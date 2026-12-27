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
}
