package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;
import static ie.gaus.rocksteady.internal.runtime.Values.number;

import ie.gaus.rocksteady.internal.bytecode.HostNumbers;
import ie.gaus.rocksteady.internal.bytecode.OptimizedCode;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Values;

/**
 * A function a built-in calls once per element, taken once per built-in call. A closure with a
 * frameless entry is called through the entries a host call takes, so it costs what a call from
 * optimized code does: the typed entry when the arguments it declares are numbers, the boxed one
 * otherwise. Each method answers EMPTY, or {@link #DECLINED}, having done nothing, while the
 * closure has no such entry; the built-in then calls it with a frame, which also warms it up.
 *
 * <p>Steps are those of a call with a frame: the callee's instructions and its return, and no step
 * for the call, which has no instruction. Extra arguments are not passed, since a function with a
 * frameless entry cannot see them.
 */
final class Callback {
  static final int DECLINED = Integer.MIN_VALUE;

  private final RuntimeRealm realm;
  private final Closure closure;
  private final Object receiver;
  private final int arity;
  // The typed entry takes no receiver, which is then undefined.
  private final boolean typed;

  Callback(RuntimeRealm realm, Object fn, Object receiver) {
    this.realm = realm;
    this.receiver = receiver;
    closure = realm.callbackClosure(fn);
    arity = closure == null ? 0 : closure.code.params().size();
    typed = closure != null && (receiver == UNDEFINED || closure.code.arrow());
  }

  /** fn(value, index, source), as array iteration calls it. */
  Object visit(Object value, long index, JsObject source) {
    OptimizedCode code = closure == null ? null : realm.callbackEntry(closure);
    if (code == null) return EMPTY;
    HostNumbers numbers;
    if (typed && arity <= 2 && value instanceof Double x && (numbers = code.hostNumbers(2)) != null)
      return realm.boxed(realm.callbackTyped(numbers, closure, x, index));
    int passed = Math.min(arity, 3);
    return realm.callFrameless(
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
    OptimizedCode code = closure == null ? null : realm.callbackEntry(closure);
    if (code == null) return EMPTY;
    HostNumbers numbers;
    if (typed
        && arity <= 2
        && accumulator instanceof Double x
        && value instanceof Double y
        && (numbers = code.hostNumbers(2)) != null)
      return realm.boxed(realm.callbackTyped(numbers, closure, x, y));
    int passed = Math.min(arity, 4);
    return realm.callFrameless(
        code,
        closure,
        receiver,
        passed,
        accumulator,
        value,
        passed > 2 ? Values.boxedNumber(index) : null,
        source);
  }

  /** The sign of fn(x, y) as a number, as sort compares, or DECLINED. */
  int compare(Object x, Object y) {
    OptimizedCode code = closure == null ? null : realm.callbackEntry(closure);
    if (code == null) return DECLINED;
    HostNumbers numbers;
    double order;
    if (typed
        && x instanceof Double a
        && y instanceof Double b
        && (numbers = code.hostNumbers(2)) != null) {
      order = realm.callbackTyped(numbers, closure, a, b);
      if (Double.doubleToRawLongBits(order) == RuntimeRealm.PASSED) order = number(realm.taken());
    } else order = number(realm.callFrameless(code, closure, receiver, 2, x, y, null, null));
    return (int) Math.signum(order);
  }
}
