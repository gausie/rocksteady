package ie.gaus.rocksteady.internal.binary;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.binary.BinaryData.indexOf;
import static ie.gaus.rocksteady.internal.binary.BinaryData.range;
import static ie.gaus.rocksteady.internal.binary.BinaryData.type;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.integer;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.numericPrimitive;

import ie.gaus.rocksteady.internal.binary.BinaryData.Waiter;
import ie.gaus.rocksteady.internal.builtins.BigInt;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm.Promise;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;

final class Atomics {
  // Finish guest coercions before locking. Every realm wrapper for a shared block
  // uses the same monitor for atomic updates, waiter registration and growth.
  static void atomics(BinaryData binary) {
    JsObject ns = binary.proto();
    binary.r.install("Atomics", ns);
    ns.properties.put(binary.r.tagKey, "Atomics");
    ns.setAttributes(binary.r.tagKey, PropertyAttributes.INFO);
    binary.r.method(
        ns,
        "isLockFree",
        1,
        (s, a) -> {
          int n = integer(arg(a, 0));
          return n == 1 || n == 2 || n == 4 || n == 8;
        });
    binary.r.method(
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
      binary.r.method(
          ns,
          op,
          arity,
          (s, a) -> {
            if (!(arg(a, 0) instanceof TypedArray t)) throw type();
            ElementType k = t.kind;
            boolean wait = op.startsWith("wait"), notify = op.equals("notify");
            if (wait || notify) {
              if (k != ElementType.Int32 && k != ElementType.BigInt64 || wait && !t.buffer.shared)
                throw type();
            } else if (k == ElementType.Uint8Clamped
                || k == ElementType.Float16
                || k == ElementType.Float32
                || k == ElementType.Float64) throw type();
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
              if (k.big()) converted = BigInt.from(numericPrimitive(raw), false);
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
                  if (binary.r.blockDeadline == 0)
                    throw new GuestException("TypeError", "Blocking waits disabled");
                  if (state != null) return state;
                  return new Waiter(t.buffer.memory, location, timeout)
                      .block(binary.r.blockDeadline);
                }
                JsObject result = binary.proto();
                result.write("async", state == null);
                if (state == null) {
                  if (binary.pending == null) binary.pending = new LinkedHashMap<>();
                  var promise = binary.r.new Promise();
                  binary.pending.put(new Waiter(t.buffer.memory, location, timeout), promise);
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
}
