package scriptajav;

import static scriptajav.Engine.*;

/** Realm-local built-in registration. Instance state stays on the engine object. */
final class Intrinsics {
  private Intrinsics() {}

  static Obj namespace(Realm realm, String name) {
    return installNamespace(new Obj(realm, realm.objectPrototype), name);
  }

  static Obj installNamespace(Obj namespace, String name) {
    Realm realm = namespace.owner;
    namespace.properties.put(realm.tagKey, name);
    namespace.setAttributes(realm.tagKey, Attributes.INFO);
    realm.install(name, namespace);
    return namespace;
  }

  static void constructor(Obj namespace, String name, Builtin constructor, Obj prototype) {
    define(namespace, name, constructor, Attributes.METHOD);
    link(constructor, prototype, Attributes.METHOD);
  }

  static void link(Builtin constructor, Obj prototype, Attributes attributes) {
    // Builtin already supplies the fixed prototype descriptor.
    constructor.properties.put("prototype", prototype);
    define(prototype, "constructor", constructor, attributes);
  }

  static void getter(Obj prototype, String name, NativeBody body) {
    define(
        prototype,
        name,
        new Accessor(new Builtin(prototype.owner, "get " + name, 0, body), null),
        Attributes.INFO);
  }

  static void define(Obj obj, Object key, Object value, Attributes attributes) {
    obj.properties.put(key, value);
    obj.setAttributes(key, attributes);
  }
}
