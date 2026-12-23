package ie.gaus.rocksteady.internal.binary;

import static ie.gaus.rocksteady.internal.binary.BinaryData.range;
import static ie.gaus.rocksteady.internal.binary.BinaryData.type;

import ie.gaus.rocksteady.internal.binary.BinaryData.Shared;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class ArrayBuffer extends JsObject {
  public final Shared memory;

  ArrayBuffer(RuntimeRealm r, JsObject proto, Shared storage) {
    super(r, proto);
    shared = true;
    maximum = storage.maximum;
    memory = storage;
  }

  byte[] data() {
    return shared ? memory.bytes : bytes;
  }

  byte[] bytes;
  public boolean immutable;
  public final boolean shared;
  public final int maximum;

  ArrayBuffer(RuntimeRealm r, JsObject proto, int length, int max, boolean shared) {
    super(r, proto);
    if (length < 0 || length > BinaryData.MAX || max >= 0 && length > max) throw range();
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
