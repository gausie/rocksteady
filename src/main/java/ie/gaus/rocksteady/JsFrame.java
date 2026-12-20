package ie.gaus.rocksteady;

/**
 * One guest source location. Line and column are one-based UTF-16 positions, or zero if unknown. An
 * empty function name denotes a script or module entry point.
 */
public record JsFrame(String source, String function, int line, int column) {
  @Override
  public String toString() {
    String location = line == 0 ? source : source + ":" + line + ":" + column;
    return function.isEmpty() ? location : function + " (" + location + ")";
  }
}
