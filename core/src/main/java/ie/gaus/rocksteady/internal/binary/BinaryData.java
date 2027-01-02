package ie.gaus.rocksteady.internal.binary;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.number;

import ie.gaus.rocksteady.internal.builtins.ArrayBuiltins;
import ie.gaus.rocksteady.internal.builtins.JsPromise;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.ShapedMap;
import ie.gaus.rocksteady.internal.objects.Symbol;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.NativeBody;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.util.*;

public final class BinaryData {
  public static final Object NUMERIC_SORT = new Object();
  public static final int MAX = ie.gaus.rocksteady.internal.runtime.Limits.MAX_BUFFER;
  final RuntimeRealm r;
  final JsObject bufferProto, sharedProto, viewProto, typedProto;
  final Map<ElementType, JsObject> intrinsicConstructors = new EnumMap<>(ElementType.class);
  final Map<JsObject, ElementType> constructors = new IdentityHashMap<>();
  final Map<ElementType, JsObject> prototypes = new EnumMap<>(ElementType.class);

  static GuestException type() {
    return new GuestException("TypeError", "Invalid binary data receiver or value");
  }

  static GuestException range() {
    return new GuestException("RangeError", "Invalid byte offset or length");
  }

  static int indexOf(Object value) {
    double n = number(value);
    if (n <= -1 || n > MAX) throw range();
    return (int) n;
  }

  // A broadcast transfers only this storage. Each realm owns its own JS wrapper.
  public static final class Shared {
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

  static final class Waiter {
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
          if (remaining <= 0) throw new GuestException("Cancelled", "Agent wait deadline");
          java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(memory, Math.min(ns, remaining));
        }
        return signalled ? "ok" : "timed-out";
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new GuestException("Cancelled", "Agent interrupted");
      } finally {
        memory.queue.remove(this);
      }
    }
  }

  Map<Waiter, JsPromise> pending;

  public boolean pollWaiters() {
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

  public ArrayBuffer wrap(Shared memory) {
    return new ArrayBuffer(r, sharedProto, memory);
  }

  public static Object detach(Object input) {
    if (!(input instanceof ArrayBuffer buffer) || buffer.shared || buffer.immutable) throw type();
    buffer.bytes = null;
    return UNDEFINED;
  }

  public BinaryData(RuntimeRealm realm) {
    ArrayBuiltins.arrays(realm);
    r = realm;
    bufferProto = proto();
    sharedProto = proto();
    viewProto = proto();
    // The property sites prove by shapes that a read of length on a typed array finds the
    // built-in getter. Thus this prototype and the prototype of each kind have shapes.
    typedProto = new JsObject(r, r.objectPrototype, new ShapedMap());
    ArrayBufferBuiltins.buffers(this, false);
    ArrayBufferBuiltins.buffers(this, true);
    DataViewBuiltins.views(this);
    TypedArrayBuiltins.typedArrays(this);
    Atomics.atomics(this);
  }

  JsObject proto() {
    return new JsObject(r, r.objectPrototype);
  }

  Builtin constructor(String name, int arity, JsObject proto, NativeBody body) {
    Builtin ctor =
        new Builtin(
            r,
            name,
            arity,
            (s, a) -> {
              throw type();
            });
    ctor.construct = body;
    ctor.ownPut("prototype", proto);
    proto.ownPut("constructor", ctor);
    proto.setAttributes("constructor", PropertyAttributes.METHOD);
    if (!name.equals("TypedArray")) r.install(name, ctor);
    if (name.equals("ArrayBuffer") || name.equals("SharedArrayBuffer") || name.equals("DataView")) {
      proto.ownPut(r.tagKey, name);
      proto.setAttributes(r.tagKey, PropertyAttributes.INFO);
    }
    return ctor;
  }

  void getter(JsObject obj, Object key, NativeBody fn) {
    obj.ownPut(
        key,
        new PropertyAccessor(
            new Builtin(
                r,
                key instanceof Symbol sym ? "get [" + sym.description + "]" : "get " + key,
                0,
                fn),
            null));
    obj.setAttributes(key, PropertyAttributes.INFO);
  }

  ArrayBuffer checked(Object v, boolean shared) {
    if (!(v instanceof ArrayBuffer b) || b.shared != shared) throw type();
    return b;
  }

  public boolean isBufferConstructor(Builtin b) {
    Object p = b.ownGet("prototype");
    return p == bufferProto || p == sharedProto;
  }

  static long bufferIndex(Object input) {
    double n = number(input);
    if (n <= -1 || n > 9007199254740991d) throw range();
    return (long) n;
  }

  public TypedArray immutableBytes(byte[] data) {
    TypedArray result = TypedArrayBuiltins.allocate(this, ElementType.Uint8, data.length);
    System.arraycopy(data, 0, result.buffer.data(), 0, data.length);
    result.buffer.immutable = true;
    return result;
  }
}
