package ie.gaus.rocksteady.internal.runtime;

import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.JsFrame;
import java.util.List;

/** A host stop or budget exhaustion. Never turn this into a JS value or a rejection. */
public final class HostAbort extends JsException {
  private final List<JsFrame> stack;

  public HostAbort(String message, List<JsFrame> stack) {
    this("Aborted", message, stack);
  }

  HostAbort(String kind, String message, List<JsFrame> stack) {
    super(GuestException.kind(kind), message);
    this.stack = stack;
  }

  @Override
  public List<JsFrame> frames() {
    return stack;
  }
}
