package scriptajav;

import static scriptajav.BinaryData.range;
import static scriptajav.BinaryData.type;

class DataView extends JsObject {
  final ArrayBuffer buffer;
  final int offset, fixed;

  DataView(Realm r, JsObject proto, ArrayBuffer buffer, int offset, int size) {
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
