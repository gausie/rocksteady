package ie.gaus.rocksteady.internal.builtins;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Values;

/// A primitive value in an object: a String, Number, Boolean, BigInt or Symbol object.
public final class Box extends JsObject {
  public final Object value;

  public Box(RuntimeRealm realm, JsObject proto, Object value) {
    super(realm, proto);
    this.value = value;
    if (value instanceof String text) {
      properties.put("length", (double) text.length());
      setAttributes("length", PropertyAttributes.FIXED);
      for (int i = 0; i < text.length(); i++) {
        realm.tick();
        String key = Values.integerString(i);
        properties.put(key, String.valueOf(text.charAt(i)));
        setAttributes(key, new PropertyAttributes(false, true, false));
      }
    }
  }
}
