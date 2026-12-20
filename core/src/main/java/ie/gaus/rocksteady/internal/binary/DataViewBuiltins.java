package ie.gaus.rocksteady.internal.binary;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.binary.BinaryData.bufferIndex;
import static ie.gaus.rocksteady.internal.binary.BinaryData.indexOf;
import static ie.gaus.rocksteady.internal.binary.BinaryData.range;
import static ie.gaus.rocksteady.internal.binary.BinaryData.type;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;

import ie.gaus.rocksteady.internal.objects.JsObject;
import java.nio.ByteBuffer;

final class DataViewBuiltins {
  static DataView view(BinaryData binary, Object self, boolean typed) {
    if (!(self instanceof DataView v) || typed != (v instanceof TypedArray)) throw type();
    return v;
  }

  static void accessors(BinaryData binary, JsObject proto, boolean typed) {
    binary.getter(proto, "buffer", (s, a) -> view(binary, s, typed).buffer);
    binary.getter(
        proto,
        "byteOffset",
        (s, a) -> {
          var v = view(binary, s, typed);
          return v.valid() ? (double) v.offset : 0d;
        });
    binary.getter(
        proto,
        "byteLength",
        (s, a) -> {
          var v = view(binary, s, typed);
          return v instanceof TypedArray t
              ? (double) t.count() * t.kind.bytes
              : v.valid() ? (double) v.size() : 0d;
        });
  }

  static void views(BinaryData binary) {
    binary.constructor(
        "DataView",
        1,
        binary.viewProto,
        (s, a) -> {
          if (!(arg(a, 0) instanceof ArrayBuffer b)) throw type();
          int offset = indexOf(arg(a, 1));
          b.check();
          if (offset > b.size()) throw range();
          return new DataView(
              binary.r,
              binary.viewProto,
              b,
              offset,
              arg(a, 2) == UNDEFINED ? (b.maximum >= 0 ? -1 : b.size() - offset) : indexOf(a[2]));
        });
    accessors(binary, binary.viewProto, false);
    for (ElementType kind : ElementType.values())
      if (kind != ElementType.Uint8Clamped)
        for (boolean write : new boolean[] {false, true}) {
          binary.r.method(
              binary.viewProto,
              (write ? "set" : "get") + kind,
              write ? 2 : 1,
              (s, a) -> {
                DataView v = view(binary, s, false);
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
}
