package rocksteady.internal.objects;

import rocksteady.internal.runtime.RuntimeRealm;

public final class ArgumentsObject extends JsObject {
  public ArgumentsObject(RuntimeRealm owner) {
    super(owner, owner.objectPrototype);
  }
}
