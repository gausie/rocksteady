package scriptajav;

import static scriptajav.Engine.display;

import scriptajav.Errors.ErrorValue;

/** An exception from compilation or guest execution. The kind identifies the JavaScript error. */
public final class JsException extends RuntimeException {
  public final String kind;

  // A specific language violation, distinct from unsupported syntax and host failures.
  enum Origin {
    UNSPECIFIED,
    EARLY,
    LINKAGE,
    UNINITIALIZED,
    UNBOUND_READ,
    UNBOUND_WRITE,
    GLOBAL_DECLARATION,
    GUEST_ERROR
  }

  final Origin origin;
  Object thrown = this;
  JsObject failedConstructor;

  JsException completionOf(JsObject constructor) {
    failedConstructor = constructor;
    return this;
  }

  static JsException guest(Object value) {
    if (value instanceof JsException e) return e;
    JsException error =
        new JsException(
            value instanceof ErrorValue v ? v.kind : "Throw",
            display(value),
            value instanceof ErrorValue ? Origin.GUEST_ERROR : Origin.UNSPECIFIED);
    error.thrown = value;
    return error;
  }

  JsException(String kind, String message) {
    this(kind, message, Origin.UNSPECIFIED);
  }

  JsException(String kind, String message, Origin origin) {
    super(kind + ": " + message);
    this.origin = origin;
    this.kind = kind;
  }
}
