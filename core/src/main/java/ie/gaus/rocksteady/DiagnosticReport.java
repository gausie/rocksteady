package ie.gaus.rocksteady;

import java.time.Duration;
import java.util.List;

/// What the diagnostic mode of a realm found. To get a report, call [Realm#diagnosticReport()] or
/// [Realm#stopDiagnostics()].
///
/// @param window the time from the start of the diagnostic mode to the report, or to the stop
/// @param samples the samples that the sampler took on the thread of the realm
/// @param guestSamples the samples in which the thread ran JavaScript code
/// @param sampler the state of the sampler, for a person. If there are no samples, this tells why.
///   The text is not part of the API.
/// @param functions the functions with the most samples, or with the most findings if there are no
///   samples. The list has a maximum of [Diagnostics#functions(int)] functions.
/// @param unattributed the findings that the engine cannot attach to a function
public record DiagnosticReport(
    Duration window,
    long samples,
    long guestSamples,
    String sampler,
    List<FunctionReport> functions,
    List<Finding> unattributed) {
  /// Makes a report and keeps copies of the lists.
  ///
  /// @param window the time of the diagnostic mode
  /// @param samples the samples on the thread of the realm
  /// @param guestSamples the samples in JavaScript code
  /// @param sampler the state of the sampler
  /// @param functions the functions in the report
  /// @param unattributed the findings without a function
  public DiagnosticReport {
    functions = List.copyOf(functions);
    unattributed = List.copyOf(unattributed);
  }

  /// Gives the report as text for a person. The text has a heading line, then a block for each
  /// function and a block for the findings without a function. Each finding has its position, the
  /// number of times that it occurred, and its reason. The format is not part of the API.
  ///
  /// @return the text of the report
  public String summary() {
    var text = new StringBuilder("Diagnostic report: ").append(window.toMillis()).append(" ms");
    if (samples > 0)
      text.append(", ")
          .append(samples)
          .append(" samples, ")
          .append(guestSamples)
          .append(" in JavaScript");
    text.append(". ").append(sampler).append(".\n");
    for (var function : functions) {
      text.append('\n').append(function.function()).append(": ").append(function.tier());
      if (guestSamples > 0) {
        text.append(". ")
            .append(function.selfSamples())
            .append(function.selfSamples() == 1 ? " sample" : " samples")
            .append(" in the function (")
            .append(Math.round(100.0 * function.selfSamples() / guestSamples))
            .append("%), ")
            .append(function.totalSamples())
            .append(" with the functions that it calls");
        long slow = Math.round(100 * function.baselineShare());
        if (slow > 0)
          text.append(". ").append(slow).append("% of its samples are in code before optimization");
      }
      text.append(".\n");
      for (var line : function.hotLines())
        text.append("  ")
            .append(place(line.position()))
            .append(": ")
            .append(line.samples())
            .append(line.samples() == 1 ? " sample\n" : " samples\n");
      for (var finding : function.findings()) line(text, finding, true);
    }
    if (!unattributed.isEmpty()) {
      text.append("\nFindings without a function:\n");
      for (var finding : unattributed) line(text, finding, false);
    }
    return text.toString();
  }

  private static void line(StringBuilder text, Finding finding, boolean placed) {
    text.append("  ");
    if (placed) text.append(place(finding.position())).append(' ');
    boolean call =
        finding.kind() == DiagnosticKind.POLYMORPHIC_CALL
            || finding.kind() == DiagnosticKind.MEGAMORPHIC_CALL;
    if (call && finding.shapes() > 0)
      text.append("(").append(finding.shapes()).append(" functions) ");
    else if (finding.count() > 1) text.append("(").append(finding.count()).append(" times) ");
    text.append(finding.reason()).append('\n');
  }

  private static String place(JsFrame position) {
    return position.source() + ":" + position.line() + ":" + position.column();
  }
}
