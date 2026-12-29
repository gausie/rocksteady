package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.NO_ARGUMENTS;

import ie.gaus.rocksteady.internal.bytecode.CompiledBody;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.objects.ArgumentsObject;
import ie.gaus.rocksteady.internal.objects.ArrayMap;
import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;

/// The step budget of a realm: the charges, the slices, the interrupt polls and the stop of a realm
/// that uses all its steps.
///
/// The charges are the same in the `BASELINE`, `TIERED` and `EAGER` modes, at each step counting
/// level. Each tier charges the same steps at the same instruction, so the budget becomes empty at
/// the same position, and a stop shows the same stack. The `EXACT` level charges each instruction
/// and each return. The `COARSE` level charges each loop iteration and each call of a closure, and
/// its generated code does not charge for each instruction or block. Built-in work charges at both
/// levels.
///
/// The interrupt bound: at `COARSE`, the realm looks for a stop each time a slice of
/// [Limits#STEP_SLICE] steps becomes empty, so it sees an interrupt within 8,192 steps. A coarse
/// realm with no budget and no host predicate has no steps to count. Its coarse steps count nothing
/// and look for a stop each time. At `EXACT`, the realm looks for a stop at each call and loop
/// iteration.
///
/// The state stays on the realm, so that generated code reads it with one field load. The methods
/// are static and take the realm first, so that a call has the same size as a call of a realm
/// method, and the JIT inlines the same methods.
public final class Steps {
  private Steps() {}

  // A coarse step: true if the slow path must run. A realm that counts takes one step from the
  // slice. A realm that does not count only looks for a stop, so a loop does not write the realm,
  // and the JIT can make the slow path a trap. The thread comes first: its volatile read makes
  // the JIT read the realm again on each step.
  private static boolean due(RuntimeRealm realm) {
    return realm.uncounted
        ? Thread.currentThread().isInterrupted() || realm.retired
        : --realm.remaining < 0;
  }

  // The step of an instruction or a return, which only the exact level charges.
  static void instructionStep(RuntimeRealm realm) {
    if (realm.exact) charge(realm, 1);
  }

  // The step of a call of a built-in from optimized code, at pc of the caller f. A caller
  // without a frame has no Activation until it needs one, so f can be null. A framed caller
  // stored pc + 1 already, as the frame goes on after the call.
  static void hostStep(RuntimeRealm realm, Activation f, int pc) {
    if (realm.exact
        && (--realm.remaining < 0 || realm.retired || Thread.currentThread().isInterrupted()))
      exactCallStop(realm, f, pc);
  }

  // The slow path of an exact call step at pc of the caller f. The stop shows the call at pc,
  // and a caller that goes on is after the call again.
  private static void exactCallStop(RuntimeRealm realm, Activation f, int pc) {
    if (f == null) {
      refillTop(realm, pc);
      return;
    }
    f.pc = pc;
    refillAt(realm, f);
    f.pc = pc + 1;
  }

  // refillAt for a caller without an Activation, whose position comes from the JVM stack.
  private static void refillTop(RuntimeRealm realm, int pc) {
    if (realm.trace == null) {
      refill(realm);
      return;
    }
    realm.trace.topPc = pc;
    try {
      refill(realm);
    } finally {
      realm.trace.topPc = GuestStack.NONE;
    }
  }

  // The step of a call of a closure at the coarse level. The callee is not on the guest stack
  // yet, so a stop here shows the call in its caller, as at the exact level.
  static void callStep(RuntimeRealm realm) {
    if (!realm.exact && due(realm)) refill(realm);
  }

  // A jump in baseline code. At the coarse level some jumps back to the same pc or before are a
  // loop iteration (see CompiledBody.loopHeads). The frame is after the jump, as the exact level
  // has it at a step of the next instruction.
  static void jumpStep(RuntimeRealm realm, Frame f, int target) {
    if (!realm.exact
        && target < f.pc
        && CompiledBody.of(f.code).loopHeads(f.code).get(target)
        && due(realm)) refill(realm);
  }

  /// A loop iteration in framed code at the coarse level.
  ///
  /// @param realm the realm of the code
  /// @param f the frame
  /// @param pc the position after the jump
  public static void loopStep(RuntimeRealm realm, Activation f, int pc) {
    if (due(realm)) {
      f.pc = pc;
      refill(realm);
    }
  }

  /// A loop iteration in frameless code at the coarse level. The code makes its Activation only if
  /// the step can stop there.
  ///
  /// @param realm the realm of the code
  /// @param f the activation, or null if the call has none yet
  /// @param callee the closure that runs
  /// @param caller the activation of the caller, or null
  /// @param pc the position after the jump
  /// @return the activation, which can be new
  public static Activation loopStep(
      RuntimeRealm realm, Activation f, Closure callee, Activation caller, int pc) {
    if (!due(realm)) return f;
    f = activation(f, callee, caller);
    f.pc = pc;
    refillAt(realm, f);
    return f;
  }

  // The slow path of a step at f.pc. The JVM stack gives the position of an activation without
  // a frame, but that is the position of the instruction, and the step comes before it. So a
  // realm that records stacks keeps the pc of the step while the step can stop.
  private static void refillAt(RuntimeRealm realm, Activation f) {
    if (realm.trace == null || f == null || f instanceof Frame) {
      refill(realm);
      return;
    }
    realm.trace.topPc = f.pc;
    try {
      refill(realm);
    } finally {
      realm.trace.topPc = GuestStack.NONE;
    }
  }

  // pay, for a step at f.pc.
  static void payStep(RuntimeRealm realm, Activation f) {
    if (--realm.remaining < 0) refillAt(realm, f);
  }

  /// Charges the steps of a call that a built-in does not make, if the slice covers them all. At
  /// the exact level these are the instructions of the callee and its return.
  ///
  /// @param realm the realm of the call
  /// @param code the body of the callee
  /// @return false, with no step charged, if the slice does not cover the steps
  public static boolean chargeCall(RuntimeRealm realm, Code code) {
    return chargeWhole(realm, realm.exact ? code.instructions().size() + 1 : 1);
  }

  /// Charges steps at both levels. The realm looks for a stop each time.
  ///
  /// @param realm the realm that does the work
  /// @param count the number of steps
  public static void charge(RuntimeRealm realm, int count) {
    if ((realm.remaining -= count) < 0 || realm.retired || Thread.currentThread().isInterrupted())
      refill(realm);
  }

  /// Charges a straight run of instructions of optimized code at once. If the slice would become
  /// empty part way, it charges one at a time, so that exhaustion, polls and the reported pc are
  /// the same as in baseline code.
  ///
  /// @param realm the realm of the code
  /// @param f the frame
  /// @param start the position of the first instruction
  /// @param count the number of instructions
  public static void chargeBlock(RuntimeRealm realm, Activation f, int start, int count) {
    if (realm.remaining >= count && !realm.retired && !Thread.currentThread().isInterrupted()) {
      realm.remaining -= count;
      return;
    }
    for (int k = 0; k < count; k++) {
      f.pc = start + k;
      charge(realm, 1);
    }
  }

  // Code that runs without a frame looks for a retired realm or an interrupted thread only as
  // it enters a function or goes round a loop, so its other steps are a subtraction and a
  // test. The count is the same, and so is the step at which the budget becomes empty.
  // Only the exact level takes these steps, and its callers test the level. This method stays as
  // small as possible, so that the JIT inlines it into each step of generated code.
  static void pay(RuntimeRealm realm) {
    if (--realm.remaining < 0) refill(realm);
  }

  /// Charges a block of frameless code at the exact level.
  ///
  /// @param realm the realm of the code
  /// @param f the activation, or null if the call has none yet
  /// @param callee the closure that runs
  /// @param caller the activation of the caller, or null
  /// @param start the position of the first instruction
  /// @param count the number of instructions
  /// @return the activation, which the slow path makes for the position
  public static Activation payBlock(
      RuntimeRealm realm, Activation f, Closure callee, Activation caller, int start, int count) {
    if (realm.remaining >= count) {
      realm.remaining -= count;
      return f;
    }
    f = activation(f, callee, caller);
    for (int k = 0; k < count; k++) {
      f.pc = start + k;
      payStep(realm, f);
    }
    return f;
  }

  /// The same as payBlock for the last block of a frameless call and the step of leaving it, at the
  /// end of the body, which leaveFrameless would take next. The block cannot throw or call
  /// anything, so nothing can tell that the call leaves the guest stack before it runs.
  ///
  /// @param realm the realm of the code
  /// @param f the activation, or null if the call has none yet
  /// @param callee the closure that runs
  /// @param caller the activation of the caller, or null
  /// @param start the position of the first instruction
  /// @param count the number of instructions
  public static void payReturn(
      RuntimeRealm realm, Activation f, Closure callee, Activation caller, int start, int count) {
    if (realm.remaining > count) realm.remaining -= count + 1;
    else {
      f = activation(f, callee, caller);
      for (int k = 0; k < count; k++) {
        f.pc = start + k;
        payStep(realm, f);
      }
      f.pc = callee.code.instructions().size();
      payStep(realm, f);
    }
  }

  /// A step at pc of a call that may have no Activation yet. Only the exact level calls this, so it
  /// stays small enough for the JIT to inline.
  ///
  /// @param realm the realm of the code
  /// @param f the activation, or null if the call has none yet
  /// @param pc the position of the step
  /// @return false, with no step charged, if the call has no activation and the step could stop
  public static boolean payAt(RuntimeRealm realm, Activation f, int pc) {
    if (f == null) {
      if (realm.remaining <= 0) return false;
      realm.remaining--;
      return true;
    }
    f.pc = pc;
    payStep(realm, f);
    return true;
  }

  /// Stops a retired realm or an interrupted thread at a loop header of exact frameless code.
  ///
  /// @param realm the realm of the code
  public static void pollStop(RuntimeRealm realm) {
    if (realm.retired || Thread.currentThread().isInterrupted()) realm.cancel();
  }

  /// Charges a block only if the slice covers all of it, with no stop or poll due.
  ///
  /// @param realm the realm of the code
  /// @param count the number of steps
  /// @return false, with no step charged, if the block does not fit
  public static boolean chargeWhole(RuntimeRealm realm, int count) {
    if (realm.remaining < count || realm.retired || Thread.currentThread().isInterrupted())
      return false;
    realm.remaining -= count;
    return true;
  }

  /// Rejects a sparse snapshot that cannot fit before it calls any indexed getters. Each read still
  /// charges its steps, with the usual interrupt polls.
  ///
  /// @param realm the realm that does the work
  /// @param count the number of steps that the work needs at least
  public static void requireSteps(RuntimeRealm realm, int count) {
    if (count > realm.remaining + realm.laterSlices) exhaustBudget(realm);
  }

  // The budget of the outermost host call. At the exact level without a host predicate, the
  // entire budget is available in one slice. Otherwise each slice has Limits.STEP_SLICE steps,
  // and the realm polls as a slice becomes empty. A coarse realm with no budget and no host
  // predicate has nothing to count: its budget can never become empty, and a slice would only time
  // its polls. Built-ins still charge their work, which also polls.
  static void start(RuntimeRealm realm) {
    realm.uncounted =
        !realm.exact && realm.interrupted == null && realm.budget == Limits.DEFAULT_BUDGET;
    if (realm.interrupted == null && realm.exact)
      realm.remaining = realm.budget - realm.cleanupSteps;
    else {
      realm.remaining = 0;
      realm.laterSlices = realm.budget - realm.cleanupSteps;
    }
  }

  private static void refill(RuntimeRealm realm) {
    long left = realm.remaining + realm.laterSlices;
    if (left < 0) exhaustBudget(realm);
    if (realm.retired || Thread.currentThread().isInterrupted()) realm.cancel();
    realm.remaining = Math.min(Limits.STEP_SLICE, left);
    realm.laterSlices = left - realm.remaining;
    pollInterrupt(realm);
  }

  private static void exhaustBudget(RuntimeRealm realm) {
    if (realm.cleanupSteps == 0 || realm.retired || Thread.currentThread().isInterrupted())
      realm.cancel();
    if (realm.aborting != null) {
      realm.retire();
      throw new GuestException("Cancelled", "Execution limit exceeded during cleanup")
          .capture(realm.aborting.frames());
    }
    throw unwindAbort(
        realm, new HostAbort("Cancelled", "Execution limit exceeded", realm.stackTrace()));
  }

  private static void pollInterrupt(RuntimeRealm realm) {
    if (realm.interrupted != null && realm.interrupted.getAsBoolean())
      throw unwindAbort(realm, new HostAbort("Execution interrupted", realm.stackTrace()));
  }

  // Keep the original stop through synchronous finally blocks, including callbacks that
  // reenter this realm. An explicit reserve caps cleanup even on an early host
  // stop. Without one, host stops can use the rest of the ordinary budget.
  static HostAbort unwindAbort(RuntimeRealm realm, HostAbort signal) {
    if (realm.aborting == null) {
      realm.aborting = signal;
      realm.interrupted = null;
      // Cleanup counts its steps, as the reserve or the slices limit it.
      realm.uncounted = false;
      realm.remaining =
          realm.cleanupSteps == 0 ? realm.remaining + realm.laterSlices : realm.cleanupSteps;
      realm.laterSlices = 0;
      if (!realm.exact && realm.remaining > Limits.STEP_SLICE) {
        // Coarse steps look for a stop only as a slice becomes empty, also in cleanup.
        realm.laterSlices = realm.remaining - Limits.STEP_SLICE;
        realm.remaining = Limits.STEP_SLICE;
      }
    }
    return realm.aborting;
  }

  /// Looks for an interrupt before a host callback.
  ///
  /// @param realm the realm that calls the host
  /// @return the stop in progress, which afterCallback compares
  public static HostAbort beforeCallback(RuntimeRealm realm) {
    pollInterrupt(realm);
    return realm.aborting;
  }

  /// Continues a stop that started in a host callback, and looks for an interrupt.
  ///
  /// @param realm the realm that called the host
  /// @param previous the value of beforeCallback
  public static void afterCallback(RuntimeRealm realm, HostAbort previous) {
    // A Java handler may have caught a nested JsException and supplied a fallback
    // or a different error. A callback entered during cleanup can return normally.
    if (realm.retired) return;
    if (realm.aborting != previous) throw realm.aborting;
    pollInterrupt(realm);
  }

  /// Gives a realm the steps of a different realm, as one realm calls into the other.
  ///
  /// @param realm the realm that gets the steps
  /// @param source the realm that has the steps
  public static void inheritSteps(RuntimeRealm realm, RuntimeRealm source) {
    realm.remaining = source.remaining;
    realm.laterSlices = source.laterSlices;
    realm.uncounted = source.uncounted;
    // Crossing a realm boundary during unwinding must not release the reserve twice.
    if (source.aborting != null) {
      realm.aborting = source.aborting;
      realm.interrupted = null;
    }
  }

  /// The arguments that apply passes on from this array-like, if it can read them without guest
  /// code, and with the step that apply takes for each one already taken. The slice must also keep
  /// a step for the call, so that no step here or at the call runs it out, and exhaustion happens
  /// where it does with a frame.
  ///
  /// @param realm the realm of the call
  /// @param list the array-like
  /// @return the arguments, or null with no step taken if apply must read them
  public static Object[] appliedQuickly(RuntimeRealm realm, Object list) {
    if (list == null || list == UNDEFINED) return NO_ARGUMENTS;
    ArrayMap elements =
        list instanceof ArgumentsObject a && a.properties instanceof ArrayMap own
            ? own
            : realm.plainArray(list);
    if (elements == null || !elements.packed()) return null;
    int n = elements.count();
    if (n > Limits.MAX_APPLY_ARGUMENTS
        || realm.remaining <= n
        || realm.retired
        || Thread.currentThread().isInterrupted()) return null;
    Object[] values = new Object[n];
    for (int k = 0; k < n; k++) {
      Object value = elements.at(k);
      // A hole or a null needs the general path, and so does an accessor.
      if (value == null || value instanceof PropertyAccessor) return null;
      values[k] = value instanceof BindingCell cell ? cell.get() : value;
    }
    realm.remaining -= n;
    return values;
  }

  /// The arguments that apply passes on from the arguments of a call, as appliedQuickly gives them
  /// from the arguments object of that call. The copy lets the callee keep the array.
  ///
  /// @param realm the realm of the call
  /// @param args the arguments of the call that would make the arguments object
  /// @return a copy of the arguments, or null with no step taken if apply must read them
  public static Object[] appliedArguments(RuntimeRealm realm, Object[] args) {
    int n = args.length;
    if (n > Limits.MAX_APPLY_ARGUMENTS
        || realm.remaining <= n
        || realm.retired
        || Thread.currentThread().isInterrupted()) return null;
    for (Object value : args) if (value == null) return null;
    realm.remaining -= n;
    return args.clone();
  }

  /// Gives back steps, for example those of appliedQuickly when the call declined.
  ///
  /// @param realm the realm that took the steps
  /// @param steps the number of steps
  public static void refund(RuntimeRealm realm, int steps) {
    realm.remaining += steps;
  }

  /// The step of a frameless call at the coarse level. The call site takes it in front of the entry
  /// of a closure, so the callee has no entry code. The step comes before a realm that records
  /// stacks puts the callee in its guest stack. The exact level charges the call instruction at its
  /// own pc, and the coarse level charges the call after it, as a framed call does.
  ///
  /// @param realm the realm of the caller
  /// @param caller the activation of the caller, or null for a caller without one. A framed caller
  ///   stored pc + 1 already.
  /// @param pc the position of the call
  public static void callStep(RuntimeRealm realm, Activation caller, int pc) {
    if (due(realm)) callStepAt(realm, caller, pc);
    if (RuntimeRealm.COUNTERS) realm.framelessCalls++;
  }

  /// The same as callStep at the exact level.
  ///
  /// @param realm the realm of the caller
  /// @param caller the activation of the caller, or null
  /// @param pc the position of the call
  public static void callStepExact(RuntimeRealm realm, Activation caller, int pc) {
    if (--realm.remaining < 0 || realm.retired || Thread.currentThread().isInterrupted())
      exactCallStop(realm, caller, pc);
    if (RuntimeRealm.COUNTERS) realm.framelessCalls++;
  }

  /// The step of a frameless call from the host, which takes a step at the coarse level.
  ///
  /// @param realm the realm of the callee
  /// @return the nesting of the callee, as a callback has only part of the JVM nesting
  public static int hostCallStep(RuntimeRealm realm) {
    if (due(realm)) refill(realm);
    if (RuntimeRealm.COUNTERS) realm.framelessCalls++;
    return realm.callbacks == 0 ? 1 : RuntimeRealm.CALLBACK_BASE + 1;
  }

  /// At the exact level a call from the host takes no step, but it is a function call, where the
  /// realm notices an interrupt.
  ///
  /// @param realm the realm of the callee
  /// @return the nesting of the callee
  public static int hostCallStepExact(RuntimeRealm realm) {
    if (realm.retired || Thread.currentThread().isInterrupted()) realm.cancel();
    if (RuntimeRealm.COUNTERS) realm.framelessCalls++;
    return realm.callbacks == 0 ? 1 : RuntimeRealm.CALLBACK_BASE + 1;
  }

  // The slow path of the coarse step of a frameless call, after the step is counted.
  private static void callStepAt(RuntimeRealm realm, Activation caller, int pc) {
    if (caller == null) {
      refillTop(realm, pc + 1);
      return;
    }
    caller.pc = pc + 1;
    refillAt(realm, caller);
  }

  /// A frameless call in tail position takes its step, then the callee runs in the place of the
  /// caller.
  ///
  /// @param realm the realm of the caller
  /// @param caller the activation of the caller, or null
  /// @param pc the position of the call
  /// @return the caller of the callee, which is null for a caller without an Activation
  public static Activation tailCaller(RuntimeRealm realm, Activation caller, int pc) {
    if (due(realm)) callStepAt(realm, caller, pc);
    return caller == null ? null : caller.caller;
  }

  /// The same as tailCaller at the exact level.
  ///
  /// @param realm the realm of the caller
  /// @param caller the activation of the caller, or null
  /// @param pc the position of the call
  /// @return the caller of the callee
  public static Activation tailCallerExact(RuntimeRealm realm, Activation caller, int pc) {
    if (--realm.remaining < 0 || realm.retired || Thread.currentThread().isInterrupted())
      exactCallStop(realm, caller, pc);
    return caller == null ? null : caller.caller;
  }

  /// The same as tailCaller after enterTail took the step.
  ///
  /// @param realm the realm of the caller
  /// @param caller the activation of the caller, or null
  /// @param pc the position of the call
  /// @return the caller of the callee
  public static Activation tailCallerTaken(RuntimeRealm realm, Activation caller, int pc) {
    return caller == null ? null : caller.caller;
  }

  /// The activation of a frameless call, which the call makes only when it needs a position.
  ///
  /// @param called the activation, or null if the call has none yet
  /// @param callee the closure that runs
  /// @param caller the activation of the caller, or null
  /// @return the activation
  public static Activation activation(Activation called, Closure callee, Activation caller) {
    return called != null ? called : new Activation(callee, caller);
  }

  /// The step of the return of a frameless call at the exact level.
  ///
  /// @param realm the realm of the code
  /// @param called the activation, or null if the call has none yet
  /// @param callee the closure that runs
  /// @param caller the activation of the caller, or null
  /// @param end the position of the return
  public static void leaveFrameless(
      RuntimeRealm realm, Activation called, Closure callee, Activation caller, int end) {
    if (called == null) {
      if (realm.remaining > 0) {
        realm.remaining--;
        return;
      }
      called = new Activation(callee, caller);
    }
    called.pc = end;
    payStep(realm, called);
  }
}
