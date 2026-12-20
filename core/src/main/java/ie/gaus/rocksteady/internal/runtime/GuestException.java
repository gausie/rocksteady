package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.display;

import ie.gaus.rocksteady.JsFrame;
import ie.gaus.rocksteady.internal.compiler.SourceText;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.Errors.ErrorValue;
import java.util.List;

/** An exception from compilation or guest execution. The kind identifies the JavaScript error. */
public final class GuestException extends ie.gaus.rocksteady.JsException {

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
  private List<JsFrame> frames = List.of();
  private int syntaxOffset = -1;

  @Override
  public List<JsFrame> frames() {
    return frames;
  }

  public GuestException capture(List<JsFrame> trace) {
    if (frames.isEmpty()) frames = trace;
    return this;
  }

  public GuestException syntaxAt(int offset) {
    syntaxOffset = offset;
    return this;
  }

  public GuestException inSource(String id, String source, boolean commonJS) {
    if (syntaxOffset >= 0)
      capture(List.of(new SourceText(source).location(id, "", syntaxOffset, commonJS)));
    return this;
  }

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
            value instanceof ErrorValue v ? v.message() : display(value),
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
