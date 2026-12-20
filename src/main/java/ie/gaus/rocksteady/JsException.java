package ie.gaus.rocksteady;

import java.util.List;

/** An exception raised while compiling or executing JavaScript. */
public class JsException extends RuntimeException {
  public final String kind;
  private final String detail;

  protected JsException(String kind, String message) {
    super(kind + ": " + message);
    this.kind = kind;
    this.detail = message;
  }

  /** The diagnostic without the exception kind prefix. */
  public final String detail() {
    return detail;
  }

  /** Innermost guest call first. No guest objects or Java stack frames are retained. */
  public List<JsFrame> frames() {
    return List.of();
  }

  /** True for an explicit guest throw or rejection, including null and undefined. */
  public boolean hasThrownValue() {
    return false;
  }

  /** The original guest value, to inspect in the originating realm. */
  public Object thrownValue() {
    throw new IllegalStateException("No guest value");
  }
}
