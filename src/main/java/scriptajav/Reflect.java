package scriptajav;

import static scriptajav.JsProxy.args;
import static scriptajav.JsProxy.define;
import static scriptajav.JsProxy.delete;
import static scriptajav.JsProxy.desc;
import static scriptajav.JsProxy.extensions;
import static scriptajav.JsProxy.invalid;
import static scriptajav.JsProxy.keys;
import static scriptajav.JsProxy.proto;
import static scriptajav.JsProxy.put;
import static scriptajav.JsProxy.read;
import static scriptajav.JsProxy.setProto;
import static scriptajav.Values.arg;
import static scriptajav.Values.propertyKey;
import static scriptajav.Values.typeOf;

import java.util.*;

final class Reflect {
  static void install(Realm r) {
    JsObject reflect = new JsObject(r, r.objectPrototype);
    r.install("Reflect", reflect);
    reflect.properties.put(r.tagKey, "Reflect");
    reflect.setAttributes(r.tagKey, PropertyAttributes.INFO);
    for (String name :
        List.of(
            "apply",
            "construct",
            "get",
            "set",
            "has",
            "getPrototypeOf",
            "setPrototypeOf",
            "isExtensible",
            "preventExtensions",
            "defineProperty",
            "deleteProperty",
            "ownKeys",
            "getOwnPropertyDescriptor")) {
      int n =
          switch (name) {
            case "apply", "defineProperty", "set" -> 3;
            case "getPrototypeOf", "isExtensible", "preventExtensions", "ownKeys" -> 1;
            default -> 2;
          };
      r.method(
          reflect,
          name,
          n,
          (s, a) -> {
            Object v = arg(a, 0), key = arg(a, 1), value = arg(a, 2);
            if (name.equals("apply")) {
              if (!typeOf(v).equals("function")) throw invalid();
              return r.invokeCallback(v, key, args(r, value));
            }
            JsObject o = r.requireObject(v);
            return switch (name) {
              case "construct" -> {
                if (!r.constructor(o)) throw invalid();
                JsObject nt = a.length > 2 ? r.requireObject(value) : o;
                if (!r.constructor(nt)) throw invalid();
                yield r.constructReflect(o, args(r, key), nt);
              }
              case "get" -> read(r, o, propertyKey(key), a.length > 2 ? value : o);
              case "set" -> put(r, o, propertyKey(key), value, a.length > 3 ? a[3] : o);
              case "has" -> o.has(propertyKey(key));
              case "getPrototypeOf" -> proto(o);
              case "setPrototypeOf" -> setProto(o, key);
              case "isExtensible", "preventExtensions" ->
                  extensions(o, name.equals("preventExtensions"));
              case "ownKeys" -> r.elements(keys(o).toArray());
              case "getOwnPropertyDescriptor" -> desc(o, propertyKey(key));
              case "deleteProperty" -> delete(o, propertyKey(key));
              case "defineProperty" -> define(r, o, propertyKey(key), r.requireObject(value));
              default -> throw invalid();
            };
          });
    }
  }
}
