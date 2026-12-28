package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.DECLINED;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.HOSTED;
import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;
import static ie.gaus.rocksteady.internal.runtime.Values.NO_ARGUMENTS;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.flat;

import ie.gaus.rocksteady.internal.builtins.GeneratorBuiltins;
import ie.gaus.rocksteady.internal.builtins.JsProxy;
import ie.gaus.rocksteady.internal.builtins.JsString;
import ie.gaus.rocksteady.internal.builtins.ObjectBuiltins;
import ie.gaus.rocksteady.internal.builtins.PromiseBuiltins;
import ie.gaus.rocksteady.internal.builtins.StringBuiltins;
import ie.gaus.rocksteady.internal.builtins.StringPadding;
import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.objects.ArrayMap;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.runtime.Errors.ErrorConstructor;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.Functions.NativeBody;
import ie.gaus.rocksteady.internal.runtime.Functions.NumericUnary;
import ie.gaus.rocksteady.internal.runtime.IterationOps.Spread;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.DoubleUnaryOperator;

/// The dispatch of calls: the calls and constructions of baseline code, the frames of calls, and
/// the calls of built-ins from optimized code.
///
/// A call from baseline code, or from optimized code that does not call its callee directly, comes
/// to [#invoke]. It runs a built-in or a host function at once. For a closure it makes a frame with
/// [#frame]. The frame either runs at once on the JVM stack (see [Tiers#runDirect]) or becomes the
/// child of the caller, which the trampoline runs next.
///
/// Optimized code calls [#hostCall] and the related methods for a built-in of the realm. They take
/// the same steps and positions as [#invoke], and return [RuntimeRealm#DECLINED] before they do
/// anything for each other callee.
///
/// The methods are static and take the realm first, so that a call has the same size as a call of a
/// realm method, and the JIT inlines the same methods.
public final class Calls {
  private Calls() {}

  // CALL, CONSTRUCT and EVAL from baseline, and from optimized code that did not call directly.
  @SuppressWarnings("unchecked")
  static void invoke(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var r = f.regs;
    var indices = (List<Integer>) i.data();
    boolean construct = i.op() == Op.CONSTRUCT;
    int d = i.dest();
    Object fn = r[i.left()];
    // Built-ins and host functions test their receiver and arguments for String.
    Object receiver =
        i.right() < 0 ? UNDEFINED : fn instanceof Closure ? r[i.right()] : flat(r[i.right()]);
    if (fn instanceof Builtin builtin && builtin.owner == realm && indices.size() == 1) {
      Object value = oneArgument(realm, builtin, i.op(), r[indices.getFirst()]);
      if (value != EMPTY) {
        r[d] = value;
        return;
      }
    }
    Object[] args = arguments(r, indices, fn);
    if (!(fn instanceof Closure)) Values.flatArguments(args);
    // An if chain rather than a pattern switch, which would bootstrap a type switch call site.
    if (fn instanceof JsObject foreign && foreign.owner != realm && !(foreign instanceof JsProxy))
      r[d] = realm.callRelated(foreign, receiver, args, construct);
    else if (fn instanceof JsProxy proxy)
      r[d] = realm.callbackBoundary(() -> proxy.invoke(realm, receiver, args, construct, proxy));
    else if (fn instanceof Builtin builtin) callBuiltin(realm, f, i, builtin, receiver, args);
    else if (fn instanceof ErrorConstructor ctor) {
      r[d] = ctor.invoke(args);
    } else if (construct) constructFrame(realm, f, fn, args, d);
    else if (fn instanceof Closure c && c.classConstructor)
      throw new GuestException("TypeError", "Class requires new");
    else if (fn instanceof StringPadding pad) r[d] = pad.apply(receiver, args);
    else if (fn instanceof HostFunction h) r[d] = invokeHost(realm, h, args);
    else callFrame(realm, f, i, fn, args);
  }

  private static void callBuiltin(
      RuntimeRealm realm, Frame f, Instruction i, Builtin fn, Object receiver, Object[] args) {
    boolean construct = i.op() == Op.CONSTRUCT;
    Object[] r = f.regs;
    int d = i.dest();
    if (i.op() == Op.EVAL && fn == realm.evalFunction)
      r[d] = realm.evaluate(arg(args, 0), f, i.strict());
    else if (construct && fn == realm.promiseConstructor)
      r[d] = PromiseBuiltins.constructPromise(realm, arg(args, 0));
    else if (construct && fn.construct != null) r[d] = fn.construct.apply(UNDEFINED, args);
    else if (fn.callsThrough != 0
        && i.op() == Op.CALL
        && callThrough(realm, f, d, fn, receiver, args)) return;
    else if (!construct || fn == realm.arrayConstructor || fn == realm.objectConstructor)
      r[d] = fn.body.apply(receiver, args);
    else constructFrame(realm, f, fn, args, d);
  }

  // Function.prototype.call and apply and Reflect.apply run an ordinary closure as the caller's
  // callee on this trampoline, as the spec's tail call in them allows, rather than on a nested
  // one. Recursion through them then goes as deep as plain recursion and costs no JVM stack.
  // False before anything has happened for other targets, which take the built-in's own path.
  private static boolean callThrough(
      RuntimeRealm realm, Frame f, int d, Builtin fn, Object receiver, Object[] args) {
    boolean reflect = fn.callsThrough == Builtin.REFLECT_APPLY;
    if (!((reflect ? arg(args, 0) : receiver) instanceof Closure c)
        || c.owner != realm
        || c.classConstructor
        || c.code.async()
        || c.code.generator()) return false;
    Object self = arg(args, reflect ? 1 : 0);
    Object[] list =
        switch (fn.callsThrough) {
          case Builtin.CALL -> ObjectBuiltins.called(args);
          case Builtin.APPLY -> ObjectBuiltins.applied(realm, arg(args, 1));
          default -> JsProxy.args(realm, arg(args, 2));
        };
    var called = frame(realm, c, list, d);
    if (!c.code.arrow()) called.receiver = self;
    called.caller = f;
    f.child = called;
    return true;
  }

  // The one-argument built-ins that need no argument array, or EMPTY for any other call.
  private static Object oneArgument(RuntimeRealm realm, Builtin builtin, Op op, Object arg) {
    if (op == Op.CALL) return unaryBuiltin(builtin.body, arg);
    // A fixed-size array here can be eliminated when the JVM inlines the constructor.
    if (op == Op.CONSTRUCT
        && builtin.construct != null
        && builtin != realm.promiseConstructor
        && !(arg instanceof Spread))
      return builtin.construct.apply(UNDEFINED, new Object[] {flat(arg)});
    return EMPTY;
  }

  private static Object[] arguments(Object[] r, List<Integer> indices, Object fn) {
    // Keep the varargs arrays passed to public HostFunction callbacks independent.
    Object[] args =
        indices.isEmpty() && fn instanceof Builtin ? NO_ARGUMENTS : new Object[indices.size()];
    boolean spread = false;
    for (int k = 0; k < args.length; k++) {
      args[k] = r[indices.get(k)];
      spread |= args[k] instanceof Spread;
    }
    if (!spread) return args;
    var all = new ArrayList<Object>();
    for (Object value : args) {
      if (value instanceof Spread list) all.addAll(list.values());
      else all.add(value);
    }
    return all.toArray();
  }

  private static void constructFrame(RuntimeRealm realm, Frame f, Object fn, Object[] args, int d) {
    if (HandoverStats.ON) framedStat(realm, f, fn);
    Frame called = frame(realm, fn, args, d);
    if (called.callee.method
        || called.code.arrow()
        || called.code.generator()
        || called.code.async())
      throw new GuestException("TypeError", "Generator is not constructible");
    ObjectOps.prepareConstruction(realm, called, args, called.callee);
    called.caller = f;
    f.child = called;
  }

  private static void callFrame(
      RuntimeRealm realm, Frame f, Instruction i, Object fn, Object[] args) {
    if (HandoverStats.ON) framedStat(realm, f, fn);
    int d = i.dest();
    var called = frame(realm, fn, args, d);
    if (i.right() >= 0 && !called.code.arrow()) called.receiver = f.regs[i.right()];
    if (called.code.async())
      f.regs[d] = realm.callbackBoundary(() -> Trampoline.start(realm, called));
    else if (called.code.generator()) f.regs[d] = GeneratorBuiltins.generator(realm, called);
    else if (called.opt != null
        && i.op() == Op.CALL
        && CallGuards.nests(f.depth, f.nesting)
        && !f.program.tailCall(f.pc - 1)) Tiers.runDirect(realm, f, called, d);
    else {
      called.caller = f;
      f.child = called;
    }
  }

  private static void framedStat(RuntimeRealm realm, Frame f, Object fn) {
    HandoverStats.count(
        "framed "
            + HandoverStats.op(f, f.pc - 1)
            + (f.program != null && f.program.tailCall(f.pc - 1) ? " in tail position" : "")
            + (f.opt != null
                ? " from optimized: "
                : " from baseline (" + HandoverStats.callee(f.callee, realm) + "): ")
            + HandoverStats.callee(fn, realm));
  }

  static Object invokeHost(RuntimeRealm realm, HostFunction h, Object... args) {
    Values.flatArguments(args);
    if (h instanceof NumericUnary || h instanceof ErrorConstructor)
      return realm.importValue(h.invoke(args));
    var previous = Steps.beforeCallback(realm);
    try {
      return realm.importValue(h.invoke(args));
    } catch (GuestException | HostAbort e) {
      throw e;
    } catch (RuntimeException ex) {
      throw GuestException.callbackFailure(ex);
    } finally {
      Steps.afterCallback(realm, previous);
    }
  }

  // The frame of a call, which takes the call's step.
  static Frame frame(RuntimeRealm realm, Object fn, Object[] args, int dest) {
    Frame f = buildFrame(realm, fn, args, dest);
    Steps.callStep(realm);
    return f;
  }

  static Frame buildFrame(RuntimeRealm realm, Object fn, Object[] args, int dest) {
    if (!(fn instanceof Closure c) || c.owner != realm)
      throw new GuestException("TypeError", "Expected local function");
    int arity = c.code.params().size();
    int base = c.code.parameterBase();
    if (base >= 0) {
      Frame result = new Frame(c.code, c.outer, dest);
      result.args = CallEntry.kept(c.code, args, dest);
      Arrays.fill(result.regs, base + arity, result.regs.length, EMPTY);
      for (int i = 0; i < arity; i++) {
        Object value = arg(args, i);
        result.regs[base + i] = dest == Frame.HOST_CALL ? realm.importValue(value) : value;
      }
      if (dest == Frame.HOST_CALL)
        for (int i = arity; i < args.length; i++) realm.importValue(args[i]);
      CallEntry.arguments(realm, c, args, dest == Frame.HOST_CALL, result.regs, base);
      return prepare(realm, result, c);
    }
    Environment params = new Environment(c.outer);
    for (int i = 0; i < arity; i++) {
      Object value = i < args.length ? args[i] : UNDEFINED;
      if (dest == Frame.HOST_CALL) value = realm.importValue(value);
      if (c.code.shape().rest() && i == arity - 1) {
        Object[] rest = new Object[Math.max(0, args.length - i)];
        for (int k = 0; k < rest.length; k++)
          rest[k] = dest == Frame.HOST_CALL ? realm.importValue(args[i + k]) : args[i + k];
        value = realm.elements(rest);
      }
      BindingCell param = new BindingCell(false, value);
      param.variable = true;
      params.cells.put(c.code.params().get(i), param);
    }
    if (dest == Frame.HOST_CALL)
      for (int i = arity; i < args.length; i++) realm.importValue(args[i]);
    CallEntry.arguments(realm, c, args, dest == Frame.HOST_CALL, params);
    Frame result = new Frame(c.code, params, dest);
    result.args = CallEntry.kept(c.code, args, dest);
    return prepare(realm, result, c);
  }

  private static Frame prepare(RuntimeRealm realm, Frame result, Closure c) {
    realm.framedCalls++;
    result.opt = Tiers.optimized(realm, c.code, result.regs);
    // Outside BASELINE: the first calls of a body (see TierPolicy.WARM), and bodies the
    // optimizer gave up on.
    if (result.opt == null) realm.baselineCalls++;
    if (c.code.arrow()) {
      result.receiver = c.lexicalThis;
      result.newTarget = c.lexicalTarget;
    } else result.newTarget = UNDEFINED;
    result.callee = c;
    return result;
  }

  // A one-argument call from optimized code to a built-in of this realm, taking the same branch
  // as invoke with the same steps and frame position, for a caller with or without a frame.
  // DECLINED before anything has happened if the callee is not such a built-in.
  public static Object hostCall(
      RuntimeRealm realm, Activation f, Object fn, Object receiver, Object arg, int pc) {
    if (!(fn instanceof Builtin builtin)
        || builtin.owner != realm
        || builtin.callsThrough != 0
        || realm.shadowPrototype != null
        || arg instanceof Spread) return DECLINED;
    Steps.hostStep(realm, f, pc);
    Object value = unaryBuiltin(builtin.body, arg);
    return value != EMPTY ? value : builtin.body.apply(flat(receiver), new Object[] {flat(arg)});
  }

  // hostCall with any other number of arguments.
  public static Object hostCall(
      RuntimeRealm realm, Activation f, Object fn, Object receiver, Object[] args, int pc) {
    if (!(fn instanceof Builtin builtin)
        || builtin.owner != realm
        || builtin.callsThrough != 0
        || realm.shadowPrototype != null) return DECLINED;
    for (Object arg : args) if (arg instanceof Spread) return DECLINED;
    Steps.hostStep(realm, f, pc);
    return builtin.body.apply(
        flat(receiver), args.length == 0 ? NO_ARGUMENTS : Values.flatArguments(args));
  }

  // A call with new from optimized code to a built-in that callBuiltin constructs without a frame,
  // with the same step. DECLINED before anything has happened for any other callee.
  public static Object hostConstruct(
      RuntimeRealm realm, Activation f, Object fn, Object[] args, int pc) {
    if (!(fn instanceof Builtin builtin)
        || builtin.owner != realm
        || realm.shadowPrototype != null
        || builtin == realm.promiseConstructor
        || builtin.construct == null
            && builtin != realm.arrayConstructor
            && builtin != realm.objectConstructor) return DECLINED;
    for (Object arg : args) if (arg instanceof Spread) return DECLINED;
    Steps.hostStep(realm, f, pc);
    args = args.length == 0 ? NO_ARGUMENTS : Values.flatArguments(args);
    return builtin.construct != null
        ? builtin.construct.apply(UNDEFINED, args)
        : builtin.body.apply(UNDEFINED, args);
  }

  // hostCall in tail position. The caller carries on to its return with the value, which waits
  // in hosted, as a built-in leaves the caller's frame in place.
  public static Object tailHostCall(
      RuntimeRealm realm, Activation f, Object fn, Object receiver, Object arg, int pc) {
    return hosted(hostCall(realm, f, fn, receiver, arg, pc), realm);
  }

  public static Object tailHostCall(
      RuntimeRealm realm, Activation f, Object fn, Object receiver, Object[] args, int pc) {
    return hosted(hostCall(realm, f, fn, receiver, args, pc), realm);
  }

  // The result of a built-in for a caller in tail position.
  public static Object hosted(Object value, RuntimeRealm realm) {
    if (value == DECLINED) return DECLINED;
    realm.hosted = value;
    return HOSTED;
  }

  // The built-ins that invoke and hostCall run with one argument without building an argument
  // array, or EMPTY for the rest.
  private static Object unaryBuiltin(NativeBody body, Object arg) {
    if (body instanceof NumericUnary unary && arg instanceof Double x) return unary.apply(x);
    if (body instanceof NativeDefinition.ModuleFunction function && !(arg instanceof Spread))
      return function.invokeOne(flat(arg));
    return EMPTY;
  }

  // A built-in of one number as a frameless call site sees it: its operation, which is the same
  // object in every realm for a Math method, so the site can call it directly. Null for others.
  public static DoubleUnaryOperator unaryTarget(RuntimeRealm realm, Object fn) {
    return fn instanceof Builtin b
            && b.owner == realm
            && b.body instanceof NumericUnary unary
            && realm.shadowPrototype == null
        ? unary.operation()
        : null;
  }

  // hostCall for that callee with the number unboxed.
  public static double callUnary(
      RuntimeRealm realm, DoubleUnaryOperator operation, Activation f, int pc, double x) {
    Steps.hostStep(realm, f, pc);
    return TierSupport.number(NumericUnary.apply(operation, x));
  }

  // The shortcuts do what the built-in does for a common receiver, with the step and the
  // positions of hostCall, but without an argument array and with the number unboxed. For any
  // other receiver they call hostCall, which takes the step.
  public static double charCodeAt(
      RuntimeRealm realm, Activation f, Object fn, Object receiver, double x, int pc) {
    if (receiver instanceof Rope rope) receiver = rope.toString();
    if (!(receiver instanceof String s))
      return Handover.pass(realm, hostCall(realm, f, fn, receiver, (Object) x, pc));
    Steps.hostStep(realm, f, pc);
    int i = (int) x;
    return i >= 0 && i < s.length() ? s.charAt(i) : Double.NaN;
  }

  public static double charCodeAt(
      RuntimeRealm realm, Activation f, Object fn, Object receiver, Object arg, int pc) {
    return arg instanceof Double x
        ? charCodeAt(realm, f, fn, receiver, (double) x, pc)
        : Handover.pass(realm, hostCall(realm, f, fn, receiver, arg, pc));
  }

  // slice, substring or substr of a string, with numbers that the site passes unboxed. Any other
  // receiver gets the built-in, with the numbers boxed as the general path boxes them.
  public static Object text(
      RuntimeRealm realm,
      Activation f,
      Object fn,
      byte kind,
      Object receiver,
      double x,
      double y,
      int pc) {
    if (receiver instanceof Rope rope) receiver = rope.toString();
    if (!(receiver instanceof String s))
      return hostCall(realm, f, fn, receiver, new Object[] {x, y}, pc);
    Steps.hostStep(realm, f, pc);
    return switch (kind) {
      case Builtin.SLICE -> StringBuiltins.slice(s, x, y);
      case Builtin.SUBSTRING -> StringBuiltins.substring(s, x, y);
      default -> JsString.substr(s, x, y);
    };
  }

  // The same with a boxed second argument. Undefined is the end of the string, which infinity
  // also gives.
  public static Object text(
      RuntimeRealm realm,
      Activation f,
      Object fn,
      byte kind,
      Object receiver,
      double x,
      Object y,
      int pc) {
    if (y instanceof Double n) return text(realm, f, fn, kind, receiver, x, (double) n, pc);
    return y == UNDEFINED
        ? text(realm, f, fn, kind, receiver, x, Double.POSITIVE_INFINITY, pc)
        : hostCall(realm, f, fn, receiver, new Object[] {x, y}, pc);
  }

  // The same with a boxed first argument. Undefined is the start of the string, as 0 is.
  public static Object text(
      RuntimeRealm realm,
      Activation f,
      Object fn,
      byte kind,
      Object receiver,
      Object x,
      double y,
      int pc) {
    if (x instanceof Double n) return text(realm, f, fn, kind, receiver, (double) n, y, pc);
    return x == UNDEFINED
        ? text(realm, f, fn, kind, receiver, 0, y, pc)
        : hostCall(realm, f, fn, receiver, new Object[] {x, y}, pc);
  }

  // String.fromCharCode of one number, which does not read its receiver.
  public static Object fromCharCode(RuntimeRealm realm, Activation f, double x, int pc) {
    Steps.hostStep(realm, f, pc);
    return String.valueOf(Values.character(x));
  }

  public static double push(
      RuntimeRealm realm, Activation f, Object fn, Object receiver, Object arg, int pc) {
    ArrayMap elements = realm.plainArray(receiver);
    if (elements == null || !elements.packed() || arg instanceof Spread)
      return Handover.pass(realm, hostCall(realm, f, fn, receiver, arg, pc));
    Steps.hostStep(realm, f, pc);
    elements.append(arg);
    return elements.count();
  }

  public static Object pop(RuntimeRealm realm, Activation f, Object fn, Object receiver, int pc) {
    ArrayMap elements = realm.plainArray(receiver);
    int last = elements == null || !elements.packed() ? -1 : elements.count() - 1;
    // A guest null, an accessor or a cell needs the general path.
    Object value = last < 0 ? null : elements.at(last);
    if (value == null || value instanceof PropertyAccessor || value instanceof BindingCell)
      return hostCall(realm, f, fn, receiver, NO_ARGUMENTS, pc);
    Steps.hostStep(realm, f, pc);
    // A plain array has a length that permits writes, so a packed one needs no general delete.
    return elements.pop();
  }

  // Function.prototype.call or apply of this realm as a frameless call site sees it: the kind of
  // call through it, or 0. The site then calls the function that the built-in calls.
  public static byte callsThrough(RuntimeRealm realm, Object fn) {
    return fn instanceof Builtin b
            && b.owner == realm
            && realm.shadowPrototype == null
            && (b.callsThrough == Builtin.CALL || b.callsThrough == Builtin.APPLY)
        ? b.callsThrough
        : 0;
  }

  /// Tells if a frameless call site can construct with this function.
  ///
  /// @param fn the callee of `new`
  /// @return true for a plain function of this realm
  public static boolean constructs(RuntimeRealm realm, Object fn) {
    Closure c = realm.localClosure(fn);
    return c != null && !c.method && c.initializers == null && !c.code.arrow();
  }

  // The start of a call that records its callee. Returns what endRecorded takes.
  public static int enterRecorded(RuntimeRealm realm, Object fn, int depth) {
    return realm.trace.push(fn, depth + 1);
  }

  public static void endRecorded(RuntimeRealm realm, int at) {
    realm.trace.size = at;
  }

  // The same for a call in tail position, whose callee takes the place of the caller. The step
  // comes first, because a stop in the step shows the call in its caller.
  public static int enterTail(RuntimeRealm realm, Object fn, Activation caller, int pc, int depth) {
    if (realm.exact) Steps.tailCallerExact(realm, caller, pc);
    else Steps.tailCaller(realm, caller, pc);
    return realm.trace.tail(fn, caller, depth);
  }

  public static void endTail(RuntimeRealm realm, int at, Activation caller) {
    realm.trace.tailEnd(at, caller);
  }
}
