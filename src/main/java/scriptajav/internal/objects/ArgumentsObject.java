package scriptajav.internal.objects;

import scriptajav.internal.runtime.RuntimeRealm;

public final class ArgumentsObject extends JsObject {
  public ArgumentsObject(RuntimeRealm owner) {
    super(owner, owner.objectPrototype);
  }
}
