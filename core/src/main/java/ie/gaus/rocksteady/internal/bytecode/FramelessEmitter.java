package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.Body.*;
import static ie.gaus.rocksteady.internal.bytecode.BytecodeLinkage.*;
import static ie.gaus.rocksteady.internal.bytecode.BytecodeLinkage.Optimized.*;
import static ie.gaus.rocksteady.internal.bytecode.CallProtocol.*;
import static java.lang.constant.ConstantDescs.*;

import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.ir.Operator;
import ie.gaus.rocksteady.internal.runtime.Handover;
import java.lang.classfile.*;
import java.lang.classfile.instruction.*;
import java.lang.constant.*;
import java.util.*;

/**
 * A frameless entry, `call`, or its typed form, `callTyped`. It runs the same instructions for a
 * call from optimized code, with every register in a JVM local and no frame. It does the pure
 * instructions, cached name and property reads and calls to other frameless entries itself. At
 * anything else it builds the frame, stores the live registers and continues in the framed entry at
 * that instruction. Thus only the common path has two implementations. An entry that is too large
 * for the JIT to compile quickly is a chain of methods (see {@link FramelessParts}).
 */
final class FramelessEmitter extends OpEmitter {
  // The typed entry takes the parameters in typedDoubles as doubles, and returns a double if
  // typedReturn is true.
  private final boolean typed;
  private int act, tempR;
  // The local that keeps what THIS gives at the coarse level, or -1. The receiver is the same for
  // the whole call, so the entry finds the value once.
  private int thisLocal = -1;
  // The instruction whose code the entry emits now, and whether the entry has line numbers.
  private int linePc;
  private boolean lines;
  // Returns whose block already paid for the exit from the call.
  private final BitSet paidReturns = new BitSet();
  // The methods of the entry, or null if it is one method.
  private final FramelessParts parts;
  // Whether cold paths that take the same locals share a method.
  private final boolean groupColdPaths;
  // The locals that each part takes as they are: the fixed parameters and those of the entry.
  private int prefix;
  // The local that holds the entry of a part that has more than one.
  private int selector;
  // The part that the emitter makes now, or -1 for the whole entry.
  private int part = -1;
  // Whether the entry makes the arguments object only when it needs it (see Body.forwards). Until
  // then its local is null.
  private boolean lazyArguments;

  FramelessEmitter(
      Body body,
      TypeFlow flow,
      StoragePlan plan,
      FramelessPlan frameless,
      boolean typed,
      FramelessParts parts,
      boolean groupColdPaths) {
    super(body, flow, plan, frameless);
    this.typed = typed;
    this.parts = parts;
    // The call of a shared cold path passes its index, which makes a small entry larger. The JIT
    // inlines a callee only if its bytecode is small, and a small entry has few cold paths.
    this.groupColdPaths = groupColdPaths && body.n >= TierPolicy.GROUPED_COLD_PATHS;
  }

  // The JVM slot of a parameter of the entry that the emitter makes now. A body that collects its
  // arguments has the array there, and the entry copies each parameter and the arguments object
  // to the slots after it.
  private int argument(int r) {
    if (body.collects) return F_ARGS + 1 + r - body.base;
    int at = F_ARGS;
    for (int k = 0; k < r - body.base; k++) at += typedParameter(body.base + k) ? 2 : 1;
    return at;
  }

  private boolean typedParameter(int r) {
    return typed && body.parameter(r) && (frameless.typedDoubles & 1 << r - body.base) != 0;
  }

  // The result of a frameless entry: a double from a typed entry that returns numbers.
  @Override
  ClassDesc entryResult() {
    return typed && frameless.typedReturn ? CD_double : CD_Object;
  }

  // Return the value on the stack from a frameless entry.
  private void framelessReturn() {
    if (typed && frameless.typedReturn) {
      out.aload(F_REALM).swap();
      PASS.emit(out).dreturn();
    } else out.areturn();
  }

  // The return takes a step only at the exact level.
  private void leaveFrameless() {
    if (!plan.exact) return;
    out.aload(F_REALM).aload(act).aload(F_CALLEE).aload(F_CALLER).loadConstant(body.n);
    LEAVE_FRAMELESS.emit(out);
  }

  @Override
  void loopStep(int pc) {
    out.aload(F_REALM).aload(act).aload(F_CALLEE).aload(F_CALLER).loadConstant(pc + 1);
    FRAMELESS_LOOP_STEP.emit(out).astore(act);
  }

  // A call that returns before it calls anything or needs its position never has an
  // Activation. Anything that takes one makes it first.
  private CodeBuilder activation(CodeBuilder b) {
    b.aload(act).aload(F_CALLEE).aload(F_CALLER);
    ACTIVATION_OF.emit(b);
    return b.dup().astore(act);
  }

  private boolean lazy(int r) {
    return lazyArguments && body.holds(r);
  }

  // The arguments object for register r, which holds it, or null if the entry did not make it
  // yet. A store keeps a new object in r and in the register of the object, so that each later
  // use sees the same object.
  private void argumentsObject(int r, boolean store) {
    int own = argument(body.base + body.arity);
    Label made = out.newLabel();
    out.aload(slot[r]).dup().ifnonnull(made).pop();
    if (slot[r] != own) {
      Label found = out.newLabel();
      out.aload(own).dup().ifnonnull(found).pop();
      out.aload(F_REALM).aload(F_CALLEE).aload(F_ARGS);
      ARGUMENTS_OBJECT.emit(out);
      if (store) out.dup().astore(own);
      out.labelBinding(found);
    } else {
      out.aload(F_REALM).aload(F_CALLEE).aload(F_ARGS);
      ARGUMENTS_OBJECT.emit(out);
    }
    if (store) out.dup().astore(slot[r]);
    out.labelBinding(made);
  }

  // A call of apply that passes the arguments object second. While the callee is apply of the
  // realm, the call gives apply the arguments of this call and makes no arguments object. Apply
  // takes the same steps for them as for the object.
  @SuppressWarnings("unchecked")
  private void applyCall(int pc) {
    var i = body.ops.get(pc);
    int[] st = flow.state(pc);
    var args = (List<Integer>) i.data();
    int d = i.dest();
    boolean number = flow.speculated(pc, st) && storage[d] == D;
    Label other = out.newLabel(), done = out.newLabel();
    out.aload(F_REALM);
    loadObject(i.left(), st[i.left()]);
    APPLIES_THROUGH.emit(out).ifeq(other);
    loadObject(i.left(), st[i.left()]);
    callContext(pc);
    if (i.right() >= 0) loadObject(i.right(), st[i.right()]);
    else out.getstatic(SUPPORT, "UNDEFINED_VALUE", CD_Object);
    loadObject(args.getFirst(), st[args.getFirst()]);
    out.aload(F_ARGS);
    out.invokedynamic(
        DynamicCallSiteDesc.of(
            LINK_FRAMELESS,
            "apply",
            MethodTypeDesc.of(
                CD_Object,
                CD_Object,
                REALM,
                ACTIVATION,
                CD_int,
                CD_int,
                CD_int,
                CD_Object,
                CD_Object,
                CD_Object.arrayType())));
    if (number) {
      out.aload(F_REALM).swap();
      PASS.emit(out);
    }
    out.goto_(done);
    out.labelBinding(other);
    argumentsObject(args.get(1), true);
    out.pop();
    framelessCall(pc);
    out.labelBinding(done);
  }

  @Override
  void initialValue(int r) {
    if (body.given(r)) out.aload(argument(r));
    else out.aconst_null();
  }

  @Override
  boolean unset(int r, int s) {
    return s == INIT && !body.given(r) && r < body.registers || s == E;
  }

  @Override
  void setPc(int pc) {
    activation(out).loadConstant(pc).putfield(ACTIVATION, "pc", CD_int);
  }

  @Override
  void thrown() {
    if (typed && frameless.typedReturn) out.dconst_0().dreturn();
    else out.aconst_null().areturn();
  }

  @Override
  void returnOp(int pc, int a, int[] st) {
    if (typed && frameless.typedReturn && st[a] == D) {
      if (!paidReturns.get(pc)) leaveFrameless();
      loadDouble(a);
      NUMBER.emit(out).dreturn();
      return;
    }
    if (typed && frameless.typedReturn) {
      // Only after a tail call: the value waits in the realm for the caller.
      loadObject(a, st[a]);
      out.astore(tempO);
      if (!paidReturns.get(pc)) leaveFrameless();
      out.aload(tempO);
      framelessReturn();
      return;
    }
    if (paidReturns.get(pc)) {
      loadObject(a, st[a]);
      out.areturn();
      return;
    }
    loadObject(a, st[a]);
    out.astore(tempO);
    leaveFrameless();
    out.aload(tempO).areturn();
  }

  @Override
  void speculatedResult(int pc) {
    Label ok = out.newLabel();
    out.dup().instanceOf(CD_Double).ifne(ok);
    callStub(
        "result" + pc,
        true,
        deoptimizeReads(pc),
        flow.live(pc + 1).cardinality(),
        () -> deoptimizeAfter(pc));
    out.labelBinding(ok);
    out.checkcast(CD_Double).invokevirtual(CD_Double, "doubleValue", MethodTypeDesc.of(CD_double));
    storeDouble(body.ops.get(pc).dest());
  }

  // A caller without a frame passes no Activation. A stack trace takes its position from the JVM
  // stack, and a frame that a callee makes gets its callers when they adopt it.
  @Override
  void callContext(int pc) {
    out.aload(F_REALM).aconst_null().loadConstant(pc).iload(F_DEPTH).iload(F_NESTING);
  }

  @Override
  boolean tailCall(int pc) {
    return body.tail(pc);
  }

  // Build the frame at pc, store the given registers in it and leave it in tempF.
  private void materialize(int pc, int[] st, BitSet registers) {
    activation(out.aload(F_REALM).aload(F_CODE))
        .aload(F_RECEIVER)
        .iload(F_DEPTH)
        .iload(F_NESTING)
        .loadConstant(pc);
    MATERIALIZE.emit(out).astore(tempF);
    out.aload(tempF).getfield(FRAME, "regs", CD_Object.arrayType()).astore(tempR);
    registers.stream()
        .forEach(
            r -> {
              int s = st[r];
              if (r >= body.registers || s == 0) return;
              if (storage[r] != LOCAL) {
                if (s == INIT && !body.given(r)) return;
                if (Integer.bitCount(s) != 1) throw new AssertionError("Inexact state");
              }
              out.aload(tempR).loadConstant(r);
              if (storage[r] == LOCAL && (s == INIT && !body.given(r) || s == E)) entryValue(r, s);
              else if (lazy(r)) argumentsObject(r, false);
              else if (storage[r] == LOCAL) out.aload(slot[r]);
              else constantOrLocal(r, s);
              out.aastore();
            });
  }

  // Continue in the first method, in a frame, from an instruction this one does not do.
  private void handOver(int pc) {
    materialize(pc, flow.state(pc), flow.live(pc));
    out.aload(F_REALM).aload(tempF);
    out.aload(F_REALM).aload(tempF).invokestatic(OPTIMIZED, ENTRY_NAME, ENTRY);
    (plan.exact ? FINISH_FRAMELESS_EXACT : FINISH_FRAMELESS).emit(out);
    framelessReturn();
  }

  // A speculated result, in tempO, was not a number. Baseline continues after the instruction.
  private void deoptimizeAfter(int pc) {
    int d = body.ops.get(pc).dest();
    materialize(pc + 1, flow.after(pc, flow.state(pc)), minus(flow.live(pc + 1), d));
    out.aload(tempR).loadConstant(d).aload(tempO).aastore();
    out.aload(F_REALM).aload(tempF).loadConstant(pc + 1).loadConstant(pc);
    DEOPTIMIZE.emit(out);
    out.aload(F_REALM).aload(tempF);
    SUSPEND.emit(out);
    framelessReturn();
  }

  // The callee left a frame for the trampoline, so this call needs one too, to resume in after
  // the call.
  private void adoptAfter(int pc) {
    materialize(pc + 1, flow.after(pc, flow.state(pc)), flow.suspended(pc));
    out.aload(F_REALM).aload(tempF).loadConstant(body.ops.get(pc).dest());
    ADOPT_FRAMELESS.emit(out);
    framelessReturn();
  }

  // An argument of the wrong type for what the code assumes goes to baseline as it would from a
  // frame.
  private void deoptimizeEntry(int r) {
    materialize(0, flow.state(0), new BitSet());
    BitSet live = flow.live(0);
    for (int p = live.nextSetBit(0); p >= 0; p = live.nextSetBit(p + 1))
      if (body.given(p)) {
        out.aload(tempR).loadConstant(p);
        if (lazy(p)) argumentsObject(p, false);
        else out.aload(argument(p));
        out.aastore();
      }
    out.aload(F_REALM).aload(tempF).iconst_0().loadConstant(body.site(0, r));
    DEOPTIMIZE.emit(out);
    out.aload(F_REALM).aload(tempF);
    SUSPEND.emit(out);
    framelessReturn();
  }

  // An operation's result, in tempO, that is not what the frameless code expects: DECLINED
  // hands over, SUSPENDED adopts, and anything else where a number was speculated deoptimizes.
  // A typed call left any result but a number in the realm.
  private void unexpected(int pc, boolean typedCall) {
    var i = body.ops.get(pc);
    boolean call = i.op() == Op.CALL || i.op() == Op.CONSTRUCT;
    boolean spec = flow.speculated(pc, flow.state(pc));
    if (typedCall) {
      out.aload(F_REALM);
      TAKEN.emit(out).astore(tempO);
    }
    // The last possibility needs no test.
    Label next = out.newLabel();
    if (call || spec) out.aload(tempO).getstatic(REALM, "DECLINED", CD_Object).if_acmpne(next);
    handOver(pc);
    out.labelBinding(next);
    if (call) {
      next = out.newLabel();
      if (spec) out.aload(tempO).getstatic(REALM, "SUSPENDED", CD_Object).if_acmpne(next);
      adoptAfter(pc);
      out.labelBinding(next);
    }
    if (spec) deoptimizeAfter(pc);
  }

  // ------------------------------------------------------------ cold paths
  //
  // HotSpot inlines a hot callee only if its bytecode is small. Thus what a frameless entry does
  // when its guesses fail lives in private static methods of the same class. Each takes the
  // locals it reads, in order of their slots, after the value on the stack if it takes one. Then
  // it takes which cold path to take. It returns what the entry returns. Cold paths that take the
  // same locals share a method, because each method costs metaspace besides its code.

  private record Stub(
      String name,
      MethodTypeDesc type,
      int[] inputs,
      int[] map,
      boolean onStack,
      Runnable body,
      int index,
      int selector) {}

  // The cold paths of one method, and an estimate of their bytes of code.
  private static final class StubGroup {
    final String name;
    final List<Stub> stubs = new ArrayList<>();
    int bytes;

    StubGroup(String name) {
      this.name = name;
    }
  }

  private final Map<String, Stub> stubs = new LinkedHashMap<>();
  // The open method for each type of cold path, and all methods in order.
  private final Map<MethodTypeDesc, StubGroup> openGroups = new HashMap<>();
  private final List<StubGroup> groups = new ArrayList<>();
  // The JVM type of each slot of the entry that the emitter makes now.
  private ClassDesc[] slotTypes;
  // A slot past the entry's locals, which stands for the value on the stack.
  private int stacked;

  // Finish the call on the cold path with the given key.
  private void callStub(String key, boolean onStack, BitSet reads, int registers, Runnable body) {
    String name = (typed ? CallProtocol.TYPED_STUB : CallProtocol.FRAMELESS_NAME + "$") + key;
    Stub stub = stubs.computeIfAbsent(name, k -> stub(onStack, reads, registers, body));
    for (int s : stub.inputs()) out.loadLocal(TypeKind.from(slotTypes[s]), s);
    if (groupColdPaths) out.loadConstant(stub.index());
    line(FramelessLines.STUB + linePc);
    out.invokestatic(OPTIMIZED, stub.name(), stub.type());
    if (entryResult() == CD_double) out.dreturn();
    else out.areturn();
  }

  private void line(int line) {
    if (lines) out.lineNumber(line);
  }

  // The code of instruction pc follows.
  private void at(int pc) {
    linePc = pc;
    line(pc + 1);
  }

  @Override
  void tailCallLine(int pc, boolean before) {
    line(before ? FramelessLines.TAIL + pc : pc + 1);
  }

  // A stub takes the locals its body reads and its index, then has the temporaries it writes.
  private Stub stub(boolean onStack, BitSet reads, int registers, Runnable body) {
    List<ClassDesc> params = new ArrayList<>();
    int[] map = new int[stacked + 1];
    Arrays.fill(map, -1);
    int next = 0;
    if (onStack) {
      params.add(CD_Object);
      map[stacked] = next++;
    }
    int[] inputs = reads.stream().toArray();
    for (int s : inputs) {
      params.add(slotTypes[s]);
      map[s] = next;
      next += TypeKind.from(slotTypes[s]).slotSize();
    }
    int selector = -1;
    if (groupColdPaths) {
      params.add(CD_int);
      selector = next++;
    }
    for (int s : new int[] {tempO, tempF, tempR}) if (map[s] < 0) map[s] = next++;
    var type = MethodTypeDesc.of(entryResult(), params);
    // Most of the code of a cold path stores registers in the frame.
    int bytes = TierPolicy.STUB_BYTES + TierPolicy.STUB_REGISTER_BYTES * registers;
    var group = openGroups.get(type);
    if (group == null || !groupColdPaths || group.bytes + bytes > TierPolicy.STUB_GROUP_BYTES) {
      group =
          new StubGroup(
              (typed ? CallProtocol.TYPED_STUB + "cold" : FRAMELESS_NAME + COLD_MARK)
                  + groups.size());
      openGroups.put(type, group);
      groups.add(group);
    }
    var stub = new Stub(group.name, type, inputs, map, onStack, body, group.stubs.size(), selector);
    group.stubs.add(stub);
    group.bytes += bytes;
    return stub;
  }

  // The entry's locals that materialize reads for these registers in these states, and those
  // every cold path reads.
  private BitSet materialReads(int[] st, BitSet registers) {
    BitSet reads = new BitSet();
    reads.set(0, F_ARGS);
    // The arguments array, from which materialize can make the arguments object, and the local
    // that can hold the object already.
    if (lazyArguments) {
      reads.set(F_ARGS);
      reads.set(argument(body.base + body.arity));
    }
    registers.stream()
        .forEach(
            r -> {
              int s = st[r];
              if (r >= body.registers || s == 0) return;
              if (storage[r] == LOCAL) {
                if (!(s == INIT && !body.given(r) || s == E)) reads.set(slot[r]);
              } else if (s == D || s == B) reads.set(slot[r]);
              else if (s == INIT && body.given(r)) reads.set(argument(r));
            });
    return reads;
  }

  private BitSet handOverReads(int pc) {
    return materialReads(flow.state(pc), flow.live(pc));
  }

  private BitSet deoptimizeReads(int pc) {
    return materialReads(
        flow.after(pc, flow.state(pc)), minus(flow.live(pc + 1), body.ops.get(pc).dest()));
  }

  private BitSet entryReads() {
    BitSet reads = materialReads(flow.state(0), new BitSet());
    BitSet live = flow.live(0);
    for (int p = live.nextSetBit(0); p >= 0; p = live.nextSetBit(p + 1))
      if (body.given(p)) reads.set(argument(p));
    return reads;
  }

  private BitSet unexpectedReads(int pc) {
    BitSet reads = handOverReads(pc);
    var op = body.ops.get(pc).op();
    if (op == Op.CALL || op == Op.CONSTRUCT)
      reads.or(materialReads(flow.after(pc, flow.state(pc)), flow.suspended(pc)));
    if (flow.speculated(pc, flow.state(pc))) reads.or(deoptimizeReads(pc));
    return reads;
  }

  // The registers that the cold path of unexpected stores in frames, for its estimate of size.
  private int unexpectedRegisters(int pc) {
    int registers = flow.live(pc).cardinality();
    var op = body.ops.get(pc).op();
    if (op == Op.CALL || op == Op.CONSTRUCT) registers += flow.suspended(pc).cardinality();
    if (flow.speculated(pc, flow.state(pc))) registers += flow.live(pc + 1).cardinality();
    return registers;
  }

  private static int mapped(int[] map, int slot) {
    if (slot >= map.length || map[slot] < 0)
      throw new AssertionError("Stub reads an unplanned local");
    return map[slot];
  }

  private void stubBody(CodeBuilder b, boolean onStack, Runnable body) {
    out = b;
    if (onStack) out.aload(stacked).astore(tempO);
    body.run();
  }

  // The cold paths of one method, each at its index.
  private void emitStubs(CodeBuilder b, List<Stub> group) {
    if (group.size() == 1) {
      emitStub(b, group.getFirst());
      return;
    }
    var cases = new ArrayList<SwitchCase>();
    for (int k = 0; k < group.size(); k++) cases.add(SwitchCase.of(k, b.newLabel()));
    b.iload(group.getFirst().selector())
        .tableswitch(0, group.size() - 1, cases.getLast().target(), cases);
    for (int k = 0; k < group.size(); k++) {
      b.labelBinding(cases.get(k).target());
      emitStub(b, group.get(k));
    }
  }

  private void emitStub(CodeBuilder b, Stub stub) {
    int[] map = stub.map();
    CodeTransform remap =
        (c, e) -> {
          if (e instanceof LoadInstruction l) c.loadLocal(l.typeKind(), mapped(map, l.slot()));
          else if (e instanceof StoreInstruction s)
            c.storeLocal(s.typeKind(), mapped(map, s.slot()));
          else if (e instanceof IncrementInstruction i) c.iinc(mapped(map, i.slot()), i.constant());
          else c.with(e);
        };
    b.transforming(remap, inner -> stubBody(inner, stub.onStack(), stub.body()));
  }

  // ------------------------------------------------------------ emission

  /** Adds the entry and its cold paths to the class. */
  void emit(ClassBuilder c) {
    int width = flow.width, base = body.base, arity = body.arity;
    storage = plan.storage.clone();
    lazyArguments =
        body.forwards
            && !typed
            && body.forwarded.stream().allMatch(r -> storage[r] == 0 || storage[r] == LOCAL);
    slot = new int[width];
    int next = argument(base + arity) + (body.collects ? 1 : 0);
    act = F_PC;
    for (int r = 0; r < width; r++) {
      if (storage[r] == 0) storage[r] = LOCAL;
      // A boxed parameter stays in its argument, and so does one that arrives as a double.
      if (storage[r] == LOCAL && body.given(r) || typedParameter(r)) slot[r] = argument(r);
      else {
        slot[r] = next;
        next += storage[r] == D ? 2 : 1;
      }
    }
    prefix = argument(base + arity) + (body.collects ? 1 : 0);
    tempD = next;
    tempO = next + 2;
    tempF = next + 3;
    tempR = next + 4;
    stacked = next + 5;
    thisLocal = sameThis() ? stacked + 1 : -1;
    selector = stacked + 2;
    slotTypes = new ClassDesc[stacked + 3];
    var type =
        typed
            ? typedType(arity, frameless.typedDoubles, frameless.typedReturn)
            : body.collects ? collectingType() : framelessType(arity);
    for (int k = 0; k < type.parameterCount(); k++) {
      int at = k < F_ARGS || body.collects ? k : argument(base + k - F_ARGS);
      slotTypes[at] = type.parameterType(k);
    }
    if (body.collects)
      for (int r = base; r <= base + arity; r++) slotTypes[argument(r)] = CD_Object;
    slotTypes[act] = ACTIVATION;
    for (int r = 0; r < width; r++)
      if (!(storage[r] == LOCAL && body.given(r) || typedParameter(r)))
        slotTypes[slot[r]] = storage[r] == D ? CD_double : storage[r] == B ? CD_boolean : CD_Object;
    slotTypes[tempD] = CD_double;
    slotTypes[tempO] = CD_Object;
    slotTypes[tempF] = FRAME;
    slotTypes[tempR] = CD_Object.arrayType();
    slotTypes[stacked] = CD_Object;
    slotTypes[stacked + 1] = CD_Object;
    slotTypes[selector] = CD_int;
    String name = typed ? TYPED_NAME : FRAMELESS_NAME;
    if (parts == null) method(c, name, type, ClassFile.ACC_STATIC, -1);
    else
      for (int k = 0; k < parts.parts(); k++) {
        // No earlier part continues in a part without entries.
        if (k > 0 && parts.entries[k].length == 0) continue;
        if (k == 0) method(c, name, type, ClassFile.ACC_STATIC, 0);
        else
          method(
              c, partName(typed, k), partType(k), ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, k);
      }
    for (var group : groups)
      c.withMethodBody(
          group.name,
          group.stubs.getFirst().type(),
          ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC,
          b -> emitStubs(b, group.stubs));
    if (readsNames)
      c.withMethodBody(
          nameGetName(),
          NAME_GET,
          ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC,
          FramelessEmitter::emitNameGet);
  }

  // ------------------------------------------------------------ name reads

  // Whether the entry reads a name at the coarse level, and so calls the method of nameGetName.
  private boolean readsNames;

  private String nameGetName() {
    return (typed ? CallProtocol.TYPED_STUB : CallProtocol.FRAMELESS_NAME + "$") + "name";
  }

  // Scopes.framelessGetCoarse, with the test of a hit in the generated class. A shared
  // method has one branch profile for all scripts. When a closure of a different script misses
  // often, the JIT keeps the call of the miss path in each inlined copy. It also keeps the register
  // spills around it. Here only the reads of this body make the profile. The method takes the
  // realm, the closure, the site, the number of sites and the pc.
  private static void emitNameGet(CodeBuilder b) {
    int cache = 5, hit = 6, value = 7;
    Label miss = b.newLabel();
    b.aload(1).getfield(CLOSURE, "names", CD_Object.arrayType()).astore(cache);
    b.aload(cache).ifnull(miss);
    b.aload(cache).iload(2).aaload().astore(value);
    b.aload(value).instanceOf(NAME_HIT).ifeq(miss);
    b.aload(value).checkcast(NAME_HIT).astore(hit);
    b.aload(hit).getfield(NAME_HIT, "env", ENVIRONMENT_CLASS);
    b.aload(1).getfield(CLOSURE, "outer", ENVIRONMENT_CLASS).if_acmpne(miss);
    b.aload(hit).getfield(NAME_HIT, "epoch", CD_long);
    BINDING_EPOCH.emit(b.aload(0)).lcmp().ifne(miss);
    b.aload(hit).getfield(NAME_HIT, "cell", BINDING_CELL);
    b.getfield(BINDING_CELL, "value", CD_Object).astore(value);
    b.aload(value).getstatic(SUPPORT, "EMPTY", CD_Object).if_acmpeq(miss);
    b.aload(value).instanceOf(LAZY_BINDING).ifne(miss);
    b.aload(hit).iconst_0().putfield(NAME_HIT, "misses", CD_int);
    b.aload(value).areturn();
    b.labelBinding(miss);
    b.aload(0).aload(1).iload(2).iload(3).iload(4);
    FRAMELESS_GET_COARSE.emit(b).areturn();
  }

  // Adds one method of the entry: the whole entry for part -1.
  private void method(ClassBuilder c, String name, MethodTypeDesc type, int flags, int part) {
    c.withMethodBody(
        name,
        type,
        flags,
        method ->
            // A line number takes effect only at the next instruction. This makes sure that each
            // line covers some code, and that the last one does not start at the end of the method.
            method.transforming(
                defaults(type, part),
                b ->
                    b.transforming(
                        new CodeTransform() {
                          private LineNumber pending;

                          @Override
                          public void accept(CodeBuilder c, CodeElement e) {
                            if (e instanceof LineNumber line) pending = line;
                            else {
                              if (pending != null && e instanceof Instruction) {
                                c.with(pending);
                                pending = null;
                              }
                              c.with(e);
                            }
                          }
                        },
                        inner -> {
                          if (part <= 0) {
                            out = inner;
                            body(part);
                            return;
                          }
                          // A later part has the locals of the whole entry in other slots.
                          int[] map = partSlots(part);
                          inner.transforming(
                              (t, e) -> {
                                if (e instanceof LoadInstruction l)
                                  t.loadLocal(l.typeKind(), mapped(map, l.slot()));
                                else if (e instanceof StoreInstruction st)
                                  t.storeLocal(st.typeKind(), mapped(map, st.slot()));
                                else if (e instanceof IncrementInstruction i)
                                  t.iinc(mapped(map, i.slot()), i.constant());
                                else t.with(e);
                              },
                              partBuilder -> {
                                out = partBuilder;
                                body(part);
                              });
                        })));
  }

  // Values for the locals of a method of the entry, in the slots of that method.
  private LocalDefaults defaults(MethodTypeDesc type, int part) {
    if (part <= 0) return new LocalDefaults(LocalDefaults.first(type), slotTypes);
    int[] map = partSlots(part);
    var types = new ClassDesc[slotTypes.length + 2];
    for (int s = 0; s < map.length; s++) if (map[s] >= 0) types[map[s]] = slotTypes[s];
    return new LocalDefaults(LocalDefaults.first(type), types);
  }

  // The registers that a later part takes, other than parameters of the entry.
  private int[] partRegisters(int part) {
    return parts.registers[part].stream()
        .filter(r -> r < flow.width && slot[r] >= prefix)
        .toArray();
  }

  // A later part takes the locals of the prefix, the registers live at its entries and the
  // receiver that THIS gives. If it has more than one entry, it also takes the entry to start at.
  private MethodTypeDesc partType(int part) {
    var types = new ArrayList<ClassDesc>();
    for (int s = 0; s < prefix; s++) if (slotTypes[s] != null) types.add(slotTypes[s]);
    for (int r : partRegisters(part)) types.add(slotTypes[slot[r]]);
    if (thisLocal >= 0) types.add(CD_Object);
    if (parts.entries[part].length > 1) types.add(CD_int);
    return MethodTypeDesc.of(entryResult(), types);
  }

  // The slot in a later part of each local of the whole entry.
  private int[] partSlots(int part) {
    int[] map = new int[slotTypes.length];
    Arrays.fill(map, -1);
    for (int s = 0; s < prefix; s++) map[s] = s;
    int next = prefix;
    for (int r : partRegisters(part)) {
      map[slot[r]] = next;
      next += TypeKind.from(slotTypes[slot[r]]).slotSize();
    }
    if (thisLocal >= 0) map[thisLocal] = next++;
    if (parts.entries[part].length > 1) map[selector] = next++;
    for (int s = prefix; s < slotTypes.length; s++)
      if (slotTypes[s] != null && map[s] < 0) {
        map[s] = next;
        next += TypeKind.from(slotTypes[s]).slotSize();
      }
    return map;
  }

  // Continue in the later part that holds the instruction at pc. The call is in tail position, and
  // its line tells a stack walk that this method is not an activation of its own.
  private void continueAt(int pc) {
    int part = parts.part(pc);
    int[] st = flow.state(pc);
    BitSet live = flow.live(pc);
    line(FramelessLines.PART);
    for (int s = 0; s < prefix; s++) {
      if (slotTypes[s] == null) continue;
      out.loadLocal(TypeKind.from(slotTypes[s]), s);
      // The part takes one more JVM frame, which counts towards Limits.JVM_NESTING.
      if (s == F_NESTING) out.iconst_1().iadd();
    }
    for (int r : partRegisters(part)) {
      int s = st[r];
      if (!live.get(r) || s == 0) {
        if (storage[r] == D) out.dconst_0();
        else if (storage[r] == B) out.iconst_0();
        else out.aconst_null();
      } else if (storage[r] == LOCAL) {
        if (s == INIT && !body.given(r) || s == E) entryValue(r, s);
        else out.aload(slot[r]);
      } else if (storage[r] == D) {
        if ((s & D) != 0) out.dload(slot[r]);
        else out.dconst_0();
      } else if ((s & B) != 0) out.iload(slot[r]);
      else out.iconst_0();
    }
    if (thisLocal >= 0) out.aload(thisLocal);
    if (parts.entries[part].length > 1) out.loadConstant(parts.entry(pc));
    out.invokestatic(OPTIMIZED, partName(typed, part), partType(part));
    if (parts.backs[this.part].length > 0) takeBack();
    if (entryResult() == CD_double) out.dreturn();
    else out.areturn();
  }

  // The locals that a jump back to target takes to the earlier part: the activation, the
  // arguments object that the entry made, and the live registers. Each is an object, unless it is
  // a register of numbers or booleans.
  private List<Integer> carried(int target, boolean numbers) {
    var all = new ArrayList<Integer>();
    if (!numbers) {
      all.add(act);
      if (lazyArguments) all.add(argument(body.base + body.arity));
    }
    int[] st = flow.state(target);
    BitSet live = flow.live(target);
    for (int r = live.nextSetBit(0); r >= 0 && r < flow.width; r = live.nextSetBit(r + 1)) {
      if (st[r] == 0 || (storage[r] == D || storage[r] == B) != numbers) continue;
      if (!all.contains(slot[r])) all.add(slot[r]);
    }
    return all;
  }

  // The register whose value is in this slot, or -1 for another local.
  private int registerIn(int s) {
    for (int r = 0; r < flow.width; r++) if (slot[r] == s) return r;
    return -1;
  }

  // A jump back to target in an earlier part. The live registers wait in the realm, and the part
  // returns to its callers until the part of target takes them.
  private void carryBack(int target) {
    line(FramelessLines.PART);
    int[] st = flow.state(target);
    var objects = carried(target, false);
    var numbers = carried(target, true);
    out.aload(F_REALM)
        .loadConstant(target)
        .loadConstant(objects.size())
        .loadConstant(numbers.size());
    CARRY.emit(out);
    for (int k = 0; k < objects.size(); k++) {
      int s = objects.get(k), r = registerIn(s);
      out.dup().loadConstant(k);
      if (r < 0 || storage[r] != LOCAL) out.aload(s);
      else if (st[r] == INIT && !body.given(r) || st[r] == E) entryValue(r, st[r]);
      else out.aload(s);
      out.aastore();
    }
    out.pop();
    if (!numbers.isEmpty()) {
      out.aload(F_REALM);
      CARRIED_NUMBERS.emit(out);
      for (int k = 0; k < numbers.size(); k++) {
        int s = numbers.get(k), r = registerIn(s);
        out.dup().loadConstant(k);
        if (storage[r] == D) {
          if ((st[r] & D) != 0) out.dload(s);
          else out.dconst_0();
        } else if ((st[r] & B) != 0) out.iload(s).i2d();
        else out.dconst_0();
        out.dastore();
      }
      out.pop();
    }
    if (entryResult() == CD_double)
      out.loadConstant(Handover.BACK_BITS)
          .invokestatic(CD_Double, "longBitsToDouble", MethodTypeDesc.of(CD_double, CD_long))
          .dreturn();
    else out.getstatic(HANDOVER, "BACK", CD_Object).areturn();
  }

  // After a call of a later part: a jump back to this part takes the registers from the realm and
  // jumps to its target. A jump back to an earlier part returns to the callers.
  private void takeBack() {
    Label result = out.newLabel(), earlier = out.newLabel();
    if (entryResult() == CD_double) {
      out.dup2()
          .invokestatic(CD_Double, "doubleToRawLongBits", MethodTypeDesc.of(CD_long, CD_double));
      out.loadConstant(Handover.BACK_BITS).lcmp().ifne(result).pop2();
    } else out.dup().getstatic(HANDOVER, "BACK", CD_Object).if_acmpne(result).pop();
    int[] targets = parts.backs[part];
    var cases = new ArrayList<SwitchCase>();
    var labelsOf = new Label[targets.length];
    for (int k = 0; k < targets.length; k++) {
      labelsOf[k] = out.newLabel();
      cases.add(SwitchCase.of(targets[k], labelsOf[k]));
    }
    out.aload(F_REALM);
    CARRIED_TARGET.emit(out).lookupswitch(earlier, cases);
    for (int k = 0; k < targets.length; k++) {
      int target = targets[k];
      out.labelBinding(labelsOf[k]);
      var objects = carried(target, false);
      out.aload(F_REALM);
      CARRIED_OBJECTS.emit(out);
      for (int j = 0; j < objects.size(); j++) {
        out.dup().loadConstant(j).aaload();
        ClassDesc type = slotTypes[objects.get(j)];
        if (!type.equals(CD_Object)) out.checkcast(type);
        out.astore(objects.get(j));
      }
      out.pop();
      var numbers = carried(target, true);
      if (!numbers.isEmpty()) {
        out.aload(F_REALM);
        CARRIED_NUMBERS.emit(out);
        for (int j = 0; j < numbers.size(); j++) {
          int s = numbers.get(j);
          out.dup().loadConstant(j).daload();
          if (storage[registerIn(s)] == D) out.dstore(s);
          else out.d2i().istore(s);
        }
        out.pop();
      }
      out.goto_(labels[target]);
    }
    out.labelBinding(earlier);
    if (entryResult() == CD_double)
      out.loadConstant(Handover.BACK_BITS)
          .invokestatic(CD_Double, "longBitsToDouble", MethodTypeDesc.of(CD_double, CD_long));
    else out.getstatic(HANDOVER, "BACK", CD_Object);
    out.labelBinding(result);
  }

  // The registers a later part sets at its start, as the first part does: those that some path
  // reads before it writes them. The part takes the others that its entries need.
  private void partStart(int part) {
    line(FramelessLines.PART);
    var initial = frameless.initial;
    BitSet taken = new BitSet();
    for (int r : partRegisters(part)) taken.set(r);
    for (int r = initial.nextSetBit(0); r >= 0 && r < flow.width; r = initial.nextSetBit(r + 1)) {
      if (slot[r] < prefix || taken.get(r)) continue;
      initialize(r);
    }
    int[] entries = parts.entries[part];
    if (entries.length == 1) {
      if (entries[0] != parts.bounds[part]) out.goto_(labels[entries[0]]);
      return;
    }
    var cases = new ArrayList<SwitchCase>();
    for (int k = 0; k < entries.length; k++) cases.add(SwitchCase.of(k, labels[entries[k]]));
    out.iload(selector).tableswitch(0, entries.length - 1, labels[entries[0]], cases);
  }

  // Give a register that the entry sets on entry its first value.
  private void initialize(int r) {
    if (storage[r] == D) out.dconst_0().dstore(slot[r]);
    else if (storage[r] == B) out.iconst_0().istore(slot[r]);
    else if (r >= body.base + body.arity && r < body.registers)
      out.getstatic(SUPPORT, "EMPTY", CD_Object).astore(slot[r]);
    else out.aconst_null().astore(slot[r]);
  }

  private boolean thisBoxes;

  // Whether the entry runs THIS at the coarse level, each time with the same rule for a primitive
  // receiver. Such an entry then finds the value of THIS once. A call to super changes the this of
  // a derived constructor, so a body with SUPER finds it at each THIS.
  private boolean sameThis() {
    if (plan.exact) return false;
    for (var i : body.ops) if (i.op() == Op.SUPER) return false;
    Boolean boxes = null;
    var own = frameless.frameless;
    for (int pc = own.nextSetBit(0); pc >= 0; pc = own.nextSetBit(pc + 1)) {
      var i = body.ops.get(pc);
      if (i.op() != Op.THIS || flow.handling(pc) == Handling.NATIVE) continue;
      boolean b = i.data() == Boolean.TRUE;
      if (boxes != null && boxes != b) return false;
      boxes = b;
    }
    if (boxes == null) return false;
    thisBoxes = boxes;
    return true;
  }

  // The code of one method: the whole entry for part -1.
  private void body(int part) {
    this.part = part;
    int n = body.n;
    labels = new Label[n + 1];
    Arrays.setAll(labels, k -> out.newLabel());
    lines = FramelessLines.fits(n);
    paidReturns.clear();
    if (part > 0) partStart(part);
    else entryStart();
    if (part < 0) instructions(0, n);
    else instructions(parts.bounds[part], parts.bounds[part + 1]);
  }

  private void entryStart() {
    var initial = frameless.initial;
    line(FramelessLines.ENTRY);
    // The call site took the step of the call. Nothing can ask where a call is until it needs a
    // frame, calls something or has no steps left, so the Activation waits until then.
    out.aconst_null().astore(act);
    at(0);
    if (thisLocal >= 0) {
      out.aload(F_REALM).aload(F_RECEIVER).loadConstant(thisBoxes ? 1 : 0);
      FRAMELESS_THIS_COARSE.emit(out).astore(thisLocal);
    }
    if (body.collects) {
      for (int k = 0; k < body.arity; k++) {
        out.aload(F_ARGS).loadConstant(k);
        ARGUMENT.emit(out).astore(argument(body.base + k));
      }
      if (lazyArguments) out.aconst_null().astore(argument(body.base + body.arity));
      else {
        out.aload(F_REALM).aload(F_CALLEE).aload(F_ARGS);
        ARGUMENTS_OBJECT.emit(out).astore(argument(body.base + body.arity));
      }
    }
    for (int r = initial.nextSetBit(0); r >= 0 && r < flow.width; r = initial.nextSetBit(r + 1)) {
      if (typedParameter(r)) continue;
      if (storage[r] != D && storage[r] != B && body.given(r)) continue;
      initialize(r);
    }
    BitSet live = flow.live(0);
    for (int r = live.nextSetBit(0); r >= 0; r = live.nextSetBit(r + 1)) {
      int s = flow.state(0)[r];
      if (r >= body.registers || s != D && s != B || typed) continue;
      // Only a parameter can be typed on entry.
      ClassDesc type = s == D ? CD_Double : CD_Boolean;
      Label ok = out.newLabel();
      out.aload(argument(r)).instanceOf(type).ifne(ok);
      int guarded = r;
      callStub(
          "entry" + r,
          false,
          entryReads(),
          flow.live(0).cardinality(),
          () -> deoptimizeEntry(guarded));
      out.labelBinding(ok);
      if (storage[r] == D)
        out.aload(argument(r))
            .checkcast(CD_Double)
            .invokevirtual(CD_Double, "doubleValue", MethodTypeDesc.of(CD_double))
            .dstore(slot[r]);
      else if (storage[r] == B)
        out.aload(argument(r))
            .checkcast(CD_Boolean)
            .invokevirtual(CD_Boolean, "booleanValue", MethodTypeDesc.of(CD_boolean))
            .istore(slot[r]);
    }
  }

  // The instructions from lo to hi, and the code that continues after them.
  private void instructions(int lo, int hi) {
    int n = body.n;
    // Labels for results that need a cold path, and whether that result is a double.
    Map<Integer, Label> declined = new TreeMap<>(), unexpected = new TreeMap<>();
    Map<Integer, Label> tails = new TreeMap<>();
    BitSet passed = new BitSet();
    for (int pc = lo; pc < hi; pc++) {
      out.labelBinding(labels[pc]);
      if (!flow.reached(pc)) continue;
      at(pc);
      if (!frameless.frameless.get(pc)) {
        if (frameless.handovers.get(pc)) handOverStub(pc);
        continue;
      }
      // The coarse level looks for a stop at each jump back instead.
      if (plan.exact && frameless.loops.get(pc)) {
        out.aload(F_REALM);
        POLL_STOP.emit(out);
      }
      if (flow.handling(pc) == Handling.NATIVE) {
        if (plan.exact && plan.starts.get(pc)) {
          int length = plan.blockLength(pc), last = pc + length - 1;
          out.aload(F_REALM).aload(act).aload(F_CALLEE).aload(F_CALLER);
          out.loadConstant(pc).loadConstant(length);
          // A block that returns pays for the exit too, as nothing after its start can throw.
          if (body.ops.get(last).op() == Op.RETURN && frameless.frameless.get(last)) {
            PAY_RETURN.emit(out);
            paidReturns.set(last);
          } else PAY_BLOCK.emit(out).astore(act);
        }
        nativeOp(pc);
        continue;
      }
      var i = body.ops.get(pc);
      int[] st = flow.state(pc);
      int d = i.dest();
      switch (i.op()) {
        case OBJECT, ARRAY -> {
          activation(out.aload(F_REALM)).loadConstant(pc);
          FRAMELESS_LITERAL.emit(out);
          storeObject(d);
          continue;
        }
        case DEFINE -> {
          activation(out.aload(F_REALM));
          loadObject(i.left(), st[i.left()]);
          if (i.data() instanceof Integer key) loadObject(key, st[key]);
          else out.aconst_null();
          loadObject(i.right(), st[i.right()]);
          out.loadConstant(pc);
          FRAMELESS_DEFINE.emit(out);
          continue;
        }
        case APPEND -> {
          activation(out.aload(F_REALM));
          loadObject(i.left(), st[i.left()]);
          loadObject(i.right(), st[i.right()]);
          out.loadConstant(pc);
          FRAMELESS_APPEND.emit(out);
          continue;
        }
        // These take the activation as it is: without one they answer DECLINED if the step
        // could need a position.
        case PUT -> {
          out.aload(F_REALM).aload(act);
          writeSite(pc);
          out.ifeq(declined.computeIfAbsent(pc, k -> out.newLabel()));
          continue;
        }
        case THIS -> {
          if (plan.exact) {
            out.aload(F_REALM).aload(act).aload(F_RECEIVER);
            out.loadConstant(i.data() == Boolean.TRUE ? 1 : 0).loadConstant(pc);
            FRAMELESS_THIS.emit(out);
          } else if (thisLocal >= 0) out.aload(thisLocal);
          else {
            out.aload(F_REALM).aload(F_RECEIVER).loadConstant(i.data() == Boolean.TRUE ? 1 : 0);
            FRAMELESS_THIS_COARSE.emit(out);
          }
        }
        case GET -> {
          if (plan.exact) {
            out.aload(F_REALM).aload(act).aload(F_CALLEE);
            out.loadConstant(plan.nameSites[pc]).loadConstant(plan.names).loadConstant(pc);
            FRAMELESS_GET.emit(out);
          } else {
            out.aload(F_REALM).aload(F_CALLEE);
            out.loadConstant(plan.nameSites[pc]).loadConstant(plan.names).loadConstant(pc);
            readsNames = true;
            out.invokestatic(OPTIMIZED, nameGetName(), NAME_GET);
          }
        }
        case UPDATE -> {
          Label other = declined.computeIfAbsent(pc, k -> out.newLabel());
          loadObject(i.left(), st[i.left()]);
          out.instanceOf(CD_Double).ifeq(other);
          if (plan.exact) {
            out.aload(F_REALM).aload(act).loadConstant(pc);
            PAY_AT.emit(out).ifeq(other);
          }
          loadObject(i.left(), st[i.left()]);
          out.checkcast(CD_Double)
              .invokevirtual(CD_Double, "doubleValue", MethodTypeDesc.of(CD_double));
          out.dup2().dstore(tempD);
          storeDouble(i.right());
          out.dload(tempD).dconst_1();
          if (i.data() == Operator.INCREMENT) out.dadd();
          else out.dsub();
          storeDouble(d);
          continue;
        }
        case PROPERTY_KEY -> {
          // A number key needs no conversion. Other keys and a nullish base hand over.
          Label other = declined.computeIfAbsent(pc, k -> out.newLabel());
          int key = i.left(), base = i.right();
          if (st[base] != D && st[base] != B) {
            loadObject(base, st[base]);
            out.ifnull(other);
            loadObject(base, st[base]);
            out.getstatic(SUPPORT, "UNDEFINED_VALUE", CD_Object).if_acmpeq(other);
          }
          if (st[key] != D) {
            loadObject(key, st[key]);
            out.instanceOf(CD_Double).ifeq(other);
          }
          if (plan.exact) {
            out.aload(F_REALM).aload(act).loadConstant(pc);
            PAY_AT.emit(out).ifeq(other);
          }
          loadObject(key, st[key]);
          storeObject(d);
          continue;
        }
        case RESOLVE -> {
          out.aload(F_REALM);
          if (plan.exact) out.aload(act);
          out.aload(F_CALLEE);
          out.loadConstant(plan.nameSites[pc]).loadConstant(plan.names).loadConstant(pc);
          (plan.exact ? FRAMELESS_RESOLVE : FRAMELESS_RESOLVE_COARSE).emit(out);
        }
        case SET -> {
          out.aload(F_REALM);
          if (plan.exact) out.aload(act);
          out.aload(F_CALLEE);
          if (i.right() != 0) loadObject(i.right() - 1, st[i.right() - 1]);
          else out.aconst_null();
          loadObject(i.left(), st[i.left()]);
          out.loadConstant(plan.nameSites[pc]).loadConstant(plan.names).loadConstant(pc);
          (plan.exact ? FRAMELESS_SET : FRAMELESS_SET_COARSE).emit(out);
          out.ifeq(declined.computeIfAbsent(pc, k -> out.newLabel()));
          continue;
        }
        case PROPERTY -> {
          out.aload(F_REALM).aload(act);
          readSite(pc);
        }
        default -> {
          if (lazyArguments && body.forwards(pc) && !body.tail(pc)) applyCall(pc);
          else {
            if (lazyArguments && body.forwards(pc)) {
              argumentsObject((Integer) ((List<?>) body.ops.get(pc).data()).get(1), true);
              out.pop();
            }
            framelessCall(pc);
          }
          if (body.tail(pc)) {
            // The callee's result is this call's. Anything else is a marker.
            Label cold = tails.computeIfAbsent(pc, k -> out.newLabel());
            if (entryResult() == CD_double) {
              out.dup2()
                  .invokestatic(
                      CD_Double, "doubleToRawLongBits", MethodTypeDesc.of(CD_long, CD_double));
              out.loadConstant(Handover.PASSED).lcmp().ifeq(cold).dreturn();
            } else out.dup().instanceOf(MARKER).ifne(cold).areturn();
            continue;
          }
          if (flow.speculated(pc, st) && storage[d] == D) {
            // A number, or the NaN that says the value waits in the realm.
            out.dup2()
                .invokestatic(
                    CD_Double, "doubleToRawLongBits", MethodTypeDesc.of(CD_long, CD_double));
            out.loadConstant(Handover.PASSED).lcmp();
            out.ifeq(unexpected.computeIfAbsent(pc, k -> out.newLabel()));
            out.dstore(slot[d]);
            passed.set(pc);
            continue;
          }
        }
      }
      Label cold = unexpected.computeIfAbsent(pc, k -> out.newLabel());
      out.dup();
      if (flow.speculated(pc, st)) out.instanceOf(CD_Double).ifeq(cold);
      else if (i.op() == Op.CALL || i.op() == Op.CONSTRUCT) out.instanceOf(MARKER).ifne(cold);
      else out.getstatic(REALM, "DECLINED", CD_Object).if_acmpeq(cold);
      if (storage[d] == D)
        out.checkcast(CD_Double)
            .invokevirtual(CD_Double, "doubleValue", MethodTypeDesc.of(CD_double))
            .dstore(slot[d]);
      else storeObject(d);
    }
    if (parts == null) {
      out.labelBinding(labels[n]);
      if (frameless.falls) falls();
    } else beyond(lo, hi);
    declined.forEach(
        (pc, label) -> {
          out.labelBinding(label);
          at(pc);
          handOverStub(pc);
        });
    tails.forEach(
        (pc, label) -> {
          out.labelBinding(label);
          at(pc);
          tailMarker(
              pc,
              flow.speculated(pc, flow.state(pc))
                  ? unexpected.computeIfAbsent(pc, k -> out.newLabel())
                  : null);
        });
    unexpected.forEach(
        (pc, label) -> {
          out.labelBinding(label);
          at(pc);
          boolean typedCall = passed.get(pc);
          if (typedCall) out.pop2();
          callStub(
              "result" + pc,
              !typedCall,
              unexpectedReads(pc),
              unexpectedRegisters(pc),
              () -> unexpected(pc, typedCall));
        });
  }

  private void falls() {
    at(body.n);
    leaveFrameless();
    out.getstatic(SUPPORT, "UNDEFINED_VALUE", CD_Object);
    framelessReturn();
  }

  // Where the instructions of a part go after its last one: the end, a later part, or the framed
  // entry. The first of these follows the last instruction, which can continue to it.
  private void beyond(int lo, int hi) {
    var own = frameless.frameless;
    BitSet after = new BitSet();
    for (int pc = own.nextSetBit(lo); pc >= 0 && pc < hi; pc = own.nextSetBit(pc + 1))
      if (flow.reached(pc))
        for (int to : FramelessParts.targets(body, flow, pc))
          if (to >= hi || to < lo) after.set(to);
    // The later targets come first, as the last instruction can continue to hi.
    for (int pc = after.nextSetBit(hi); pc >= 0; pc = after.nextSetBit(pc + 1)) {
      out.labelBinding(labels[pc]);
      if (pc == body.n) falls();
      else if (!flow.reached(pc)) out.aconst_null().athrow();
      else if (own.get(pc)) continueAt(pc);
      else {
        at(pc);
        handOverStub(pc);
      }
    }
    for (int pc = after.nextSetBit(0); pc >= 0 && pc < lo; pc = after.nextSetBit(pc + 1)) {
      out.labelBinding(labels[pc]);
      if (own.get(pc)) carryBack(pc);
      else {
        at(pc);
        handOverStub(pc);
      }
    }
  }

  // A call in tail position gave a marker, or a typed one PASSED. A built-in's value continues
  // here after the call, DECLINED hands over, and the rest is the callee's result.
  private void tailMarker(int pc, Label unexpected) {
    var i = body.ops.get(pc);
    int d = i.dest();
    if (entryResult() == CD_double) {
      out.pop2().aload(F_REALM);
      TAKEN.emit(out);
    }
    Label other = out.newLabel(), result = out.newLabel();
    out.dup().getstatic(REALM, "HOSTED", CD_Object).if_acmpne(other);
    out.pop().aload(F_REALM);
    HOSTED.emit(out);
    if (flow.speculated(pc, flow.state(pc))) out.dup().instanceOf(CD_Double).ifeq(unexpected);
    if (storage[d] == D)
      out.checkcast(CD_Double)
          .invokevirtual(CD_Double, "doubleValue", MethodTypeDesc.of(CD_double))
          .dstore(slot[d]);
    else storeObject(d);
    out.goto_(labels[pc + 1]);
    out.labelBinding(other).dup().getstatic(REALM, "DECLINED", CD_Object).if_acmpne(result);
    out.pop();
    handOverStub(pc);
    out.labelBinding(result);
    framelessReturn();
  }

  private void handOverStub(int pc) {
    callStub("at" + pc, false, handOverReads(pc), flow.live(pc).cardinality(), () -> handOver(pc));
  }
}
