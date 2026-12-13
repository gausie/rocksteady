package scriptajav;

import static scriptajav.Engine.UNDEFINED;

import java.util.*;

/** Exposes live exports and triggers evaluation for deferred imports. */
final class ModuleNamespace extends JsObject {
  private final Realm realm;
  private final ModuleInstance deferred;

  ModuleNamespace(Realm realm, ModuleInstance deferred) {
    super(realm, null);
    this.realm = realm;
    this.deferred = deferred;
  }

  void observe(Object key) {
    if (deferred == null || !(key instanceof String name) || name.equals("then")) return;
    if (!deferred.evaluated && !deferred.ready(new HashSet<>()))
      throw new JsException("TypeError", "Module cannot be evaluated synchronously");
    if (!deferred.evaluated)
      realm.boundary(
          () -> {
            deferred.evaluateModule();
            return UNDEFINED;
          });
  }

  @Override
  PropertyAttributes attributes(Object key) {
    observe(key);
    return super.attributes(key);
  }

  @Override
  boolean enumerable(Object key) {
    return owns(key) && attributes(key).enumerable();
  }

  @Override
  List<String> ownNames() {
    observe("");
    // Namespace keys were inserted in export-name order, including numeric strings.
    List<String> names = new ArrayList<>();
    for (Object key : properties.keySet()) if (key instanceof String name) names.add(name);
    return names;
  }

  @Override
  boolean owns(Object key) {
    observe(key);
    if (properties.get(key) instanceof BindingCell cell) cell.get();
    return super.owns(key);
  }

  @Override
  boolean writable(Object key) {
    return false;
  }
}
