package scriptajav;

import static scriptajav.BinaryData.range;
import static scriptajav.BinaryData.type;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import scriptajav.BinaryData.Shared;

final class ArrayBuffer extends JsObject {
  final Shared memory;

  ArrayBuffer(Realm r, JsObject proto, Shared storage) {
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

  ArrayBuffer(Realm r, JsObject proto, int length, int max, boolean shared) {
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
