package ie.gaus.rocksteady.internal.binary;

import static ie.gaus.rocksteady.internal.binary.BinaryData.range;
import static ie.gaus.rocksteady.internal.binary.BinaryData.type;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;

public class DataView extends JsObject {
  public final ArrayBuffer buffer;
  public final int offset, fixed;

  DataView(RuntimeRealm r, JsObject proto, ArrayBuffer buffer, int offset, int size) {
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

  public void revalidateConstruction() {
    buffer.check();
    if (!valid()) throw range();
  }

  public void check() {
    if (!valid()) throw type();
  }

  int size() {
    return fixed < 0 ? buffer.size() - offset : fixed;
  }
}
