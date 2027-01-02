package ie.gaus.rocksteady.internal.builtins;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.ShapedMap;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.NativeBody;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;

/** Realm-local built-in registration. Instance state stays on the engine object. */
public final class Intrinsics {
  private Intrinsics() {}

  public static JsObject namespace(RuntimeRealm realm, String name) {
    // A shape lets a property site keep the slot of a method such as Math.sqrt. A hash table
    // sends each read to the search.
    JsObject namespace = new JsObject(realm, realm.objectPrototype, new ShapedMap());
    namespace.ownPut(realm.tagKey, name);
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
    constructor.ownPut("prototype", prototype);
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
    obj.ownPut(key, value);
    obj.setAttributes(key, attributes);
  }
}
