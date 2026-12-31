package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.DECLINED;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.SUSPENDED;
import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;

import ie.gaus.rocksteady.internal.bytecode.CompiledBody;
import ie.gaus.rocksteady.internal.bytecode.OptimizedCode;
import ie.gaus.rocksteady.internal.diagnostics.Probes;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import java.util.Arrays;

/// The handover of frames and values from code without a frame to its callers.
///
/// Code without a frame keeps its registers in JVM locals and has an [Activation] in place of a
/// frame. When an instruction needs a frame, the code calls [#materialize]. This makes the frame
/// that an ordinary call would have made, and the code continues in its framed code. If that code
/// cannot finish, [#suspend] keeps the frame in the realm and returns [RuntimeRealm#SUSPENDED].
/// Each caller without a frame then makes its own frame and calls [#adopt] or [#adoptFrameless] to
/// take the frame of its callee as its child. At the end, the trampoline has the same chain of
/// frames that framed calls make.
///
/// A typed entry returns a double. For any other value it returns the NaN [#PASSED], and [#pass]
/// keeps the value in the realm until the caller calls [#taken]. A built-in in tail position keeps
/// its value for [#hosted] in the same way.
///
/// The name agrees with [HandoverStats], which counts these events. The methods are static and take
/// the realm first, so that a call has the same size as a call of a realm method.
public final class Handover {
  private Handover() {}

  /// The NaN that a typed entry returns for a value that is not a number. The value waits in the
  /// realm for the caller to take. When no value waits, the realm keeps [RuntimeRealm#DECLINED], so
  /// a site that always declines keeps nothing.
  public static final long PASSED = 0x7ff8_0000_7061_7373L;

  /// What a later method of a frameless entry returns at a jump back to an earlier method. The JVM
  /// has no jumps between methods, so the method returns to its callers until the method that holds
  /// the target takes the registers from the realm and jumps.
  public static final Object BACK = new Object();

  /// The same for an entry that returns a double.
  public static final long BACK_BITS = 0x7ff8_0000_6261_636bL;

  // Keeps a null value apart from no value.
  private static final Object PASSED_NULL = new Object();

  // The frame that an ordinary call would have built. It takes the place of the activation among
  // the callers. The caller stores the registers that are live at pc.
  public static Frame materialize(
      RuntimeRealm realm,
      OptimizedCode code,
      Activation called,
      Object receiver,
      int depth,
      int nesting,
      int pc) {
    Closure c = called.callee;
    Code body = c.code;
    realm.framedCalls++;
    if (HandoverStats.ON) HandoverStats.count("materialize at " + HandoverStats.op(called, pc));
    Frame f = new Frame(body, c.outer, Frame.DISCARD);
    int base = CompiledBody.of(body).directBase(body), arity = CompiledBody.of(body).arity(body);
    Object[] regs = f.regs;
    for (int k = base; k < base + arity; k++) regs[k] = UNDEFINED;
    Arrays.fill(regs, base + arity, regs.length, EMPTY);
    if (body.arrow()) {
      f.receiver = c.lexicalThis;
      f.newTarget = c.lexicalTarget;
    } else if (receiver == realm.constructed
        && c == realm.constructedTarget
        && depth == realm.constructedDepth) {
      f.receiver = receiver;
      f.newTarget = c;
      f.constructing = true;
    } else {
      f.receiver = receiver;
      f.newTarget = UNDEFINED;
    }
    f.callee = c;
    f.caller = called.caller;
    f.opt = code;
    f.depth = depth;
    f.nesting = nesting + code.extraNesting;
    f.program = CompiledBody.baseline(body);
    f.pc = pc;
    if (realm.trace != null || realm.probe != null) observe(realm, f, pc);
    return f;
  }

  // Out of line, so that materialize stays small enough for C2 to copy it into its callers.
  private static void observe(RuntimeRealm realm, Frame f, int pc) {
    if (realm.trace != null) {
      int at = realm.trace.top(f.callee);
      if (at >= 0) realm.trace.entries[at] = f;
    }
    if (realm.probe != null) Probes.materialized(realm, f, pc);
  }

  // The callers of f are frameless calls on the JVM stack, and an instruction needs their frames.
  // The frame stops before the instruction, as for a child frame. Each frameless caller then
  // makes its frame and adopts its callee, and the trampoline runs the instruction again. The
  // instruction refunds its step, because it takes the step again then.
  static void rerun(RuntimeRealm realm, Frame f) {
    f.pc--;
    f.child = f;
    if (realm.exact) Steps.refund(realm, 1);
  }

  // After the function's ordinary code ran in a frame built part way through a frameless call.
  public static Object finishFrameless(RuntimeRealm realm, Frame f, boolean ran) {
    if (f.child == f) f.child = null;
    if (!ran) f.opt = null;
    if (f.child != null || f.pc != f.code.instructions().size()) return suspend(realm, f);
    return f.result;
  }

  // The same at the exact level, with the step of the return.
  public static Object finishFramelessExact(RuntimeRealm realm, Frame f, boolean ran) {
    if (f.child == f) f.child = null;
    if (!ran) f.opt = null;
    if (f.child != null || f.pc != f.code.instructions().size()) return suspend(realm, f);
    Steps.charge(realm, 1);
    return f.result;
  }

  public static Object suspend(RuntimeRealm realm, Frame f) {
    realm.handed = f;
    return SUSPENDED;
  }

  // The frame that a frameless callee left, for a host or a built-in that runs it.
  static Frame takeHanded(RuntimeRealm realm) {
    Frame f = realm.handed;
    realm.handed = null;
    return f;
  }

  // A caller with a frame takes the frame its frameless callee left as its child.
  public static void adopt(RuntimeRealm realm, Frame f, int dest) {
    Frame child = realm.handed;
    realm.handed = null;
    child.caller = f;
    child.dest = dest;
    f.child = child;
  }

  public static Object adoptFrameless(RuntimeRealm realm, Frame f, int dest) {
    if (HandoverStats.ON) {
      HandoverStats.uncount("materialize at " + HandoverStats.op(f, f.pc));
      HandoverStats.count("materialize to adopt after " + HandoverStats.op(f, f.pc - 1));
    }
    if (realm.probe != null) Probes.adopted(realm, f);
    adopt(realm, f, dest);
    return suspend(realm, f);
  }

  /// Keeps the target of a jump back and makes space for the registers that it takes. Only returns
  /// come between this call and [#carriedObjects], so one space for each realm is enough.
  ///
  /// @return the space for the object registers
  public static Object[] carry(RuntimeRealm realm, int target, int objects, int numbers) {
    realm.carriedTarget = target;
    if (realm.carriedObjects.length < objects) realm.carriedObjects = new Object[objects];
    if (realm.carriedNumbers.length < numbers) realm.carriedNumbers = new double[numbers];
    return realm.carriedObjects;
  }

  public static double[] carriedNumbers(RuntimeRealm realm) {
    return realm.carriedNumbers;
  }

  public static Object[] carriedObjects(RuntimeRealm realm) {
    return realm.carriedObjects;
  }

  public static int carriedTarget(RuntimeRealm realm) {
    return realm.carriedTarget;
  }

  public static Object hosted(RuntimeRealm realm) {
    Object value = realm.hosted;
    realm.hosted = null;
    return value;
  }

  public static double pass(RuntimeRealm realm, Object value) {
    if (value instanceof Double number) return TierSupport.number(number);
    if (value != DECLINED) realm.passed = value == null ? PASSED_NULL : value;
    return Double.longBitsToDouble(PASSED);
  }

  public static Object taken(RuntimeRealm realm) {
    Object value = realm.passed;
    if (value == null) return DECLINED;
    realm.passed = null;
    return value == PASSED_NULL ? null : value;
  }

  // The result of such an entry for a caller that wants it boxed.
  public static Object boxed(RuntimeRealm realm, double value) {
    return Double.doubleToRawLongBits(value) == PASSED ? taken(realm) : Values.boxedNumber(value);
  }
}
