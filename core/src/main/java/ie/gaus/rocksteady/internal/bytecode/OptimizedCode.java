package ie.gaus.rocksteady.internal.bytecode;

import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.lang.invoke.*;
import java.util.BitSet;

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

  OptimizedCode(
      MethodHandle entry,
      BitSet entries,
      boolean speculative,
      int typedParams,
      boolean readsEmpty) {
    this.entry = entry;
    this.entries = entries;
    this.speculative = speculative;
    this.typedParams = typedParams;
    this.readsEmpty = readsEmpty;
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

  private static final MethodHandle SAME, RELINK, RUN;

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
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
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
