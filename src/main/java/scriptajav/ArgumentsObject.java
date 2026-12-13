package scriptajav;


final class ArgumentsObject extends JsObject {
  ArgumentsObject(Realm owner) {
    super(owner, owner.objectPrototype);
  }
}
