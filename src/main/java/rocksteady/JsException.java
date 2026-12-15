package rocksteady;

/** An exception raised while compiling or executing JavaScript. */
public class JsException extends RuntimeException {
  public final String kind;

  protected JsException(String kind, String message) {
    super(kind + ": " + message);
    this.kind = kind;
  }
}
