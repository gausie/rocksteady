package ie.gaus.rocksteady.internal.modules;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;

/// The object that an import of a module source gives.
public final class ModuleSourceObject extends JsObject {
  public ModuleSourceObject(RuntimeRealm realm) {
    super(realm, realm.moduleSourcePrototype);
  }
}
