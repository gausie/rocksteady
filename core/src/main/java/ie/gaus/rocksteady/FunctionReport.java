package ie.gaus.rocksteady;

import java.util.List;

/// The diagnostics of one JavaScript function.
///
/// @param function the function. The line and the column give the start of the function.
/// @param selfSamples the samples in which this function was at the top of the JavaScript stack
/// @param totalSamples the samples in which this function was at any level of the JavaScript stack
/// @param baselineShare the part of the self samples, from 0 to 1, in which the function ran code
///   that the engine did not optimize yet. This is 0 if there are no samples.
/// @param tier a short description of the code that the function runs now, for a person, for
///   example "optimized for the types it saw". The text is not part of the API.
/// @param hotLines the positions in the function with the most samples, first the position with the
///   most
/// @param findings the findings in this function. First come the findings on the line with the most
///   samples, and then the findings with the largest count.
/// @see DiagnosticReport#functions()
public record FunctionReport(
    JsFrame function,
    long selfSamples,
    long totalSamples,
    double baselineShare,
    String tier,
    List<LineTime> hotLines,
    List<Finding> findings) {
  /// Makes a report and keeps copies of the lists.
  ///
  /// @param function the function
  /// @param selfSamples the samples with the function at the top of the JavaScript stack
  /// @param totalSamples the samples with the function at any level of the JavaScript stack
  /// @param baselineShare the part of the self samples in code that the engine did not optimize
  /// @param tier the code that the function runs now
  /// @param hotLines the positions with the most samples
  /// @param findings the findings in the function
  public FunctionReport {
    hotLines = List.copyOf(hotLines);
    findings = List.copyOf(findings);
  }
}
