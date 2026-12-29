package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;

import ie.gaus.rocksteady.internal.builtins.JsProxy;
import ie.gaus.rocksteady.internal.objects.JsObject;

/**
 * The object environment record of a with statement. The environment of the statement keeps it in
 * {@code Environment.with}, and a name search asks the object through {@link #has}. Code that does
 * not use with does not pay for it.
 *
 * <p>Each operation asks the object again, as the spec does: a property can appear or disappear
 * between the search for a name and its use. A reference that RESOLVE made keeps the environment.
 * Thus an assignment writes to this object also when the property disappeared in between.
 */
final class WithScope {
  private final RuntimeRealm realm;
  final JsObject object;

  WithScope(RuntimeRealm realm, JsObject object) {
    this.realm = realm;
    this.object = object;
  }

  // HasBinding: the object has the property and its Symbol.unscopables does not hide it.
  boolean has(Object key) {
    if (!object.has(key)) return false;
    Object hidden = realm.read(object, RuntimeRealm.unscopablesKey);
    return !(hidden instanceof JsObject list && truth(realm.read(list, key)));
  }

  // A cell for one lookup, or null. Reads and writes through the cell ask the object again.
  BindingCell binding(String name) {
    return has(name) ? new Binding(name) : null;
  }

  /** GetBindingValue. */
  Object value(String name, boolean strict) {
    if (object.has(name)) return realm.read(object, name);
    if (strict) throw new GuestException("ReferenceError", "Unknown " + name);
    return UNDEFINED;
  }

  /** SetMutableBinding. */
  void set(String name, Object value, boolean strict) {
    if (!object.has(name) && strict) throw new GuestException("ReferenceError", "Unknown " + name);
    if (!JsProxy.put(realm, object, name, value, object) && strict)
      throw new GuestException("TypeError", "Read-only property");
  }

  /** DeleteBinding. */
  boolean delete(String name) {
    return ObjectOps.deleteProperty(realm, object, name);
  }

  private final class Binding extends BindingCell {
    private final String name;

    Binding(String name) {
      super(false, UNDEFINED);
      this.name = name;
    }

    // Plain reads in sloppy code. The compiler sends strict reads through GET_RESOLVED.
    @Override
    public Object get() {
      return value(name, false);
    }

    @Override
    public void set(Object next, boolean strict) {
      WithScope.this.set(name, next, strict);
    }
  }
}
