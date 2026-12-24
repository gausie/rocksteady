package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;

/** A mutable binding shared by closures and live module imports. */
public class BindingCell {
  public Object get() {
    if (value == EMPTY)
      throw new GuestException(
          "ReferenceError", "Uninitialized export", GuestException.Origin.UNINITIALIZED);
    if (value instanceof LazyBinding lazy) lazy.init().run();
    return value;
  }

  boolean variable, intrinsic;
  // An immutable binding that sloppy assignment leaves alone: a function expression's own name.
  boolean silent;
  // A var or function that sloppy eval code added to a function scope.
  boolean deletable;
  public final boolean constant;
  public Object value;

  public void set(Object next, boolean strict) {
    value = next;
  }

  public BindingCell(boolean constant, Object value) {
    this.constant = constant;
    this.value = value;
  }
}
