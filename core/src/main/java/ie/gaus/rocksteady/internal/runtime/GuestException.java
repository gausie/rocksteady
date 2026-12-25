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
  // The trace when the error was made, in a realm that records stacks. A trace that the code
  // gives later wins.
  private final List<JsFrame> made;
  private int syntaxOffset = -1;

  @Override
  public List<JsFrame> frames() {
    return frames.isEmpty() ? made : frames;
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
    return hasThrownValue() ? Values.flat(thrown) : super.thrownValue();
  }

  // Scripts must not learn Java class names or messages. The host can read the cause.
  public static GuestException callbackFailure(Throwable failure) {
    var error = new GuestException("Error", "Native callback failed");
    error.initCause(failure);
    return error;
  }

  public static GuestException guest(Object value) {
    if (value instanceof GuestException e) return e;
    GuestException error =
        new GuestException(
            value instanceof ErrorValue v ? v.kind : Kind.THROWN.jsName(),
            value instanceof ErrorValue v ? v.message() : display(value),
            value instanceof ErrorValue ? Origin.GUEST_ERROR : Origin.UNSPECIFIED);
    error.thrown = value;
    return error;
  }

  public GuestException(String kind, String message) {
    this(kind, message, Origin.UNSPECIFIED);
  }

  private static final java.util.Map<String, Kind> KINDS = new java.util.HashMap<>();

  static {
    for (Kind kind : Kind.values()) KINDS.put(kind.jsName(), kind);
  }

  static Kind kind(String name) {
    Kind kind = KINDS.get(name);
    if (kind == null) throw new IllegalArgumentException("Unknown error kind " + name);
    return kind;
  }

  public GuestException(String kind, String message, Origin origin) {
    super(kind(kind), message);
    this.origin = origin;
    made = GuestStack.created();
  }
}
