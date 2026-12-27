package ie.gaus.rocksteady.internal.diagnostics;

import ie.gaus.rocksteady.DiagnosticKind;
import ie.gaus.rocksteady.DiagnosticReport;
import ie.gaus.rocksteady.Finding;
import ie.gaus.rocksteady.FunctionReport;
import ie.gaus.rocksteady.internal.bytecode.CompiledBody;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.Limits;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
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
  final boolean exact, baseline;
  final CodeRegistry registry = new CodeRegistry();
  private final long started = System.nanoTime();
  private long stopped = -1;

  // The findings of each body, by kind, pc and reason.
  private record Key(DiagnosticKind kind, int pc, String reason) {}

  static final class Event {
    long count;
  }

  private final Map<Code, Map<Key, Event>> events = new IdentityHashMap<>();
  private int size;

  // The last frame that a call without a frame made, and its finding. The next hook can find
  // that the frame has a different cause, and move the count there.
  Frame handed;
  int handedPc;
  Event handedEvent;

  /// Makes the records for a realm.
  ///
  /// @param sampling the time between samples, or zero for no sampler
  /// @param kinds the kinds of findings to record
  /// @param functions the maximum number of functions in a report
  /// @param exact true if the realm counts steps at the exact level
  /// @param baseline true if the realm runs only baseline code
  public RealmProbe(
      Duration sampling,
      Set<DiagnosticKind> kinds,
      int functions,
      boolean exact,
      boolean baseline) {
    this.sampling = sampling;
    this.kinds = kinds;
    this.functions = functions;
    this.exact = exact;
    this.baseline = baseline;
  }

  /// Adds one to the count of a finding.
  ///
  /// @return the finding, or null if the realm does not record the kind or has too many findings
  Event record(Code code, DiagnosticKind kind, int pc, String reason) {
    if (!kinds.contains(kind)) return null;
    var found = events.computeIfAbsent(code, k -> new HashMap<>());
    var key = new Key(kind, pc, reason);
    Event event = found.get(key);
    if (event == null) {
      if (size >= Limits.DIAGNOSTIC_FINDINGS) return null;
      found.put(key, event = new Event());
      size++;
    }
    event.count++;
    return event;
  }

  // A finding that had a different cause. A finding with no count does not show in a report.
  void uncount(Event event) {
    if (event != null) event.count--;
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
    var names = registry.codes();
    var reports = new ArrayList<FunctionReport>();
    var weights = new IdentityHashMap<FunctionReport, Long>();
    events.forEach(
        (code, found) -> {
          String name = registry.name(code, names);
          var findings = new ArrayList<Finding>();
          long total = 0;
          for (var entry : found.entrySet()) {
            long count = entry.getValue().count;
            if (count <= 0) continue;
            Key key = entry.getKey();
            findings.add(
                new Finding(
                    key.kind(), registry.position(code, key.pc(), name), key.reason(), count, 0));
            total += count;
          }
          if (findings.isEmpty()) return;
          findings.sort(
              Comparator.comparingLong(Finding::count)
                  .reversed()
                  .thenComparing(Finding::kind)
                  .thenComparing(f -> f.position().line())
                  .thenComparing(f -> f.position().column()));
          var report =
              new FunctionReport(
                  registry.function(code, name), 0, 0, 0, tier(code), List.of(), findings);
          reports.add(report);
          weights.put(report, total);
        });
    reports.sort(
        Comparator.<FunctionReport>comparingLong(weights::get)
            .reversed()
            .thenComparing(r -> r.function().source())
            .thenComparing(r -> r.function().line())
            .thenComparing(r -> r.function().column()));
    return new DiagnosticReport(
        Duration.ofNanos(end - started),
        0,
        0,
        reports.subList(0, Math.min(functions, reports.size())),
        List.of());
  }

  private String tier(Code code) {
    if (baseline) return "baseline";
    return CompiledBody.of(code).level(exact).state(code);
  }
}
