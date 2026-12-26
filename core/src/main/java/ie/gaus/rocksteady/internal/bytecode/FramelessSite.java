package ie.gaus.rocksteady.internal.bytecode;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.ExecutionMode;
import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.runtime.Activation;
import ie.gaus.rocksteady.internal.runtime.CallGuards;
import ie.gaus.rocksteady.internal.runtime.Construction;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.Functions.NumericUnary;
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
      FRAMELESS_EXACT,
      CONSTRUCTIBLE_EXACT,
      MISS,
      LINKABLE,
      BUILTIN,
      SHORTCUT,
      CHAR_CODE,
      CHAR_CODE_BOXED,
      PUSH,
      POP,
      HOST,
      UNARY,
      UNARY_CALL,
      UNARY_BOXED,
      TAIL_HOST,
      HOSTS,
      TAIL_HOSTS,
      HOST_CONSTRUCT,
      TAIL_CALLER,
      TAIL_CALLER_EXACT,
      CALL_STEP,
      CALL_STEP_EXACT,
      RECORDED_SHARED,
      LEAN,
      LEAN_CONSTRUCT,
      NEXT,
      BOXED,
      CONSTRUCTIBLE,
      BEGIN,
      FINISH,
      COUNT,
      THROUGH,
      APPLY_THROUGH,
      FIT,
      SELECT,
      RECORDED,
      ENTER_TAIL,
      TAIL_TAKEN,
      END_TAIL,
      END_TAIL_NUMBER,
      ENTER_RECORDED,
      END_RECORDED,
      END_RECORDED_NUMBER;

  static {
    try {
      var lookup = MethodHandles.lookup();
      FRAMELESS =
          lookup.findStatic(
              CallGuards.class,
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
      LINKABLE =
          lookup.findStatic(
              FramelessSite.class,
              "linkable",
              MethodType.methodType(boolean.class, int.class, Object.class, RuntimeRealm.class));
      BUILTIN =
          lookup.findStatic(
              FramelessSite.class, "builtin", MethodType.methodType(boolean.class, Object.class));
      SHORTCUT =
          lookup.findStatic(
              CallGuards.class,
              "shortcut",
              MethodType.methodType(boolean.class, byte.class, Object.class, RuntimeRealm.class));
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
              CallGuards.class,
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
      CHAR_CODE =
          lookup.findStatic(
              FramelessSite.class,
              "charCodeAt",
              HOST.type().changeReturnType(double.class).changeParameterType(7, double.class));
      CHAR_CODE_BOXED =
          lookup.findStatic(
              FramelessSite.class, "charCodeAt", HOST.type().changeReturnType(double.class));
      PUSH = lookup.findStatic(FramelessSite.class, "push", CHAR_CODE_BOXED.type());
      POP = lookup.findStatic(FramelessSite.class, "pop", HOST.type().dropParameterTypes(7, 8));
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
      CONSTRUCTIBLE = lookup.findStatic(CallGuards.class, "constructible", FRAMELESS.type());
      FRAMELESS_EXACT = lookup.findStatic(CallGuards.class, "framelessExact", FRAMELESS.type());
      CONSTRUCTIBLE_EXACT =
          lookup.findStatic(CallGuards.class, "constructibleExact", FRAMELESS.type());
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
              CallGuards.class,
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
      RECORDED =
          lookup.findStatic(
              CallGuards.class,
              "recorded",
              FRAMELESS
                  .type()
                  .changeParameterType(0, Code.class)
                  .insertParameterTypes(1, boolean.class));
      TAIL_TAKEN = lookup.findStatic(RuntimeRealm.class, "tailCallerTaken", TAIL_CALLER.type());
      RECORDED_SHARED =
          lookup.findStatic(
              CallGuards.class,
              "recordedShared",
              FRAMELESS.type().insertParameterTypes(1, boolean.class));
      CALL_STEP =
          lookup.findStatic(
              RuntimeRealm.class,
              "callStep",
              MethodType.methodType(void.class, RuntimeRealm.class, Activation.class, int.class));
      CALL_STEP_EXACT = lookup.findStatic(RuntimeRealm.class, "callStepExact", CALL_STEP.type());
      TAIL_CALLER_EXACT =
          lookup.findStatic(RuntimeRealm.class, "tailCallerExact", TAIL_CALLER.type());
      LEAN =
          lookup.findStatic(
              CallGuards.class, "lean", FRAMELESS.type().changeParameterType(0, Code.class));
      LEAN_CONSTRUCT =
          lookup.findStatic(
              CallGuards.class,
              "leanConstructible",
              FRAMELESS.type().changeParameterType(0, Code.class));
      ENTER_TAIL =
          lookup.findStatic(
              FramelessSite.class,
              "enterTail",
              MethodType.methodType(
                  int.class,
                  Object.class,
                  RuntimeRealm.class,
                  Activation.class,
                  int.class,
                  int.class));
      END_TAIL =
          lookup.findStatic(
              FramelessSite.class,
              "endTail",
              MethodType.methodType(
                  Object.class,
                  Throwable.class,
                  Object.class,
                  int.class,
                  Object.class,
                  RuntimeRealm.class,
                  Activation.class));
      END_TAIL_NUMBER =
          lookup.findStatic(
              FramelessSite.class,
              "endTail",
              MethodType.methodType(
                  double.class,
                  Throwable.class,
                  double.class,
                  int.class,
                  Object.class,
                  RuntimeRealm.class,
                  Activation.class));
      ENTER_RECORDED =
          lookup.findStatic(
              FramelessSite.class,
              "enterRecorded",
              MethodType.methodType(
                  int.class,
                  Object.class,
                  RuntimeRealm.class,
                  Activation.class,
                  int.class,
                  int.class));
      END_RECORDED =
          lookup.findStatic(
              FramelessSite.class,
              "endRecorded",
              MethodType.methodType(
                  Object.class,
                  Throwable.class,
                  Object.class,
                  int.class,
                  Object.class,
                  RuntimeRealm.class));
      END_RECORDED_NUMBER =
          lookup.findStatic(
              FramelessSite.class,
              "endRecorded",
              MethodType.methodType(
                  double.class,
                  Throwable.class,
                  double.class,
                  int.class,
                  Object.class,
                  RuntimeRealm.class));
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  // A realm that records stacks keeps the callee of each call without a frame in its guest
  // stack while the call runs.
  private static int enterRecorded(
      Object fn, RuntimeRealm realm, Activation caller, int pc, int depth) {
    return realm.enterRecorded(fn, depth);
  }

  private static Object endRecorded(
      Throwable thrown, Object result, int at, Object fn, RuntimeRealm realm) {
    realm.endRecorded(at);
    return result;
  }

  private static double endRecorded(
      Throwable thrown, double result, int at, Object fn, RuntimeRealm realm) {
    realm.endRecorded(at);
    return result;
  }

  private static int enterTail(
      Object fn, RuntimeRealm realm, Activation caller, int pc, int depth) {
    return realm.enterTail(fn, caller, pc, depth);
  }

  private static Object endTail(
      Throwable thrown, Object result, int at, Object fn, RuntimeRealm realm, Activation caller) {
    realm.endTail(at, caller);
    return result;
  }

  private static double endTail(
      Throwable thrown, double result, int at, Object fn, RuntimeRealm realm, Activation caller) {
    realm.endTail(at, caller);
    return result;
  }

  // The call with the site's type, as a call that records its callee.
  static MethodHandle record(MethodHandle call, boolean tail) {
    boolean number = call.type().returnType() == double.class;
    MethodHandle end =
        tail ? number ? END_TAIL_NUMBER : END_TAIL : number ? END_RECORDED_NUMBER : END_RECORDED;
    end = end.asType(end.type().changeParameterType(1, call.type().returnType()));
    MethodHandle body =
        MethodHandles.tryFinally(MethodHandles.dropArguments(call, 0, int.class), end);
    return MethodHandles.foldArguments(body, 0, tail ? ENTER_TAIL : ENTER_RECORDED);
  }

  // The code that a site links for a callee: the body of the callee and its entry, which records
  // the callee in a realm that records stacks. The guard tests the body by identity, so two
  // bodies with the same content are two callees.
  private record Linked(Code body, OptimizedCode code, boolean recorded) {
    @Override
    public boolean equals(Object other) {
      return other instanceof Linked l
          && l.body == body
          && l.code == code
          && l.recorded == recorded;
    }

    @Override
    public int hashCode() {
      return System.identityHashCode(body) ^ System.identityHashCode(code);
    }
  }

  // What a site can link besides a function with frameless code, for the test below. A site of
  // new links only a function that new can call so, and only a plain call links a built-in.
  // A site in tail position links only call: the callee of call takes the place of the caller,
  // as the trampoline does for it. Apply copies its list first, so it keeps the general path.
  private static final int CONSTRUCTS = 1,
      CALLS_THROUGH = 2,
      UNARY_BUILTIN = 4,
      SHORTCUTS = 8,
      TAIL_CALLS_THROUGH = 128;

  // True if a miss can possibly link this callee: a function with code that runs without a frame,
  // or a built-in that the site can call itself. The test lets every other call decline at once,
  // so that it does not pay for the miss and the site does not have to give up on it.
  private static boolean linkable(int accepts, Object fn, RuntimeRealm realm) {
    if (fn instanceof Closure c) {
      CompiledBody body = realm.methods(c.code);
      return (body.frameless() != null || realm.execution() == ExecutionMode.EAGER && body.cold())
          && ((accepts & CONSTRUCTS) == 0 || realm.constructs(fn));
    }
    return fn instanceof Builtin b
        && ((accepts & CALLS_THROUGH) != 0
                && (b.callsThrough == Builtin.CALL || b.callsThrough == Builtin.APPLY)
            || (accepts & TAIL_CALLS_THROUGH) != 0 && b.callsThrough == Builtin.CALL
            || (accepts & UNARY_BUILTIN) != 0 && b.body instanceof NumericUnary
            || b.shortcut != 0 && (accepts & SHORTCUTS << b.shortcut) != 0);
  }

  private static boolean builtin(Object fn) {
    return fn instanceof Builtin;
  }

  // The call of a built-in that the site makes itself, behind a test. Any other callee declines
  // before the site collects the arguments.
  private static MethodHandle builtinsOnly(MethodHandle host) {
    return MethodHandles.guardWithTest(
        BUILTIN,
        host,
        MethodHandles.dropArguments(
            MethodHandles.constant(Object.class, RuntimeRealm.DECLINED),
            0,
            host.type().parameterList()));
  }

  // The shortcut of a built-in that a site with this many arguments can link, or null.
  private static Shortcut shortcut(byte kind, int passed) {
    return switch (kind) {
      case Builtin.CHAR_CODE_AT -> passed == 1 ? CHAR_CODE_AT : null;
      case Builtin.PUSH -> passed == 1 ? PUSH_ONE : null;
      case Builtin.POP -> passed == 0 ? POP_LAST : null;
      default -> null;
    };
  }

  private int passed() {
    return type().parameterCount() - FRAMELESS_PREFIX;
  }

  private int accepts() {
    int passed = passed();
    if (construct) return CONSTRUCTS;
    if (spread) return 0;
    if (tail) return TAIL_CALLS_THROUGH;
    int accepts = CALLS_THROUGH;
    if (passed == 1)
      accepts |= UNARY_BUILTIN | SHORTCUTS << Builtin.CHAR_CODE_AT | SHORTCUTS << Builtin.PUSH;
    if (passed == 0) accepts |= SHORTCUTS << Builtin.POP;
    return accepts;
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
    if (code == null) return declined;
    if (realm.records())
      return CallGuards.recorded(((Closure) fn).code, false, fn, realm, caller, pc, depth, nesting)
          ? code.generic(passed, spread, true)
          : declined;
    return (code.exact
            ? CallGuards.framelessExact(code, fn, realm, caller, pc, depth, nesting)
            : CallGuards.frameless(code, fn, realm, caller, pc, depth, nesting))
        ? code.generic(passed, spread, false)
        : declined;
  }

  // The entry of the code for a call that is not in tail position, with every value boxed: the
  // site's prefix, then the arguments, or one array of them if spread is set.
  static MethodHandle generic(OptimizedCode code, int passed, boolean spread, boolean recorded) {
    MethodHandle entry = MethodHandles.insertArguments(code.direct, FRAMELESS_PREFIX, code);
    entry = MethodHandles.filterArguments(entry, 4, NEXT, NEXT);
    var types = Collections.<Class<?>>nCopies(passed, Object.class);
    MethodHandle fitted = fit(entry, code, passed, spread, types);
    fitted = fitted.asType(fitted.type().changeParameterType(0, Object.class));
    return step(recorded ? record(fitted, false) : fitted, code);
  }

  // The step of the call in front of a target that takes the site's prefix. A tail call took its
  // step already.
  private static MethodHandle step(MethodHandle target, OptimizedCode code) {
    return MethodHandles.foldArguments(target, 1, code.exact ? CALL_STEP_EXACT : CALL_STEP);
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

  // A callee of the site that is a built-in with a shortcut: the site runs it itself.
  private record Shortcut(byte kind) {}

  private static final Shortcut CHAR_CODE_AT = new Shortcut(Builtin.CHAR_CODE_AT),
      PUSH_ONE = new Shortcut(Builtin.PUSH),
      POP_LAST = new Shortcut(Builtin.POP);

  private static double charCodeAt(
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      double x) {
    return realm.charCodeAt(caller, fn, receiver, x, pc);
  }

  private static double charCodeAt(
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      Object arg) {
    return realm.charCodeAt(caller, fn, receiver, arg, pc);
  }

  private static double push(
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      Object arg) {
    return realm.push(caller, fn, receiver, arg, pc);
  }

  private static Object pop(
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver) {
    return realm.pop(caller, fn, receiver, pc);
  }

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
  // A closed site does not link again: its last test goes to the megamorphic target or declines.
  private boolean closed;
  private int links, misses;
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
                ? builtinsOnly(HOST_CONSTRUCT.asCollector(Object[].class, passed))
                : spread
                    ? builtinsOnly(HOSTS)
                    : passed == 1
                        ? builtinsOnly(tail ? TAIL_HOST : HOST)
                        : passed <= TierPolicy.SITE_HOST_ARITY
                            ? builtinsOnly(
                                (tail ? TAIL_HOSTS : HOSTS).asCollector(Object[].class, passed))
                            : MethodHandles.dropArguments(
                                MethodHandles.constant(Object.class, RuntimeRealm.DECLINED),
                                0,
                                type.parameterList()));
    // A callee linked by the miss runs at once, so its first call needs no frame either.
    miss =
        MethodHandles.guardWithTest(
            MethodHandles.insertArguments(LINKABLE, 0, accepts()),
            MethodHandles.guardWithTest(
                MISS.bindTo(this)
                    .asCollector(Object[].class, type.parameterCount())
                    .asType(type.changeReturnType(boolean.class)),
                dynamicInvoker(),
                decline),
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
  private MethodHandle own(MethodHandle entry, OptimizedCode code, boolean recorded) {
    entry = MethodHandles.insertArguments(entry, FRAMELESS_PREFIX, code);
    if (!tail) return MethodHandles.filterArguments(entry, 4, NEXT, NEXT);
    // The callee takes the caller's place: the same depth and the caller's caller, with the
    // call's step taken here. Only the JVM stack grows.
    entry = MethodHandles.filterArguments(entry, 5, NEXT);
    entry = MethodHandles.insertArguments(entry, 3, -1);
    entry =
        MethodHandles.collectArguments(
            entry, 2, recorded ? TAIL_TAKEN : code.exact ? TAIL_CALLER_EXACT : TAIL_CALLER);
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

  private MethodHandle call(OptimizedCode code, boolean recorded) {
    MethodHandle call = entry(code, recorded);
    return tail ? call : step(call, code);
  }

  // The call of the code with the site's type, without the step of the call.
  private MethodHandle entry(OptimizedCode code, boolean recorded) {
    MethodHandle call;
    if (typed(code)) call = adapt(own(code.typed, code, recorded));
    else {
      int passed = type().parameterCount() - FRAMELESS_PREFIX;
      var types = type().parameterList().subList(FRAMELESS_PREFIX, type().parameterCount());
      call = adapt(fit(own(code.direct, code, recorded), code, passed, spread, types));
    }
    return recorded ? record(call, tail) : call;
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
            ? builtinsOnly(HOSTS)
            : passed == 1
                ? builtinsOnly(HOST)
                : passed <= TierPolicy.SITE_HOST_ARITY
                    ? builtinsOnly(HOSTS.asCollector(Object[].class, passed))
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
              tail,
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

  // Generated classes are shared between realms on different threads.
  // Whether the site now has a callee it has not tried for this call. The site's arguments,
  // boxed.
  private synchronized boolean miss(Object[] site) {
    Object fn = site[0];
    var realm = (RuntimeRealm) site[1];
    // A function that new cannot take as a plain function gets the general path.
    Object code = construct && !realm.constructs(fn) ? null : realm.framelessTarget(fn);
    boolean records = realm.records();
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
    if (code == null && fn instanceof Builtin b && (accepts() & SHORTCUTS << b.shortcut) != 0)
      code = CallGuards.shortcut(b.shortcut, fn, realm) ? shortcut(b.shortcut, passed()) : null;
    if (code == null && !construct && !spread)
      code =
          switch (realm.callsThrough(fn)) {
            case Builtin.CALL -> CALL_THROUGH;
            case Builtin.APPLY -> tail ? null : APPLY;
            default -> null;
          };
    if (HandoverStats.ON)
      HandoverStats.count(
          "site miss: "
              + (code == null
                  ? HandoverStats.callee(fn, realm)
                  : callees.contains(code) ? "linked callee declined (depth)" : "link"));
    if (code instanceof OptimizedCode optimized && fn instanceof Closure c)
      code = new Linked(c.code, optimized, records);
    // A call can get here after another thread closed the site.
    if (closed) return compiled;
    if (code == null) {
      // Only an unusual callee passes the test in front of the miss and still has nothing to
      // link, for example a function of a different realm. Each such call pays for the miss.
      if (++misses > TierPolicy.SITE_MISSES) close(false);
      return compiled;
    }
    // Two bodies with the same content share their code. One link with the test of the code
    // serves both, so that a site that sees many such bodies does not run out of links.
    if (code instanceof Linked l && l.body() != null)
      for (int k = 0; k < callees.size(); k++)
        if (callees.get(k) instanceof Linked o
            && o.code() == l.code()
            && o.recorded() == l.recorded()
            && o.body() != l.body()) {
          callees.remove(k);
          bodies.remove(k);
          code = new Linked(null, l.code(), l.recorded());
          break;
        }
    // A callee already linked got here because the call is too deep for now.
    if (callees.contains(code)) return compiled;
    misses = 0;
    // Code that its body no longer runs only costs a test, so it goes first.
    for (int k = callees.size() - 1; k >= 0; k--)
      if (bodies.get(k) != null && bodies.get(k).frameless() != optimized(callees.get(k))) {
        callees.remove(k);
        bodies.remove(k);
      }
    // Each new target makes the JIT discard the compiled code of each caller that holds the
    // site, and the JIT can need 1 s to compile a large caller again. Thus the site stops
    // linking at the callee after SITE_TARGETS, or after SITE_LINKS links, and keeps its callees.
    if (callees.size() == TierPolicy.SITE_TARGETS || ++links > TierPolicy.SITE_LINKS) {
      close(true);
      return !tail && !construct || compiled;
    }
    callees.add(code);
    bodies.add(optimized(code) != null && fn instanceof Closure c ? realm.methods(c.code) : null);
    setTarget(chain(miss));
    return true;
  }

  // A linked callee in front of target. The test is the body of the callee and its owner. A
  // call site of the body tells if it still runs the linked code. The JIT folds that test.
  private MethodHandle linkedCall(Linked linked, MethodHandle target) {
    OptimizedCode code = linked.code();
    if (linked.body() == null) {
      MethodHandle test =
          linked.recorded()
              ? MethodHandles.insertArguments(RECORDED_SHARED, 0, code, construct)
              : (code.exact
                      ? construct ? CONSTRUCTIBLE_EXACT : FRAMELESS_EXACT
                      : construct ? CONSTRUCTIBLE : FRAMELESS)
                  .bindTo(code);
      MethodHandle call = call(code, linked.recorded());
      return MethodHandles.guardWithTest(test, construct ? construction(call) : call, target);
    }
    MutableCallSite valid = linked.body().methods().level(code.exact).linked(code);
    if (valid == null) return target;
    MethodHandle test =
        linked.recorded()
            ? MethodHandles.insertArguments(RECORDED, 0, linked.body(), construct)
            : (construct ? LEAN_CONSTRUCT : LEAN).bindTo(linked.body());
    MethodHandle call = call(code, linked.recorded());
    if (construct) call = construction(call);
    MethodHandle linkedOnly =
        MethodHandles.dropArguments(valid.dynamicInvoker(), 0, type().parameterList());
    return MethodHandles.guardWithTest(
        linkedOnly, MethodHandles.guardWithTest(test, call, target), target);
  }

  // The callee for the dispatch method, which calls the entry of the code itself when the site
  // passes what the entry takes.
  private SiteDispatch.Callee dispatched(Code body, MutableCallSite valid, OptimizedCode code) {
    MethodHandle own = typed(code) ? code.typed : code.collects ? null : code.direct;
    boolean direct = own != null && SiteDispatch.direct(type(), own.type(), FRAMELESS_PREFIX);
    return new SiteDispatch.Callee(
        body, valid, code, direct ? own : entry(code, false), direct, code.exact);
  }

  // Whether the site tests this callee in its dispatch method (see SiteDispatch): a plain call
  // of one body in a realm that does not record stacks. Other callees keep their handles.
  private boolean dispatched(Linked linked) {
    return !tail && !construct && !linked.recorded() && linked.body() != null;
  }

  private static OptimizedCode optimized(Object callee) {
    return callee instanceof Linked l ? l.code() : null;
  }

  // The linked callees, each with its test, in front of the given target.
  private MethodHandle chain(MethodHandle target) {
    var dispatched = new ArrayList<SiteDispatch.Callee>();
    for (var callee : callees) {
      if (callee instanceof Linked linked && dispatched(linked)) {
        OptimizedCode code = linked.code();
        MutableCallSite valid = linked.body().methods().level(code.exact).linked(code);
        // The last callee goes first, as in the chain of handles.
        if (valid != null) dispatched.addFirst(dispatched(linked.body(), valid, code));
        continue;
      }
      target =
          switch (callee) {
            case Linked linked -> linkedCall(linked, target);
            case Through kind ->
                MethodHandles.guardWithTest(
                    MethodHandles.insertArguments(THROUGH, 0, kind.kind()), through(kind), target);
            case Shortcut shortcut ->
                MethodHandles.guardWithTest(
                    MethodHandles.insertArguments(SHORTCUT, 0, shortcut.kind()),
                    adapt(
                        switch (shortcut.kind()) {
                          case Builtin.CHAR_CODE_AT ->
                              type().parameterType(FRAMELESS_PREFIX) == double.class
                                  ? CHAR_CODE
                                  : CHAR_CODE_BOXED;
                          case Builtin.PUSH -> PUSH;
                          default -> POP;
                        }),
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
    }
    return dispatched.isEmpty() ? target : SiteDispatch.of(type(), dispatched, target);
  }

  // Stops linking. A plain call with a callee that is not linked finds the entry of that callee
  // at each call. Other calls of such a callee decline.
  private void close(boolean found) {
    closed = true;
    boolean generic = found && !tail && !construct;
    setTarget(
        chain(
            generic
                ? megamorphic()
                : HandoverStats.ON
                    ? MethodHandles.foldArguments(
                        decline,
                        MethodHandles.insertArguments(
                            COUNT,
                            0,
                            "declined after giving up on "
                                + (found ? "links" : "misses")
                                + ", arity "
                                + (type().parameterCount() - FRAMELESS_PREFIX)
                                + ": "))
                    : decline));
  }
}
