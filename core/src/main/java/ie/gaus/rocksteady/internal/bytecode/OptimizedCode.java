package ie.gaus.rocksteady.internal.bytecode;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.Handover;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Steps;
import ie.gaus.rocksteady.internal.runtime.TierSupport;
import java.lang.invoke.*;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;

/**
 * One JVM method for a whole function body. It runs a frame from its entry, after a call that
 * pushed a child frame, or at a loop header, and leaves the frame exactly as baseline code would at
 * the same program counter. Code is shared by every closure and realm that runs the same body.
 */
public final class OptimizedCode {
  // The key of this code in the cache of the optimizing compiler.
  final String key;
  private final MethodHandle entry;
  private final BitSet entries;
  final boolean speculative;

  // The frameless entry, taking the callee, the realm, the caller, the caller's pc, the call's
  // depth and nesting, the receiver, this code and one value per parameter. Null if the body has
  // none.
  final MethodHandle direct;
  // The same entry taking some parameters as doubles, returning a double, or both. Null if the
  // code expects no numbers there.
  final MethodHandle typed;
  // Whether the frameless entry can return without a frame that it builds. The host builds frames
  // as cheaply as such an entry would. If the host takes the entry anyway, it disturbs the JIT's
  // profile of host calls.
  // An entry that collects its arguments is not for the host, which passes only those declared.
  public final boolean hostable;
  // Whether the frameless entry takes all the arguments in one array, for the arguments object.
  final boolean collects;
  // JVM frames that an activation of this code takes besides its own: 1 if the framed entry is
  // split, as it calls a part. They count towards Limits.JVM_NESTING.
  public final int extraNesting;
  // Whether the code charges steps at the exact level. A call site picks its guard by this.
  boolean exact;

  OptimizedCode(
      String key,
      MethodHandle entry,
      MethodHandle direct,
      MethodHandle typed,
      BitSet entries,
      boolean speculative,
      boolean hostable,
      boolean collects,
      boolean split) {
    this.key = key;
    this.entry = entry;
    this.direct = direct;
    this.typed = typed;
    this.entries = entries;
    this.speculative = speculative;
    this.hostable = hostable && !collects;
    this.collects = collects;
    this.extraNesting = split ? 1 : 0;
  }

  public boolean frameless() {
    return direct != null;
  }

  // The hidden class of this code. The diagnostic mode finds the function of a site from the
  // class that holds the site. Only a report calls this, so this code does not keep the class.
  Class<?> owner() {
    return MethodHandles.lookup().revealDirect(entry).getDeclaringClass();
  }

  // The entries that sites with too many callees call, by the number of arguments that they pass.
  // The last one is for a site that passes them in an array.
  // The second half is for a realm that records stacks.
  private final MethodHandle[] generic = new MethodHandle[2 * (TierPolicy.MAX_FRAMELESS_ARITY + 2)];

  MethodHandle generic(int passed, boolean spread, boolean recorded) {
    int half = generic.length / 2;
    int k = (spread ? half - 1 : passed) + (recorded ? half : 0);
    var h = generic[k];
    if (h == null) generic[k] = h = FramelessSite.generic(this, passed, spread, recorded);
    return h;
  }

  // Entries for a call from the host or a built-in: the function, the realm, the receiver and the
  // arguments. The call has no caller and no call instruction, as one made with a frame.
  private final MethodHandle[] host = new MethodHandle[TierPolicy.MAX_HOST_ARITY + 1];
  private HostNumbers numbers1, numbers2;
  private final boolean[] noHostNumbers = new boolean[3];

  /** The frameless entry for a host call with this many arguments, up to MAX_HOST_ARITY. */
  public MethodHandle host(int passed) {
    var h = host[passed];
    if (h == null) {
      h = hostEntry(direct, passed, Object.class, true);
      if (passed > 2) h = h.asSpreader(Object[].class, passed);
      host[passed] = h;
    }
    return h;
  }

  /**
   * The typed entry for a host call with one or two numbers, returning a double, or null. It always
   * takes two, ignoring the second for one, so that all host calls share one call shape.
   */
  public HostNumbers hostNumbers(int passed) {
    var h = passed == 1 ? numbers1 : numbers2;
    return h != null || noHostNumbers[passed] ? h : linkHostNumbers(passed);
  }

  /**
   * hostNumbers(2) for a built-in's callback. A copy, so that host calls keep a profile in which
   * linking is rare enough to compile out: hostcall1 slowed by a tenth after map without it.
   */
  public HostNumbers callbackNumbers() {
    var h = numbers2;
    return h != null || noHostNumbers[2] ? h : linkHostNumbers(2);
  }

  // Out of line, so that a host call inlining hostNumbers compiles to as little as possible.
  private HostNumbers linkHostNumbers(int passed) {
    var h = typed == null ? null : hostEntry(typed, passed, double.class, false);
    if (h == null) {
      noHostNumbers[passed] = true;
      return null;
    }
    for (int k = 2; k < 2 + passed; k++)
      if (h.type().parameterType(k) == Object.class) h = MethodHandles.filterArguments(h, k, BOX);
    if (h.type().returnType() != double.class) {
      // A result that is not a number waits in the realm, as for a typed caller.
      int count = h.type().parameterCount();
      int[] order = new int[count + 1];
      order[0] = 1;
      for (int k = 0; k < count; k++) order[k + 1] = k;
      h =
          MethodHandles.permuteArguments(
              MethodHandles.collectArguments(PASS, 1, h),
              h.type().changeReturnType(double.class),
              order);
    }
    if (passed == 1) h = MethodHandles.dropArguments(h, 3, double.class);
    var numbers = HostNumbers.of(h);
    if (passed == 1) numbers1 = numbers;
    else numbers2 = numbers;
    return numbers;
  }

  // Missing arguments are undefined and extra ones, of this type, are dropped. Null if a missing
  // one would have to be a number. Without a receiver parameter the receiver is undefined.
  private MethodHandle hostEntry(MethodHandle entry, int passed, Class<?> extra, boolean receiver) {
    // The step gives the nesting, which is smaller in a callback. It takes the realm, so the
    // nesting moves in front of the realm, where the step's result goes.
    var h =
        MethodHandles.insertArguments(entry, CallProtocol.F_CALLER, null, RuntimeRealm.HOST_PC, 1);
    int[] order = new int[h.type().parameterCount()];
    for (int k = 0; k < order.length; k++) order[k] = k;
    order[1] = 2;
    order[2] = 1;
    var moved = h.type().dropParameterTypes(2, 3).insertParameterTypes(1, int.class);
    h =
        MethodHandles.foldArguments(
            MethodHandles.permuteArguments(h, moved, order),
            1,
            exact ? HOST_STEP_EXACT : HOST_STEP);
    h =
        receiver
            ? MethodHandles.insertArguments(h, 3, this)
            : MethodHandles.insertArguments(h, 2, Engine.UNDEFINED, this);
    int first = receiver ? 3 : 2, declared = h.type().parameterCount() - first;
    for (int k = passed; k < declared; k++)
      if (h.type().parameterType(first + k) != Object.class) return null;
    if (passed < declared) {
      Object[] missing = new Object[declared - passed];
      Arrays.fill(missing, Engine.UNDEFINED);
      h = MethodHandles.insertArguments(h, first + passed, missing);
    } else if (passed > declared)
      h =
          MethodHandles.dropArguments(
              h, first + declared, Collections.nCopies(passed - declared, extra));
    return h;
  }

  public boolean enters(int pc) {
    return entries.get(pc);
  }

  /** Returns false without doing anything if this code cannot resume at the frame's pc. */
  public boolean run(RuntimeRealm realm, Frame f) {
    try {
      return (boolean) entry.invokeExact(realm, f);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  // Shared with FramelessSite, which adapts entries the same way.
  static final MethodHandle BOX, PASS, HOST_STEP, HOST_STEP_EXACT;

  static {
    try {
      var lookup = MethodHandles.lookup();
      BOX =
          lookup
              .findStatic(
                  TierSupport.class, "box", MethodType.methodType(Double.class, double.class))
              .asType(MethodType.methodType(Object.class, double.class));
      PASS =
          lookup.findStatic(
              Handover.class,
              "pass",
              MethodType.methodType(double.class, RuntimeRealm.class, Object.class));
      HOST_STEP =
          lookup.findStatic(
              Steps.class, "hostCallStep", MethodType.methodType(int.class, RuntimeRealm.class));
      HOST_STEP_EXACT = lookup.findStatic(Steps.class, "hostCallStepExact", HOST_STEP.type());
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  // A site named "tail" is a call whose result the caller returns as baseline would after
  // it replaces its frame with the callee's. A site named "construct" is a call with new.
  // A site named "apply" is a call of apply that passes the caller's arguments in an array.
  public static CallSite linkFrameless(MethodHandles.Lookup ignored, String name, MethodType type) {
    if (name.equals("apply")) return FramelessSite.applying(type);
    return new FramelessSite(type, name.equals("tail"), name.equals("construct"));
  }

  static OptimizedCode compile(Code code, long params, BitSet sites, boolean exact) {
    return new OptimizingCompiler(code, params, sites, exact).compile();
  }
}
