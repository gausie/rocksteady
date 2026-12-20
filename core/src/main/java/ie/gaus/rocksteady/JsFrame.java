package ie.gaus.rocksteady;

/// One entry in a JavaScript call stack.
///
/// @param source the script or module ID, or a file path for scripts run from a file
/// @param function the function name, or an empty string for the top level of a script or module
/// @param line the one-based line number, or 0 if unknown
/// @param column the one-based column in UTF-16 code units, or 0 if unknown
/// @see JsException#frames()
/// @see SourceMaps#original(java.util.List)
public record JsFrame(String source, String function, int line, int column) {
  /// Formats the frame as `function (source:line:column)`, omitting the parts that are unknown.
  ///
  /// @return the formatted frame
  @Override
  public String toString() {
    String location = line == 0 ? source : source + ":" + line + ":" + column;
    return function.isEmpty() ? location : function + " (" + location + ")";
  }
}
