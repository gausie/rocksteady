package ie.gaus.rocksteady.internal.bytecode;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.runtime.Activation;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.TierSupport;
import java.lang.invoke.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;

/**
 * One JVM method for a whole function body. It runs a frame from its entry, after a call that
 * pushed a child frame, or at a loop header, and leaves the frame exactly as baseline code would at
 * the same program counter. Code is shared by every closure and realm that runs the same body.
 */
public final class OptimizedCode {
  private final MethodHandle entry;
  private final BitSet entries;
  final boolean speculative;
  // Parameters this code takes unboxed from a direct call. See Frame.typedArgs.
  private final int typedParams;
  // Whether the code can read an uninitialized local from the frame or hand one to baseline.
  // If not, a direct call need not mark its locals uninitialized.
  public final boolean readsEmpty;

  // The frameless entry, taking the callee, the realm, the caller, the caller's pc, the call's
  // depth and nesting, the receiver, this code and one value per parameter. Null if the body has
  // none.
  private final MethodHandle direct;
  // The same entry taking some parameters as doubles, returning a double, or both. Null if the
  // code expects no numbers there.
  private final MethodHandle typed;

  OptimizedCode(
      MethodHandle entry,
      MethodHandle direct,
      MethodHandle typed,
      BitSet entries,
      boolean speculative,
      int typedParams,
      boolean readsEmpty) {
    this.entry = entry;
    this.direct = direct;
    this.typed = typed;
    this.entries = entries;
    this.speculative = speculative;
    this.typedParams = typedParams;
    this.readsEmpty = readsEmpty;
  }

  public boolean frameless() {
    return direct != null;
  }

  public boolean typedParam(int k) {
    return k < 4 && (typedParams & (1 << k)) != 0;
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

  // Direct calls between optimized functions go through a call site that remembers the last few
  // callees, so the JIT can inline their code into the caller.
  public static CallSite link(MethodHandles.Lookup ignored, String name, MethodType type)
      throws ReflectiveOperationException {
    return new Site(type);
  }

  private static final MethodHandle[] NUMERIC_CALLS = new MethodHandle[3];
  private static final MethodHandle SAME,
      RELINK,
      RUN,
      FRAMELESS,
      MISS,
      NUMERIC,
      NUMBER_OR_PASSED,
      HOST,
      NEXT,
      BOX,
      PASS,
      BOXED;

  static {
    try {
      var lookup = MethodHandles.lookup();
      SAME =
          lookup.findStatic(
              OptimizedCode.class,
              "same",
              MethodType.methodType(boolean.class, OptimizedCode.class, OptimizedCode.class));
      RELINK =
          lookup.findVirtual(
              Site.class,
              "relink",
              MethodType.methodType(
                  boolean.class, OptimizedCode.class, RuntimeRealm.class, Frame.class));
      RUN =
          lookup.findVirtual(
              OptimizedCode.class,
              "run",
              MethodType.methodType(boolean.class, RuntimeRealm.class, Frame.class));
      FRAMELESS =
          lookup.findStatic(
              RuntimeRealm.class,
              "frameless",
              MethodType.methodType(
                  boolean.class,
                  OptimizedCode.class,
                  Object.class,
                  RuntimeRealm.class,
                  Activation.class,
                  int.class,
                  int.class,
                  int.class));
      MISS =
          lookup.findVirtual(
              FramelessSite.class,
              "miss",
              MethodType.methodType(void.class, Object.class, RuntimeRealm.class));
      NUMERIC =
          lookup.findStatic(
              RuntimeRealm.class,
              "numeric",
              MethodType.methodType(
                  boolean.class,
                  NumericCompiler.class,
                  Object.class,
                  RuntimeRealm.class,
                  Activation.class,
                  int.class,
                  int.class,
                  int.class));
      NUMBER_OR_PASSED =
          lookup.findStatic(
              TierSupport.class,
              "numberOrPassed",
              MethodType.methodType(double.class, Object.class));
      for (int k = 0; k < NUMERIC_CALLS.length; k++) {
        var params =
            new ArrayList<Class<?>>(
                List.of(
                    MethodHandle.class,
                    Object.class,
                    RuntimeRealm.class,
                    Activation.class,
                    int.class,
                    int.class,
                    int.class,
                    Object.class));
        params.addAll(Collections.nCopies(k, double.class));
        NUMERIC_CALLS[k] =
            lookup.findStatic(
                OptimizedCode.class, "numeric" + k, MethodType.methodType(double.class, params));
      }
      HOST =
          lookup.findStatic(
              OptimizedCode.class,
              "host",
              MethodType.methodType(
                  Object.class,
                  Object.class,
                  RuntimeRealm.class,
                  Activation.class,
                  int.class,
                  int.class,
                  int.class,
                  Object.class,
                  Object.class));
      NEXT =
          lookup.findStatic(
              OptimizedCode.class, "next", MethodType.methodType(int.class, int.class));
      BOX =
          lookup
              .findStatic(
                  TierSupport.class, "box", MethodType.methodType(Double.class, double.class))
              .asType(MethodType.methodType(Object.class, double.class));
      PASS =
          lookup.findVirtual(
              RuntimeRealm.class, "pass", MethodType.methodType(double.class, Object.class));
      BOXED =
          lookup.findVirtual(
              RuntimeRealm.class, "boxed", MethodType.methodType(Object.class, double.class));
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  // Parameters of a frameless call site before the arguments: the function, the realm, the
  // caller, its pc, depth and nesting, and the receiver.
  static final int FRAMELESS_PREFIX = 7;

  public static CallSite linkFrameless(MethodHandles.Lookup ignored, String name, MethodType type) {
    return new FramelessSite(type);
  }

  private static int next(int level) {
    return level + 1;
  }

  // A function the numeric tier runs, called as invoke would call it with these numbers.
  private static double numeric0(
      MethodHandle code,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver) {
    return realm.callNumeric(code, caller, pc, 0, 0);
  }

  private static double numeric1(
      MethodHandle code,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      double x) {
    return realm.callNumeric(code, caller, pc, x, 0);
  }

  private static double numeric2(
      MethodHandle code,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      double x,
      double y) {
    return realm.callNumeric(code, caller, pc, x, y);
  }

  // A built-in taking one argument, called as the caller would call it with a frame.
  private static Object host(
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      Object arg) {
    return realm.hostCall(caller, fn, receiver, arg, pc);
  }

  // A call site that runs its last few callees without a frame, or with the numeric tier's code
  // as invoke would, or a built-in if it takes one argument. It answers DECLINED, before
  // anything has happened, for a callee the caller must call the usual way.
  private static final class FramelessSite extends MutableCallSite {
    private static final int KEPT = 4, RELINKS = 16, MISSES = 1024;
    // OptimizedCode or NumericCompiler.
    private final List<Object> callees = new ArrayList<>();
    private final MethodHandle miss, decline;
    private int relinks, misses;

    FramelessSite(MethodType type) {
      super(type);
      // Doing the built-in here keeps that path out of the caller's code.
      decline =
          adapt(
              type.parameterCount() == FRAMELESS_PREFIX + 1
                  ? HOST
                  : MethodHandles.dropArguments(
                      MethodHandles.constant(Object.class, RuntimeRealm.DECLINED),
                      0,
                      type.parameterList()));
      miss = MethodHandles.foldArguments(decline, fixed(MISS.bindTo(this)));
      setTarget(miss);
    }

    // A handle of the site's type that looks only at the function and the realm.
    private MethodHandle fixed(MethodHandle target) {
      var params = type().parameterList();
      return MethodHandles.dropArguments(target, 2, params.subList(2, params.size()));
    }

    // Boxes the numbers the site passes where the target takes objects, and turns the result
    // into what the site expects. The target takes the realm second, as the site does.
    private MethodHandle adapt(MethodHandle target) {
      for (int k = FRAMELESS_PREFIX; k < type().parameterCount(); k++)
        if (type().parameterType(k) == double.class
            && target.type().parameterType(k) != double.class)
          target = MethodHandles.filterArguments(target, k, BOX);
      Class<?> wanted = type().returnType();
      if (wanted != target.type().returnType()) {
        int count = target.type().parameterCount();
        int[] order = new int[count + 1];
        order[0] = 1;
        for (int k = 0; k < count; k++) order[k + 1] = k;
        target =
            MethodHandles.permuteArguments(
                MethodHandles.collectArguments(wanted == double.class ? PASS : BOXED, 1, target),
                target.type().changeReturnType(wanted),
                order);
      }
      return target.asType(type());
    }

    // An entry of the code, taking the caller's depth and nesting and adding the call.
    private static MethodHandle own(MethodHandle entry, OptimizedCode code) {
      entry = MethodHandles.insertArguments(entry, FRAMELESS_PREFIX, code);
      return MethodHandles.filterArguments(entry, 4, NEXT, NEXT);
    }

    // The typed entry, if the site has a number for every parameter it takes as one.
    private boolean typed(OptimizedCode code) {
      if (code.typed == null || code.typed.type().parameterCount() - 1 != type().parameterCount())
        return false;
      for (int k = FRAMELESS_PREFIX; k < type().parameterCount(); k++)
        if (code.typed.type().parameterType(k + 1) == double.class
            && type().parameterType(k) != double.class) return false;
      return true;
    }

    private MethodHandle call(OptimizedCode code) {
      if (typed(code)) return adapt(own(code.typed, code));
      int passed = type().parameterCount() - FRAMELESS_PREFIX;
      int declared = code.direct.type().parameterCount() - FRAMELESS_PREFIX - 1;
      MethodHandle target = own(code.direct, code);
      // Missing arguments are undefined. Extra ones were evaluated and are not passed.
      if (passed < declared) {
        Object[] missing = new Object[declared - passed];
        Arrays.fill(missing, Engine.UNDEFINED);
        target = MethodHandles.insertArguments(target, FRAMELESS_PREFIX + passed, missing);
      } else if (passed > declared)
        target =
            MethodHandles.dropArguments(
                target,
                FRAMELESS_PREFIX + declared,
                type()
                    .parameterList()
                    .subList(FRAMELESS_PREFIX + declared, type().parameterCount()));
      return adapt(target);
    }

    // Numbers the site has boxed become PASSED unless they are Doubles, and the numeric code
    // declines then.
    private MethodHandle numeric(NumericCompiler fast) {
      MethodHandle target =
          NUMERIC_CALLS[type().parameterCount() - FRAMELESS_PREFIX].bindTo(fast.bound());
      for (int k = FRAMELESS_PREFIX; k < type().parameterCount(); k++)
        if (type().parameterType(k) != double.class)
          target =
              MethodHandles.filterArguments(
                  target,
                  k,
                  NUMBER_OR_PASSED.asType(
                      MethodType.methodType(double.class, type().parameterType(k))));
      return adapt(target);
    }

    // Generated classes are shared between realms on different threads.
    private synchronized void miss(Object fn, RuntimeRealm realm) {
      Object code = realm.framelessTarget(fn);
      if (code == null) code = realm.numericTarget(fn, type().parameterCount() - FRAMELESS_PREFIX);
      // A callee already linked got here because the call is too deep for now.
      if (code == null ? ++misses > MISSES : !callees.contains(code) && ++relinks > RELINKS) {
        // Too many callees, or never one that can run without a frame.
        setTarget(decline);
        callees.clear();
      } else if (code != null && !callees.contains(code)) {
        if (callees.size() == KEPT) callees.removeFirst();
        callees.add(code);
        MethodHandle target = miss;
        for (var callee : callees)
          target =
              callee instanceof OptimizedCode optimized
                  ? MethodHandles.guardWithTest(
                      FRAMELESS.bindTo(optimized), call(optimized), target)
                  : MethodHandles.guardWithTest(
                      NUMERIC.bindTo(callee), numeric((NumericCompiler) callee), target);
        setTarget(target);
      }
    }
  }

  private static boolean same(OptimizedCode expected, OptimizedCode actual) {
    return expected == actual;
  }

  private static final class Site extends MutableCallSite {
    private int links;

    Site(MethodType type) {
      super(type);
      setTarget(RELINK.bindTo(this));
    }

    // Megamorphic sites stop relinking and call through the code object.
    private boolean relink(OptimizedCode code, RuntimeRealm realm, Frame f) {
      if (++links > 4) setTarget(RUN);
      else
        setTarget(
            MethodHandles.guardWithTest(
                SAME.bindTo(code),
                MethodHandles.dropArguments(code.entry, 0, OptimizedCode.class),
                getTarget()));
      return code.run(realm, f);
    }
  }

  static OptimizedCode compile(Code code, long params, BitSet sites) {
    return new OptimizingCompiler(code, params, sites).compile();
  }
}
