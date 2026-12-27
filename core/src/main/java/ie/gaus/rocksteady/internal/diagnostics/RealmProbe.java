package ie.gaus.rocksteady.internal.diagnostics;

import ie.gaus.rocksteady.DiagnosticKind;
import ie.gaus.rocksteady.DiagnosticReport;
import java.time.Duration;
import java.util.List;
import java.util.Set;

/// The records of the diagnostic mode of one realm. Only the thread of the realm uses it, so it has
/// no locks.
///
/// The engine calls [Probes] only from slow paths, and only if the realm has a probe. Thus a realm
/// without the diagnostic mode does not pay for it, and the generated classes do not change.
public final class RealmProbe {
  final Duration sampling;
  final Set<DiagnosticKind> kinds;
  final int functions;
  final CodeRegistry registry = new CodeRegistry();
  private final long started = System.nanoTime();
  private long stopped = -1;

  /// Makes the records for a realm.
  ///
  /// @param sampling the time between samples, or zero for no sampler
  /// @param kinds the kinds of findings to record
  /// @param functions the maximum number of functions in a report
  public RealmProbe(Duration sampling, Set<DiagnosticKind> kinds, int functions) {
    this.sampling = sampling;
    this.kinds = kinds;
    this.functions = functions;
  }

  /// Stops the records. A later report gives the same window.
  public void stop() {
    if (stopped < 0) stopped = System.nanoTime();
  }

  /// Makes a report from the records.
  ///
  /// @return the report
  public DiagnosticReport report() {
    long end = stopped < 0 ? System.nanoTime() : stopped;
    return new DiagnosticReport(Duration.ofNanos(end - started), 0, 0, List.of(), List.of());
  }
}
