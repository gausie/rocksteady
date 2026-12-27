package ie.gaus.rocksteady;

/// One reason that a part of a script runs more slowly than it can.
///
/// @param kind the type of the finding
/// @param position the position in the script. The line and the column are 0 if the engine does not
///   know them.
/// @param reason a description of the cause for a person. The text is not part of the API. It can
///   change in any release.
/// @param count the number of times that the engine found this cause
/// @param shapes the number of different object shapes or functions that the site found, or 0 if
///   the kind does not count them
/// @see FunctionReport#findings()
public record Finding(
    DiagnosticKind kind, JsFrame position, String reason, long count, int shapes) {}
