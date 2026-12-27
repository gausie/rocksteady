package ie.gaus.rocksteady.internal.diagnostics;

import ie.gaus.rocksteady.DiagnosticKind;
import ie.gaus.rocksteady.DiagnosticReport;
import ie.gaus.rocksteady.Finding;
import ie.gaus.rocksteady.FunctionReport;
import ie.gaus.rocksteady.JsFrame;
import ie.gaus.rocksteady.internal.bytecode.CompiledBody;
import ie.gaus.rocksteady.internal.compiler.LocalLowering;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.Limits;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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
  final SiteRecords sites = new SiteRecords();
  private final long started = System.nanoTime();
  private long stopped = -1;

  // The findings of each body, by kind, pc and reason.
  private record Key(DiagnosticKind kind, int pc, String reason) {}

  static final class Event {
    long count;
    int shapes;
  }

  private final Map<Code, Map<Key, Event>> events = new IdentityHashMap<>();

  // The position of a finding that belongs to no function.
  private static final JsFrame NOWHERE = new JsFrame("", "", 0, 0);
  private int size;

  // The last frame that a call without a frame made, and its finding. The next hook can find
  // that the frame has a different cause, and move the count there.
  Frame handed;
  int handedPc;
  Event handedEvent;

  // The reason of an element access that a call without an activation declined, and its pc. The
  // frame that the call makes next gives the function.
  String declined;
  int declinedPc;
  // The frame that the call made after the access declined. It can decline the access again.
  Frame retried;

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
    return record(code, kind, pc, reason, 0);
  }

  /// Adds one to the count of a finding, and keeps the largest number of shapes or functions.
  ///
  /// @return the finding, or null if the realm does not record the kind or has too many findings
  Event record(Code code, DiagnosticKind kind, int pc, String reason, int shapes) {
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
    event.shapes = Math.max(event.shapes, shapes);
    return event;
  }

  // A finding that had a different cause. A finding with no count does not show in a report.
  void uncount(Event event) {
    if (event != null) event.count--;
  }

  // The pc of each name site of a body: the GET, SET and RESOLVE instructions in their order.
  private final Map<Code, int[]> namePcs = new IdentityHashMap<>();

  /// Gives the pc of a name site, numbered as optimized code numbers them.
  ///
  /// @return the pc, or -1 if the body has fewer sites
  int namePc(Code code, int site) {
    int[] pcs = namePcs.get(code);
    if (pcs == null) {
      var body = code.instructions();
      pcs = new int[body.size()];
      int n = 0;
      for (int pc = 0; pc < body.size(); pc++) {
        var op = body.get(pc).op();
        if (op == Op.GET || op == Op.SET || op == Op.RESOLVE) pcs[n++] = pc;
      }
      pcs = Arrays.copyOf(pcs, n);
      if (namePcs.size() < Limits.DIAGNOSTIC_FINDINGS) namePcs.put(code, pcs);
    }
    return site < pcs.length ? pcs[site] : -1;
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
    // The events of the realm and the findings of the sites, merged by body, kind, pc and reason.
    var merged = new IdentityHashMap<Code, Map<Key, Event>>();
    events.forEach(
        (code, byKey) ->
            byKey.forEach((key, event) -> merge(merged, code, key, event.count, event.shapes)));
    var unattributed = new ArrayList<Finding>();
    var codes = Collections.newSetFromMap(new IdentityHashMap<Code, Boolean>());
    codes.addAll(names.keySet());
    codes.addAll(events.keySet());
    sites.report(
        codes,
        exact,
        kinds,
        (code, kind, pc, reason, count, shapes) -> {
          if (code == null) unattributed.add(new Finding(kind, NOWHERE, reason, count, shapes));
          else merge(merged, code, new Key(kind, pc, reason), count, shapes);
        });
    var found = new IdentityHashMap<Code, List<Finding>>();
    merged.forEach(
        (code, byKey) -> {
          String name = registry.name(code, names);
          byKey.forEach(
              (key, event) -> {
                if (event.count <= 0) return;
                var position = registry.position(code, key.pc(), name);
                found
                    .computeIfAbsent(code, k -> new ArrayList<>())
                    .add(
                        new Finding(key.kind(), position, key.reason(), event.count, event.shapes));
              });
        });
    if (baseline) {
      if (kinds.contains(DiagnosticKind.KEPT_IN_BASELINE))
        unattributed.add(
            new Finding(
                DiagnosticKind.KEPT_IN_BASELINE,
                NOWHERE,
                "the realm uses ExecutionMode.BASELINE",
                1,
                0));
    }
    if (kinds.contains(DiagnosticKind.HEAP_SCOPE))
      for (Code code : names.keySet()) {
        if (code.pending() == null) continue;
        var kept = LocalLowering.keptReason(code);
        if (kept == null) continue;
        var position = registry.position(code, kept.pc(), registry.name(code, names));
        found
            .computeIfAbsent(code, k -> new ArrayList<>())
            .add(new Finding(DiagnosticKind.HEAP_SCOPE, position, kept.reason(), 1, 0));
      }
    if (!baseline) {
      for (Code code : codes) {
        var finding = TierReasons.of(this, code, registry.name(code, names));
        if (finding != null) found.computeIfAbsent(code, k -> new ArrayList<>()).add(finding);
      }
    }
    var reports = new ArrayList<FunctionReport>();
    var weights = new IdentityHashMap<FunctionReport, Long>();
    found.forEach(
        (code, findings) -> {
          findings.sort(
              Comparator.comparingLong(Finding::count)
                  .reversed()
                  .thenComparing(Finding::kind)
                  .thenComparing(f -> f.position().line())
                  .thenComparing(f -> f.position().column()));
          String name = registry.name(code, names);
          var report =
              new FunctionReport(
                  registry.function(code, name), 0, 0, 0, tier(code), List.of(), findings);
          reports.add(report);
          weights.put(report, findings.stream().mapToLong(Finding::count).sum());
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
        unattributed);
  }

  private static void merge(
      Map<Code, Map<Key, Event>> merged, Code code, Key key, long count, int shapes) {
    var event =
        merged.computeIfAbsent(code, k -> new HashMap<>()).computeIfAbsent(key, k -> new Event());
    event.count += count;
    event.shapes = Math.max(event.shapes, shapes);
  }

  // The code that the function runs now, for a person.
  private String tier(Code code) {
    if (baseline) return "baseline";
    var decisions = CompiledBody.of(code).level(exact).decisions(code);
    if (decisions.refused()) return "baseline";
    if (decisions.specialized()) return "specialized";
    return decisions.generic() ? "generic" : "baseline";
  }
}
