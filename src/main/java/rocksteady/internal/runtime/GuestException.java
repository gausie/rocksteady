package rocksteady.internal.runtime;

import static rocksteady.Engine.display;

import rocksteady.internal.objects.JsObject;
import rocksteady.internal.runtime.Errors.ErrorValue;

/** An exception from compilation or guest execution. The kind identifies the JavaScript error. */
public final class GuestException extends rocksteady.JsException {

  // A specific language violation, distinct from unsupported syntax and host failures.
  public enum Origin {
    UNSPECIFIED,
    EARLY,
    LINKAGE,
    UNINITIALIZED,
    UNBOUND_READ,
    UNBOUND_WRITE,
    GLOBAL_DECLARATION,
    GUEST_ERROR
  }

  public final Origin origin;
  public Object thrown = this;
  JsObject failedConstructor;

  GuestException completionOf(JsObject constructor) {
    failedConstructor = constructor;
    return this;
  }

  @Override
  public boolean hasThrownValue() {
    return thrown != this;
  }

  @Override
  public Object thrownValue() {
    return hasThrownValue() ? thrown : super.thrownValue();
  }

  public static GuestException guest(Object value) {
    if (value instanceof GuestException e) return e;
    GuestException error =
        new GuestException(
            value instanceof ErrorValue v ? v.kind : "Throw",
            display(value),
            value instanceof ErrorValue ? Origin.GUEST_ERROR : Origin.UNSPECIFIED);
    error.thrown = value;
    return error;
  }

  public GuestException(String kind, String message) {
    this(kind, message, Origin.UNSPECIFIED);
  }

  public GuestException(String kind, String message, Origin origin) {
    super(kind, message);
    this.origin = origin;
  }
}
