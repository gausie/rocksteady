package ie.gaus.rocksteady.internal.objects;

import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;

public final class ArgumentsObject extends JsObject {
  public ArgumentsObject(RuntimeRealm owner) {
    super(owner, owner.objectPrototype);
  }
}
