package ie.gaus.rocksteady;

/// One entry in a JavaScript call stack.
///
/// @param source the script or module ID. For a script that runs from a file, this is the file
///   path.
/// @param function the function name. For the top level of a script or module, this is an empty
///   string.
/// @param line the line number, starting at 1. If the line is not known, this is 0.
/// @param column the column in UTF-16 code units, starting at 1. If the column is not known, this
///   is 0.
/// @see JsException#frames()
/// @see SourceMaps#original(java.util.List)
public record JsFrame(String source, String function, int line, int column) {
  /// Formats the frame as `function (source:line:column)`. The parts that are not known are not
  /// included.
  ///
  /// @return the formatted frame
  @Override
  public String toString() {
    String location = line == 0 ? source : source + ":" + line + ":" + column;
    return function.isEmpty() ? location : function + " (" + location + ")";
  }
}
