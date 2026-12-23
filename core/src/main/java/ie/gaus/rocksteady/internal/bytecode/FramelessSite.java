package ie.gaus.rocksteady.internal.bytecode;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.internal.runtime.Activation;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.lang.invoke.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.DoubleUnaryOperator;

/**
 * A call site that runs its last few callees without a frame, or a built-in if it takes one
 * argument, unboxed if it takes a number. It answers DECLINED, before anything has happened, for a
 * callee the caller must call the usual way. Generated code links it through {@link
 * OptimizedCode#linkFrameless}.
 */
final class FramelessSite extends MutableCallSite {
  // Parameters of a frameless call site before the arguments: the function, the realm, the
  // caller, its pc, depth and nesting, and the receiver.
  private static final int FRAMELESS_PREFIX = 7;

  private static final MethodHandle FRAMELESS,
      MISS,
      HOST,
      UNARY,
      UNARY_CALL,
      UNARY_BOXED,
      TAIL_HOST,
      TAIL_CALLER,
      NEXT,
      BOXED;

  static {
    try {
      var lookup = MethodHandles.lookup();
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
              FramelessSite.class,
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
              FramelessSite.class,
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
              FramelessSite.class, "unary", UNARY_CALL.type().changeParameterType(8, Object.class));
      TAIL_HOST = lookup.findStatic(FramelessSite.class, "tailHost", HOST.type());
      TAIL_CALLER =
          lookup.findStatic(
              RuntimeRealm.class,
              "tailCaller",
              MethodType.methodType(
                  Activation.class, RuntimeRealm.class, Activation.class, int.class));
      NEXT =
          lookup.findStatic(
              FramelessSite.class, "next", MethodType.methodType(int.class, int.class));
      BOXED =
          lookup.findVirtual(
              RuntimeRealm.class, "boxed", MethodType.methodType(Object.class, double.class));
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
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
      if (type().parameterType(k) == double.class && target.type().parameterType(k) != double.class)
        target = MethodHandles.filterArguments(target, k, OptimizedCode.BOX);
    Class<?> wanted = type().returnType();
    if (wanted != target.type().returnType()) {
      int count = target.type().parameterCount();
      int[] order = new int[count + 1];
      order[0] = 1;
      for (int k = 0; k < count; k++) order[k + 1] = k;
      target =
          MethodHandles.permuteArguments(
              MethodHandles.collectArguments(
                  wanted == double.class ? OptimizedCode.PASS : BOXED, 1, target),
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
              type().parameterList().subList(FRAMELESS_PREFIX + declared, type().parameterCount()));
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
    if (code == null
        ? ++misses > TierPolicy.SITE_MISSES
        : !callees.contains(code) && ++relinks > TierPolicy.SITE_RELINKS) {
      // Too many callees, or never one that can run without a frame.
      setTarget(decline);
      callees.clear();
    } else if (code != null && !callees.contains(code)) {
      if (callees.size() == TierPolicy.SITE_TARGETS) callees.removeFirst();
      callees.add(code);
      MethodHandle target = miss;
      for (var callee : callees)
        target =
            switch (callee) {
              case OptimizedCode optimized ->
                  MethodHandles.guardWithTest(FRAMELESS.bindTo(optimized), call(optimized), target);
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
