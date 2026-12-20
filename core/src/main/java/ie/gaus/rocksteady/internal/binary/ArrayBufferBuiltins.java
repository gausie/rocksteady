package ie.gaus.rocksteady.internal.binary;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.binary.BinaryData.bufferIndex;
import static ie.gaus.rocksteady.internal.binary.BinaryData.indexOf;
import static ie.gaus.rocksteady.internal.binary.BinaryData.range;
import static ie.gaus.rocksteady.internal.binary.BinaryData.type;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.relative;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.util.*;

final class ArrayBufferBuiltins {
  static void buffers(BinaryData binary, boolean shared) {
    JsObject proto = shared ? binary.sharedProto : binary.bufferProto;
    Builtin ctor =
        binary.constructor(
            shared ? "SharedArrayBuffer" : "ArrayBuffer",
            1,
            proto,
            (self, args) -> {
              long size = bufferIndex(arg(args, 0));
              Object max =
                  arg(args, 1) instanceof JsObject o
                      ? binary.r.read(o, "maxByteLength")
                      : UNDEFINED;
              long maximum = max == UNDEFINED ? -1 : bufferIndex(max);
              if (maximum >= 0 && size > maximum) throw range();
              JsObject prototype = proto;
              if (self instanceof JsObject target) {
                Object p = binary.r.read(target, "prototype");
                if (p instanceof JsObject obj) prototype = obj;
                else {
                  BinaryData data = RuntimeRealm.functionRealm(target).binaryData();
                  prototype = shared ? data.sharedProto : data.bufferProto;
                }
              }
              if (size > binary.r.bufferLimit || maximum > binary.r.bufferLimit) throw range();
              return new ArrayBuffer(binary.r, prototype, (int) size, (int) maximum, shared);
            });
    binary.getter(ctor, binary.r.speciesKey, (s, a) -> s);
    binary.getter(proto, "byteLength", (s, a) -> (double) binary.checked(s, shared).size());
    binary.getter(
        proto,
        "maxByteLength",
        (s, a) -> {
          ArrayBuffer b = binary.checked(s, shared);
          return (double) (b.maximum < 0 || b.data() == null ? b.size() : b.maximum);
        });
    binary.getter(
        proto, shared ? "growable" : "resizable", (s, a) -> binary.checked(s, shared).maximum >= 0);
    binary.r.method(
        proto,
        shared ? "grow" : "resize",
        1,
        (s, a) -> {
          ArrayBuffer b = binary.checked(s, shared);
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
    binary.r.method(
        proto,
        "slice",
        2,
        (s, a) -> {
          ArrayBuffer b = binary.checked(s, shared);
          b.check();
          int n = b.size();
          int start = relative(arg(a, 0), n), end = arg(a, 1) == UNDEFINED ? n : relative(a[1], n);
          b.check();
          int count = Math.max(end - start, 0);
          Object constructor = binary.r.read(b, "constructor");
          Object species =
              constructor == UNDEFINED
                  ? UNDEFINED
                  : binary.r.read(binary.r.requireObject(constructor), binary.r.speciesKey);
          ArrayBuffer out;
          if (species == UNDEFINED || species == null || species == ctor)
            out = new ArrayBuffer(binary.r, proto, count, -1, shared);
          else {
            JsObject selected = binary.r.requireObject(species);
            if (!binary.r.constructor(selected)) throw type();
            out =
                binary.checked(
                    binary.r.constructReflect(selected, new Object[] {(double) count}, selected),
                    shared);
            out.check();
            if (out == b || out.immutable || out.size() < count) throw type();
          }
          b.check();
          if (b.size() > start)
            System.arraycopy(b.data(), start, out.data(), 0, Math.min(b.size() - start, count));
          return out;
        });
    if (shared) return;
    binary.r.method(
        proto,
        "sliceToImmutable",
        2,
        (s, a) -> {
          ArrayBuffer b = binary.checked(s, false);
          b.check();
          int length = b.size();
          int start = relative(arg(a, 0), length),
              end = arg(a, 1) == UNDEFINED ? length : relative(a[1], length);
          b.check();
          if (end > b.size()) throw range();
          int count = Math.max(0, end - start);
          ArrayBuffer out = new ArrayBuffer(binary.r, proto, count, -1, false);
          if (count > 0) System.arraycopy(b.data(), start, out.data(), 0, count);
          out.immutable = true;
          return out;
        });
    binary.getter(proto, "immutable", (s, a) -> binary.checked(s, false).immutable);
    binary.getter(proto, "detached", (s, a) -> binary.checked(s, false).bytes == null);
    binary.r.method(ctor, "isView", 1, (s, a) -> arg(a, 0) instanceof DataView);
    for (String name : List.of("transfer", "transferToFixedLength", "transferToImmutable"))
      binary.r.method(
          proto,
          name,
          0,
          (s, a) -> {
            ArrayBuffer b = binary.checked(s, false);
            int n = arg(a, 0) == UNDEFINED ? b.size() : indexOf(a[0]);
            b.check();
            if (b.immutable) throw type();
            ArrayBuffer out =
                new ArrayBuffer(
                    binary.r, proto, n, name.equals("transfer") ? b.maximum : -1, false);
            System.arraycopy(b.bytes, 0, out.bytes, 0, Math.min(b.size(), n));
            out.immutable = name.equals("transferToImmutable");
            b.bytes = null;
            return out;
          });
  }
}
