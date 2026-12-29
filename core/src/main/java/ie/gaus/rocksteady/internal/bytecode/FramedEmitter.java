package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.Body.*;
import static ie.gaus.rocksteady.internal.bytecode.BytecodeLinkage.*;
import static ie.gaus.rocksteady.internal.bytecode.BytecodeLinkage.Optimized.*;
import static java.lang.constant.ConstantDescs.*;

import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.objects.SiteKind;
import ie.gaus.rocksteady.internal.runtime.Handover;
import java.lang.classfile.*;
import java.lang.classfile.instruction.*;
import java.lang.constant.*;
import java.util.*;
import java.util.function.IntBinaryOperator;
import java.util.function.IntPredicate;
import java.util.function.IntUnaryOperator;

/**
 * The framed entry, `run`. The frame holds every register on entry and whenever control leaves, so
 * the runtime operations shared with baseline code see the state they expect. It can start at each
 * entry of the plan.
 *
 * <p>The emitter splits a framed entry that is too large for the JIT into parts, one method for
 * each range of instructions in a [SplitPlan]. A jump to another part puts the registers in the
 * frame and returns [#CONTINUE], and `run` calls the part that holds the frame's pc.
 */
final class FramedEmitter extends OpEmitter {
  // What a part returns to say: continue in the part that holds the frame's pc. A part returns 0
  // when it cannot start at the frame's pc, and 1 when the frame is complete or must continue in
  // the trampoline.
  static final int CONTINUE = 2;
  static final String PART_NAME = "part$";
  static final MethodTypeDesc PART = MethodTypeDesc.of(CD_int, REALM, FRAME);

  private final int tempL, tempX;
  private final boolean sites;
  // The instructions this method holds.
  private final int lo, hi;
  private final boolean part, measure;
  private Label redispatch;

  FramedEmitter(
      Body body, TypeFlow flow, StoragePlan plan, FramelessPlan frameless, boolean sites) {
    this(body, flow, plan, frameless, sites, 0, body.n, false, false);
  }

  /// The method for the instructions from lo to hi, which is a part if part is true.
  ///
  /// @param measure true to mark the code of each instruction with a line number and to leave out
  ///   the code that puts registers in the frame before a jump to another part. The compiler builds
  ///   such a method only to find the size of each instruction's code.
  FramedEmitter(
      Body body,
      TypeFlow flow,
      StoragePlan plan,
      FramelessPlan frameless,
      boolean sites,
      int lo,
      int hi,
      boolean part,
      boolean measure) {
    super(body, flow, plan, frameless);
    this.sites = sites;
    storage = plan.storage;
    slot = plan.slot;
    tempD = plan.tempD;
    tempO = plan.tempO;
    tempF = plan.tempF;
    tempL = plan.tempL;
    tempX = plan.tempX;
    this.lo = lo;
    this.hi = hi;
    this.part = part;
    this.measure = measure;
  }

  // Line numbers in a measured method: 0 for code that no instruction owns, else one more than
  // the instruction's distance from the start of the method's range.
  private void line(int pc) {
    if (measure) out.lineNumber(pc < 0 ? 0 : pc - lo + 1);
  }

  void emit(CodeBuilder out) {
    if (!part || measure) {
      emit(out, null);
      return;
    }
    // A part uses few of the registers of the body. Its locals get slots in the order of first
    // use, so that each frame of its stack map is small. The JVM needs these frames, and the time
    // to compute them grows with the number of locals.
    int[] map = new int[tempX + 1];
    Arrays.fill(map, -1);
    int[] next = {0};
    IntBinaryOperator mapped =
        (s, size) -> {
          if (map[s] < 0) {
            map[s] = next[0];
            next[0] += size;
          }
          return map[s];
        };
    // The transform knows the locals that the method uses only at its end, so it keeps the code
    // until then. The code that sets the locals then goes first, and no backward jump goes to the
    // start, which the JVM would count as a loop.
    var kept = new ArrayList<CodeElement>();
    var remap =
        new CodeTransform() {
          @Override
          public void accept(CodeBuilder c, CodeElement e) {
            if (e instanceof LoadInstruction l)
              e =
                  LoadInstruction.of(
                      l.typeKind(), mapped.applyAsInt(l.slot(), l.typeKind().slotSize()));
            else if (e instanceof StoreInstruction st)
              e =
                  StoreInstruction.of(
                      st.typeKind(), mapped.applyAsInt(st.slot(), st.typeKind().slotSize()));
            else if (e instanceof IncrementInstruction i)
              e = IncrementInstruction.of(mapped.applyAsInt(i.slot(), 1), i.constant());
            kept.add(e);
          }

          @Override
          public void atEnd(CodeBuilder c) {
            FramedEmitter.this.out = c;
            initialize(map);
            kept.forEach(c::with);
          }
        };
    for (int s = 0; s < 3; s++) mapped.applyAsInt(s, 1);
    out.transforming(remap, inner -> emit(inner, map));
  }

  // Each local has a value of its type from the start, so that most stack map frames are the
  // same as the frame before them (see LocalDefaults). With a map, only the locals that the
  // method uses get a value, in their slots from the map.
  private void initialize(int[] map) {
    IntPredicate used = s -> map == null || map[s] >= 0;
    IntUnaryOperator at = s -> map == null ? s : map[s];
    if (used.test(tempL)) out.iconst_0().istore(at.applyAsInt(tempL));
    out.dconst_0();
    for (int r = 0; r < flow.width; r++)
      if (storage[r] == D && used.test(slot[r])) out.dup2().dstore(at.applyAsInt(slot[r]));
    if (used.test(tempD)) out.dstore(at.applyAsInt(tempD));
    else out.pop2();
    out.iconst_0();
    for (int r = 0; r < flow.width; r++)
      if (storage[r] == B && used.test(slot[r])) out.dup().istore(at.applyAsInt(slot[r]));
    out.pop();
    out.aconst_null().checkcast(CD_Object);
    for (int r = 0; r < flow.width; r++)
      if (storage[r] == LOCAL && used.test(slot[r])) out.dup().astore(at.applyAsInt(slot[r]));
    if (used.test(tempO)) out.astore(at.applyAsInt(tempO));
    else out.pop();
    if (used.test(tempX)) out.aconst_null().checkcast(JS_EXCEPTION).astore(at.applyAsInt(tempX));
  }

  private void emit(CodeBuilder out, int[] map) {
    this.out = out;
    int n = body.n, registers = body.registers;
    labels = new Label[n + 1];
    Arrays.setAll(labels, k -> out.newLabel());
    line(-1);
    out.aload(1).getfield(FRAME, "regs", CD_Object.arrayType()).astore(2);
    if (map == null) initialize(null);
    Label refuse = out.newLabel();
    List<SwitchCase> cases = new ArrayList<>();
    Map<Integer, Label> resumes = new TreeMap<>();
    plan.entries.stream()
        .filter(p -> p >= lo && p < hi)
        .forEach(
            p -> {
              Label l = out.newLabel();
              resumes.put(p, l);
              cases.add(SwitchCase.of(p, l));
            });
    out.aload(1).getfield(FRAME, "pc", CD_int).lookupswitch(refuse, cases);
    out.labelBinding(refuse).iconst_0().ireturn();
    redispatch = out.newLabel();
    Map<String, Label> handlers = new LinkedHashMap<>();
    Map<String, int[]> handlerStates = new HashMap<>();
    Map<String, BitSet> handlerRegisters = new HashMap<>();
    Map<String, Integer> handlerFirst = new HashMap<>();
    resumes.forEach(
        (p, l) -> {
          out.labelBinding(l);
          line(p);
          resume(p);
          out.goto_(labels[p]);
        });
    for (int pc = lo; pc < hi; pc++) {
      out.labelBinding(labels[pc]);
      line(pc);
      int[] st = flow.state(pc);
      if (st == null) continue;
      if (plan.handsOverBlock(pc)) {
        Label whole = out.newLabel();
        out.aload(0).loadConstant(plan.blockLength(pc));
        CHARGE_WHOLE.emit(out).ifne(whole);
        spillAll(st, flow.live(pc));
        out.aload(0).aload(1).loadConstant(pc);
        EXIT.emit(out).iconst_1().ireturn();
        out.labelBinding(whole);
      } else if (plan.exact && flow.handling(pc) == Handling.NATIVE && plan.starts.get(pc)) {
        out.aload(0).aload(1).loadConstant(pc).loadConstant(plan.blockLength(pc));
        CHARGE_BLOCK.emit(out);
      }
      switch (flow.handling(pc)) {
        case EXIT -> {
          spillAll(st, flow.live(pc));
          out.aload(0).aload(1).loadConstant(pc);
          EXIT.emit(out).iconst_1().ireturn();
        }
        case HELPER -> helper(pc);
        case NATIVE -> nativeOp(pc);
      }
      if (plan.throwsToHandler(pc)) {
        // One handler per distinct set of registers to save, which consecutive instructions
        // usually share.
        var saved = new BitSet();
        var key = new StringBuilder();
        for (int r : flow.reach(flow.guards(pc)).stream().toArray()) {
          int s = st[r];
          if (r >= registers || storage[r] == 0 || storage[r] == LOCAL || s == INIT || s == 0)
            continue;
          saved.set(r);
          key.append(r).append(':').append(s).append(',');
        }
        String id = key.toString();
        Label handler = handlers.computeIfAbsent(id, k -> out.newLabel());
        handlerStates.putIfAbsent(id, st);
        handlerRegisters.putIfAbsent(id, saved);
        handlerFirst.putIfAbsent(id, pc);
        out.exceptionCatch(labels[pc], labels[pc + 1], handler, JS_EXCEPTION);
      }
    }
    // The end of the range comes next, so the last instruction's handler range ends here.
    out.labelBinding(labels[hi]);
    line(-1);
    leaveFor(hi);
    for (int to : outside()) {
      out.labelBinding(labels[to]);
      line(-1);
      leaveFor(to);
    }
    // A throw that a try statement of this activation catches continues here. The JVM stack
    // does not unwind, so a try in a directly called function stays in that function.
    handlers.forEach(
        (id, label) -> {
          out.labelBinding(label).astore(tempX);
          line(handlerFirst.get(id));
          spillAll(handlerStates.get(id), handlerRegisters.get(id));
          out.aload(0).aload(1).aload(tempX);
          CAUGHT.emit(out).goto_(redispatch);
        });
    // Completions that leave a try block resume at the frame's pc, or leave if it has no entry.
    // A part leaves for the part that holds the pc, which refuses it if it has no entry there.
    Label leave = out.newLabel();
    out.labelBinding(redispatch);
    line(-1);
    out.aload(1).getfield(FRAME, "pc", CD_int).lookupswitch(leave, cases);
    out.labelBinding(leave).loadConstant(part ? CONTINUE : 1).ireturn();
  }

  // The instructions outside the range that code in the range jumps to, except its end.
  private SortedSet<Integer> outside() {
    var result = new TreeSet<Integer>();
    for (int pc = lo; pc < hi; pc++)
      if (flow.reached(pc))
        for (int to : SplitPlan.jumps(body, flow, pc))
          if ((to < lo || to > hi) && to <= body.n) result.add(to);
    return result;
  }

  // Code that continues at an instruction outside the range: the end of the body, or the part
  // that holds the instruction, which can start there.
  private void leaveFor(int to) {
    if (to == body.n) {
      out.aload(1);
      FINISH.emit(out).iconst_1().ireturn();
    } else if (measure || !flow.reached(to)) out.loadConstant(CONTINUE).ireturn();
    else {
      if (!plan.entries.get(to)) throw new AssertionError("Jump to another part at " + to);
      spillAll(flow.state(to), flow.live(to));
      setPc(to);
      out.loadConstant(CONTINUE).ireturn();
    }
  }

  // The frame holds every register on entry. Check what the code assumes and unbox.
  private void resume(int p) {
    BitSet live = flow.live(p);
    for (int r = live.nextSetBit(0); r >= 0; r = live.nextSetBit(r + 1)) resumeRegister(p, r);
  }

  private void resumeRegister(int p, int r) {
    int s = flow.state(p)[r];
    if (r >= body.registers || s != D && s != B) return;
    Label ok = out.newLabel();
    ClassDesc type = s == D ? CD_Double : CD_Boolean;
    out.aload(2).loadConstant(r).aaload().instanceOf(type).ifne(ok);
    out.aload(0).aload(1).loadConstant(p).loadConstant(body.site(p, r));
    DEOPTIMIZE.emit(out).iconst_1().ireturn();
    out.labelBinding(ok);
    if (storage[r] == D)
      out.aload(2)
          .loadConstant(r)
          .aaload()
          .checkcast(CD_Double)
          .invokevirtual(CD_Double, "doubleValue", MethodTypeDesc.of(CD_double))
          .dstore(slot[r]);
    else if (storage[r] == B)
      out.aload(2)
          .loadConstant(r)
          .aaload()
          .checkcast(CD_Boolean)
          .invokevirtual(CD_Boolean, "booleanValue", MethodTypeDesc.of(CD_boolean))
          .istore(slot[r]);
  }

  private void spill(int r, int s) {
    // Pseudo registers are never live where the code needs the frame.
    if (r >= body.registers || storage[r] == 0 || storage[r] == LOCAL || s == INIT || s == 0)
      return;
    if (Integer.bitCount(s) != 1) throw new AssertionError("Inexact state");
    out.aload(2).loadConstant(r);
    constantOrLocal(r, s);
    out.aastore();
  }

  private void spillAll(int[] st, BitSet registers) {
    registers.stream().forEach(r -> spill(r, st[r]));
  }

  @Override
  void initialValue(int r) {
    out.aload(2).loadConstant(r).aaload();
  }

  @Override
  void setPc(int pc) {
    out.aload(1).loadConstant(pc).putfield(FRAME, "pc", CD_int);
  }

  @Override
  void returnOp(int pc, int a, int[] st) {
    out.aload(1);
    loadObject(a, st[a]);
    COMPLETE.emit(out).iconst_1().ireturn();
  }

  @Override
  void thrown() {
    out.iconst_1().ireturn();
  }

  @Override
  void loopStep(int pc) {
    out.aload(0).aload(1).loadConstant(pc + 1);
    LOOP_STEP.emit(out);
  }

  @Override
  void jump(int pc, int t) {
    // The step comes first, as the code at the loop header does not take it.
    if (loopsBack(pc, t)) loopStep(pc);
    if (t <= pc && plan.counting) {
      // A loop in generic code that runs long enough is worth a specialization now, not after
      // enough calls. Hand the frame over at the loop header if the specialization worked.
      Label go = out.newLabel();
      out.iinc(tempL, 1).iload(tempL).loadConstant(TierPolicy.LOOP_HANDOVER).if_icmplt(go);
      spillAll(flow.state(t), flow.live(t));
      setPc(t);
      out.aload(0).aload(1);
      LOOP_HOT.emit(out).ifeq(go).iconst_1().ireturn();
      out.labelBinding(go);
    }
    out.goto_(labels[t]);
  }

  @Override
  void speculatedResult(int pc) {
    int d = body.ops.get(pc).dest();
    Label ok = out.newLabel();
    out.astore(tempO).aload(tempO).instanceOf(CD_Double).ifne(ok);
    out.aload(2).loadConstant(d).aload(tempO).aastore();
    spillAll(flow.after(pc, flow.state(pc)), minus(flow.live(pc + 1), d));
    out.aload(0).aload(1).loadConstant(pc + 1).loadConstant(pc);
    DEOPTIMIZE.emit(out).iconst_1().ireturn();
    out.labelBinding(ok);
    out.aload(tempO)
        .checkcast(CD_Double)
        .invokevirtual(CD_Double, "doubleValue", MethodTypeDesc.of(CD_double));
    storeDouble(d);
  }

  @Override
  void callContext(int pc) {
    // The frame continues after the call, also when the callee hands its frames over to it. A
    // frameless callee does not store this position.
    out.aload(1).loadConstant(pc + 1).putfield(FRAME, "pc", CD_int);
    out.aload(0)
        .aload(1)
        .loadConstant(pc)
        .aload(1)
        .getfield(FRAME, "depth", CD_int)
        .aload(1)
        .getfield(FRAME, "nesting", CD_int);
  }

  // Anything but a number returns as one particular NaN, with the value left in the realm.
  @Override
  void numberReturned(int pc) {
    int d = body.ops.get(pc).dest();
    Label passed = out.newLabel();
    out.dstore(tempD).dload(tempD);
    out.invokestatic(CD_Double, "doubleToRawLongBits", MethodTypeDesc.of(CD_long, CD_double));
    out.loadConstant(Handover.PASSED).lcmp().ifeq(passed);
    out.dload(tempD).dstore(slot[d]).goto_(labels[pc + 1]).labelBinding(passed);
    out.aload(0);
    TAKEN.emit(out);
  }

  // A call in tail position, outside any try, as the trampoline would make it: the callee takes
  // the place of this frame. A frameless callee runs as a JVM call and its result is this frame's
  // result. Baseline takes no step for this frame's return then, but the trampoline does, so the
  // frame refunds that step first. A callee that left frames hands them over in place of this
  // frame. A built-in leaves this frame in place, and the frame continues with its value.
  @Override
  boolean tailCall(int pc) {
    return body.tail(pc) && flow.guards(pc) == null && !body.code.async() && !body.code.generator();
  }

  private void tailDirectCall(int pc, Label general, Label done) {
    int d = body.ops.get(pc).dest();
    Label hosted = out.newLabel(), returned = out.newLabel();
    TAIL_REPLACES.emit(out.aload(1)).ifeq(general);
    framelessCall(pc);
    out.astore(tempO).aload(tempO).getstatic(REALM, "DECLINED", CD_Object).if_acmpeq(general);
    out.aload(tempO).getstatic(REALM, "SUSPENDED", CD_Object).if_acmpne(hosted);
    out.aload(0).aload(1).loadConstant(d);
    ADOPT.emit(out);
    setPc(pc + 1);
    out.iconst_1().ireturn();
    out.labelBinding(hosted);
    out.aload(tempO).getstatic(REALM, "HOSTED", CD_Object).if_acmpne(returned);
    out.aload(0);
    HOSTED.emit(out).astore(tempO);
    result(pc, done);
    out.labelBinding(returned);
    out.aload(0).aload(1).aload(tempO);
    TAIL_RETURNED.emit(out).iconst_1().ireturn();
  }

  // A closure with a frameless entry runs as a JVM call with its arguments passed straight from
  // this frame's registers, numbers unboxed where both sides allow it. Any other callee, or one
  // the site declines, takes the general path.
  private void directCall(int pc, Label general, Label done) {
    var i = body.ops.get(pc);
    int d = i.dest();
    Label returned = out.newLabel();
    framelessCall(pc);
    out.astore(tempO).aload(tempO).getstatic(REALM, "DECLINED", CD_Object).if_acmpeq(general);
    out.aload(tempO).getstatic(REALM, "SUSPENDED", CD_Object).if_acmpne(returned);
    out.aload(0).aload(1).loadConstant(d);
    ADOPT.emit(out).goto_(done);
    out.labelBinding(returned);
    result(pc, done);
  }

  // The result of a direct call, in tempO, goes to its register.
  private void result(int pc, Label done) {
    int[] st = flow.state(pc);
    int d = body.ops.get(pc).dest();
    boolean unboxed = flow.speculated(pc, st) && storage[d] == D;
    if (unboxed) {
      Label boxed = out.newLabel();
      out.aload(tempO).instanceOf(CD_Double).ifeq(boxed);
      out.aload(tempO)
          .checkcast(CD_Double)
          .invokevirtual(CD_Double, "doubleValue", MethodTypeDesc.of(CD_double))
          .dstore(slot[d])
          .goto_(labels[pc + 1])
          .labelBinding(boxed);
    }
    out.aload(2).loadConstant(d).aload(tempO).aastore().goto_(done);
  }

  // A read, an assignment, a name or the receiver that a site answers needs no spill and no
  // position in the frame: the site takes the step at pc itself. Only DECLINED takes the general
  // path.
  private void siteFirst(int pc) {
    var i = body.ops.get(pc);
    int[] st = flow.state(pc);
    if (!sites || flow.regions.dynamic(pc)) return;
    boolean keyed = i.data() instanceof String || i.data() instanceof Integer;
    if (i.op() == Op.PUT && i.dest() == 0 && keyed) {
      Label general = out.newLabel();
      out.aload(0).aload(1);
      writeSite(pc);
      out.ifeq(general).goto_(labels[pc + 1]);
      out.labelBinding(general);
      return;
    }
    boolean value =
        switch (i.op()) {
          case PROPERTY -> i.right() == 0 && keyed;
          // An arrow function's receiver is the one it closed over.
          case THIS -> !body.code.arrow();
          case GET -> true;
          default -> false;
        };
    // A result that is not a speculated number goes to the frame, as the helper leaves it.
    if (!value || !flow.speculated(pc, st) && storage[i.dest()] != 0) return;
    switch (i.op()) {
      case PROPERTY -> {
        out.aload(0).aload(1);
        readSite(pc);
      }
      case GET -> {
        out.aload(0).aload(1).loadConstant(plan.nameSites[pc]).loadConstant(pc);
        FRAMED_GET.emit(out);
      }
      case THIS -> {
        if (plan.exact) {
          out.aload(0).aload(1).aload(1).getfield(FRAME, "receiver", CD_Object);
          out.loadConstant(i.data() == Boolean.TRUE ? 1 : 0).loadConstant(pc);
          FRAMELESS_THIS.emit(out);
        } else {
          out.aload(0).aload(1).getfield(FRAME, "receiver", CD_Object);
          out.loadConstant(i.data() == Boolean.TRUE ? 1 : 0);
          FRAMELESS_THIS_COARSE.emit(out);
        }
      }
      default -> throw new AssertionError(i.op());
    }
    Label declined = out.newLabel();
    out.dup().getstatic(REALM, "DECLINED", CD_Object).if_acmpeq(declined);
    if (flow.speculated(pc, st)) speculatedResult(pc);
    else storeObject(i.dest());
    out.goto_(labels[pc + 1]);
    out.labelBinding(declined).pop();
  }

  private void helper(int pc) {
    var i = body.ops.get(pc);
    int[] st = flow.state(pc);
    siteFirst(pc);
    Label done = null;
    if (body.direct(pc) || tailCall(pc)) {
      Label general = out.newLabel();
      done = out.newLabel();
      if (body.direct(pc)) directCall(pc, general, done);
      else tailDirectCall(pc, general, done);
      out.labelBinding(general);
    }
    body.reads(pc).stream().forEach(r -> spill(r, st[r]));
    setPc(pc);
    if (TierPolicy.SPECIALIZED && i.op() == Op.PROPERTY)
      out.aload(0)
          .aload(1)
          .invokedynamic(
              DynamicCallSiteDesc.of(
                  LINK, SiteKind.READ.site(pc), MethodTypeDesc.of(CD_void, REALM, FRAME)));
    else if (TierPolicy.SPECIALIZED && i.op() == Op.PUT)
      out.aload(0)
          .aload(1)
          .invokedynamic(
              DynamicCallSiteDesc.of(
                  LINK, SiteKind.WRITE.site(pc), MethodTypeDesc.of(CD_void, REALM, FRAME)));
    else if (TierPolicy.SPECIALIZED && i.op() == Op.GET)
      CACHED_GET.emit(
          out.aload(0).aload(1).loadConstant(plan.nameSites[pc]).loadConstant(plan.names));
    else operation(i.op()).emit(out.aload(0).aload(1));
    if (i.op() == Op.THROW) {
      out.iconst_1().ireturn();
      return;
    }
    if (flow.regions.dynamic(pc)) {
      int to = flow.regions.expected(pc);
      out.aload(1).getfield(FRAME, "pc", CD_int).loadConstant(to).if_icmpeq(labels[to]);
      spillAll(st, flow.reach(flow.transfers(pc)));
      out.goto_(redispatch);
      return;
    }
    if (done != null) out.labelBinding(done);
    int[] after = flow.after(pc, st);
    if (i.op() == Op.YIELD) {
      // The generator or async function is suspended. It resumes at the next instruction.
      spillAll(after, flow.suspended(pc));
      out.iconst_1().ireturn();
      return;
    }
    if (CHILD.contains(i.op())) {
      Label run = out.newLabel();
      HAS_CHILD.emit(out.aload(1)).ifeq(run);
      spillAll(after, flow.suspended(pc));
      out.iconst_1().ireturn();
      out.labelBinding(run);
    }
    if (i.op() == Op.NEXT)
      out.aload(1).getfield(FRAME, "pc", CD_int).loadConstant(pc + 1).if_icmpne(labels[target(i)]);
    if (flow.speculated(pc, st)) {
      int d = i.dest();
      Label ok = out.newLabel();
      out.aload(2).loadConstant(d).aaload().instanceOf(CD_Double).ifne(ok);
      spillAll(after, minus(flow.live(pc + 1), d));
      out.aload(0).aload(1).loadConstant(pc + 1).loadConstant(pc);
      DEOPTIMIZE.emit(out).iconst_1().ireturn();
      out.labelBinding(ok);
      if (storage[d] == D)
        out.aload(2)
            .loadConstant(d)
            .aaload()
            .checkcast(CD_Double)
            .invokevirtual(CD_Double, "doubleValue", MethodTypeDesc.of(CD_double))
            .dstore(slot[d]);
    }
  }
}
