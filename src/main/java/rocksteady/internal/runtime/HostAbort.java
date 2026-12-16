package rocksteady.internal.runtime;

import java.util.List;
import rocksteady.JsException;
import rocksteady.JsFrame;

/** A host-requested abrupt completion. Never turn this into a JS value or a rejection. */
public final class HostAbort extends JsException {
  private final List<JsFrame> stack;

  public HostAbort(String message, List<JsFrame> stack) {
    super("Aborted", message);
    this.stack = stack;
  }

  @Override
  public List<JsFrame> frames() {
    return stack;
  }
}
