package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.COUNTERS;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.SUSPENDED;
import static ie.gaus.rocksteady.internal.runtime.Values.number;

import ie.gaus.rocksteady.ExecutionMode;
import ie.gaus.rocksteady.internal.bytecode.CompiledBody;
import ie.gaus.rocksteady.internal.bytecode.HostNumbers;
import ie.gaus.rocksteady.internal.bytecode.OptimizedCode;
import ie.gaus.rocksteady.internal.bytecode.TierPolicy;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;

/// The entries of a compiled body and the moves of control between the tiers.
///
/// A body starts in baseline code, which runs in a [Frame] on the trampoline. After a number of
/// calls or loop iterations (see TierPolicy), the optimizing compiler makes [OptimizedCode] with
/// these entries:
///
/// - The framed entry `run` takes the realm and a frame. The trampoline calls it for each frame
///   that has optimized code. [#runDirect] calls it on the JVM stack for a framed call that can
///   nest. It returns false if it cannot start at the pc of the frame, and baseline code then runs
///   the frame.
/// - The frameless entry `call` keeps the registers in JVM locals and has an [Activation] in place
///   of a frame. An optimized caller calls it through a FramelessSite. A host call or a call from a
///   built-in calls it through a host entry, for example from [#callFrameless].
/// - The typed entry `callTyped` is the frameless entry with some numbers as doubles. It returns a
///   double, or [Handover#PASSED] for each other value. A host call with numbers calls it through
///   HostNumbers, for example from [#hostTyped].
///
/// Control moves between the entries at these points:
///
/// - A framed call makes a frame. If the callee has optimized code, the frame runs its framed
///   entry.
/// - Baseline code calls [#loop] at a back edge. After enough iterations, optimized code continues
///   the same frame at the loop header. Optimized code calls [#loopHot] to change to generic code.
/// - Optimized code that finds a value it did not expect continues the same frame in baseline code.
/// - Frameless code that needs a frame makes the frame and gives it to its callers. [Handover]
///   holds these methods.
///
/// The methods are static and take the realm first. Thus a call has the same size as a call of a
/// realm method, and the JIT inlines the same methods.
public final class Tiers {
  private Tiers() {}

  // The frameless entry a host call to this function can take, or null.
  static OptimizedCode hostTarget(RuntimeRealm realm, Object fn) {
    Closure c =
        realm.trace == null && realm.shadowPrototype == null ? realm.localClosure(fn) : null;
    return c != null ? CompiledBody.of(c.code).host(realm.exact) : null;
  }

  // Eager mode compiles a function for its first call, so a call can run it without a frame from
  // the start. The arguments start at from. Speculation examines them in the form that they
  // have after the import.
  public static OptimizedCode eagerTarget(RuntimeRealm realm, Object fn, Object[] args, int from) {
    Closure c = realm.localClosure(fn);
    if (realm.execution != ExecutionMode.EAGER
        || realm.trace != null
        || c == null
        || !realm.methods(c.code).cold()) return null;
    int base = c.code.parameterBase();
    if (base < 0) return null;
    Object[] regs = new Object[c.code.registers()];
    for (int k = 0; k < Math.min(args.length - from, c.code.params().size()); k++) {
      Object value = args[from + k];
      regs[base + k] = value instanceof Number ? 0d : value;
    }
    realm.methods(c.code).optimized(c.code, regs, true);
    return hostTarget(realm, fn);
  }

  static Object callOne(RuntimeRealm realm, OptimizedCode code, Object fn, Object x) {
    if (code == null && realm.execution == ExecutionMode.EAGER)
      code = eagerTarget(realm, fn, new Object[] {x}, 0);
    if (code != null) return hostFrameless(realm, code, (Closure) fn, 1, x, null, null);
    return realm.call(fn, new Object[] {x});
  }

  static Object callTwo(RuntimeRealm realm, OptimizedCode code, Object fn, Object x, Object y) {
    if (code == null && realm.execution == ExecutionMode.EAGER)
      code = eagerTarget(realm, fn, new Object[] {x, y}, 0);
    if (code != null) return hostFrameless(realm, code, (Closure) fn, 2, x, y, null);
    return realm.call(fn, new Object[] {x, y});
  }

  // A host call straight into the function's frameless entry, with Doubles passed to its typed
  // entry if it has one. The function builds frames only if it needs them, and then they run
  // here as a call with frames would.
  private static Object hostFrameless(
      RuntimeRealm realm,
      OptimizedCode code,
      Closure c,
      int passed,
      Object x,
      Object y,
      Object[] rest) {
    realm.begin();
    try {
      Object result = enterHost(realm, code, c, passed, x, y, rest);
      realm.check();
      return result;
    } catch (HostAbort abort) {
      throw realm.propagateAbort(abort);
    } finally {
      realm.nesting--;
    }
  }

  // As hostFrameless, inside a boundary.
  static Object enterHost(
      RuntimeRealm realm,
      OptimizedCode code,
      Closure c,
      int passed,
      Object x,
      Object y,
      Object[] rest) {
    if (passed == 1) x = realm.importValue(x);
    else if (passed == 2) {
      x = realm.importValue(x);
      y = realm.importValue(y);
    } else if (passed > 2) {
      Object[] imported = new Object[passed];
      for (int k = 0; k < passed; k++) imported[k] = realm.importValue(rest[k]);
      rest = imported;
    }
    try {
      Object result =
          switch (passed) {
            case 0 -> (Object) code.host(0).invokeExact(c, realm, (Object) UNDEFINED);
            case 1 -> (Object) code.host(1).invokeExact(c, realm, (Object) UNDEFINED, x);
            case 2 -> (Object) code.host(2).invokeExact(c, realm, (Object) UNDEFINED, x, y);
            default -> (Object) code.host(passed).invokeExact(c, realm, (Object) UNDEFINED, rest);
          };
      return result == SUSPENDED ? Trampoline.execute(realm, Handover.takeHanded(realm)) : result;
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  // A host call with numbers into the typed entry. Each value that is not a number returns as
  // PASSED, and the value waits in the realm. The method is small so that the JIT inlines it into
  // the host's loop.
  static double hostTyped(RuntimeRealm realm, HostNumbers numbers, Closure c, double x, double y) {
    realm.begin();
    try {
      double value = numbers.call(c, realm, x, y);
      if (Double.doubleToRawLongBits(value) == Handover.PASSED && realm.passed == SUSPENDED)
        value = resume(realm);
      realm.check();
      return value;
    } catch (HostAbort abort) {
      throw realm.propagateAbort(abort);
    } finally {
      realm.nesting--;
    }
  }

  // The typed entry left frames to run. Their result takes the place of the entry's.
  private static double resume(RuntimeRealm realm) {
    realm.passed = null;
    return Handover.pass(realm, Trampoline.execute(realm, Handover.takeHanded(realm)));
  }

  // bindUnary and bindBinary: numbers in and out, through the typed entry if there is one. The
  // bind checked the closure. This method checks what can change, as hostTarget does.
  static double hostNumber(
      RuntimeRealm realm, Closure c, CompiledBody body, int passed, double x, double y) {
    OptimizedCode code = realm.trace == null && realm.shadowPrototype == null ? body.host() : null;
    HostNumbers numbers = code == null ? null : code.hostNumbers(passed);
    if (numbers == null)
      return number(
          passed == 1 ? realm.call(c, (Object) x) : realm.call(c, (Object) x, (Object) y));
    double value = hostTyped(realm, numbers, c, x, y);
    return Double.doubleToRawLongBits(value) == Handover.PASSED
        ? number(Handover.taken(realm))
        : value;
  }

  // A call from a built-in through the entry a host call takes. Null if the function has none
  // yet: calls with frames make it warm, as host calls do. Traces need frames.
  public static OptimizedCode callbackEntry(RuntimeRealm realm, Closure c) {
    return realm.trace == null && realm.shadowPrototype == null
        ? CompiledBody.of(c.code).host(realm.exact)
        : null;
  }

  // A built-in's call through the frameless entry, with the arguments the callee declares. The
  // built-in runs inside a boundary already, so the values are this realm's.
  public static Object callFrameless(
      RuntimeRealm realm,
      OptimizedCode code,
      Closure c,
      Object receiver,
      int passed,
      Object x,
      Object y,
      Object z,
      Object w) {
    realm.enterCallback();
    try {
      Object result =
          switch (passed) {
            case 0 -> (Object) code.host(0).invokeExact(c, realm, receiver);
            case 1 -> (Object) code.host(1).invokeExact(c, realm, receiver, x);
            case 2 -> (Object) code.host(2).invokeExact(c, realm, receiver, x, y);
            case 3 -> (Object) code.host(3).invokeExact(c, realm, receiver, new Object[] {x, y, z});
            default ->
                (Object) code.host(4).invokeExact(c, realm, receiver, new Object[] {x, y, z, w});
          };
      if (result == SUSPENDED) result = Trampoline.execute(realm, Handover.takeHanded(realm));
      realm.check();
      return result;
    } catch (HostAbort abort) {
      throw realm.propagateAbort(abort);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    } finally {
      realm.leaveCallback();
    }
  }

  // hostTyped for a built-in. A copy, so that the JIT keeps its profile of the entries a host
  // calls apart from those of every callback.
  public static double callbackTyped(
      RuntimeRealm realm, HostNumbers numbers, Closure c, double x, double y) {
    realm.enterCallback();
    try {
      double value = numbers.call(c, realm, x, y);
      if (Double.doubleToRawLongBits(value) == Handover.PASSED && realm.passed == SUSPENDED)
        value = resume(realm);
      realm.check();
      return value;
    } catch (HostAbort abort) {
      throw realm.propagateAbort(abort);
    } finally {
      realm.leaveCallback();
    }
  }

  /** The code a frameless call to this function would run now, at any depth of the call. */
  public static OptimizedCode framelessTarget(RuntimeRealm realm, Object fn) {
    Closure c = realm.localClosure(fn);
    return c != null && realm.shadowPrototype == null ? realm.methods(c.code).frameless() : null;
  }

  static OptimizedCode optimized(RuntimeRealm realm, Code code, Object[] regs) {
    if (realm.execution == ExecutionMode.BASELINE) return null;
    return realm.methods(code).optimized(code, regs, realm.execution == ExecutionMode.EAGER);
  }

  // Run an optimized callee as a JVM call. If it pushes a frame of its own, deoptimizes or
  // leaves the optimized code, the trampoline continues it as an ordinary child frame.
  static void runDirect(RuntimeRealm realm, Frame f, Frame called, int dest) {
    called.caller = f;
    called.depth = f.depth + 1;
    called.nesting = f.nesting + 1 + called.opt.extraNesting;
    called.program = CompiledBody.baseline(called.code);
    if (realm.trace != null) runRecorded(realm, f, called);
    else if (!called.opt.run(realm, called)) called.opt = null;
    else if (COUNTERS) realm.optimizedRuns++;
    if (called.child == called) called.child = null;
    if (called.child != null || called.pc != called.code.instructions().size()) {
      f.child = called;
      return;
    }
    Steps.instructionStep(realm);
    if (dest != Frame.DISCARD) f.regs[dest] = called.result;
  }

  // runDirect in a realm that records stacks. The callee takes the place of the caller in the
  // entry of the caller. This is a separate method, so that runDirect stays small.
  private static void runRecorded(RuntimeRealm realm, Frame f, Frame called) {
    int at = realm.trace.top(f);
    if (at >= 0) realm.trace.entries[at] = called;
    try {
      if (!called.opt.run(realm, called)) called.opt = null;
      else if (COUNTERS) realm.optimizedRuns++;
    } finally {
      if (at >= 0) realm.trace.entries[at] = f;
    }
  }

  // A loop in code that still runs in baseline. Either the optimizer had not compiled the code when
  // the activation began, or the code left optimized code. Enter optimized code at the loop header.
  static void backEdge(RuntimeRealm realm, Frame f) {
    if (f.yieldSlot >= 0
        || ++f.loops < (f.callee == null ? TierPolicy.SCRIPT_LOOPS : TierPolicy.FUNCTION_LOOPS))
      return;
    f.loops = 0;
    if (realm.execution == ExecutionMode.BASELINE) return;
    var code = realm.methods(f.code).looped(f.code, f.regs, realm.execution == ExecutionMode.EAGER);
    if (code != null && code.enters(f.pc)) f.opt = code;
  }

  // A back edge that stays in one baseline chunk. The chunk continues unless optimized code can
  // now enter at the loop header.
  public static boolean loop(RuntimeRealm realm, Frame f) {
    if (realm.execution != ExecutionMode.BASELINE) backEdge(realm, f);
    return f.opt == null;
  }

  // Generic optimized code at a loop header with every live register in the frame.
  public static boolean loopHot(RuntimeRealm realm, Frame f) {
    if (f.yieldSlot >= 0) return false;
    var code = realm.methods(f.code).hot(f.code, f.regs);
    if (code == null || code == f.opt || !code.enters(f.pc)) return false;
    f.opt = code;
    return true;
  }
}
