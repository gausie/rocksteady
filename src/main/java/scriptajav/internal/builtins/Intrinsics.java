package scriptajav.internal.builtins;

import scriptajav.internal.objects.JsObject;
import scriptajav.internal.objects.PropertyAccessor;
import scriptajav.internal.objects.PropertyAttributes;
import scriptajav.internal.runtime.Functions.Builtin;
import scriptajav.internal.runtime.Functions.NativeBody;
import scriptajav.internal.runtime.RuntimeRealm;

/** Realm-local built-in registration. Instance state stays on the engine object. */
public final class Intrinsics {
  private Intrinsics() {}

  public static JsObject namespace(RuntimeRealm realm, String name) {
    JsObject namespace = new JsObject(realm, realm.objectPrototype);
    namespace.properties.put(realm.tagKey, name);
    namespace.setAttributes(realm.tagKey, PropertyAttributes.INFO);
    realm.install(name, namespace);
    return namespace;
  }

  public static void constructor(
      JsObject namespace, String name, Builtin constructor, JsObject prototype) {
    define(namespace, name, constructor, PropertyAttributes.METHOD);
    link(constructor, prototype, PropertyAttributes.METHOD);
  }

  public static void link(Builtin constructor, JsObject prototype, PropertyAttributes attributes) {
    // Builtin already supplies the fixed prototype descriptor.
    constructor.properties.put("prototype", prototype);
    define(prototype, "constructor", constructor, attributes);
  }

  public static void getter(JsObject prototype, String name, NativeBody body) {
    define(
        prototype,
        name,
        new PropertyAccessor(new Builtin(prototype.owner, "get " + name, 0, body), null),
        PropertyAttributes.INFO);
  }

  public static void define(JsObject obj, Object key, Object value, PropertyAttributes attributes) {
    obj.properties.put(key, value);
    obj.setAttributes(key, attributes);
  }
}
