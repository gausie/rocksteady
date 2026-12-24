package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;

import ie.gaus.rocksteady.internal.builtins.JsProxy;
import ie.gaus.rocksteady.internal.objects.JsObject;
import java.util.*;

/**
 * The object environment record of a with statement. An environment holds it in place of its cells,
 * so a name search asks the object through {@link #containsKey} and code that does not use with
 * pays nothing for it.
 *
 * <p>Each operation asks the object again, as the spec does: a property can appear or disappear
 * between the search for a name and its use. A reference that RESOLVE made keeps the environment,
 * so an assignment writes to this object even when the property went away in between.
 */
final class WithScope extends AbstractMap<String, BindingCell> {
  private final RuntimeRealm realm;
  final JsObject object;

  WithScope(RuntimeRealm realm, JsObject object) {
    this.realm = realm;
    this.object = object;
  }

  // HasBinding: the object has the property and its Symbol.unscopables does not hide it.
  @Override
  public boolean containsKey(Object key) {
    if (!object.has(key)) return false;
    Object hidden = realm.read(object, RuntimeRealm.unscopablesKey);
    return !(hidden instanceof JsObject list && truth(realm.read(list, key)));
  }

  // A cell for one lookup. Reads and writes through it ask the object again.
  @Override
  public BindingCell get(Object key) {
    return containsKey(key) ? new Binding((String) key) : null;
  }

  @Override
  public Set<Entry<String, BindingCell>> entrySet() {
    return Set.of();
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
    return realm.deleteProperty(object, name);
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
