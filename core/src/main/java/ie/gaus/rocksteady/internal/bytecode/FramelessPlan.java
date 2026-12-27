package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.Body.*;

import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import java.util.*;

/**
 * What the frameless entries of a body do: the instructions they run themselves, where they hand
 * over to the framed entry, and which parameters and results the typed entry keeps unboxed.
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
  // Whether a path returns without a frame, and whether one falls off the end.
  final boolean returnsFrameless, falls;
  // Registers a frameless entry sets on entry. It reads a register untouched since then as a
  // constant, so only one that some path may have written, and that is read where it may not
  // have been, needs a value before that.
  final BitSet initial = new BitSet();

  // A second frameless entry takes the parameters this code expects to be numbers as doubles,
  // and returns a double if every return is of a number, so calls between such functions box
  // nothing. A result that is not a number comes back through RuntimeRealm.pass.
  int typedDoubles;
  boolean typedEntry, typedReturn;

  // Every plain function has a frameless entry, as it is the only direct way in from optimized
  // code. If no path returns without a frame, the entry builds the frame at once and runs the
  // first method, which costs what a framed call would and duplicates no code. A body whose full
  // frameless entry is too large runs at most limit instructions itself, the first ones that a
  // walk from the entry finds, and hands over at the rest. With a limit of 0 the entry only hands
  // over.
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
      // A lookup that misses or a callee that needs a frame is done again with one.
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
            case UPDATE -> true;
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
          case GET, SET, RESOLVE, UPDATE, PROPERTY, CALL, CONSTRUCT, THIS, PUT -> true;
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

  // The reasons below are for the diagnostic mode. Each follows a decision above and changes
  // nothing, so that a change to a decision needs the same change here.

  // Why the body has no frameless entry, or null if it has one. This follows the constructor.
  static String refusal(Body body) {
    var code = body.code;
    if (!TierPolicy.SPECIALIZED) return "the engine makes only generic code";
    if (body.base < 0) return "the function keeps its variables in a scope on the heap";
    if (body.mapped) return "the arguments object of the function changes with its parameters";
    if (code.async()) return "the function is async";
    if (code.generator()) return "the function is a generator";
    if (body.arity > TierPolicy.MAX_FRAMELESS_ARITY)
      return "the function has more than " + TierPolicy.MAX_FRAMELESS_ARITY + " parameters";
    if (body.base + body.arity > body.registers)
      return "the parameters of the function are not all in registers";
    return null;
  }

  // Why the frameless entry makes a frame at pc, or null if it does not.
  String handover(int pc) {
    if (frameless == null || handovers == null || !handovers.get(pc)) return null;
    if (!returnsFrameless) {
      int stop = firstStop();
      return stop < 0
          ? "no path of the function returns without a frame"
          : "no path of the function returns without a frame. The first instruction that needs"
              + " a frame is "
              + body.ops.get(stop).op()
              + " at pc "
              + stop
              + ": "
              + opReason(stop);
    }
    if (!framelessOp(pc)) return opReason(pc);
    if (declines(pc)) return "the code without a frame could not do " + body.ops.get(pc).op();
    return "the code without a frame runs only a part of the function, to keep its class small";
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
  private String opReason(int pc) {
    var i = body.ops.get(pc);
    if (flow.guards(pc) != null) return "the instruction is in a try statement";
    return switch (flow.handling(pc)) {
      case NATIVE -> i.op() + " changes the scope";
      case EXIT -> "optimized code gives " + i.op() + " to baseline code";
      case HELPER ->
          switch (i.op()) {
            case SET, RESOLVE -> "the arguments object of a call without a frame is in no scope";
            case THIS -> "an arrow function reads the receiver from its scope";
            case PROPERTY, PUT -> "the key of " + i.op() + " is not a name or a register";
            case TRY -> "a try statement needs a frame to unwind to";
            case CALL -> "the call is not a direct call";
            case CONSTRUCT -> "the construction is not a direct call";
            default -> i.op() + " needs a frame";
          };
    };
  }

  // Why planTyped gives no typed entry, or null if it gives one. This follows planTyped.
  String typedRefusal(StoragePlan plan) {
    if (frameless == null) return refusal(body);
    if (body.collects) return "the entry takes its arguments in an array";
    if (typedEntry) return null;
    BitSet live = flow.live(0);
    int[] entry = flow.state(0);
    for (int r = live.nextSetBit(0); r >= 0; r = live.nextSetBit(r + 1)) {
      int s = entry[r];
      if (r >= body.registers || s != D && s != B) continue;
      String name =
          body.parameter(r) ? "parameter " + body.code.params().get(r - body.base) : "a local";
      if (s != D) return name + " is a boolean at the entry";
      if (plan.storage[r] != D)
        return name + " is a number, but the framed entry keeps it in a box";
      if (!body.parameter(r)) return "a local that is not a parameter is a number at the entry";
    }
    return "no parameter is a number at the entry, and not all returns give a number";
  }
}
