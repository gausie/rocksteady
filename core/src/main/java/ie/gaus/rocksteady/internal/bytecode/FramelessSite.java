package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.BuiltinTargets.builtinsOnly;
import static ie.gaus.rocksteady.internal.bytecode.SiteHandles.*;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.ExecutionMode;
import ie.gaus.rocksteady.internal.diagnostics.Probes;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.runtime.Activation;
import ie.gaus.rocksteady.internal.runtime.CallGuards;
import ie.gaus.rocksteady.internal.runtime.Calls;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.Functions.NumericUnary;
import ie.gaus.rocksteady.internal.runtime.HandoverStats;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Tiers;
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
  // A realm that records stacks keeps the callee of each call without a frame in its guest
  // stack while the call runs.
  static int enterRecorded(Object fn, RuntimeRealm realm, Activation caller, int pc, int depth) {
    return Calls.enterRecorded(realm, fn, depth);
  }

  static Object endRecorded(
      Throwable thrown, Object result, int at, Object fn, RuntimeRealm realm) {
    Calls.endRecorded(realm, at);
    return result;
  }

  static double endRecorded(
      Throwable thrown, double result, int at, Object fn, RuntimeRealm realm) {
    Calls.endRecorded(realm, at);
    return result;
  }

  static int enterTail(Object fn, RuntimeRealm realm, Activation caller, int pc, int depth) {
    return Calls.enterTail(realm, fn, caller, pc, depth);
  }

  static Object endTail(
      Throwable thrown, Object result, int at, Object fn, RuntimeRealm realm, Activation caller) {
    Calls.endTail(realm, at, caller);
    return result;
  }

  static double endTail(
      Throwable thrown, double result, int at, Object fn, RuntimeRealm realm, Activation caller) {
    Calls.endTail(realm, at, caller);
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

  // A callee that the site links: the test in front of it and the call behind the test.
  private sealed interface Callee permits LinkedCallee, ThroughCallee, ShortcutCallee, UnaryCallee {
    MethodHandle guard(FramelessSite site);

    MethodHandle target(FramelessSite site);

    // The callee in front of next, which runs if the test fails.
    default MethodHandle link(FramelessSite site, MethodHandle next) {
      return MethodHandles.guardWithTest(guard(site), target(site), next);
    }
  }

  // A function with frameless code: the body of the callee and its entry, which records the
  // callee in a realm that records stacks. The guard tests the body by identity, so two bodies
  // with the same content are two callees. A null body stands for all bodies that share the
  // code, and the guard then tests the code. Compiled is the body as the realm runs it, which
  // tells if it still runs this code. It is not part of the identity of the callee.
  private record LinkedCallee(
      Code body, OptimizedCode code, boolean recorded, CompiledBody compiled) implements Callee {
    @Override
    public MethodHandle guard(FramelessSite site) {
      if (body == null)
        return recorded
            ? MethodHandles.insertArguments(RECORDED_SHARED, 0, code, site.construct)
            : (code.exact
                    ? site.construct ? CONSTRUCTIBLE_EXACT : FRAMELESS_EXACT
                    : site.construct ? CONSTRUCTIBLE : FRAMELESS)
                .bindTo(code);
      return recorded
          ? MethodHandles.insertArguments(RECORDED, 0, body, site.construct)
          : (site.construct ? LEAN_CONSTRUCT : LEAN).bindTo(body);
    }

    @Override
    public MethodHandle target(FramelessSite site) {
      MethodHandle call = site.call(code, recorded);
      return site.construct ? site.construction(call) : call;
    }

    // A call site of the body tells if it still runs the linked code. The JIT folds that test.
    @Override
    public MethodHandle link(FramelessSite site, MethodHandle next) {
      if (body == null) return Callee.super.link(site, next);
      MutableCallSite valid = valid();
      if (valid == null) return next;
      MethodHandle linkedOnly =
          MethodHandles.dropArguments(valid.dynamicInvoker(), 0, site.type().parameterList());
      return MethodHandles.guardWithTest(linkedOnly, Callee.super.link(site, next), next);
    }

    private MutableCallSite valid() {
      return CompiledBody.of(body).level(code.exact).linked(code);
    }

    // Whether the site tests this callee in its dispatch method (see SiteDispatch). This is true
    // for a plain call of one body in a realm that does not record stacks. Other callees keep
    // their handles.
    boolean dispatched(FramelessSite site) {
      return !site.tail && !site.construct && !recorded && body != null;
    }

    // Code that its body no longer runs only costs a test.
    boolean stale() {
      return compiled.frameless() != code;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof LinkedCallee l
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
  // A site in tail position links call: the callee of call takes the place of the caller, as the
  // trampoline does for it. Apply copies its list first, so it keeps the general path. Of the
  // built-ins, a site in tail position links only the shortcuts that save boxes of numbers.
  private static final int CONSTRUCTS = 1,
      CALLS_THROUGH = 2,
      UNARY_BUILTIN = 4,
      SHORTCUTS = 8,
      TAIL_CALLS_THROUGH = 1 << 12;

  // True if a miss can possibly link this callee: a function with code that runs without a frame,
  // or a built-in that the site can call itself. The test lets every other call decline at once.
  // Thus the call does not pay for the miss, and the site does not have to stop linking for it.
  static boolean linkable(int accepts, Object fn, RuntimeRealm realm) {
    if (fn instanceof Closure c) {
      CompiledBody body = realm.methods(c.code);
      return (body.frameless() != null || realm.execution() == ExecutionMode.EAGER && body.cold())
          && ((accepts & CONSTRUCTS) == 0 || Calls.constructs(realm, fn));
    }
    return fn instanceof Builtin b
        && ((accepts & CALLS_THROUGH) != 0
                && (b.callsThrough == Builtin.CALL || b.callsThrough == Builtin.APPLY)
            || (accepts & TAIL_CALLS_THROUGH) != 0 && b.callsThrough == Builtin.CALL
            || (accepts & UNARY_BUILTIN) != 0 && b.body instanceof NumericUnary
            || b.shortcut != 0 && (accepts & SHORTCUTS << b.shortcut) != 0);
  }

  // The shortcut of a built-in that a site with this many arguments can link, or null.
  private static ShortcutCallee shortcut(byte kind, int passed) {
    return switch (kind) {
      case Builtin.CHAR_CODE_AT -> passed == 1 ? CHAR_CODE_AT : null;
      case Builtin.PUSH -> passed == 1 ? PUSH_ONE : null;
      case Builtin.POP -> passed == 0 ? POP_LAST : null;
      case Builtin.SLICE -> passed == 2 ? SLICE : null;
      case Builtin.SUBSTRING -> passed == 2 ? SUBSTRING : null;
      case Builtin.SUBSTR -> passed == 2 ? SUBSTR : null;
      case Builtin.FROM_CHAR_CODE -> passed == 1 ? FROM_CHAR_CODE_ONE : null;
      default -> null;
    };
  }

  private int passed() {
    return type().parameterCount() - CallProtocol.PREFIX;
  }

  // Whether the site passes this argument as an unboxed number.
  private boolean number(int k) {
    return passed() > k && type().parameterType(CallProtocol.PREFIX + k) == double.class;
  }

  private int accepts() {
    int passed = passed();
    if (construct) return CONSTRUCTS;
    if (spread) return 0;
    int accepts = tail ? TAIL_CALLS_THROUGH : CALLS_THROUGH;
    if (passed == 1 && !tail)
      accepts |= UNARY_BUILTIN | SHORTCUTS << Builtin.CHAR_CODE_AT | SHORTCUTS << Builtin.PUSH;
    if (passed == 0 && !tail) accepts |= SHORTCUTS << Builtin.POP;
    // These shortcuts only save the boxes of numbers. With boxed arguments the general path costs
    // as much, and a link would make the JIT compile the caller again. In tail position they give
    // the value as tailHostCall does.
    if (passed == 1 && number(0)) accepts |= SHORTCUTS << Builtin.FROM_CHAR_CODE;
    if (passed == 2 && (number(0) || number(1)))
      accepts |=
          SHORTCUTS << Builtin.SLICE | SHORTCUTS << Builtin.SUBSTRING | SHORTCUTS << Builtin.SUBSTR;
    return accepts;
  }

  // The entry of the code that a site with too many callees calls. If the callee cannot run
  // without a frame now, this is the site's way to decline.
  static MethodHandle select(
      MethodHandle declined,
      int passed,
      boolean spread,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting) {
    OptimizedCode code = Tiers.framelessTarget(realm, fn);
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

  // The entry of the code for a call that is not in tail position, with every value boxed. It
  // takes the site's prefix, then the arguments, or one array of them if spread is set.
  static MethodHandle generic(OptimizedCode code, int passed, boolean spread, boolean recorded) {
    MethodHandle entry = MethodHandles.insertArguments(code.direct, CallProtocol.PREFIX, code);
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

  // The entry with the arguments that the site passes. Missing ones are undefined. The site
  // evaluates extra ones but does not pass them. A callee that collects its arguments gets them
  // all.
  static MethodHandle fit(
      MethodHandle target, OptimizedCode code, int passed, boolean spread, List<Class<?>> types) {
    int declared = target.type().parameterCount() - CallProtocol.PREFIX;
    if (code.collects) return spread ? target : target.asCollector(Object[].class, passed);
    if (spread)
      return MethodHandles.filterArguments(
          target.asSpreader(CallProtocol.PREFIX, Object[].class, declared),
          CallProtocol.PREFIX,
          MethodHandles.insertArguments(FIT, 1, declared));
    if (passed < declared) {
      Object[] missing = new Object[declared - passed];
      Arrays.fill(missing, Engine.UNDEFINED);
      return MethodHandles.insertArguments(target, CallProtocol.PREFIX + passed, missing);
    }
    if (passed > declared)
      return MethodHandles.dropArguments(
          target, CallProtocol.PREFIX + declared, types.subList(declared, passed));
    return target;
  }

  // A callee of the site that is Function.prototype.call or apply: the site calls the function
  // that the built-in would call, through a site of its own.
  private record ThroughCallee(byte kind) implements Callee {
    @Override
    public MethodHandle guard(FramelessSite site) {
      return MethodHandles.insertArguments(THROUGH, 0, kind);
    }

    @Override
    public MethodHandle target(FramelessSite site) {
      return site.through(this);
    }
  }

  // A site of apply with the caller's arguments in an array, which the caller passes in place of
  // its arguments object. The caller tested that the callee is apply. The function that apply
  // calls goes through a site of its own, as through gives it.
  static CallSite applying(MethodType type) {
    var applied =
        new FramelessSite(
            MethodType.methodType(Object.class, Object.class)
                .appendParameterTypes(type.parameterList().subList(1, CallProtocol.PREFIX))
                .appendParameterTypes(Object[].class),
            false,
            false,
            true);
    return new ConstantCallSite(
        MethodHandles.insertArguments(APPLY_ARGUMENTS, 0, applied.dynamicInvoker()).asType(type));
  }

  private static final ThroughCallee CALL_THROUGH = new ThroughCallee(Builtin.CALL),
      APPLY = new ThroughCallee(Builtin.APPLY);

  // A callee of the site that is a built-in with a shortcut: the site runs it itself.
  private record ShortcutCallee(byte kind) implements Callee {
    @Override
    public MethodHandle guard(FramelessSite site) {
      return MethodHandles.insertArguments(SHORTCUT, 0, kind);
    }

    @Override
    public MethodHandle target(FramelessSite site) {
      boolean number = site.number(0);
      MethodHandle target =
          switch (kind) {
            case Builtin.CHAR_CODE_AT -> number ? CHAR_CODE : CHAR_CODE_BOXED;
            case Builtin.PUSH -> PUSH;
            case Builtin.POP -> POP;
            case Builtin.FROM_CHAR_CODE -> FROM_CHAR_CODE;
            default ->
                MethodHandles.insertArguments(
                    !number ? TEXT_BOXED_START : site.number(1) ? TEXT : TEXT_BOXED_END, 0, kind);
          };
      return site.adapt(site.tail ? hosted(target) : target);
    }

    // The value for a caller in tail position, which continues to its return with it.
    private static MethodHandle hosted(MethodHandle target) {
      int count = target.type().parameterCount();
      int[] order = new int[count + 1];
      for (int k = 0; k < count; k++) order[k] = k;
      order[count] = CallProtocol.F_REALM;
      return MethodHandles.permuteArguments(
          MethodHandles.collectArguments(HOSTED_VALUE, 0, target), target.type(), order);
    }
  }

  private static final ShortcutCallee CHAR_CODE_AT = new ShortcutCallee(Builtin.CHAR_CODE_AT),
      PUSH_ONE = new ShortcutCallee(Builtin.PUSH),
      POP_LAST = new ShortcutCallee(Builtin.POP),
      SLICE = new ShortcutCallee(Builtin.SLICE),
      SUBSTRING = new ShortcutCallee(Builtin.SUBSTRING),
      SUBSTR = new ShortcutCallee(Builtin.SUBSTR),
      FROM_CHAR_CODE_ONE = new ShortcutCallee(Builtin.FROM_CHAR_CODE);

  // A built-in of one number: the site calls its operation with the number unboxed.
  private record UnaryCallee(DoubleUnaryOperator operation) implements Callee {
    @Override
    public MethodHandle guard(FramelessSite site) {
      return UNARY.bindTo(operation);
    }

    @Override
    public MethodHandle target(FramelessSite site) {
      return site.adapt(
          (site.type().parameterType(CallProtocol.PREFIX) == double.class
                  ? UNARY_CALL
                  : UNARY_BOXED)
              .bindTo(operation));
    }
  }

  // The arguments for a callee that declares this many parameters. A missing one is undefined,
  // and the callee cannot see an extra one.
  static Object[] fit(Object[] args, int declared) {
    if (args.length == declared) return args;
    Object[] fitted = Arrays.copyOf(args, declared);
    for (int k = args.length; k < declared; k++) fitted[k] = Engine.UNDEFINED;
    return fitted;
  }

  static void count(String key, Object fn, RuntimeRealm realm) {
    HandoverStats.count(key + HandoverStats.callee(fn, realm));
  }

  static int next(int level) {
    return level + 1;
  }

  private final List<Callee> callees = new ArrayList<>();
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
    int passed = type.parameterCount() - CallProtocol.PREFIX;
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
    for (int k = CallProtocol.PREFIX; k < type().parameterCount(); k++)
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
    entry = MethodHandles.insertArguments(entry, CallProtocol.PREFIX, code);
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
    for (int k = CallProtocol.PREFIX; k < type().parameterCount(); k++)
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
      int passed = type().parameterCount() - CallProtocol.PREFIX;
      var types = type().parameterList().subList(CallProtocol.PREFIX, type().parameterCount());
      call = adapt(fit(own(code.direct, code, recorded), code, passed, spread, types));
    }
    return recorded ? record(call, tail) : call;
  }

  // The target of a site with too many callees to test for each: it finds the entry of the
  // callee at each call. The JIT cannot inline that entry, but the call needs no frame.
  private MethodHandle megamorphic() {
    int passed = type().parameterCount() - CallProtocol.PREFIX;
    MethodType generic =
        spread
            ? type()
            : HOST.type()
                .dropParameterTypes(CallProtocol.PREFIX, CallProtocol.PREFIX + 1)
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
  private MethodHandle through(ThroughCallee kind) {
    int passed = type().parameterCount() - CallProtocol.PREFIX;
    MethodType outer = type().changeReturnType(Object.class);
    var prefix = type().parameterList().subList(1, CallProtocol.PREFIX);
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
      // apply(self, list): a missing one is undefined and the callee does not use an extra one.
      if (passed < 2)
        target =
            MethodHandles.insertArguments(
                target,
                CallProtocol.PREFIX + passed,
                Collections.nCopies(2 - passed, Engine.UNDEFINED).toArray());
      else
        target =
            MethodHandles.dropArguments(
                target,
                CallProtocol.PREFIX + 2,
                type().parameterList().subList(CallProtocol.PREFIX + 2, type().parameterCount()));
      return adapt(target);
    }
    var rest =
        passed > 1
            ? type().parameterList().subList(CallProtocol.PREFIX + 1, type().parameterCount())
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
      target = MethodHandles.insertArguments(target, CallProtocol.PREFIX - 1, Engine.UNDEFINED);
    else if (type().parameterType(CallProtocol.PREFIX) == double.class)
      target = MethodHandles.filterArguments(target, CallProtocol.PREFIX - 1, OptimizedCode.BOX);
    int[] order = new int[target.type().parameterCount()];
    order[0] = CallProtocol.PREFIX - 1;
    for (int k = 1; k < order.length; k++) order[k] = k < CallProtocol.PREFIX - 1 ? k : k + 1;
    return adapt(MethodHandles.permuteArguments(target, outer, order));
  }

  // A call with new: the site replaces its receiver with a new object. The result is that object
  // if the callee does not return a different object. The realm keeps the construction during the
  // call, and a throw ends it too.
  private MethodHandle construction(MethodHandle call) {
    MethodType type = call.type();
    int count = type.parameterCount();
    int receiver = CallProtocol.PREFIX - 1;
    // abandon(thrown, fn, realm) for a throw, which takes all the arguments of the call.
    MethodHandle abandon =
        MethodHandles.dropArguments(
                ABANDON, 3, type.parameterList().subList(CallProtocol.F_REALM + 1, count))
            .asType(type.insertParameterTypes(0, Throwable.class));
    MethodHandle guarded = MethodHandles.catchException(call, Throwable.class, abandon);
    // finish(call(..., receiver, args...), receiver, fn, realm).
    MethodHandle finished = MethodHandles.collectArguments(FINISH, 0, guarded);
    int[] order = new int[count + 3];
    for (int k = 0; k < count; k++) order[k] = k;
    order[count] = receiver;
    order[count + 1] = CallProtocol.F_CALLEE;
    order[count + 2] = CallProtocol.F_REALM;
    finished = MethodHandles.permuteArguments(finished, type, order);
    // The receiver from begin(fn, realm, depth), in place of the one passed.
    MethodHandle begun = MethodHandles.collectArguments(finished, receiver, BEGIN);
    order = new int[count + 2];
    for (int k = 0; k < count + 2; k++)
      order[k] =
          k < receiver
              ? k
              : k == receiver
                  ? CallProtocol.F_CALLEE
                  : k == receiver + 1
                      ? CallProtocol.F_REALM
                      : k == receiver + 2 ? CallProtocol.F_DEPTH : k - 2;
    return MethodHandles.permuteArguments(begun, type, order);
  }

  // Generated classes are shared between realms on different threads.
  // Whether the site now has a callee it has not tried for this call. The site's arguments,
  // boxed.
  synchronized boolean miss(Object[] site) {
    Object fn = site[0];
    var realm = (RuntimeRealm) site[1];
    // A function that new cannot take as a plain function gets the general path.
    OptimizedCode code =
        construct && !Calls.constructs(realm, fn) ? null : Tiers.framelessTarget(realm, fn);
    boolean records = realm.records();
    // Generated code is shared, so a body compiled just now can already be linked.
    boolean compiled =
        code == null
            && (!construct || Calls.constructs(realm, fn))
            && (code =
                    spread
                        ? Tiers.eagerTarget(realm, fn, (Object[]) site[CallProtocol.PREFIX], 0)
                        : Tiers.eagerTarget(realm, fn, site, CallProtocol.PREFIX))
                != null;
    Callee callee =
        code != null && fn instanceof Closure c
            ? new LinkedCallee(c.code, code, records, realm.methods(c.code))
            : null;
    // A tail call cannot return a built-in's result for the caller, which still has to return.
    if (callee == null
        && !tail
        && !construct
        && !spread
        && type().parameterCount() == CallProtocol.PREFIX + 1) {
      DoubleUnaryOperator operation = Calls.unaryTarget(realm, fn);
      if (operation != null) callee = new UnaryCallee(operation);
    }
    if (callee == null && fn instanceof Builtin b && (accepts() & SHORTCUTS << b.shortcut) != 0)
      callee = CallGuards.shortcut(b.shortcut, fn, realm) ? shortcut(b.shortcut, passed()) : null;
    if (callee == null && !construct && !spread)
      callee =
          switch (Calls.callsThrough(realm, fn)) {
            case Builtin.CALL -> CALL_THROUGH;
            case Builtin.APPLY -> tail ? null : APPLY;
            default -> null;
          };
    if (HandoverStats.ON)
      HandoverStats.count(
          "site miss: "
              + (callee == null
                  ? HandoverStats.callee(fn, realm)
                  : callees.contains(callee) ? "linked callee declined (depth)" : "link"));
    // A call can get here after another thread closed the site.
    if (closed) return compiled;
    if (callee == null) {
      // Only an unusual callee passes the test in front of the miss and still has nothing to
      // link, for example a function of a different realm. Each such call pays for the miss.
      if (++misses > TierPolicy.SITE_MISSES) {
        close(false);
        if (realm.probe != null)
          Probes.callClosed(
              realm,
              (Activation) site[CallProtocol.F_CALLER],
              (Integer) site[CallProtocol.F_PC],
              Probes.CALL_MISSES,
              TierPolicy.SITE_MISSES,
              fn,
              0);
      }
      return compiled;
    }
    // Two bodies with the same content share their code. One link with the test of the code
    // serves both, so that a site that sees many such bodies does not use all its links.
    if (callee instanceof LinkedCallee l && l.body() != null)
      for (int k = 0; k < callees.size(); k++)
        if (callees.get(k) instanceof LinkedCallee o
            && o.code() == l.code()
            && o.recorded() == l.recorded()
            && o.body() != l.body()) {
          callees.remove(k);
          callee = new LinkedCallee(null, l.code(), l.recorded(), l.compiled());
          break;
        }
    // A callee already linked got here because the call is too deep for now.
    if (callees.contains(callee)) return compiled;
    misses = 0;
    // Code that its body no longer runs only costs a test, so it goes first.
    callees.removeIf(k -> k instanceof LinkedCallee l && l.stale());
    // Each new target makes the JIT discard the compiled code of each caller that holds the
    // site, and the JIT can need 1 s to compile a large caller again. Thus the site does not link
    // again at the callee after SITE_TARGETS, or after SITE_LINKS links, and keeps its callees.
    if (callees.size() == TierPolicy.SITE_TARGETS || ++links > TierPolicy.SITE_LINKS) {
      close(true);
      if (realm.probe != null)
        Probes.callClosed(
            realm,
            (Activation) site[CallProtocol.F_CALLER],
            (Integer) site[CallProtocol.F_PC],
            callees.size() == TierPolicy.SITE_TARGETS ? Probes.CALL_TARGETS : Probes.CALL_LINKS,
            callees.size() == TierPolicy.SITE_TARGETS
                ? TierPolicy.SITE_TARGETS
                : TierPolicy.SITE_LINKS,
            fn,
            callees.size() + (callees.size() == TierPolicy.SITE_TARGETS ? 1 : 0));
      return !tail && !construct || compiled;
    }
    callees.add(callee);
    setTarget(chain(miss));
    if (realm.probe != null)
      Probes.callLinked(
          realm,
          (Activation) site[CallProtocol.F_CALLER],
          (Integer) site[CallProtocol.F_PC],
          fn,
          callees.size(),
          callee instanceof LinkedCallee l ? boxes(l.code()) : 0);
    return true;
  }

  // Whether the site gives a number that the entry of the code takes only in a box. The value is
  // 0 if not, 1 if the code has no typed entry, 2 if the site cannot call its typed entry.
  private int boxes(OptimizedCode code) {
    if (typed(code)) return 0;
    for (int k = CallProtocol.PREFIX; k < type().parameterCount(); k++)
      if (type().parameterType(k) == double.class) return code.typed == null ? 1 : 2;
    return 0;
  }

  // The callee for the dispatch method, which calls the entry of the code itself when the site
  // passes what the entry takes.
  private SiteDispatch.Callee dispatched(Code body, MutableCallSite valid, OptimizedCode code) {
    MethodHandle own = typed(code) ? code.typed : code.collects ? null : code.direct;
    boolean direct = own != null && SiteDispatch.direct(type(), own.type(), CallProtocol.PREFIX);
    return new SiteDispatch.Callee(
        body, valid, code, direct ? own : entry(code, false), direct, code.exact);
  }

  // The linked callees, each with its test, in front of the given target.
  private MethodHandle chain(MethodHandle target) {
    var dispatched = new ArrayList<SiteDispatch.Callee>();
    for (Callee callee : callees) {
      if (callee instanceof LinkedCallee linked && linked.dispatched(this)) {
        MutableCallSite valid = linked.valid();
        // The last callee goes first, as in the chain of handles.
        if (valid != null) dispatched.addFirst(dispatched(linked.body(), valid, linked.code()));
        continue;
      }
      target = callee.link(this, target);
    }
    return dispatched.isEmpty() ? target : SiteDispatch.of(type(), dispatched, target);
  }

  // Makes the site link no more callees. A plain call with a callee that the site did not link
  // finds the entry of that callee at each call. Other calls of such a callee decline.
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
                                + (type().parameterCount() - CallProtocol.PREFIX)
                                + ": "))
                    : decline));
  }
}
