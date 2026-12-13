package scriptajav.internal.builtins;

import static scriptajav.Engine.UNDEFINED;
import static scriptajav.internal.runtime.Values.arg;
import static scriptajav.internal.runtime.Values.string;

import java.util.*;
import scriptajav.internal.objects.JsObject;
import scriptajav.internal.objects.PropertyAccessor;
import scriptajav.internal.objects.PropertyAttributes;
import scriptajav.internal.objects.PropertyDescriptors;
import scriptajav.internal.runtime.Errors.ErrorConstructor;
import scriptajav.internal.runtime.Errors.ErrorValue;
import scriptajav.internal.runtime.Functions.Builtin;
import scriptajav.internal.runtime.GuestException;
import scriptajav.internal.runtime.RuntimeRealm;

public final class ErrorBuiltins {
  static void setIgnoringPrototype(
      RuntimeRealm realm, JsObject proto, JsObject target, Object key, Object value) {
    if (proto == target) throw new GuestException("TypeError", "Cannot set prototype property");
    if (target.owns(key)) ObjectBuiltins.assign(realm, target, key, value);
    else {
      JsObject descriptor = new JsObject(realm, null);
      PropertyDescriptors.describeNumber(realm, descriptor, value);
      PropertyDescriptors.define(realm, target, key, descriptor);
    }
  }

  public static void errors(RuntimeRealm realm) {
    if (realm.baseError != null) return;
    realm.baseError = new ErrorConstructor(realm, "Error", null);
    realm.install("Error", realm.baseError);
    realm.errorPrototypes = new HashMap<>();
    realm.errorPrototypes.put("Error", realm.baseError.proto);
    Builtin getStack =
        new Builtin(
            realm,
            "get stack",
            0,
            (s, a) -> realm.requireObject(s) instanceof ErrorValue e ? e.stack : UNDEFINED);
    Builtin setStack =
        new Builtin(
            realm,
            "set stack",
            1,
            (s, a) -> {
              JsObject target = realm.requireObject(s);
              if (!(arg(a, 0) instanceof String stack))
                throw new GuestException("TypeError", "Stack must be a string");
              setIgnoringPrototype(realm, realm.baseError.proto, target, "stack", stack);
              return UNDEFINED;
            });
    realm.baseError.proto.properties.put("stack", new PropertyAccessor(getStack, setStack));
    realm.baseError.proto.setAttributes("stack", PropertyAttributes.INFO);
    realm.method(
        realm.baseError,
        "isError",
        1,
        (s, a) -> arg(a, 0) instanceof ErrorValue || arg(a, 0) instanceof GuestException);
    realm.method(
        realm.baseError.proto,
        "toString",
        0,
        (s, a) -> {
          if (s instanceof GuestException error) return error.getMessage();
          JsObject obj = realm.requireObject(s);
          Object name = realm.read(obj, "name");
          String n = name == UNDEFINED ? "Error" : string(name);
          Object message = realm.read(obj, "message");
          String m = message == UNDEFINED ? "" : string(message);
          return n.isEmpty() ? m : m.isEmpty() ? n : n + ": " + m;
        });
    for (String name :
        List.of(
            "ReferenceError",
            "SyntaxError",
            "TypeError",
            "RangeError",
            "EvalError",
            "URIError",
            "SuppressedError")) {
      var ctor = new ErrorConstructor(realm, name, realm.baseError);
      realm.errorPrototypes.put(name, ctor.proto);
      realm.install(name, ctor);
      if (name.equals("TypeError")) realm.typeErrorConstructor = ctor;
      if (name.equals("SuppressedError")) realm.suppressedError = ctor;
    }
  }
}
