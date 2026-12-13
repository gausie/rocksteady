package scriptajav;

import static scriptajav.BinaryData.type;
import static scriptajav.Engine.UNDEFINED;
import static scriptajav.Engine.display;
import static scriptajav.JsObject.index;
import static scriptajav.Values.number;

import java.nio.ByteOrder;
import java.util.*;

final class TypedArray extends DataView {
  final ElementType kind;

  TypedArray(Realm r, JsObject proto, ElementType kind, ArrayBuffer buffer, int offset, int size) {
    super(r, proto, buffer, offset, size);
    this.kind = kind;
  }

  int count() {
    return valid() ? size() / kind.bytes : 0;
  }

  boolean indexed(Object key) {
    if (!(key instanceof String s) || s.isEmpty()) return false;
    if (index(s) >= 0
        || s.equals("-0")
        || s.equals("NaN")
        || s.equals("Infinity")
        || s.equals("-Infinity")) return true;
    if (!Character.isDigit(s.charAt(0)) && s.charAt(0) != '-') return false;
    double n = number(s);
    return Double.isFinite(n) && display(n).equals(s);
  }

  boolean validIndex(Object key) {
    long i = index(key);
    return i >= 0 && i < count();
  }

  JsObject describe(Object key) {
    JsObject desc = new JsObject(owner, owner.objectPrototype);
    PropertyDescriptors.describeNumber(owner, desc, get(key));
    if (buffer.immutable) {
      desc.write("configurable", false);
      desc.write("writable", false);
    }
    return desc;
  }

  @Override
  Object get(Object key) {
    if (!indexed(key)) return super.get(key);
    long i = index(key);
    return i >= 0 && i < count() ? readIndex((int) i) : UNDEFINED;
  }

  // Callers check the current view length immediately before this load.
  Object readIndex(int index) {
    return kind.load(
        buffer.access(ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN),
        offset + index * kind.bytes);
  }

  @Override
  boolean has(Object key) {
    return indexed(key) ? validIndex(key) : super.has(key);
  }

  @Override
  boolean enumerable(Object key) {
    return indexed(key) ? validIndex(key) : super.enumerable(key);
  }

  @Override
  List<String> ownNames() {
    List<String> result = new ArrayList<>();
    for (int i = 0; i < count(); i++) {
      owner.tick();
      result.add(Integer.toString(i));
    }
    result.addAll(super.ownNames());
    return result;
  }

  @Override
  void write(Object key, Object v) {
    if (!indexed(key)) {
      super.write(key, v);
      return;
    }
    if (buffer.immutable) throw type();
    long bits = kind.encode(v);
    if (validIndex(key))
      kind.store(
          buffer.access(ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN),
          offset + (int) index(key) * kind.bytes,
          bits);
  }
}
