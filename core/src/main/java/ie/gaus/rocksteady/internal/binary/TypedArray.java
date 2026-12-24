package ie.gaus.rocksteady.internal.binary;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.Engine.display;
import static ie.gaus.rocksteady.internal.binary.BinaryData.type;
import static ie.gaus.rocksteady.internal.objects.JsObject.index;
import static ie.gaus.rocksteady.internal.runtime.Values.number;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyDescriptors;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.nio.ByteOrder;
import java.util.*;

public final class TypedArray extends DataView {
  final ElementType kind;

  TypedArray(
      RuntimeRealm r, JsObject proto, ElementType kind, ArrayBuffer buffer, int offset, int size) {
    super(r, proto, buffer, offset, size);
    this.kind = kind;
  }

  public int count() {
    return valid() ? size() / kind.bytes : 0;
  }

  public boolean indexed(Object key) {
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

  public boolean validIndex(Object key) {
    long i = index(key);
    return i >= 0 && i < count();
  }

  public JsObject describe(Object key) {
    JsObject desc = new JsObject(owner, owner.objectPrototype);
    PropertyDescriptors.describeNumber(owner, desc, get(key));
    if (buffer.immutable) {
      desc.write("configurable", false);
      desc.write("writable", false);
    }
    return desc;
  }

  @Override
  public Object get(Object key) {
    if (!indexed(key)) return super.get(key);
    long i = index(key);
    return i >= 0 && i < count() ? readIndex((int) i) : UNDEFINED;
  }

  // Callers check the current view length immediately before this load.
  public Object readIndex(int index) {
    if (!kind.big())
      return Values.boxedNumber(kind.element(buffer.data(), offset + index * kind.bytes));
    return kind.load(
        buffer.access(ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN),
        offset + index * kind.bytes);
  }

  /// Whether the elements are numbers, not BigInt values.
  public boolean numeric() {
    return !kind.big();
  }

  /// Writes a number at an index below the current count, in a buffer that is not immutable. The
  /// typed array must be [#numeric()].
  public void storeIndex(int index, double n) {
    kind.element(buffer.data(), offset + index * kind.bytes, n);
  }

  @Override
  public boolean has(Object key) {
    return indexed(key) ? validIndex(key) : super.has(key);
  }

  @Override
  public boolean enumerable(Object key) {
    return indexed(key) ? validIndex(key) : super.enumerable(key);
  }

  @Override
  public List<String> ownNames() {
    List<String> result = new ArrayList<>();
    for (int i = 0; i < count(); i++) {
      owner.tick();
      result.add(Integer.toString(i));
    }
    result.addAll(super.ownNames());
    return result;
  }

  @Override
  public void write(Object key, Object v) {
    if (!indexed(key)) {
      super.write(key, v);
      return;
    }
    if (!store(key, v)) throw type();
  }

  // Writes an element. False for an immutable buffer, which fails without converting the value.
  public boolean store(Object key, Object v) {
    if (buffer.immutable) return false;
    long bits = kind.encode(v);
    if (validIndex(key))
      kind.store(
          buffer.access(ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN),
          offset + (int) index(key) * kind.bytes,
          bits);
    return true;
  }
}
