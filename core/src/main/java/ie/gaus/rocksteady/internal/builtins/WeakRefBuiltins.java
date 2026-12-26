package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.tagKey;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.util.*;

public final class WeakRefBuiltins {
  /// The object that WeakRef makes. It does not keep its target alive.
  public static final class WeakTarget extends JsObject {
    public final java.lang.ref.WeakReference<Object> ref;

    public WeakTarget(RuntimeRealm realm, JsObject prototype, Object value) {
      super(realm, prototype);
      ref = new java.lang.ref.WeakReference<>(value);
    }
  }

  public static JsObject weakRefs(RuntimeRealm realm) {
    if (realm.weakRefPrototype != null) return realm.weakRefPrototype;
    JsObject proto = realm.weakRefPrototype = new JsObject(realm, realm.objectPrototype);
    Builtin ctor =
        new Builtin(
            realm,
            "WeakRef",
            1,
            (s, args) -> {
              throw new GuestException("TypeError", "WeakRef requires new");
            });
    realm.keptTargets = Collections.newSetFromMap(new IdentityHashMap<>());
    ctor.construct =
        (s, args) -> {
          Object value = arg(args, 0);
          if (!FinalizationRegistry.weakable(value))
            throw new GuestException("TypeError", "Invalid WeakRef target");
          realm.keptTargets.add(value);
          return new WeakTarget(realm, proto, value);
        };
    ctor.properties.put("prototype", proto);
    proto.properties.put("constructor", ctor);
    proto.setAttributes("constructor", PropertyAttributes.METHOD);
    proto.properties.put(tagKey, "WeakRef");
    proto.setAttributes(tagKey, PropertyAttributes.INFO);
    realm.method(
        proto,
        "deref",
        0,
        (s, args) -> {
          if (!(s instanceof WeakTarget target))
            throw new GuestException("TypeError", "Invalid WeakRef receiver");
          Object value = target.ref.get();
          if (value == null) return UNDEFINED;
          realm.keptTargets.add(value);
          return value;
        });
    realm.install("WeakRef", ctor);
    return proto;
  }
}
