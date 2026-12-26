package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.tagKey;

import ie.gaus.rocksteady.internal.binary.TypedArray;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.util.function.Supplier;

/// The iterators of strings, regular expression matches and arrays.
public final class IntrinsicIterators {
  private IntrinsicIterators() {}

  private static final class TextIterator extends JsObject {
    final boolean matches;
    final Supplier<JsObject> advance;

    TextIterator(RuntimeRealm r, JsObject proto, boolean matches, Supplier<JsObject> advance) {
      super(r, proto);
      this.matches = matches;
      this.advance = advance;
    }
  }

  public static JsObject textIterator(
      RuntimeRealm realm, boolean matches, Supplier<JsObject> advance) {
    JsObject proto = matches ? realm.regexpIteratorPrototype : realm.stringIteratorPrototype;
    if (proto == null) {
      proto = new JsObject(realm, realm.iterators());
      proto.properties.put(tagKey, matches ? "RegExp String Iterator" : "String Iterator");
      proto.setAttributes(tagKey, PropertyAttributes.INFO);
      realm.method(
          proto,
          "next",
          0,
          (self, a) -> {
            if (!(self instanceof TextIterator it) || it.matches != matches)
              throw new GuestException("TypeError", "Invalid iterator receiver");
            return it.advance.get();
          });
      if (matches) realm.regexpIteratorPrototype = proto;
      else realm.stringIteratorPrototype = proto;
    }
    return new TextIterator(realm, proto, matches, advance);
  }

  private static final class ArrayIterator extends JsObject {
    final JsObject source;
    final String kind;
    long index;

    ArrayIterator(RuntimeRealm realm, JsObject source, String kind) {
      super(realm, realm.arrayIteratorPrototype);
      this.source = source;
      this.kind = kind;
    }

    JsObject advance() {
      RuntimeRealm realm = owner;
      if (index >= 0 && source instanceof TypedArray typed) typed.check();
      long i = index;
      if (i < 0 || i >= (source instanceof TypedArray t ? t.count() : realm.lengthOf(source))) {
        index = -1;
        return realm.iteration(UNDEFINED, true);
      }
      index = i + 1;
      if (kind.equals("keys")) return realm.iteration((double) i, false);
      Object value = realm.read(source, Values.integerString(i));
      return realm.iteration(
          kind.equals("entries") ? realm.elements(new Object[] {(double) i, value}) : value, false);
    }
  }

  public static JsObject arrayIterator(RuntimeRealm realm, Object self, String kind) {
    if (realm.arrayIteratorPrototype == null) {
      JsObject proto = realm.arrayIteratorPrototype = new JsObject(realm, realm.iterators());
      proto.properties.put(tagKey, "Array Iterator");
      proto.setAttributes(tagKey, PropertyAttributes.INFO);
      realm.method(
          proto,
          "next",
          0,
          (receiver, args) -> {
            if (!(receiver instanceof ArrayIterator it))
              throw new GuestException("TypeError", "Expected array iterator");
            return it.advance();
          });
      realm.arrayIteratorNext = proto.properties.get("next");
    }
    return new ArrayIterator(realm, realm.box(self), kind);
  }
}
