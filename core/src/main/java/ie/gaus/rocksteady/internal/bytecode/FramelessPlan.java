package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.Body.*;

import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import java.util.*;

/**
 * What the frameless entries of a body do. This includes the instructions that they run themselves,
 * the places where they hand over to the framed entry, and the parameters and results that the
 * typed entry keeps unboxed.
 */
final class FramelessPlan {
  private final Body body;
  private final TypeFlow flow;
  // Instructions the frameless entry runs itself, or null if the body has no such entry.
  final BitSet frameless;
  // Instructions where it may build a frame. Each is an entry of the first method.
  final BitSet handovers;
  // Where the frameless entry looks for a stop: the instructions a backward jump goes to.
  final BitSet loops = new BitSet();
  // Instructions a frameless entry reaches only after a call in tail position returned to it.
  final BitSet tailOnly = new BitSet();
  // Whether a path returns without a frame, and whether a path continues past the end.
  final boolean returnsFrameless, falls;
  // Registers that a frameless entry sets on entry. It reads a register that no path changed
  // since then as a constant. Thus a register needs a value before that only if some path can
  // write it, and some instruction reads it where the write possibly did not occur.
  final BitSet initial = new BitSet();

  // A second frameless entry takes the parameters that this code expects to be numbers as
  // doubles. It returns a double if every return is of a number, so calls between such functions
  // box nothing. A result that is not a number returns through RuntimeRealm.pass.
  int typedDoubles;
  boolean typedEntry, typedReturn;

  // Every plain function has a frameless entry, as it is the only direct way in from optimized
  // code. If no path returns without a frame, the entry builds the frame at once and runs the
  // first method. This costs the same as a framed call and duplicates no code. If the full
  // frameless entry of a body is too large, the entry runs at most limit instructions itself.
  // These are the first ones that a walk from the entry finds. The entry hands over at the rest.
  // With a limit of 0 the entry only hands over.
  FramelessPlan(Body body, TypeFlow flow, int limit) {
    this.body = body;
    this.flow = flow;
    var code = body.code;
    int n = body.n;
    if (!TierPolicy.SPECIALIZED
        || body.base < 0
        || body.mapped
        || code.async()
        || code.generator()
        || body.arity > TierPolicy.MAX_FRAMELESS_ARITY
        || body.base + body.arity > body.registers) {
      frameless = null;
      handovers = null;
      returnsFrameless = false;
      falls = false;
      return;
    }
    BitSet own = new BitSet(), leave = new BitSet(), seen = new BitSet();
    boolean returns = false;
    ArrayDeque<Integer> work = new ArrayDeque<>(), later = new ArrayDeque<>();
    boolean first = true;
    if (limit > 0) work.add(0);
    while (!work.isEmpty() || !later.isEmpty()) {
      if (work.isEmpty()) {
        // What only a tail call reaches, when its callee was a built-in.
        if (first) {
          tailOnly.set(0, n + 1);
          tailOnly.andNot(seen);
          first = false;
        }
        work.addAll(later);
        later.clear();
      }
      int pc = work.poll();
      if (seen.get(pc)) continue;
      seen.set(pc);
      if (pc == n) {
        returns = true;
        continue;
      }
      if (!flow.reached(pc)) continue;
      if (!framelessOp(pc) || own.cardinality() >= limit) {
        leave.set(pc);
        continue;
      }
      own.set(pc);
      // A lookup that misses or a callee that needs a frame occurs again with a frame.
      if (declines(pc)) leave.set(pc);
      if (body.ops.get(pc).op() == Op.RETURN) returns = true;
      boolean tail = body.tail(pc);
      if (tail) returns = true;
      for (int to : flow.successors(pc)) {
        (tail ? later : work).add(to);
        if (to <= pc) loops.set(to);
      }
    }
    returnsFrameless = returns;
    if (!returns) {
      own.clear();
      leave.clear();
      leave.set(0);
      seen.clear();
      loops.clear();
      tailOnly.clear();
    }
    frameless = own;
    handovers = leave;
    falls = seen.get(n);
    entryInits();
  }

  /** Whether a plan with a smaller limit would differ from this one. */
  boolean reducible() {
    return frameless != null && !frameless.isEmpty();
  }

  /** The limit of a smaller plan, after this one was too large. */
  int smaller() {
    int limit = frameless.cardinality() / 2;
    return limit < TierPolicy.MIN_FRAMELESS_REGION ? 0 : limit;
  }

  void dropTyped() {
    typedDoubles = 0;
    typedEntry = false;
    typedReturn = false;
  }

  boolean framelessOp(int pc) {
    var i = body.ops.get(pc);
    // A try needs a frame to unwind to.
    if (flow.guards(pc) != null) return false;
    if (flow.virtual(pc) != 0) return true;
    return switch (flow.handling(pc)) {
      case NATIVE ->
          switch (i.op()) {
            // The scope is the closure's until an instruction that needs a frame changes it.
            case SAVE_ENV, LEAVE, EXIT_LOOP -> false;
            default -> true;
          };
      case HELPER ->
          switch (i.op()) {
            case GET, OBJECT, ARRAY, DEFINE, APPEND -> true;
            // The arguments object of a call without a frame is in no environment.
            case SET, RESOLVE -> !"arguments".equals(i.data());
            // Only a number, which cannot run guest code. Other values hand over.
            case UPDATE, PROPERTY_KEY -> true;
            // An arrow function's receiver is the one it closed over.
            case THIS -> !body.code.arrow();
            case PROPERTY ->
                i.right() == 0 && (i.data() instanceof String || i.data() instanceof Integer);
            case PUT ->
                i.dest() == 0 && (i.data() instanceof String || i.data() instanceof Integer);
            case CALL -> body.direct(pc) || body.tail(pc);
            case CONSTRUCT -> body.direct(pc);
            default -> false;
          };
      case EXIT -> false;
    };
  }

  private boolean declines(int pc) {
    return flow.handling(pc) == Handling.HELPER
        && switch (body.ops.get(pc).op()) {
          case GET, SET, RESOLVE, UPDATE, PROPERTY_KEY, PROPERTY, CALL, CONSTRUCT, THIS, PUT ->
              true;
          default -> false;
        };
  }

  private void entryInits() {
    int n = body.n;
    for (int pc = 0; pc <= n; pc++) {
      if (!flow.reached(pc) || flow.live(pc) == null) continue;
      // What is read here, or kept for a catch, after the instruction before or this one.
      BitSet used = (BitSet) flow.live(pc).clone();
      if (pc < n && flow.guards(pc) != null) used.or(flow.reach(flow.guards(pc)));
      if (pc > 0 && flow.guards(pc - 1) != null) used.or(flow.reach(flow.guards(pc - 1)));
      int[] st = flow.state(pc);
      for (int r = used.nextSetBit(0); r >= 0 && r < flow.width; r = used.nextSetBit(r + 1))
        if ((st[r] & (INIT | E)) != 0 && Integer.bitCount(st[r]) > 1) initial.set(r);
    }
  }

  // Needs the storage of the framed entry, as a typed parameter must be a number there too.
  void planTyped(StoragePlan plan) {
    // An entry that takes its arguments in an array has no typed form.
    if (frameless == null || body.collects) return;
    int n = body.n;
    BitSet live = flow.live(0);
    int[] entry = flow.state(0);
    for (int r = live.nextSetBit(0); r >= 0; r = live.nextSetBit(r + 1)) {
      int s = entry[r];
      if (r >= body.registers || s != D && s != B) continue;
      if (s != D || plan.storage[r] != D || !body.parameter(r)) return;
      typedDoubles |= 1 << r - body.base;
    }
    typedReturn = !falls;
    // An entry that only hands over returns whatever the first method returns.
    BitSet returning = frameless;
    if (returning.isEmpty()) {
      returning = new BitSet();
      returning.set(0, n);
      typedReturn = !flow.reached(n);
    }
    // A callee in tail position returns for the caller, so its result says nothing here.
    for (int pc = returning.nextSetBit(0); pc >= 0; pc = returning.nextSetBit(pc + 1))
      if (flow.reached(pc)
          && body.ops.get(pc).op() == Op.RETURN
          && flow.state(pc)[body.ops.get(pc).left()] != D
          && !tailOnly.get(pc)) typedReturn = false;
    typedEntry = typedDoubles != 0 || typedReturn;
  }

  // The causes below are for the diagnostic mode. Each follows a decision above and changes
  // nothing, so that a change to a decision needs the same change here.

  // Why the body has no frameless entry, or null if it has one. This follows the constructor.
  static Explanation.Refusal refusal(Body body) {
    var code = body.code;
    if (!TierPolicy.SPECIALIZED) return Explanation.Refusal.NO_SPECIALIZATION;
    if (body.base < 0) return Explanation.Refusal.HEAP_SCOPE;
    if (body.mapped) return Explanation.Refusal.MAPPED_ARGUMENTS;
    if (code.async()) return Explanation.Refusal.ASYNC;
    if (code.generator()) return Explanation.Refusal.GENERATOR;
    if (body.arity > TierPolicy.MAX_FRAMELESS_ARITY) return Explanation.Refusal.PARAMETERS;
    if (body.base + body.arity > body.registers) return Explanation.Refusal.PARAMETER_STORAGE;
    return null;
  }

  // Why the frameless entry makes a frame at pc, or null if it does not.
  Explanation.Handover handover(int pc) {
    if (frameless == null || handovers == null || !handovers.get(pc)) return null;
    if (!returnsFrameless) {
      int stop = firstStop();
      return new Explanation.Handover(
          stop < 0 ? Explanation.Cause.OTHER : opCause(stop), stop, true);
    }
    if (!framelessOp(pc)) return new Explanation.Handover(opCause(pc), pc, false);
    if (declines(pc)) return new Explanation.Handover(Explanation.Cause.DECLINED, pc, false);
    return new Explanation.Handover(Explanation.Cause.PART, pc, false);
  }

  // The first instruction that a walk from the entry finds and that needs a frame, or -1. This
  // follows the walk of the constructor without a limit.
  private int firstStop() {
    var seen = new BitSet();
    var work = new ArrayDeque<Integer>();
    work.add(0);
    while (!work.isEmpty()) {
      int pc = work.poll();
      if (pc >= body.n || seen.get(pc) || !flow.reached(pc)) continue;
      seen.set(pc);
      if (!framelessOp(pc)) return pc;
      for (int to : flow.successors(pc)) work.add(to);
    }
    return -1;
  }

  // Why framelessOp is false at pc. This follows framelessOp.
  private Explanation.Cause opCause(int pc) {
    if (flow.guards(pc) != null) return Explanation.Cause.IN_TRY;
    return switch (flow.handling(pc)) {
      case NATIVE -> Explanation.Cause.SCOPE;
      case EXIT -> Explanation.Cause.EXIT;
      case HELPER ->
          switch (body.ops.get(pc).op()) {
            case SET, RESOLVE -> Explanation.Cause.ARGUMENTS;
            case THIS -> Explanation.Cause.ARROW_THIS;
            case PROPERTY, PUT -> Explanation.Cause.KEY;
            case TRY -> Explanation.Cause.TRY;
            case CALL -> Explanation.Cause.CALL;
            case CONSTRUCT -> Explanation.Cause.CONSTRUCT;
            default -> Explanation.Cause.OTHER;
          };
    };
  }

  // Why planTyped gives no typed entry, or null if it gives one. The parameter goes to name[0].
  // This follows planTyped.
  Explanation.Typed typedRefusal(StoragePlan plan, String[] name) {
    if (body.collects) return Explanation.Typed.COLLECTS;
    if (typedEntry) return null;
    BitSet live = flow.live(0);
    int[] entry = flow.state(0);
    for (int r = live.nextSetBit(0); r >= 0; r = live.nextSetBit(r + 1)) {
      int s = entry[r];
      if (r >= body.registers || s != D && s != B) continue;
      if (body.parameter(r)) name[0] = body.code.params().get(r - body.base);
      if (s != D)
        return body.parameter(r) ? Explanation.Typed.BOOLEAN_PARAMETER : Explanation.Typed.NOTHING;
      if (plan.storage[r] != D) return Explanation.Typed.BOXED_PARAMETER;
      if (!body.parameter(r)) return Explanation.Typed.NUMBER_LOCAL;
    }
    return Explanation.Typed.NOTHING;
  }

  // Whether the typed entry returns a number on some paths and a different value on others.
  boolean mixedReturn() {
    if (!typedEntry || typedReturn) return false;
    boolean number = false, other = false;
    for (int pc = 0; pc < body.n; pc++) {
      if (!flow.reached(pc) || body.ops.get(pc).op() != Op.RETURN || tailOnly.get(pc)) continue;
      if (flow.state(pc)[body.ops.get(pc).left()] == D) number = true;
      else other = true;
    }
    return number && (other || falls);
  }
}
