package rocksteady.internal.builtins;

import static rocksteady.Engine.UNDEFINED;
import static rocksteady.internal.runtime.RuntimeRealm.tagKey;
import static rocksteady.internal.runtime.Values.arg;

import java.util.*;
import rocksteady.internal.objects.JsObject;
import rocksteady.internal.objects.PropertyAttributes;
import rocksteady.internal.runtime.Functions.Builtin;
import rocksteady.internal.runtime.GuestException;
import rocksteady.internal.runtime.RuntimeRealm;
import rocksteady.internal.runtime.RuntimeRealm.WeakTarget;

public final class WeakRefBuiltins {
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
