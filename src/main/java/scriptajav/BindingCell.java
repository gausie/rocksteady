package scriptajav;

import static scriptajav.Values.EMPTY;

/** A mutable binding shared by closures and live module imports. */
class BindingCell {
  Object get() {
    if (value == EMPTY)
      throw new JsException(
          "ReferenceError", "Uninitialized export", JsException.Origin.UNINITIALIZED);
    if (value instanceof LazyBinding lazy) lazy.init().run();
    return value;
  }

  boolean variable, intrinsic;
  final boolean constant;
  Object value;

  void set(Object next, boolean strict) {
    value = next;
  }

  BindingCell(boolean constant, Object value) {
    this.constant = constant;
    this.value = value;
  }
}
