package scriptajav;

import static scriptajav.Engine.*;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import scriptajav.Engine.Error;

final class BinaryData {
  static final Object NUMERIC_SORT = new Object();
  static final int MAX = 16 * 1024 * 1024;
  private final Realm r;
  private final Obj bufferProto, sharedProto, viewProto, typedProto;
  private final Map<Kind, Obj> intrinsicConstructors = new EnumMap<>(Kind.class);
  private final Map<Obj, Kind> constructors = new IdentityHashMap<>();
  private final Map<Kind, Obj> prototypes = new EnumMap<>(Kind.class);

  private static Error type() {
    return new Error("TypeError", "Invalid binary data receiver or value");
  }

  private static Error range() {
    return new Error("RangeError", "Invalid byte offset or length");
  }

  private static int indexOf(Object value) {
    double n = number(value);
    if (n <= -1 || n > MAX) throw range();
    return (int) n;
  }

  private enum Kind {
    Int8(1),
    Uint8(1),
    Uint8Clamped(1),
    Int16(2),
    Uint16(2),
    Int32(4),
    Uint32(4),
    Float16(2),
    Float32(4),
    Float64(8),
    BigInt64(8),
    BigUint64(8);
    final int bytes;

    Kind(int bytes) {
      this.bytes = bytes;
    }

    boolean big() {
      return this == BigInt64 || this == BigUint64;
    }

    Object load(ByteBuffer data, int i) {
      if (big()) {
        long x = data.getLong(i);
        BigInteger v = BigInteger.valueOf(x);
        return this == BigUint64 && x < 0 ? v.add(BigInteger.ONE.shiftLeft(64)) : v;
      }
      return (double)
          switch (this) {
            case Int8 -> data.get(i);
            case Uint8, Uint8Clamped -> Byte.toUnsignedInt(data.get(i));
            case Int16 -> data.getShort(i);
            case Uint16 -> Short.toUnsignedInt(data.getShort(i));
            case Int32 -> data.getInt(i);
            case Uint32 -> Integer.toUnsignedLong(data.getInt(i));
            case Float16 -> Float.float16ToFloat(data.getShort(i));
            case Float32 -> data.getFloat(i);
            case Float64 -> data.getDouble(i);
            default -> throw new AssertionError();
          };
    }

    long encode(Object v) {
      if (big()) return BigInts.from(numericPrimitive(v), false).longValue();
      double n = number(v);
      return switch (this) {
        case Uint8Clamped -> (long) Math.rint(Math.clamp(n, 0, 255));
        case Float16 -> Float.floatToFloat16((float) Realm.half(n));
        case Float32 -> Float.floatToRawIntBits((float) n);
        case Float64 -> Double.doubleToRawLongBits(n);
        default -> Realm.int32(n);
      };
    }

    void store(ByteBuffer data, int i, long bits) {
      switch (bytes) {
        case 1 -> data.put(i, (byte) bits);
        case 2 -> data.putShort(i, (short) bits);
        case 4 -> data.putInt(i, (int) bits);
        case 8 -> data.putLong(i, bits);
      }
    }
  }

  // A broadcast transfers only this storage. Each realm owns its own JS wrapper.
  static final class Shared {
    volatile byte[] bytes;
    final int maximum;
    final ArrayDeque<Waiter> queue = new ArrayDeque<>();

    Shared(byte[] bytes, int maximum) {
      this.bytes = bytes;
      this.maximum = maximum;
    }

    synchronized int wake(int address, int count) {
      int n = 0;
      for (var it = queue.iterator(); it.hasNext() && n < count; ) {
        Waiter w = it.next();
        if (w.address != address) continue;
        it.remove();
        if (w.left() > 0) {
          w.signalled = true;
          n++;
        }
      }
      if (n > 0) notifyAll();
      return n;
    }
  }

  private static final class Waiter {
    final Shared memory;
    final int address;
    final long start = System.nanoTime(), duration;
    boolean signalled;

    Waiter(Shared memory, int address, double ms) {
      this.memory = memory;
      this.address = address;
      duration = Double.isNaN(ms) ? Long.MAX_VALUE : (long) Math.ceil(ms * 1_000_000);
      memory.queue.addLast(this);
    }

    long left() {
      return duration - (System.nanoTime() - start);
    }

    String block(long deadline) {
      try {
        for (long ns; !signalled && (ns = left()) > 0; ) {
          long remaining = deadline - System.nanoTime();
          if (remaining <= 0) throw new Error("Cancelled", "Agent wait deadline");
          java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(memory, Math.min(ns, remaining));
        }
        return signalled ? "ok" : "timed-out";
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new Error("Cancelled", "Agent interrupted");
      } finally {
        memory.queue.remove(this);
      }
    }
  }

  private Map<Waiter, Realm.Promise> pending;

  boolean pollWaiters() {
    if (pending == null || pending.isEmpty()) return false;
    return pending
        .entrySet()
        .removeIf(
            entry -> {
              var w = entry.getKey();
              synchronized (w.memory) {
                if (!w.signalled && w.left() > 0) return false;
                w.memory.queue.remove(w);
              }
              entry.getValue().settle(w.signalled ? "ok" : "timed-out", false);
              return true;
            });
  }

  Buffer wrap(Shared memory) {
    return new Buffer(r, sharedProto, memory);
  }

  static final class Buffer extends Obj {
    final Shared memory;

    private Buffer(Realm r, Obj proto, Shared storage) {
      super(r, proto);
      shared = true;
      maximum = storage.maximum;
      memory = storage;
    }

    byte[] data() {
      return shared ? memory.bytes : bytes;
    }

    byte[] bytes;
    boolean immutable;
    final boolean shared;
    final int maximum;

    Buffer(Realm r, Obj proto, int length, int max, boolean shared) {
      super(r, proto);
      if (length < 0 || length > r.bufferLimit || max >= 0 && length > max) throw range();
      bytes = shared ? null : new byte[length];
      memory = shared ? new Shared(new byte[length], max) : null;
      maximum = max;
      this.shared = shared;
    }

    int size() {
      var data = data();
      return data == null ? 0 : data.length;
    }

    void check() {
      if (data() == null) throw type();
    }

    ByteBuffer access(boolean little) {
      check();
      return ByteBuffer.wrap(data()).order(little ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
    }
  }

  static Object detach(Object input) {
    if (!(input instanceof Buffer buffer) || buffer.shared || buffer.immutable) throw type();
    buffer.bytes = null;
    return UNDEFINED;
  }

  static class View extends Obj {
    final Buffer buffer;
    final int offset, fixed;

    View(Realm r, Obj proto, Buffer buffer, int offset, int size) {
      super(r, proto);
      buffer.check();
      if (offset > buffer.size() || size > buffer.size() - offset) throw range();
      this.buffer = buffer;
      this.offset = offset;
      this.fixed = size;
    }

    boolean valid() {
      return buffer.data() != null && offset + Math.max(0, fixed) <= buffer.size();
    }

    void revalidateConstruction() {
      buffer.check();
      if (!valid()) throw range();
    }

    void check() {
      if (!valid()) throw type();
    }

    int size() {
      return fixed < 0 ? buffer.size() - offset : fixed;
    }
  }

  static final class Typed extends View {
    final Kind kind;

    Typed(Realm r, Obj proto, Kind kind, Buffer buffer, int offset, int size) {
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

    Obj describe(Object key) {
      Obj desc = new Obj(owner, owner.objectPrototype);
      owner.describeNumber(desc, get(key));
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

  BinaryData(Realm realm) {
    realm.arrays();
    r = realm;
    bufferProto = proto();
    sharedProto = proto();
    viewProto = proto();
    typedProto = proto();
    buffers(false);
    buffers(true);
    views();
    typedArrays();
    atomics();
  }

  private Obj proto() {
    return new Obj(r, r.objectPrototype);
  }

  private Builtin constructor(String name, int arity, Obj proto, NativeBody body) {
    Builtin ctor =
        new Builtin(
            r,
            name,
            arity,
            (s, a) -> {
              throw type();
            });
    ctor.construct = body;
    ctor.properties.put("prototype", proto);
    proto.properties.put("constructor", ctor);
    proto.setAttributes("constructor", Attributes.METHOD);
    if (!name.equals("TypedArray")) r.install(name, ctor);
    if (name.equals("ArrayBuffer") || name.equals("SharedArrayBuffer") || name.equals("DataView")) {
      proto.properties.put(r.tagKey, name);
      proto.setAttributes(r.tagKey, Attributes.INFO);
    }
    return ctor;
  }

  private void getter(Obj obj, Object key, NativeBody fn) {
    obj.properties.put(
        key,
        new Accessor(
            new Builtin(
                r,
                key instanceof Symbol sym ? "get [" + sym.description + "]" : "get " + key,
                0,
                fn),
            null));
    obj.setAttributes(key, Attributes.INFO);
  }

  private Buffer checked(Object v, boolean shared) {
    if (!(v instanceof Buffer b) || b.shared != shared) throw type();
    return b;
  }

  boolean isBufferConstructor(Builtin b) {
    Object p = b.properties.get("prototype");
    return p == bufferProto || p == sharedProto;
  }

  private static long bufferIndex(Object input) {
    double n = number(input);
    if (n <= -1 || n > 9007199254740991d) throw range();
    return (long) n;
  }

  private void buffers(boolean shared) {
    Obj proto = shared ? sharedProto : bufferProto;
    Builtin ctor =
        constructor(
            shared ? "SharedArrayBuffer" : "ArrayBuffer",
            1,
            proto,
            (self, args) -> {
              long size = bufferIndex(arg(args, 0));
              Object max = arg(args, 1) instanceof Obj o ? r.read(o, "maxByteLength") : UNDEFINED;
              long maximum = max == UNDEFINED ? -1 : bufferIndex(max);
              if (maximum >= 0 && size > maximum) throw range();
              Obj prototype = proto;
              if (self instanceof Obj target) {
                Object p = r.read(target, "prototype");
                if (p instanceof Obj obj) prototype = obj;
                else {
                  BinaryData data = Realm.functionRealm(target).binaryData();
                  prototype = shared ? data.sharedProto : data.bufferProto;
                }
              }
              if (size > r.bufferLimit || maximum > r.bufferLimit) throw range();
              return new Buffer(r, prototype, (int) size, (int) maximum, shared);
            });
    getter(ctor, r.speciesKey, (s, a) -> s);
    getter(proto, "byteLength", (s, a) -> (double) checked(s, shared).size());
    getter(
        proto,
        "maxByteLength",
        (s, a) -> {
          Buffer b = checked(s, shared);
          return (double) (b.maximum < 0 || b.data() == null ? b.size() : b.maximum);
        });
    getter(proto, shared ? "growable" : "resizable", (s, a) -> checked(s, shared).maximum >= 0);
    r.method(
        proto,
        shared ? "grow" : "resize",
        1,
        (s, a) -> {
          Buffer b = checked(s, shared);
          if (b.maximum < 0) throw type();
          int n = indexOf(arg(a, 0));
          b.check();
          if (n > b.maximum || shared && n < b.size()) throw range();
          if (shared) {
            synchronized (b.memory) {
              if (n < b.size()) throw range();
              b.memory.bytes = Arrays.copyOf(b.data(), n);
            }
          } else b.bytes = Arrays.copyOf(b.bytes, n);
          return UNDEFINED;
        });
    r.method(
        proto,
        "slice",
        2,
        (s, a) -> {
          Buffer b = checked(s, shared);
          b.check();
          int n = b.size();
          int start = relative(arg(a, 0), n), end = arg(a, 1) == UNDEFINED ? n : relative(a[1], n);
          b.check();
          int count = Math.max(end - start, 0);
          Object constructor = r.read(b, "constructor");
          Object species =
              constructor == UNDEFINED
                  ? UNDEFINED
                  : r.read(r.requireObject(constructor), r.speciesKey);
          Buffer out;
          if (species == UNDEFINED || species == null || species == ctor)
            out = new Buffer(r, proto, count, -1, shared);
          else {
            Obj selected = r.requireObject(species);
            if (!r.constructor(selected)) throw type();
            out =
                checked(
                    r.constructReflect(selected, new Object[] {(double) count}, selected), shared);
            out.check();
            if (out == b || out.immutable || out.size() < count) throw type();
          }
          b.check();
          if (b.size() > start)
            System.arraycopy(b.data(), start, out.data(), 0, Math.min(b.size() - start, count));
          return out;
        });
    if (shared) return;
    r.method(
        proto,
        "sliceToImmutable",
        2,
        (s, a) -> {
          Buffer b = checked(s, false);
          b.check();
          int length = b.size();
          int start = relative(arg(a, 0), length),
              end = arg(a, 1) == UNDEFINED ? length : relative(a[1], length);
          b.check();
          if (end > b.size()) throw range();
          int count = Math.max(0, end - start);
          Buffer out = new Buffer(r, proto, count, -1, false);
          if (count > 0) System.arraycopy(b.data(), start, out.data(), 0, count);
          out.immutable = true;
          return out;
        });
    getter(proto, "immutable", (s, a) -> checked(s, false).immutable);
    getter(proto, "detached", (s, a) -> checked(s, false).bytes == null);
    r.method(ctor, "isView", 1, (s, a) -> arg(a, 0) instanceof View);
    for (String name : List.of("transfer", "transferToFixedLength", "transferToImmutable"))
      r.method(
          proto,
          name,
          0,
          (s, a) -> {
            Buffer b = checked(s, false);
            int n = arg(a, 0) == UNDEFINED ? b.size() : indexOf(a[0]);
            b.check();
            if (b.immutable) throw type();
            Buffer out = new Buffer(r, proto, n, name.equals("transfer") ? b.maximum : -1, false);
            System.arraycopy(b.bytes, 0, out.bytes, 0, Math.min(b.size(), n));
            out.immutable = name.equals("transferToImmutable");
            b.bytes = null;
            return out;
          });
  }

  private View view(Object self, boolean typed) {
    if (!(self instanceof View v) || typed != (v instanceof Typed)) throw type();
    return v;
  }

  private void accessors(Obj proto, boolean typed) {
    getter(proto, "buffer", (s, a) -> view(s, typed).buffer);
    getter(
        proto,
        "byteOffset",
        (s, a) -> {
          var v = view(s, typed);
          return v.valid() ? (double) v.offset : 0d;
        });
    getter(
        proto,
        "byteLength",
        (s, a) -> {
          var v = view(s, typed);
          return v instanceof Typed t
              ? (double) t.count() * t.kind.bytes
              : v.valid() ? (double) v.size() : 0d;
        });
  }

  private void views() {
    constructor(
        "DataView",
        1,
        viewProto,
        (s, a) -> {
          if (!(arg(a, 0) instanceof Buffer b)) throw type();
          int offset = indexOf(arg(a, 1));
          b.check();
          if (offset > b.size()) throw range();
          return new View(
              r,
              viewProto,
              b,
              offset,
              arg(a, 2) == UNDEFINED ? (b.maximum >= 0 ? -1 : b.size() - offset) : indexOf(a[2]));
        });
    accessors(viewProto, false);
    for (Kind kind : Kind.values())
      if (kind != Kind.Uint8Clamped)
        for (boolean write : new boolean[] {false, true}) {
          r.method(
              viewProto,
              (write ? "set" : "get") + kind,
              write ? 2 : 1,
              (s, a) -> {
                View v = view(s, false);
                if (write && v.buffer.immutable) throw type();
                long requested = bufferIndex(arg(a, 0));
                long bits = write ? kind.encode(arg(a, 1)) : 0;
                v.check();
                if (requested + kind.bytes > v.size()) throw range();
                int index = (int) requested;
                ByteBuffer bytes = v.buffer.access(truth(arg(a, write ? 2 : 1)));
                if (!write) return kind.load(bytes, index + v.offset);
                kind.store(bytes, index + v.offset, bits);
                return UNDEFINED;
              });
        }
  }

  Typed immutableBytes(byte[] data) {
    Typed result = allocate(Kind.Uint8, data.length);
    System.arraycopy(data, 0, result.buffer.data(), 0, data.length);
    result.buffer.immutable = true;
    return result;
  }

  Obj prototypeFor(Obj o) {
    if (o instanceof Typed t) return prototypes.get(t.kind);

    return viewProto;
  }

  private Typed allocate(Kind kind, long length) {
    if (length < 0 || length > MAX / kind.bytes) throw range();
    int n = (int) length * kind.bytes;
    return new Typed(r, prototypes.get(kind), kind, new Buffer(r, bufferProto, n, -1, false), 0, n);
  }

  private Typed copy(Kind kind, Obj src) {
    long n = src instanceof Typed typed ? typed.count() : r.lengthOf(src);
    Typed out = allocate(kind, n);
    for (int i = 0; i < n; i++) {
      r.tick();
      String k = Integer.toString(i);
      out.write(k, r.read(src, k));
    }
    return out;
  }

  private Typed make(Kind kind, Object[] args) {
    Object first = arg(args, 0);
    if (first instanceof Buffer b) {
      int offset = indexOf(arg(args, 1));
      if (offset % kind.bytes != 0) throw range();
      int n = arg(args, 2) == UNDEFINED ? -1 : indexOf(args[2]) * kind.bytes;
      b.check();
      if (n < 0 && b.maximum < 0) {
        n = b.size() - offset;
        if (n < 0 || n % kind.bytes != 0) throw range();
      }
      return new Typed(r, prototypes.get(kind), kind, b, offset, n);
    }
    if (first instanceof Typed src) {
      src.check();
      if (src.kind.big() != kind.big()) throw type();
      return copy(kind, src);
    }
    if (first instanceof Obj obj)
      return from(intrinsicConstructors.get(kind), new Object[] {obj}, false);
    return allocate(kind, indexOf(first));
  }

  private Typed create(Obj c, long n) {
    Kind k = constructors.get(c);
    if (k != null) return allocate(k, n);
    if (!(r.constructReflect(c, new Object[] {(double) n}, c) instanceof Typed t)) throw type();
    t.check();
    if (t.count() < n || t.buffer.immutable) throw type();
    return t;
  }

  private Typed from(Object self, Object[] args, boolean of) {
    Obj c = r.requireObject(self);
    if (!r.constructor(c)) throw type();
    Object mapper = of ? UNDEFINED : arg(args, 1);
    if (mapper != UNDEFINED && !typeOf(mapper).equals("function")) throw type();
    Obj source = null;
    List<Object> values = null;
    long n = args.length;
    if (!of) {
      Object input = arg(args, 0);
      source = r.box(input);
      Object method = r.read(source, r.iteratorKey);
      if (method == null || method == UNDEFINED) n = r.lengthOf(source);
      else {
        values = new ArrayList<>();
        if (r.intrinsicArrayIteration(source, method)) {
          for (long i = 0; i < r.lengthOf(source); i++) {
            r.tick();
            values.add(r.read(source, Long.toString(i)));
          }
        } else {
          Obj it = r.requireObject(r.invokeCallback(method, input));
          Object next = r.read(it, "next");
          while (true) {
            r.tick();
            Obj item = r.requireObject(r.invokeCallback(next, it));
            if (truth(r.read(item, "done"))) break;
            values.add(r.read(item, "value"));
          }
        }
        n = values.size();
      }
    }
    Typed out = create(c, n);
    for (int i = 0; i < n; i++) {
      r.tick();
      String key = Integer.toString(i);
      Object value = of ? args[i] : values == null ? r.read(source, key) : values.get(i);
      if (mapper != UNDEFINED) value = r.invokeCallback(mapper, arg(args, 2), value, (double) i);
      out.write(key, value);
    }
    return out;
  }

  private Typed fill(Typed t, Object[] args) {
    int n = t.count();
    long bits = t.kind.encode(arg(args, 0));
    int start = relative(arg(args, 1), n),
        end = arg(args, 2) == UNDEFINED ? n : relative(args[2], n);
    t.check();
    end = Math.min(end, t.count());
    ByteBuffer data = t.buffer.access(ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN);
    for (int i = start; i < end; i++) {
      r.tick();
      t.kind.store(data, t.offset + i * t.kind.bytes, bits);
    }
    return t;
  }

  private Typed withValue(Typed t, Object[] args) {
    int n = t.count(), index = integer(arg(args, 0));
    if (index < 0) index += n;
    long bits = t.kind.encode(arg(args, 1));
    if (index < 0 || index >= t.count()) throw range();
    Typed out = allocate(t.kind, n);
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

  private Typed copyWithin(Typed t, Object[] args) {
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

  private Typed species(Typed source, Object... args) {
    Object c = r.read(source, "constructor");
    if (c == UNDEFINED) return make(source.kind, args);
    Object species = r.read(r.requireObject(c), r.speciesKey);
    if (species == UNDEFINED || species == null || constructors.get(species) == source.kind)
      return make(source.kind, args);
    Obj ctor = r.requireObject(species);
    if (!r.constructor(ctor)
        || !(r.constructReflect(ctor, args, ctor) instanceof Typed out)
        || out.kind.big() != source.kind.big()) throw type();
    out.check();
    if (args.length == 1 && (out.buffer.immutable || out.count() < (double) args[0])) throw type();
    return out;
  }

  private Typed transform(Typed t, String name, Object[] args) {
    int length = t.count();
    if (name.equals("slice")) {
      int start = relative(arg(args, 0), length),
          end = arg(args, 1) == UNDEFINED ? length : relative(args[1], length);
      int size = Math.max(0, end - start);
      Typed out = species(t, (double) size);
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
          r.tick();
          out.write(Integer.toString(i), t.get(Integer.toString(i + start)));
        }
      return out;
    }
    Object callback = arg(args, 0), receiver = arg(args, 1);
    if (!typeOf(callback).equals("function")) throw type();
    boolean map = name.equals("map");
    Typed out = map ? species(t, (double) length) : null;
    List<Object> kept = map ? null : new ArrayList<>();
    for (int i = 0; i < length; i++) {
      r.tick();
      String key = Integer.toString(i);
      Object value = t.get(key);
      Object result = r.invokeCallback(callback, receiver, value, (double) i, t);
      if (map) out.write(key, result);
      else if (truth(result)) kept.add(value);
    }
    if (!map) {
      out = species(t, (double) kept.size());
      for (int i = 0; i < kept.size(); i++) {
        r.tick();
        out.write(Integer.toString(i), kept.get(i));
      }
    }
    return out;
  }

  private void typedArrays() {
    Builtin base =
        constructor(
            "TypedArray",
            0,
            typedProto,
            (s, a) -> {
              throw type();
            });
    getter(base, r.speciesKey, (s, a) -> s);
    accessors(typedProto, true);
    getter(typedProto, r.tagKey, (s, a) -> s instanceof Typed t ? t.kind + "Array" : UNDEFINED);
    getter(typedProto, "length", (s, a) -> (double) ((Typed) view(s, true)).count());
    for (Kind k : Kind.values()) {
      Obj proto = new Obj(r, typedProto);
      prototypes.put(k, proto);
      Builtin ctor =
          constructor(
              k + "Array",
              3,
              proto,
              (TargetConstructor)
                  (s, a) -> {
                    if (!(s instanceof Obj target) || constructors.get(target) == k)
                      return make(k, a);
                    int length = arg(a, 0) instanceof Obj ? -1 : indexOf(arg(a, 0));
                    Obj selected =
                        r.read(target, "prototype") instanceof Obj custom
                            ? custom
                            : Realm.functionRealm(target).binaryData().prototypes.get(k);
                    Typed result = length < 0 ? make(k, a) : allocate(k, length);
                    result.prototype = selected;
                    return result;
                  });
      ctor.prototype = base;
      constructors.put(ctor, k);
      intrinsicConstructors.put(k, ctor);
      if (k == Kind.Uint8) codecs(ctor, proto);
      for (Obj obj : List.of(proto, ctor)) {
        obj.properties.put("BYTES_PER_ELEMENT", (double) k.bytes);
        obj.setAttributes("BYTES_PER_ELEMENT", Attributes.FIXED);
      }
    }
    r.method(base, "of", 0, (s, a) -> from(s, a, true));
    r.method(base, "from", 1, (s, a) -> from(s, a, false));
    r.method(
        typedProto,
        "set",
        1,
        (s, a) -> {
          Typed t = (Typed) view(s, true);
          if (t.buffer.immutable) throw type();
          int offset = indexOf(arg(a, 1));
          t.check();
          int capacity = t.count();
          Obj src = r.box(arg(a, 0));
          if (src instanceof Typed other) {
            other.check();
            if (t.kind.big() != other.kind.big()) throw type();
          }
          long length = src instanceof Typed typed ? typed.count() : r.lengthOf(src);
          if (offset + length > capacity) throw range();
          if (src instanceof Typed other && t.buffer == other.buffer) src = copy(t.kind, other);
          for (int k = 0; k < length; k++) {
            r.tick();
            t.write(Integer.toString(k + offset), r.read(src, Integer.toString(k)));
          }
          return UNDEFINED;
        });
    r.method(
        typedProto,
        "subarray",
        2,
        (s, a) -> {
          Typed t = (Typed) view(s, true);
          int n = t.count();
          int start = relative(arg(a, 0), n);
          int end = arg(a, 1) == UNDEFINED ? n : relative(a[1], n);
          double offset = t.offset + start * t.kind.bytes;
          return t.fixed < 0 && arg(a, 1) == UNDEFINED
              ? species(t, t.buffer, offset)
              : species(t, t.buffer, offset, (double) Math.max(0, end - start));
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
      int arity = Realm.arrayArity(name);
      r.method(
          typedProto,
          name,
          arity,
          (s, a) -> {
            Typed t = (Typed) view(s, true);
            t.check();
            if (t.buffer.immutable
                && switch (name) {
                  case "reverse", "sort", "copyWithin", "fill" -> true;
                  default -> false;
                }) throw type();
            if (name.equals("fill")) return fill(t, a);
            if (name.equals("with")) return withValue(t, a);
            if (name.equals("copyWithin")) return copyWithin(t, a);
            if (name.equals("slice") || name.equals("map") || name.equals("filter"))
              return transform(t, name, a);
            Object result =
                switch (name) {
                  case "keys", "values", "entries" -> r.arrayIterator(t, name);
                  case "sort", "toSorted" ->
                      r.arrayExtra(
                          t,
                          name,
                          arg(a, 0) == UNDEFINED ? new Object[] {NUMERIC_SORT} : a,
                          t.count());
                  case "reverse", "toReversed" -> r.arrayExtra(t, name, a, t.count());
                  default -> r.arrayMethod(t, name, a, t.count(), true);
                };
            if (result instanceof Obj o && o.array) return copy(t.kind, o);
            return result;
          });
    }
    r.method(
        typedProto,
        "toLocaleString",
        0,
        (s, a) -> {
          Typed t = (Typed) view(s, true);
          t.check();
          return r.localeJoin(t, t.count(), a);
        });
    typedProto.properties.put(r.iteratorKey, typedProto.get("values"));
    typedProto.setAttributes(r.iteratorKey, Attributes.METHOD);
    typedProto.properties.put("toString", r.arrayToString);
    typedProto.setAttributes("toString", Attributes.METHOD);
  }

  // Finish guest coercions before locking. Every realm wrapper for a shared block
  // uses the same monitor for atomic updates, waiter registration and growth.
  private void atomics() {
    Obj ns = proto();
    r.install("Atomics", ns);
    ns.properties.put(r.tagKey, "Atomics");
    ns.setAttributes(r.tagKey, Attributes.INFO);
    r.method(
        ns,
        "isLockFree",
        1,
        (s, a) -> {
          int n = integer(arg(a, 0));
          return n == 1 || n == 2 || n == 4 || n == 8;
        });
    r.method(
        ns,
        "pause",
        0,
        (s, a) -> {
          Object n = arg(a, 0);
          if (n != UNDEFINED
              && (!(n instanceof Double d) || !Double.isFinite(d) || Math.rint(d) != d))
            throw type();
          Thread.onSpinWait();
          return UNDEFINED;
        });
    for (String op :
        List.of(
            "load",
            "store",
            "add",
            "sub",
            "and",
            "or",
            "xor",
            "exchange",
            "compareExchange",
            "notify",
            "wait",
            "waitAsync")) {
      int arity =
          switch (op) {
            case "load" -> 2;
            case "compareExchange", "wait", "waitAsync" -> 4;
            default -> 3;
          };
      r.method(
          ns,
          op,
          arity,
          (s, a) -> {
            if (!(arg(a, 0) instanceof Typed t)) throw type();
            Kind k = t.kind;
            boolean wait = op.startsWith("wait"), notify = op.equals("notify");
            if (wait || notify) {
              if (k != Kind.Int32 && k != Kind.BigInt64 || wait && !t.buffer.shared) throw type();
            } else if (k == Kind.Uint8Clamped
                || k == Kind.Float16
                || k == Kind.Float32
                || k == Kind.Float64) throw type();
            t.check();
            if (t.buffer.immutable && !notify && !op.equals("load")) throw type();
            int length = t.count();
            int i = indexOf(arg(a, 1));
            if (i >= length) throw range();
            Object raw = arg(a, 2);
            if (notify) {
              int count = raw == UNDEFINED ? Integer.MAX_VALUE : Math.max(0, (int) number(raw));
              return t.buffer.shared
                  ? (double) t.buffer.memory.wake(t.offset + k.bytes * i, count)
                  : 0d;
            }
            Object converted = UNDEFINED;
            long value = 0, next = 0;
            if (!op.equals("load")) {
              if (k.big()) converted = BigInts.from(numericPrimitive(raw), false);
              else {
                double n = number(raw);
                converted = Double.isNaN(n) || n == 0 ? 0d : n < 0 ? Math.ceil(n) : Math.floor(n);
              }
              value = k.encode(converted);
              if (op.equals("compareExchange")) next = k.encode(arg(a, 3));
            }
            double timeout = wait ? number(arg(a, 3)) : 0;
            t.check();
            if (i >= t.count()) throw range();
            int location = t.offset + k.bytes * i;
            synchronized (t.buffer.shared ? t.buffer.memory : t.buffer) {
              ByteBuffer data = t.buffer.access(ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN);
              Object old = k.load(data, location);
              long bits = k.encode(old);
              if (op.equals("load")) return old;
              if (wait) {
                String state = bits != value ? "not-equal" : timeout <= 0 ? "timed-out" : null;
                if (!op.equals("waitAsync")) {
                  if (r.blockDeadline == 0) throw new Error("TypeError", "Blocking waits disabled");
                  if (state != null) return state;
                  return new Waiter(t.buffer.memory, location, timeout).block(r.blockDeadline);
                }
                Obj result = proto();
                result.write("async", state == null);
                if (state == null) {
                  if (pending == null) pending = new LinkedHashMap<>();
                  var promise = r.new Promise();
                  pending.put(new Waiter(t.buffer.memory, location, timeout), promise);
                  result.write("value", promise);
                } else result.write("value", state);
                return result;
              }
              long result =
                  switch (op) {
                    case "add" -> bits + value;
                    case "sub" -> bits - value;
                    case "and" -> bits & value;
                    case "or" -> bits | value;
                    case "xor" -> bits ^ value;
                    case "compareExchange" -> {
                      long mask = k.bytes == 8 ? -1L : (1L << k.bytes * 8) - 1;
                      yield ((bits ^ value) & mask) == 0 ? next : bits;
                    }
                    default -> value;
                  };
              k.store(data, location, result);
              return op.equals("store") ? converted : old;
            }
          });
    }
  }

  private Error malformed() {
    return new Error("SyntaxError", "Invalid encoded bytes");
  }

  private static boolean space64(char c) {
    return c == 32 || c == 9 || c == 10 || c == 12 || c == 13;
  }

  private void codecs(Builtin ctor, Obj p) {
    for (String name :
        List.of("fromHex", "fromBase64", "toBase64", "toHex", "setFromHex", "setFromBase64")) {
      boolean hex = name.endsWith("Hex"),
          encode = name.startsWith("to"),
          create = name.startsWith("from");
      r.method(
          create ? ctor : p,
          name,
          encode ? 0 : 1,
          (s, a) -> {
            Typed t = null;
            if (!create) {
              if (!(s instanceof Typed v) || v.kind != Kind.Uint8) throw type();
              t = v;
              if (!encode && t.buffer.immutable) throw type();
            }
            if (!encode && !(arg(a, 0) instanceof String)) throw type();
            Object opts = hex ? UNDEFINED : arg(a, encode ? 0 : 1);
            Object alphabet =
                opts == UNDEFINED ? UNDEFINED : r.read(r.requireObject(opts), "alphabet");
            boolean url = "base64url".equals(alphabet);
            if (alphabet != UNDEFINED && !url && !"base64".equals(alphabet)) throw type();
            if (encode) {
              boolean omit = opts != UNDEFINED && truth(r.read((Obj) opts, "omitPadding"));
              t.check();
              if (t.count() > MAX / 2) throw range();
              byte[] bytes = Arrays.copyOfRange(t.buffer.data(), t.offset, t.offset + t.count());
              if (hex) return HexFormat.of().formatHex(bytes);
              var encoder = url ? Base64.getUrlEncoder() : Base64.getEncoder();
              return (omit ? encoder.withoutPadding() : encoder).encodeToString(bytes);
            }
            Object mode = opts == UNDEFINED ? UNDEFINED : r.read((Obj) opts, "lastChunkHandling");
            if (mode != UNDEFINED
                && !"strict".equals(mode)
                && !"loose".equals(mode)
                && !"stop-before-partial".equals(mode)) throw type();
            if (t != null) t.check();
            String input = (String) a[0];
            if (input.length() > MAX * 2) throw range();
            int capacity = create ? MAX : t.count(), read = 0, written = 0;
            if (!create && t.buffer.immutable) throw type();
            byte[] bytes = create ? new byte[Math.min(input.length(), MAX)] : t.buffer.data();
            int start = create ? 0 : t.offset;
            if (hex) {
              if (input.length() % 2 != 0) throw malformed();
              while (read < input.length() && written < capacity) {
                r.tick();
                char hi = input.charAt(read), lo = input.charAt(read + 1);
                if (!HexFormat.isHexDigit(hi) || !HexFormat.isHexDigit(lo)) throw malformed();
                bytes[start + written++] = (byte) HexFormat.fromHexDigits(input, read, read + 2);
                read += 2;
              }
            } else {
              int bits = 0, digits = 0;
              boolean stop = "stop-before-partial".equals(mode), strict = "strict".equals(mode);
              for (int i = 0; written < capacity; ) {
                r.tick();
                while (i < input.length() && space64(input.charAt(i))) i++;
                boolean end = i == input.length();
                if (end && digits == 0) {
                  read = i;
                  break;
                }
                boolean padding = !end && input.charAt(i) == '=';
                if (padding || end) {
                  if (end && stop) break;
                  if (digits < 2 || end && strict) throw malformed();
                  if (padding) {
                    i++;
                    while (i < input.length() && space64(input.charAt(i))) i++;
                    if (digits == 2) {
                      if (i == input.length() && stop) break;
                      if (i >= input.length() || input.charAt(i++) != '=') throw malformed();
                      while (i < input.length() && space64(input.charAt(i))) i++;
                    }
                    if (i != input.length()) throw malformed();
                  }
                  int unused = digits == 2 ? 4 : 2;
                  if (strict && (bits & ((1 << unused) - 1)) != 0) throw malformed();
                  bits >>>= unused;
                  if (digits == 3) bytes[start + written++] = (byte) (bits >>> 8);
                  bytes[start + written++] = (byte) bits;
                  read = i;
                  break;
                }
                if (digits > capacity - written) break;
                char c = input.charAt(i++);
                int n =
                    c >= 'A' && c <= 'Z'
                        ? c - 'A'
                        : c >= 'a' && c <= 'z'
                            ? c - 'a' + 26
                            : c >= '0' && c <= '9'
                                ? c - '0' + 52
                                : c == (url ? '-' : '+') ? 62 : c == (url ? '_' : '/') ? 63 : -1;
                if (n < 0) throw malformed();
                bits = (bits << 6) | n;
                if (++digits == 4) {
                  bytes[start + written++] = (byte) (bits >>> 16);
                  bytes[start + written++] = (byte) (bits >>> 8);
                  bytes[start + written++] = (byte) bits;
                  bits = digits = 0;
                  read = i;
                }
              }
            }
            if (create) {
              Typed result = allocate(Kind.Uint8, written);
              System.arraycopy(bytes, 0, result.buffer.data(), 0, written);
              return result;
            }
            Obj result = proto();
            result.write("read", (double) read);
            result.write("written", (double) written);
            return result;
          });
    }
  }
}
