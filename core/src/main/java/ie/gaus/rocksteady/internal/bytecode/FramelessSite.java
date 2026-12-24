package ie.gaus.rocksteady.internal.bytecode;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.internal.runtime.Activation;
import ie.gaus.rocksteady.internal.runtime.Construction;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.HandoverStats;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.lang.invoke.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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
      HOSTS,
      TAIL_HOSTS,
      HOST_CONSTRUCT,
      TAIL_CALLER,
      NEXT,
      BOXED,
      CONSTRUCTIBLE,
      BEGIN,
      FINISH,
      COUNT,
      THROUGH,
      APPLY_THROUGH,
      FIT,
      SELECT;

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
      HOSTS =
          lookup.findStatic(
              FramelessSite.class, "hosts", HOST.type().changeParameterType(7, Object[].class));
      TAIL_HOSTS = lookup.findStatic(FramelessSite.class, "tailHosts", HOSTS.type());
      HOST_CONSTRUCT = lookup.findStatic(FramelessSite.class, "hostConstruct", HOSTS.type());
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
      CONSTRUCTIBLE = lookup.findStatic(RuntimeRealm.class, "constructible", FRAMELESS.type());
      BEGIN =
          lookup.findStatic(
              Construction.class,
              "begin",
              MethodType.methodType(Object.class, Object.class, RuntimeRealm.class));
      FINISH =
          lookup.findStatic(
              Construction.class,
              "finish",
              MethodType.methodType(Object.class, Object.class, Object.class));
      COUNT =
          lookup.findStatic(
              FramelessSite.class,
              "count",
              MethodType.methodType(void.class, String.class, Object.class, RuntimeRealm.class));
      THROUGH =
          lookup.findStatic(
              RuntimeRealm.class,
              "callsThrough",
              FRAMELESS.type().changeParameterType(0, byte.class));
      APPLY_THROUGH =
          lookup.findStatic(
              FramelessSite.class,
              "applyThrough",
              HOST.type()
                  .insertParameterTypes(0, MethodHandle.class)
                  .appendParameterTypes(Object.class));
      FIT =
          lookup.findStatic(
              FramelessSite.class,
              "fit",
              MethodType.methodType(Object[].class, Object[].class, int.class));
      SELECT =
          lookup.findStatic(
              FramelessSite.class,
              "select",
              MethodType.methodType(
                      MethodHandle.class, MethodHandle.class, int.class, boolean.class)
                  .appendParameterTypes(FRAMELESS.type().dropParameterTypes(0, 1).parameterList()));
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  // The entry of the code that a site with too many callees calls, if the callee is one that can
  // run without a frame now, or the site's way to decline.
  private static MethodHandle select(
      MethodHandle declined,
      int passed,
      boolean spread,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting) {
    OptimizedCode code = realm.framelessTarget(fn);
    return code != null && RuntimeRealm.frameless(code, fn, realm, caller, pc, depth, nesting)
        ? code.generic(passed, spread)
        : declined;
  }

  // The entry of the code for a call that is not in tail position, with every value boxed: the
  // site's prefix, then the arguments, or one array of them if spread is set.
  static MethodHandle generic(OptimizedCode code, int passed, boolean spread) {
    MethodHandle entry = MethodHandles.insertArguments(code.direct, FRAMELESS_PREFIX, code);
    entry = MethodHandles.filterArguments(entry, 4, NEXT, NEXT);
    var types = Collections.<Class<?>>nCopies(passed, Object.class);
    MethodHandle fitted = fit(entry, code, passed, spread, types);
    return fitted.asType(fitted.type().changeParameterType(0, Object.class));
  }

  // The entry with the arguments that the site passes: missing ones are undefined, and extra ones
  // were evaluated and are not passed. A callee that collects its arguments gets them all.
  private static MethodHandle fit(
      MethodHandle target, OptimizedCode code, int passed, boolean spread, List<Class<?>> types) {
    int declared = target.type().parameterCount() - FRAMELESS_PREFIX;
    if (code.collects) return spread ? target : target.asCollector(Object[].class, passed);
    if (spread)
      return MethodHandles.filterArguments(
          target.asSpreader(FRAMELESS_PREFIX, Object[].class, declared),
          FRAMELESS_PREFIX,
          MethodHandles.insertArguments(FIT, 1, declared));
    if (passed < declared) {
      Object[] missing = new Object[declared - passed];
      Arrays.fill(missing, Engine.UNDEFINED);
      return MethodHandles.insertArguments(target, FRAMELESS_PREFIX + passed, missing);
    }
    if (passed > declared)
      return MethodHandles.dropArguments(
          target, FRAMELESS_PREFIX + declared, types.subList(declared, passed));
    return target;
  }

  // A callee of the site that is Function.prototype.call or apply: the site calls the function
  // that the built-in would call, through a site of its own.
  private record Through(byte kind) {}

  private static final Through CALL_THROUGH = new Through(Builtin.CALL),
      APPLY = new Through(Builtin.APPLY);

  // f.apply(self, list) as a call of f through a site that takes the arguments in an array. The
  // steps that apply takes for the list come first, and come back if f declines.
  private static Object applyThrough(
      MethodHandle site,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      Object self,
      Object list)
      throws Throwable {
    Object[] args = realm.appliedQuickly(list);
    if (args == null) return RuntimeRealm.DECLINED;
    Object value =
        (Object) site.invokeExact(receiver, realm, caller, pc, depth, nesting, self, args);
    if (value == RuntimeRealm.DECLINED) realm.refund(args.length);
    return value;
  }

  // The arguments for a callee that declares this many parameters. A missing one is undefined,
  // and the callee cannot see an extra one.
  private static Object[] fit(Object[] args, int declared) {
    if (args.length == declared) return args;
    Object[] fitted = Arrays.copyOf(args, declared);
    for (int k = args.length; k < declared; k++) fitted[k] = Engine.UNDEFINED;
    return fitted;
  }

  private static void count(String key, Object fn, RuntimeRealm realm) {
    HandoverStats.count(key + HandoverStats.callee(fn, realm));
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

  // A built-in with a different number of arguments, which the site collects into an array.
  private static Object hosts(
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      Object[] args) {
    return realm.hostCall(caller, fn, receiver, args, pc);
  }

  private static Object hostConstruct(
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      Object[] args) {
    return realm.hostConstruct(caller, fn, args, pc);
  }

  private static Object tailHosts(
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      Object[] args) {
    return realm.tailHostCall(caller, fn, receiver, args, pc);
  }

  // OptimizedCode, or the operation of a built-in of one number.
  private final List<Object> callees = new ArrayList<>();
  // The body each OptimizedCode came from, or null for a built-in.
  private final List<CompiledBody> bodies = new ArrayList<>();
  private final MethodHandle miss, decline;
  // Whether the site passes all the arguments in one array, as apply does.
  private final boolean tail, construct, spread;
  private int relinks, misses;
  // The sites for the functions that call and apply call, made when first needed.
  private FramelessSite called, applied;

  FramelessSite(MethodType type, boolean tail, boolean construct) {
    this(type, tail, construct, false);
  }

  private FramelessSite(MethodType type, boolean tail, boolean construct, boolean spread) {
    super(type);
    this.tail = tail;
    this.construct = construct;
    this.spread = spread;
    // Doing the built-in here keeps that path out of the caller's code.
    int passed = type.parameterCount() - FRAMELESS_PREFIX;
    decline =
        adapt(
            construct
                ? HOST_CONSTRUCT.asCollector(Object[].class, passed)
                : spread
                    ? HOSTS
                    : passed == 1
                        ? tail ? TAIL_HOST : HOST
                        : passed <= TierPolicy.SITE_HOST_ARITY
                            ? (tail ? TAIL_HOSTS : HOSTS).asCollector(Object[].class, passed)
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
    if (construct
        || spread
        || code.typed == null
        || code.typed.type().parameterCount() - 1 != type().parameterCount()) return false;
    for (int k = FRAMELESS_PREFIX; k < type().parameterCount(); k++)
      if (code.typed.type().parameterType(k + 1) == double.class
          && type().parameterType(k) != double.class) return false;
    return true;
  }

  private MethodHandle call(OptimizedCode code) {
    if (typed(code)) return adapt(own(code.typed, code));
    int passed = type().parameterCount() - FRAMELESS_PREFIX;
    var types = type().parameterList().subList(FRAMELESS_PREFIX, type().parameterCount());
    return adapt(fit(own(code.direct, code), code, passed, spread, types));
  }

  // The target of a site with too many callees to test for each: it finds the entry of the
  // callee at each call. The JIT cannot inline that entry, but the call needs no frame.
  private MethodHandle megamorphic() {
    int passed = type().parameterCount() - FRAMELESS_PREFIX;
    MethodType generic =
        spread
            ? type()
            : HOST.type()
                .dropParameterTypes(FRAMELESS_PREFIX, FRAMELESS_PREFIX + 1)
                .appendParameterTypes(Collections.nCopies(passed, Object.class));
    MethodHandle declined =
        spread
            ? HOSTS
            : passed == 1
                ? HOST
                : passed <= TierPolicy.SITE_HOST_ARITY
                    ? HOSTS.asCollector(Object[].class, passed)
                    : MethodHandles.dropArguments(
                        MethodHandles.constant(Object.class, RuntimeRealm.DECLINED),
                        0,
                        generic.parameterList());
    return adapt(
        MethodHandles.foldArguments(
            MethodHandles.exactInvoker(generic),
            MethodHandles.insertArguments(SELECT, 0, declined, passed, spread)));
  }

  // A call of Function.prototype.call or apply, as a call of the function it calls. The function
  // takes the place of the built-in, and the first argument takes the place of the receiver.
  private MethodHandle through(Through kind) {
    int passed = type().parameterCount() - FRAMELESS_PREFIX;
    MethodType outer = type().changeReturnType(Object.class);
    var prefix = type().parameterList().subList(1, FRAMELESS_PREFIX);
    MethodHandle target;
    if (kind == APPLY) {
      if (applied == null)
        applied =
            new FramelessSite(
                MethodType.methodType(Object.class, Object.class)
                    .appendParameterTypes(prefix)
                    .appendParameterTypes(Object[].class),
                false,
                false,
                true);
      target = MethodHandles.insertArguments(APPLY_THROUGH, 0, applied.dynamicInvoker());
      // apply(self, list): a missing one is undefined and an extra one is not used.
      if (passed < 2)
        target =
            MethodHandles.insertArguments(
                target,
                FRAMELESS_PREFIX + passed,
                Collections.nCopies(2 - passed, Engine.UNDEFINED).toArray());
      else
        target =
            MethodHandles.dropArguments(
                target,
                FRAMELESS_PREFIX + 2,
                type().parameterList().subList(FRAMELESS_PREFIX + 2, type().parameterCount()));
      return adapt(target);
    }
    var rest =
        passed > 1
            ? type().parameterList().subList(FRAMELESS_PREFIX + 1, type().parameterCount())
            : List.<Class<?>>of();
    if (called == null)
      called =
          new FramelessSite(
              MethodType.methodType(Object.class, Object.class)
                  .appendParameterTypes(prefix)
                  .appendParameterTypes(rest),
              false,
              false);
    target = called.dynamicInvoker();
    // The receiver of the callee is the first argument, or undefined.
    if (passed == 0)
      target = MethodHandles.insertArguments(target, FRAMELESS_PREFIX - 1, Engine.UNDEFINED);
    else if (type().parameterType(FRAMELESS_PREFIX) == double.class)
      target = MethodHandles.filterArguments(target, FRAMELESS_PREFIX - 1, OptimizedCode.BOX);
    int[] order = new int[target.type().parameterCount()];
    order[0] = FRAMELESS_PREFIX - 1;
    for (int k = 1; k < order.length; k++) order[k] = k < FRAMELESS_PREFIX - 1 ? k : k + 1;
    return adapt(MethodHandles.permuteArguments(target, outer, order));
  }

  // A call with new: the site replaces its receiver with a new object. The result is that object
  // if the callee does not return a different object.
  private MethodHandle construction(MethodHandle call) {
    int count = call.type().parameterCount();
    // finish(call(..., receiver, args...), receiver), with the receiver used once.
    MethodHandle finished = MethodHandles.collectArguments(FINISH, 0, call);
    int[] order = new int[count + 1];
    for (int k = 0; k < count; k++) order[k] = k;
    order[count] = FRAMELESS_PREFIX - 1;
    finished = MethodHandles.permuteArguments(finished, call.type(), order);
    // The receiver from begin(fn, realm), in place of the one passed.
    MethodHandle begun = MethodHandles.collectArguments(finished, FRAMELESS_PREFIX - 1, BEGIN);
    order = new int[count + 1];
    for (int k = 0; k <= count; k++)
      order[k] =
          k < FRAMELESS_PREFIX - 1
              ? k
              : k == FRAMELESS_PREFIX - 1 ? 0 : k == FRAMELESS_PREFIX ? 1 : k - 1;
    return MethodHandles.permuteArguments(begun, call.type(), order);
  }

  // True if new with this callee always takes the general path.
  private static boolean never(Object fn, RuntimeRealm realm) {
    if (!(fn instanceof Closure c)) return true;
    var code = c.code;
    return !realm.constructs(fn)
        || code.mapsParameters()
        || code.async()
        || code.generator()
        || code.methods().refused();
  }

  // Generated classes are shared between realms on different threads.
  // Whether the site now has a callee it has not tried for this call. The site's arguments,
  // boxed.
  private synchronized boolean miss(Object[] site) {
    Object fn = site[0];
    var realm = (RuntimeRealm) site[1];
    // A function that new cannot take as a plain function gets the general path.
    Object code = construct && !realm.constructs(fn) ? null : realm.framelessTarget(fn);
    // Generated code is shared, so a body compiled just now can already be linked.
    boolean compiled =
        code == null
            && (!construct || realm.constructs(fn))
            && (code =
                    spread
                        ? realm.eagerTarget(fn, (Object[]) site[FRAMELESS_PREFIX], 0)
                        : realm.eagerTarget(fn, site, FRAMELESS_PREFIX))
                != null;
    // A tail call cannot return a built-in's result for the caller, which still has to return.
    if (code == null
        && !tail
        && !construct
        && !spread
        && type().parameterCount() == FRAMELESS_PREFIX + 1) code = realm.unaryTarget(fn);
    // In tail position the call through a built-in leaves the caller's frame in place, which a
    // frameless callee of the site would replace.
    if (code == null && !tail && !construct && !spread)
      code =
          switch (realm.callsThrough(fn)) {
            case Builtin.CALL -> CALL_THROUGH;
            case Builtin.APPLY -> APPLY;
            default -> null;
          };
    if (HandoverStats.ON)
      HandoverStats.count(
          "site miss: "
              + (code == null
                  ? HandoverStats.callee(fn, realm)
                  : callees.contains(code) ? "linked callee declined (depth)" : "link"));
    // A callee already linked got here because the call is too deep for now. A site of new
    // that has only seen a callee that can never construct without a frame stops at once.
    // Otherwise each call pays for the miss, and that cost shows in cold runs.
    if (code == null
        ? ++misses > TierPolicy.SITE_MISSES || construct && callees.isEmpty() && never(fn, realm)
        : !callees.contains(code) && ++relinks > TierPolicy.SITE_RELINKS) {
      // Too many callees, or never one that can run without a frame. A plain call with too many
      // callees finds the entry of each.
      boolean generic = code != null && !tail && !construct;
      setTarget(
          generic
              ? megamorphic()
              : HandoverStats.ON
                  ? MethodHandles.foldArguments(
                      decline,
                      MethodHandles.insertArguments(
                          COUNT,
                          0,
                          "declined after giving up on "
                              + (code == null ? "misses" : "relinks")
                              + ", arity "
                              + (type().parameterCount() - FRAMELESS_PREFIX)
                              + ": "))
                  : decline);
      callees.clear();
      bodies.clear();
    } else if (code != null && !callees.contains(code)) {
      misses = 0;
      // Code that its body no longer runs only costs a test, so it goes first.
      for (int k = callees.size() - 1; k >= 0; k--)
        if (bodies.get(k) != null && bodies.get(k).frameless() != callees.get(k)) {
          callees.remove(k);
          bodies.remove(k);
        }
      if (callees.size() == TierPolicy.SITE_TARGETS) {
        callees.removeFirst();
        bodies.removeFirst();
      }
      callees.add(code);
      bodies.add(
          code instanceof OptimizedCode && fn instanceof Closure c ? c.code.methods() : null);
      MethodHandle target = miss;
      for (var callee : callees)
        target =
            switch (callee) {
              case OptimizedCode optimized when construct ->
                  MethodHandles.guardWithTest(
                      CONSTRUCTIBLE.bindTo(optimized), construction(call(optimized)), target);
              case OptimizedCode optimized ->
                  MethodHandles.guardWithTest(FRAMELESS.bindTo(optimized), call(optimized), target);
              case Through kind ->
                  MethodHandles.guardWithTest(
                      MethodHandles.insertArguments(THROUGH, 0, kind.kind()),
                      through(kind),
                      target);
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
