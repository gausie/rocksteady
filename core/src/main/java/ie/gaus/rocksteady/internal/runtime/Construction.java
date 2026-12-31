package ie.gaus.rocksteady.internal.runtime;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.Shape;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import java.util.Arrays;

/// The receiver of a `new` call that runs without a frame. The frameless entry gets the new object
/// as its receiver. The realm keeps the object, the function and the depth of the call, so that a
/// frame that the call builds becomes a construction of the same object, as `prepareConstruction`
/// makes it. A wrapper object for each `new` call would cost an allocation.
public final class Construction {
  private Construction() {}

  /// The receiver for a call of this function with `new`, as `prepareConstruction` makes it. A call
  /// site uses this method only for a closure of the realm without initializers. The realm keeps
  /// the construction until [#finish] or [#abandon].
  ///
  /// @param fn the function to construct with
  /// @param realm the realm of the function
  /// @param depth the depth of the caller, one less than the depth of the call
  /// @return the receiver to give to the frameless entry
  public static Object begin(Object fn, RuntimeRealm realm, int depth) {
    Closure c = (Closure) fn;
    JsObject proto = c.ownPrototype();
    if (proto == null) proto = prototype(c, realm);
    var object = new JsObject(realm, proto, Shape.ROOT, c.constructedSize);
    if (realm.constructed != null) save(realm);
    realm.constructed = object;
    realm.constructedTarget = c;
    realm.constructedDepth = depth + 1;
    return object;
  }

  // The prototype that the general read finds. Out of line, so that begin stays small enough for
  // C2 to copy it into each site.
  private static JsObject prototype(Closure c, RuntimeRealm realm) {
    return realm.read(c, "prototype") instanceof JsObject o ? o : realm.objectPrototype;
  }

  // A construction runs inside another one. Its end gives the other one back.
  private static void save(RuntimeRealm realm) {
    int n = realm.constructions;
    Object[] saved = realm.savedConstructions;
    if (2 * n == saved.length) {
      saved = realm.savedConstructions = Arrays.copyOf(saved, Math.max(8, 4 * n));
      realm.savedDepths = Arrays.copyOf(realm.savedDepths, saved.length / 2);
    }
    saved[2 * n] = realm.constructed;
    saved[2 * n + 1] = realm.constructedTarget;
    realm.savedDepths[n] = realm.constructedDepth;
    realm.constructions = n + 1;
  }

  // The construction that the current one interrupted, or none. The realm does not keep the
  // object after its call.
  private static void end(RuntimeRealm realm) {
    int n = realm.constructions;
    if (n == 0) {
      realm.constructed = null;
      realm.constructedTarget = null;
      return;
    }
    Object[] saved = realm.savedConstructions;
    n--;
    realm.constructed = saved[2 * n];
    realm.constructedTarget = (Closure) saved[2 * n + 1];
    realm.constructedDepth = realm.savedDepths[n];
    saved[2 * n] = saved[2 * n + 1] = null;
    realm.constructions = n;
  }

  /// The result of the `new` call, from the result of the frameless entry. An object result
  /// replaces the new object, as at the end of a framed construction.
  ///
  /// @param result what the frameless entry returned
  /// @param object the receiver from [#begin(Object, RuntimeRealm, int)]
  /// @param fn the function of the construction
  /// @param realm the realm of the function
  /// @return the value of the `new` expression, or the marker the entry returned
  public static Object finish(Object result, Object object, Object fn, RuntimeRealm realm) {
    end(realm);
    if (result instanceof RuntimeRealm.Marker
        || result instanceof JsObject
        || result instanceof HostFunction
        || result instanceof GuestException) return result;
    ((Closure) fn).constructed((JsObject) object);
    return object;
  }

  /// Ends the construction when the frameless entry throws, and throws again.
  ///
  /// @param thrown what the entry threw
  /// @param fn the function of the construction
  /// @param realm the realm of the function
  /// @return never
  /// @throws Throwable the thrown value, always
  public static Object abandon(Throwable thrown, Object fn, RuntimeRealm realm) throws Throwable {
    end(realm);
    throw thrown;
  }
}
