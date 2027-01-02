package ie.gaus.rocksteady.internal.binary;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.binary.BinaryData.MAX;
import static ie.gaus.rocksteady.internal.binary.BinaryData.NUMERIC_SORT;
import static ie.gaus.rocksteady.internal.binary.BinaryData.indexOf;
import static ie.gaus.rocksteady.internal.binary.BinaryData.range;
import static ie.gaus.rocksteady.internal.binary.BinaryData.type;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.integer;
import static ie.gaus.rocksteady.internal.runtime.Values.relative;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.internal.builtins.ArrayBuiltins;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.ShapedMap;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.NativeBody;
import ie.gaus.rocksteady.internal.runtime.Functions.TargetConstructor;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;

public final class TypedArrayBuiltins {
  public static JsObject prototypeFor(BinaryData binary, JsObject o) {
    if (o instanceof TypedArray t) return binary.prototypes.get(t.kind);

    return binary.viewProto;
  }

  static TypedArray allocate(BinaryData binary, ElementType kind, long length) {
    if (length < 0 || length > MAX / kind.bytes) throw range();
    int n = (int) length * kind.bytes;
    return new TypedArray(
        binary.r,
        binary.prototypes.get(kind),
        kind,
        new ArrayBuffer(binary.r, binary.bufferProto, n, -1, false),
        0,
        n);
  }

  static TypedArray copy(BinaryData binary, ElementType kind, JsObject src) {
    long n = src instanceof TypedArray typed ? typed.count() : binary.r.lengthOf(src);
    TypedArray out = allocate(binary, kind, n);
    // Elements of a typed array are plain numbers, so a copy of them runs no guest code and needs
    // no keys. Each element still takes its step.
    if (src instanceof TypedArray typed && typed.numeric() && out.numeric()) {
      for (int i = 0; i < n; i++) {
        binary.r.tick();
        out.storeIndex(
            i, typed.kind.element(typed.buffer.data(), typed.offset + i * typed.kind.bytes));
      }
      return out;
    }
    for (int i = 0; i < n; i++) {
      binary.r.tick();
      String k = Integer.toString(i);
      out.write(k, binary.r.read(src, k));
    }
    return out;
  }

  static TypedArray make(BinaryData binary, ElementType kind, Object[] args) {
    Object first = arg(args, 0);
    if (first instanceof ArrayBuffer b) {
      int offset = indexOf(arg(args, 1));
      if (offset % kind.bytes != 0) throw range();
      int n = arg(args, 2) == UNDEFINED ? -1 : indexOf(args[2]) * kind.bytes;
      b.check();
      if (n < 0 && b.maximum < 0) {
        n = b.size() - offset;
        if (n < 0 || n % kind.bytes != 0) throw range();
      }
      return new TypedArray(binary.r, binary.prototypes.get(kind), kind, b, offset, n);
    }
    if (first instanceof TypedArray src) {
      src.check();
      if (src.kind.big() != kind.big()) throw type();
      return copy(binary, kind, src);
    }
    if (first instanceof JsObject obj)
      return from(binary, binary.intrinsicConstructors.get(kind), new Object[] {obj}, false);
    return allocate(binary, kind, indexOf(first));
  }

  static TypedArray create(BinaryData binary, JsObject c, long n) {
    ElementType k = binary.constructors.get(c);
    if (k != null) return allocate(binary, k, n);
    if (!(binary.r.constructReflect(c, new Object[] {(double) n}, c) instanceof TypedArray t))
      throw type();
    t.check();
    if (t.count() < n || t.buffer.immutable) throw type();
    return t;
  }

  static TypedArray from(BinaryData binary, Object self, Object[] args, boolean of) {
    JsObject c = binary.r.requireObject(self);
    if (!binary.r.constructor(c)) throw type();
    Object mapper = of ? UNDEFINED : arg(args, 1);
    if (mapper != UNDEFINED && !typeOf(mapper).equals("function")) throw type();
    JsObject source = null;
    List<Object> values = null;
    long n = args.length;
    if (!of) {
      Object input = arg(args, 0);
      source = binary.r.box(input);
      Object method = binary.r.read(source, binary.r.iteratorKey);
      if (method == null || method == UNDEFINED) n = binary.r.lengthOf(source);
      else {
        values = new ArrayList<>();
        if (binary.r.intrinsicArrayIteration(source, method)) {
          for (long i = 0; i < binary.r.lengthOf(source); i++) {
            binary.r.tick();
            values.add(binary.r.read(source, Long.toString(i)));
          }
        } else {
          JsObject it = binary.r.requireObject(binary.r.invokeCallback(method, input));
          Object next = binary.r.read(it, "next");
          while (true) {
            binary.r.tick();
            JsObject item = binary.r.requireObject(binary.r.invokeCallback(next, it));
            if (truth(binary.r.read(item, "done"))) break;
            values.add(binary.r.read(item, "value"));
          }
        }
        n = values.size();
      }
    }
    TypedArray out = create(binary, c, n);
    for (int i = 0; i < n; i++) {
      binary.r.tick();
      String key = Integer.toString(i);
      Object value = of ? args[i] : values == null ? binary.r.read(source, key) : values.get(i);
      if (mapper != UNDEFINED)
        value = binary.r.invokeCallback(mapper, arg(args, 2), value, (double) i);
      out.write(key, value);
    }
    return out;
  }

  static TypedArray fill(BinaryData binary, TypedArray t, Object[] args) {
    int n = t.count();
    long bits = t.kind.encode(arg(args, 0));
    int start = relative(arg(args, 1), n),
        end = arg(args, 2) == UNDEFINED ? n : relative(args[2], n);
    t.check();
    end = Math.min(end, t.count());
    ByteBuffer data = t.buffer.access(ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN);
    for (int i = start; i < end; i++) {
      binary.r.tick();
      t.kind.store(data, t.offset + i * t.kind.bytes, bits);
    }
    return t;
  }

  static TypedArray withValue(BinaryData binary, TypedArray t, Object[] args) {
    int n = t.count(), index = integer(arg(args, 0));
    if (index < 0) index += n;
    long bits = t.kind.encode(arg(args, 1));
    if (index < 0 || index >= t.count()) throw range();
    TypedArray out = allocate(binary, t.kind, n);
    int count = Math.min(n, t.count());
    System.arraycopy(t.buffer.data(), t.offset, out.buffer.data(), 0, count * t.kind.bytes);
    if (index < n)
      t.kind.store(
          out.buffer.access(ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN),
          index * t.kind.bytes,
          bits);
    for (int i = count; i < n; i++) out.write(Integer.toString(i), UNDEFINED);
    return out;
  }

  static TypedArray copyWithin(BinaryData binary, TypedArray t, Object[] args) {
    int n = t.count(), to = relative(arg(args, 0), n), start = relative(arg(args, 1), n);
    int end = arg(args, 2) == UNDEFINED ? n : relative(args[2], n);
    if (Math.min(end - start, n - to) > 0) {
      t.check();
      n = Math.min(n, t.count());
      int count = Math.min(Math.min(end, n) - start, n - to), width = t.kind.bytes;
      if (count > 0)
        System.arraycopy(
            t.buffer.data(),
            t.offset + start * width,
            t.buffer.data(),
            t.offset + to * width,
            count * width);
    }
    return t;
  }

  static TypedArray species(BinaryData binary, TypedArray source, Object... args) {
    Object c = binary.r.read(source, "constructor");
    if (c == UNDEFINED) return make(binary, source.kind, args);
    Object species = binary.r.read(binary.r.requireObject(c), binary.r.speciesKey);
    if (species == UNDEFINED || species == null || binary.constructors.get(species) == source.kind)
      return make(binary, source.kind, args);
    JsObject ctor = binary.r.requireObject(species);
    if (!binary.r.constructor(ctor)
        || !(binary.r.constructReflect(ctor, args, ctor) instanceof TypedArray out)
        || out.kind.big() != source.kind.big()) throw type();
    out.check();
    if (args.length == 1 && (out.buffer.immutable || out.count() < (double) args[0])) throw type();
    return out;
  }

  static TypedArray transform(BinaryData binary, TypedArray t, String name, Object[] args) {
    int length = t.count();
    if (name.equals("slice")) {
      int start = relative(arg(args, 0), length),
          end = arg(args, 1) == UNDEFINED ? length : relative(args[1], length);
      int size = Math.max(0, end - start);
      TypedArray out = species(binary, t, (double) size);
      if (out.buffer.immutable) throw type();
      if (size == 0) return out;
      t.check();
      size = Math.min(size, t.count() - start);
      if (out.kind == t.kind && size > 0) {
        int base = t.offset + start * t.kind.bytes, bytes = size * t.kind.bytes;
        if (t.buffer.data() == out.buffer.data()
            && out.offset > base
            && out.offset < base + bytes) {
          // TypedArray.slice reads each byte after earlier writes to a species-provided view.
          for (int i = 0; i < bytes; i++)
            out.buffer.data()[out.offset + i] = t.buffer.data()[base + i];
        } else System.arraycopy(t.buffer.data(), base, out.buffer.data(), out.offset, bytes);
      } else
        for (int i = 0; i < size; i++) {
          binary.r.tick();
          out.write(Integer.toString(i), t.get(Integer.toString(i + start)));
        }
      return out;
    }
    Object callback = arg(args, 0), receiver = arg(args, 1);
    if (!typeOf(callback).equals("function")) throw type();
    boolean map = name.equals("map");
    TypedArray out = map ? species(binary, t, (double) length) : null;
    List<Object> kept = map ? null : new ArrayList<>();
    for (int i = 0; i < length; i++) {
      binary.r.tick();
      String key = Integer.toString(i);
      Object value = t.get(key);
      Object result = binary.r.invokeCallback(callback, receiver, value, (double) i, t);
      if (map) out.write(key, result);
      else if (truth(result)) kept.add(value);
    }
    if (!map) {
      out = species(binary, t, (double) kept.size());
      for (int i = 0; i < kept.size(); i++) {
        binary.r.tick();
        out.write(Integer.toString(i), kept.get(i));
      }
    }
    return out;
  }

  /// The body of the `length` getter. Property sites compare with it to know that a read of
  /// `length` gives the count without a call.
  public static final NativeBody LENGTH =
      (s, a) -> (double) ((TypedArray) DataViewBuiltins.view(null, s, true)).count();

  static void typedArrays(BinaryData binary) {
    Builtin base =
        binary.constructor(
            "TypedArray",
            0,
            binary.typedProto,
            (s, a) -> {
              throw type();
            });
    binary.getter(base, binary.r.speciesKey, (s, a) -> s);
    DataViewBuiltins.accessors(binary, binary.typedProto, true);
    binary.getter(
        binary.typedProto,
        binary.r.tagKey,
        (s, a) -> s instanceof TypedArray t ? t.kind + "Array" : UNDEFINED);
    binary.getter(binary.typedProto, "length", LENGTH);
    for (ElementType k : ElementType.values()) {
      JsObject proto = new JsObject(binary.r, binary.typedProto, new ShapedMap());
      binary.prototypes.put(k, proto);
      Builtin ctor =
          binary.constructor(
              k + "Array",
              3,
              proto,
              (TargetConstructor)
                  (s, a) -> {
                    if (!(s instanceof JsObject target) || binary.constructors.get(target) == k)
                      return make(binary, k, a);
                    int length = arg(a, 0) instanceof JsObject ? -1 : indexOf(arg(a, 0));
                    JsObject selected =
                        binary.r.read(target, "prototype") instanceof JsObject custom
                            ? custom
                            : RuntimeRealm.functionRealm(target).binaryData().prototypes.get(k);
                    TypedArray result =
                        length < 0 ? make(binary, k, a) : allocate(binary, k, length);
                    result.prototype = selected;
                    return result;
                  });
      ctor.prototype = base;
      binary.constructors.put(ctor, k);
      binary.intrinsicConstructors.put(k, ctor);
      if (k == ElementType.Uint8) ByteCodecs.codecs(binary, ctor, proto);
      for (JsObject obj : List.of(proto, ctor)) {
        obj.ownPut("BYTES_PER_ELEMENT", (double) k.bytes);
        obj.setAttributes("BYTES_PER_ELEMENT", PropertyAttributes.FIXED);
      }
    }
    binary.r.method(base, "of", 0, (s, a) -> from(binary, s, a, true));
    binary.r.method(base, "from", 1, (s, a) -> from(binary, s, a, false));
    binary.r.method(
        binary.typedProto,
        "set",
        1,
        (s, a) -> {
          TypedArray t = (TypedArray) DataViewBuiltins.view(binary, s, true);
          if (t.buffer.immutable) throw type();
          int offset = indexOf(arg(a, 1));
          t.check();
          int capacity = t.count();
          JsObject src = binary.r.box(arg(a, 0));
          if (src instanceof TypedArray other) {
            other.check();
            if (t.kind.big() != other.kind.big()) throw type();
          }
          long length = src instanceof TypedArray typed ? typed.count() : binary.r.lengthOf(src);
          if (offset + length > capacity) throw range();
          if (src instanceof TypedArray other && t.buffer == other.buffer)
            src = copy(binary, t.kind, other);
          for (int k = 0; k < length; k++) {
            binary.r.tick();
            t.write(Integer.toString(k + offset), binary.r.read(src, Integer.toString(k)));
          }
          return UNDEFINED;
        });
    binary.r.method(
        binary.typedProto,
        "subarray",
        2,
        (s, a) -> {
          TypedArray t = (TypedArray) DataViewBuiltins.view(binary, s, true);
          int n = t.count();
          int start = relative(arg(a, 0), n);
          int end = arg(a, 1) == UNDEFINED ? n : relative(a[1], n);
          double offset = t.offset + start * t.kind.bytes;
          return t.fixed < 0 && arg(a, 1) == UNDEFINED
              ? species(binary, t, t.buffer, offset)
              : species(binary, t, t.buffer, offset, (double) Math.max(0, end - start));
        });
    for (String name :
        List.of(
            "keys",
            "values",
            "entries",
            "map",
            "filter",
            "forEach",
            "every",
            "some",
            "find",
            "findLast",
            "findIndex",
            "findLastIndex",
            "includes",
            "indexOf",
            "lastIndexOf",
            "at",
            "join",
            "slice",
            "reduce",
            "reduceRight",
            "reverse",
            "fill",
            "copyWithin",
            "with",
            "toReversed",
            "sort",
            "toSorted")) {
      int arity = ArrayBuiltins.arrayArity(name);
      binary.r.method(
          binary.typedProto,
          name,
          arity,
          (s, a) -> {
            TypedArray t = (TypedArray) DataViewBuiltins.view(binary, s, true);
            t.check();
            if (t.buffer.immutable
                && switch (name) {
                  case "reverse", "sort", "copyWithin", "fill" -> true;
                  default -> false;
                }) throw type();
            if (name.equals("fill")) return fill(binary, t, a);
            if (name.equals("with")) return withValue(binary, t, a);
            if (name.equals("copyWithin")) return copyWithin(binary, t, a);
            if (name.equals("slice") || name.equals("map") || name.equals("filter"))
              return transform(binary, t, name, a);
            Object result =
                switch (name) {
                  case "keys", "values", "entries" -> binary.r.arrayIterator(t, name);
                  case "sort", "toSorted" ->
                      ArrayBuiltins.arrayExtra(
                          binary.r,
                          t,
                          name,
                          arg(a, 0) == UNDEFINED ? new Object[] {NUMERIC_SORT} : a,
                          t.count());
                  case "reverse", "toReversed" ->
                      ArrayBuiltins.arrayExtra(binary.r, t, name, a, t.count());
                  default -> null;
                };
            if (result == null)
              return ArrayBuiltins.arrayMethod(binary.r, t, name, a, t.count(), true);
            // The array methods give a new array where these give a new typed array.
            if (result instanceof JsObject o && o.array) return copy(binary, t.kind, o);
            return result;
          });
    }
    binary.r.method(
        binary.typedProto,
        "toLocaleString",
        0,
        (s, a) -> {
          TypedArray t = (TypedArray) DataViewBuiltins.view(binary, s, true);
          t.check();
          return ArrayBuiltins.localeJoin(binary.r, t, t.count(), a);
        });
    binary.typedProto.ownPut(binary.r.iteratorKey, binary.typedProto.get("values"));
    binary.typedProto.setAttributes(binary.r.iteratorKey, PropertyAttributes.METHOD);
    binary.typedProto.ownPut("toString", binary.r.arrayToString);
    binary.typedProto.setAttributes("toString", PropertyAttributes.METHOD);
  }
}
