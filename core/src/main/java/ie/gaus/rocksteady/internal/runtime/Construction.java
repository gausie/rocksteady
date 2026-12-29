package ie.gaus.rocksteady.internal.runtime;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.ShapedMap;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;

/// The receiver of a `new` call that runs without a frame. The frameless entry gives the object to
/// `this`. If the call builds a frame, the frame becomes a construction of the same object, as
/// `prepareConstruction` makes it.
public final class Construction {
  final JsObject object;
  final Closure target;

  private Construction(JsObject object, Closure target) {
    this.object = object;
    this.target = target;
  }

  /// The receiver for a call of this function with `new`, as `prepareConstruction` makes it. A call
  /// site uses this method only for a closure of the realm without initializers.
  ///
  /// @param fn the function to construct with
  /// @param realm the realm of the function
  /// @return the receiver to give to the frameless entry
  public static Object begin(Object fn, RuntimeRealm realm) {
    Closure c = (Closure) fn;
    JsObject proto = c.ownPrototype();
    if (proto == null) proto = prototype(c, realm);
    return new Construction(new JsObject(realm, proto, new ShapedMap(c.constructedSize)), c);
  }

  // The prototype that the general read finds. Out of line, so that begin stays small enough for
  // C2 to copy it into each site.
  private static JsObject prototype(Closure c, RuntimeRealm realm) {
    return realm.read(c, "prototype") instanceof JsObject o ? o : realm.objectPrototype;
  }

  /// The result of the `new` call, from the result of the frameless entry. An object result
  /// replaces the new object, as at the end of a framed construction.
  ///
  /// @param result what the frameless entry returned
  /// @param construction the receiver from [#begin(Object, RuntimeRealm)]
  /// @return the value of the `new` expression, or the marker the entry returned
  public static Object finish(Object result, Object construction) {
    if (result instanceof RuntimeRealm.Marker
        || result instanceof JsObject
        || result instanceof HostFunction
        || result instanceof GuestException) return result;
    var done = (Construction) construction;
    done.target.constructed(done.object);
    return done.object;
  }

  static Object receiver(Object receiver) {
    return receiver instanceof Construction c ? c.object : receiver;
  }
}
