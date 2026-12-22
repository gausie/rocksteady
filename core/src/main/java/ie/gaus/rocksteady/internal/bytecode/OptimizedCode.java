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
import java.util.function.DoubleUnaryOperator;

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

  // Entries for a call from the host: the function, the realm and the arguments. The call has no
  // caller and no call instruction, as one made with a frame.
  private final MethodHandle[] host = new MethodHandle[9];
  private HostNumbers numbers1, numbers2;
  private final boolean[] noHostNumbers = new boolean[3];

  /** The frameless entry for a host call with this many arguments, up to 8. */
  public MethodHandle host(int passed) {
    var h = host[passed];
    if (h == null) {
      h = hostEntry(direct, passed, Object.class);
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

  // Out of line, so that a host call inlining hostNumbers compiles to as little as possible.
  private HostNumbers linkHostNumbers(int passed) {
    var h = typed == null ? null : hostEntry(typed, passed, double.class);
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
  // one would have to be a number.
  private MethodHandle hostEntry(MethodHandle entry, int passed, Class<?> extra) {
    var h =
        MethodHandles.insertArguments(
            entry, 2, null, RuntimeRealm.HOST_PC, 1, 1, Engine.UNDEFINED, this);
    int declared = h.type().parameterCount() - 2;
    for (int k = passed; k < declared; k++)
      if (h.type().parameterType(2 + k) != Object.class) return null;
    if (passed < declared) {
      Object[] missing = new Object[declared - passed];
      Arrays.fill(missing, Engine.UNDEFINED);
      h = MethodHandles.insertArguments(h, 2 + passed, missing);
    } else if (passed > declared)
      h =
          MethodHandles.dropArguments(
              h, 2 + declared, Collections.nCopies(passed - declared, extra));
    return h;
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

  private static final MethodHandle SAME,
      RELINK,
      RUN,
      FRAMELESS,
      MISS,
      HOST,
      UNARY,
      UNARY_CALL,
      UNARY_BOXED,
      TAIL_HOST,
      TAIL_CALLER,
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
              FramelessSite.class, "miss", MethodType.methodType(boolean.class, Object[].class));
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
      UNARY =
          lookup.findStatic(
              RuntimeRealm.class,
              "unary",
              MethodType.methodType(
                  boolean.class,
                  DoubleUnaryOperator.class,
                  Object.class,
                  RuntimeRealm.class,
                  Activation.class,
                  int.class,
                  int.class,
                  int.class));
      UNARY_CALL =
          lookup.findStatic(
              OptimizedCode.class,
              "unary",
              MethodType.methodType(
                  double.class,
                  DoubleUnaryOperator.class,
                  Object.class,
                  RuntimeRealm.class,
                  Activation.class,
                  int.class,
                  int.class,
                  int.class,
                  Object.class,
                  double.class));
      UNARY_BOXED =
          lookup.findStatic(
              OptimizedCode.class, "unary", UNARY_CALL.type().changeParameterType(8, Object.class));
      TAIL_HOST = lookup.findStatic(OptimizedCode.class, "tailHost", HOST.type());
      TAIL_CALLER =
          lookup.findStatic(
              RuntimeRealm.class,
              "tailCaller",
              MethodType.methodType(
                  Activation.class, RuntimeRealm.class, Activation.class, int.class));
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

  // A site named "tail" is a call whose result the caller returns as baseline would after
  // replacing its frame with the callee's.
  public static CallSite linkFrameless(MethodHandles.Lookup ignored, String name, MethodType type) {
    return new FramelessSite(type, name.equals("tail"));
  }

  private static int next(int level) {
    return level + 1;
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

  // A built-in of one number, called with one.
  private static double unary(
      DoubleUnaryOperator operation,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      double x) {
    return realm.callUnary(operation, caller, pc, x);
  }

  // The same with the argument boxed, which is a number unless something else is going on.
  private static double unary(
      DoubleUnaryOperator operation,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      Object arg) {
    return arg instanceof Double x
        ? realm.callUnary(operation, caller, pc, x)
        : realm.pass(realm.hostCall(caller, fn, receiver, arg, pc));
  }

  // The same in tail position. A built-in has no frame to take the caller's place, so the caller
  // goes on to its return with the value.
  private static Object tailHost(
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      Object arg) {
    return realm.tailHostCall(caller, fn, receiver, arg, pc);
  }

  // A call site that runs its last few callees without a frame, or a built-in if it takes one
  // argument, unboxed if it takes a number. It answers DECLINED, before anything has happened,
  // for a callee the caller must call the usual way.
  private static final class FramelessSite extends MutableCallSite {
    private static final int KEPT = 4, RELINKS = 16, MISSES = 1024;
    // OptimizedCode, or the operation of a built-in of one number.
    private final List<Object> callees = new ArrayList<>();
    private final MethodHandle miss, decline;
    private final boolean tail;
    private int relinks, misses;

    FramelessSite(MethodType type, boolean tail) {
      super(type);
      this.tail = tail;
      // Doing the built-in here keeps that path out of the caller's code.
      decline =
          adapt(
              type.parameterCount() == FRAMELESS_PREFIX + 1
                  ? tail ? TAIL_HOST : HOST
                  : MethodHandles.dropArguments(
                      MethodHandles.constant(Object.class, RuntimeRealm.DECLINED),
                      0,
                      type.parameterList()));
      // A callee linked by the miss runs at once, so its first call needs no frame either.
      miss =
          MethodHandles.guardWithTest(
              MISS.bindTo(this)
                  .asCollector(Object[].class, type.parameterCount())
                  .asType(type.changeReturnType(boolean.class)),
              dynamicInvoker(),
              decline);
      setTarget(miss);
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
    private MethodHandle own(MethodHandle entry, OptimizedCode code) {
      entry = MethodHandles.insertArguments(entry, FRAMELESS_PREFIX, code);
      if (!tail) return MethodHandles.filterArguments(entry, 4, NEXT, NEXT);
      // The callee takes the caller's place: the same depth and the caller's caller, with the
      // call's step taken here. Only the JVM stack grows.
      entry = MethodHandles.filterArguments(entry, 5, NEXT);
      entry = MethodHandles.insertArguments(entry, 3, -1);
      entry = MethodHandles.collectArguments(entry, 2, TAIL_CALLER);
      int[] order = new int[entry.type().parameterCount()];
      for (int k = 2; k < order.length; k++) order[k] = k - 1;
      order[1] = 1;
      return MethodHandles.permuteArguments(entry, entry.type().dropParameterTypes(2, 3), order);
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

    // Generated classes are shared between realms on different threads.
    // Whether the site now has a callee it has not tried for this call. The site's arguments,
    // boxed.
    private synchronized boolean miss(Object[] site) {
      Object fn = site[0];
      var realm = (RuntimeRealm) site[1];
      Object code = realm.framelessTarget(fn);
      // Generated code is shared, so a body compiled just now can already be linked.
      boolean compiled =
          code == null && (code = realm.eagerTarget(fn, site, FRAMELESS_PREFIX)) != null;
      // A tail call cannot return a built-in's result for the caller, which still has to return.
      if (code == null && !tail && type().parameterCount() == FRAMELESS_PREFIX + 1)
        code = realm.unaryTarget(fn);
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
              switch (callee) {
                case OptimizedCode optimized ->
                    MethodHandles.guardWithTest(
                        FRAMELESS.bindTo(optimized), call(optimized), target);
                default ->
                    MethodHandles.guardWithTest(
                        UNARY.bindTo(callee),
                        adapt(
                            (type().parameterType(FRAMELESS_PREFIX) == double.class
                                    ? UNARY_CALL
                                    : UNARY_BOXED)
                                .bindTo(callee)),
                        target);
              };
        setTarget(target);
        return true;
      }
      return compiled;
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
