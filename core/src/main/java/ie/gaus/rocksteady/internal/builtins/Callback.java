package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;
import static ie.gaus.rocksteady.internal.runtime.Values.number;

import ie.gaus.rocksteady.internal.bytecode.HostNumbers;
import ie.gaus.rocksteady.internal.bytecode.OptimizedCode;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.Handover;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Tiers;
import ie.gaus.rocksteady.internal.runtime.Values;

/**
 * A function a built-in calls for each element, taken once per built-in call. Calls go, in order:
 *
 * <ol>
 *   <li>to a shortcut in {@link CallbackShortcuts}, for the shapes that have one;
 *   <li>through the closure's frameless entry, as a host call would, so that it costs what a call
 *       from optimized code does: typed when the arguments it declares are numbers, boxed
 *       otherwise;
 *   <li>with a new frame while the closure is still warming up to such an entry, since those calls
 *       are what warm it up;
 *   <li>with one frame reused for the rest of the built-in call, for a closure that will keep
 *       needing a frame;
 *   <li>the ordinary way, for anything else.
 * </ol>
 *
 * <p>Steps are those of a call with a frame. At the exact level, these are the callee's
 * instructions and its return, and no step for the call, which has no instruction. At the coarse
 * level, the call is one step. The caller does not give extra arguments to a frameless entry,
 * because a function with such an entry cannot see them.
 */
final class Callback {
  static final int DECLINED = Integer.MIN_VALUE;

  private final RuntimeRealm realm;
  private final Object fn, receiver;
  private final Closure closure;
  private final int arity;
  // The typed entry takes no receiver, which is then undefined.
  private final boolean typed;
  private final boolean strings;
  private int subtracting;
  private Frame reused;
  private int calls;
  private boolean refused;

  Callback(RuntimeRealm realm, Object fn, Object receiver) {
    this.realm = realm;
    this.fn = fn;
    this.receiver = receiver;
    closure = realm.localClosure(fn);
    arity = closure == null ? 0 : closure.code.params().size();
    typed = closure != null && (receiver == UNDEFINED || closure.code.arrow());
    strings = CallbackShortcuts.watchesStrings(realm, closure);
  }

  /** A comparator, as sort calls it. */
  static Callback comparator(RuntimeRealm realm, Object fn) {
    var callback = new Callback(realm, fn, UNDEFINED);
    callback.subtracting = CallbackShortcuts.subtracting(realm, callback.closure);
    return callback;
  }

  /** fn(value, index, source), as array iteration calls it. */
  Object visit(Object value, long index, JsObject source) {
    if (!strings || !(value instanceof String text)) return call(value, index, source);
    Object answer = CallbackShortcuts.stringTest(realm, closure, text);
    if (answer != EMPTY) return answer;
    answer = call(value, index, source);
    if (answer instanceof Boolean) CallbackShortcuts.observe(closure);
    return answer;
  }

  private Object call(Object value, long index, JsObject source) {
    OptimizedCode code = entry();
    HostNumbers numbers;
    if (code == null) {
      if (framed())
        return realm.runReused(
            reused, value, arity > 1 ? Values.boxedNumber(index) : null, source, UNDEFINED);
      return realm.invokeCallback(fn, receiver, value, Values.boxedNumber(index), source);
    }
    if (typed
        && arity <= 2
        && value instanceof Double x
        && (numbers = code.callbackNumbers()) != null)
      return Handover.boxed(realm, Tiers.callbackTyped(realm, numbers, closure, x, index));
    int passed = Math.min(arity, 3);
    return Tiers.callFrameless(
        realm,
        code,
        closure,
        receiver,
        passed,
        value,
        passed > 1 ? Values.boxedNumber(index) : null,
        source,
        null);
  }

  /** fn(accumulator, value, index, source), as reduce calls it. */
  Object reduce(Object accumulator, Object value, long index, JsObject source) {
    OptimizedCode code = entry();
    HostNumbers numbers;
    if (code == null) {
      if (framed())
        return realm.runReused(
            reused, accumulator, value, arity > 2 ? Values.boxedNumber(index) : null, source);
      return realm.invokeCallback(
          fn, receiver, accumulator, value, Values.boxedNumber(index), source);
    }
    if (typed
        && arity <= 2
        && accumulator instanceof Double x
        && value instanceof Double y
        && (numbers = code.callbackNumbers()) != null)
      return Handover.boxed(realm, Tiers.callbackTyped(realm, numbers, closure, x, y));
    int passed = Math.min(arity, 4);
    return Tiers.callFrameless(
        realm,
        code,
        closure,
        receiver,
        passed,
        accumulator,
        value,
        passed > 2 ? Values.boxedNumber(index) : null,
        source);
  }

  /** The sign of fn(x, y) as a number, as sort compares. */
  int compare(Object x, Object y) {
    if (subtracting != 0 && x instanceof Double a && y instanceof Double b) {
      int sign = CallbackShortcuts.subtract(realm, closure, subtracting, a, b);
      if (sign != DECLINED) return sign;
    }
    OptimizedCode code = entry();
    HostNumbers numbers;
    double order;
    if (code == null)
      order =
          number(
              framed()
                  ? realm.runReused(reused, x, y, UNDEFINED, UNDEFINED)
                  : realm.invokeCallback(fn, receiver, x, y));
    else if (typed
        && x instanceof Double a
        && y instanceof Double b
        && (numbers = code.callbackNumbers()) != null) {
      order = Tiers.callbackTyped(realm, numbers, closure, a, b);
      if (Double.doubleToRawLongBits(order) == Handover.PASSED)
        order = number(Handover.taken(realm));
    } else order = number(Tiers.callFrameless(realm, code, closure, receiver, 2, x, y, null, null));
    return (int) Math.signum(order);
  }

  private OptimizedCode entry() {
    return closure == null ? null : Tiers.callbackEntry(realm, closure);
  }

  // Whether to call through the reused frame, which is prepared at most once.
  private boolean framed() {
    if (reused == null
        && !refused
        && closure != null
        && ++calls >= CallbackShortcuts.REUSE_FROM_CALL
        && !realm.warming(closure)) {
      reused = realm.reusableFrame(closure, receiver);
      refused = reused == null;
    }
    return reused != null;
  }
}
