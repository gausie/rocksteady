package ie.gaus.rocksteady.internal.modules;

import static ie.gaus.rocksteady.Engine.UNDEFINED;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.runtime.BindingCell;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.util.*;

/** Exposes live exports and triggers evaluation for deferred imports. */
public final class ModuleNamespace extends JsObject {
  private final RuntimeRealm realm;
  private final ModuleInstance deferred;

  ModuleNamespace(RuntimeRealm realm, ModuleInstance deferred) {
    super(realm, null);
    this.realm = realm;
    this.deferred = deferred;
  }

  public void observe(Object key) {
    if (deferred == null || !(key instanceof String name) || name.equals("then")) return;
    if (!deferred.evaluated && !deferred.ready(new HashSet<>()))
      throw new GuestException("TypeError", "Module cannot be evaluated synchronously");
    if (!deferred.evaluated)
      realm.boundary(
          () -> {
            deferred.evaluateModule();
            return UNDEFINED;
          });
  }

  @Override
  public PropertyAttributes attributes(Object key) {
    observe(key);
    return super.attributes(key);
  }

  @Override
  public boolean enumerable(Object key) {
    return owns(key) && attributes(key).enumerable();
  }

  @Override
  public List<String> ownNames() {
    observe("");
    // Namespace keys were inserted in export-name order, including numeric strings.
    List<String> names = new ArrayList<>();
    for (Object key : properties.keySet()) if (key instanceof String name) names.add(name);
    return names;
  }

  @Override
  public boolean owns(Object key) {
    observe(key);
    if (properties.get(key) instanceof BindingCell cell) cell.get();
    return super.owns(key);
  }

  @Override
  public boolean writable(Object key) {
    return false;
  }
}
