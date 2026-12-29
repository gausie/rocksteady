package ie.gaus.rocksteady.internal.diagnostics;

import ie.gaus.rocksteady.DiagnosticKind;
import ie.gaus.rocksteady.DiagnosticReport;
import ie.gaus.rocksteady.Finding;
import ie.gaus.rocksteady.FunctionReport;
import ie.gaus.rocksteady.JsFrame;
import ie.gaus.rocksteady.LineTime;
import ie.gaus.rocksteady.internal.bytecode.CompiledBody;
import ie.gaus.rocksteady.internal.bytecode.Explanation;
import ie.gaus.rocksteady.internal.compiler.LocalLowering;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.Limits;
import java.lang.ref.Cleaner;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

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
  // Whether the final report goes to JFR events. False without the module jdk.jfr.
  private final boolean jfrEvents;
  final CodeRegistry registry = new CodeRegistry();
  final SiteRecords sites = new SiteRecords();
  private final long started = System.nanoTime();
  // The sampler stops on a thread of the cleaner if the host does not stop it.
  private static final Cleaner CLEANER = Cleaner.create();
  // The samples, the action that stops the sampler, and the state of the sampler for a person. The
  // counts and the action are null without a sampler.
  private final SampleCounts counts;
  private final Runnable sampler;
  private final String state;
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
  // The last change of the variables that has a cause other than new declarations, its variable
  // or function, and the binding epoch after it.
  int change;
  String changeDetail;
  long changedEpoch = -1;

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
  /// @param events true to write the findings of the final report as JFR events
  public RealmProbe(
      Duration sampling,
      Set<DiagnosticKind> kinds,
      int functions,
      boolean exact,
      boolean baseline,
      boolean events) {
    this.sampling = sampling;
    this.kinds = kinds;
    this.functions = functions;
    this.exact = exact;
    this.baseline = baseline;
    this.jfrEvents = events && jfr();
    if (sampling.isZero()) {
      counts = null;
      sampler = null;
      state = "sampling is off";
      return;
    }
    if (!jfr()) {
      counts = null;
      sampler = null;
      state =
          "sampling is not available: the module jdk.jfr is not in the module graph. Add"
              + " --add-modules jdk.jfr";
      return;
    }
    var samples = new SampleCounts();
    Runnable started;
    String result;
    try {
      started = JfrSampler.start(sampling, Thread.currentThread(), samples);
      result = "JFR takes a sample each " + sampling.toMillis() + " ms";
    } catch (RuntimeException | Error e) {
      started = null;
      result = "sampling is not available: JFR did not start: " + e.getMessage();
    }
    counts = started == null ? null : samples;
    sampler = started;
    state = result;
  }

  /// Stops the sampler when the realm becomes unreachable, if the host does not stop the diagnostic
  /// mode first.
  ///
  /// @param realm the realm that has this probe
  public void watch(Object realm) {
    if (sampler != null) CLEANER.register(realm, sampler);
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

  // A finding that had a different cause. A finding with no count is not in a report.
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

  /// Stops the records and the sampler. A later report gives the same window.
  ///
  /// @return true for the first stop
  public boolean stop() {
    if (stopped >= 0) return false;
    stopped = System.nanoTime();
    if (sampler != null) sampler.run();
    return true;
  }

  /// Writes the findings of a report as JFR events, if the settings ask for them.
  ///
  /// @param report the final report
  public void emit(DiagnosticReport report) {
    if (jfrEvents) JfrFindings.emit(report);
  }

  // Whether this module can use the JFR API.
  private static boolean jfr() {
    var jfr = ModuleLayer.boot().findModule("jdk.jfr");
    return jfr.isPresent() && RealmProbe.class.getModule().canRead(jfr.get());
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
    var starts = sites.starts(codes, exact);
    sites.report(
        starts,
        kinds,
        (code, kind, pc, reason, count, shapes) -> {
          if (code == null) unattributed.add(new Finding(kind, NOWHERE, reason, count, shapes));
          else merge(merged, code, new Key(kind, pc, reason), count, shapes);
        });
    merged.forEach(RealmProbe::withStatements);
    var found = new IdentityHashMap<Code, List<Finding>>();
    var explained = new IdentityHashMap<Code, Explanation>();
    merged.forEach(
        (code, byKey) -> {
          String name = registry.name(code, names);
          // A site that went from a few shapes or functions to too many gives one finding.
          var many = new HashSet<Integer>();
          byKey.forEach(
              (key, event) -> {
                if (event.count > 0
                    && (key.kind() == DiagnosticKind.MEGAMORPHIC_CALL
                        || key.kind() == DiagnosticKind.MEGAMORPHIC_PROPERTY)) many.add(key.pc());
              });
          byKey.forEach(
              (key, event) -> {
                if (event.count <= 0) return;
                if ((key.kind() == DiagnosticKind.POLYMORPHIC_CALL
                        || key.kind() == DiagnosticKind.POLYMORPHIC_PROPERTY)
                    && many.contains(key.pc())) return;
                var position = registry.position(code, key.pc(), name);
                String reason = explained(code, key, event, name, explained);
                if (reason == null) return;
                found
                    .computeIfAbsent(code, k -> new ArrayList<>())
                    .add(new Finding(key.kind(), position, reason, event.count, event.shapes));
              });
        });
    if (!baseline)
      for (Code code : names.keySet()) {
        String name = registry.name(code, names);
        // Nothing calls the code of a script or a module.
        if (name.isEmpty()) continue;
        var explanation = explain(code, explained);
        if (explanation == null) continue;
        var position = registry.position(code, -1, name);
        var list = found.computeIfAbsent(code, k -> new ArrayList<>());
        // HEAP_SCOPE tells the cause of a scope on the heap better.
        if (explanation.frameless() != null
            && kinds.contains(DiagnosticKind.FRAME_HANDOVER)
            && !(explanation.frameless() == Explanation.Refusal.HEAP_SCOPE
                && kinds.contains(DiagnosticKind.HEAP_SCOPE)
                && LocalLowering.keptReason(code) != null))
          list.add(
              new Finding(
                  DiagnosticKind.FRAME_HANDOVER,
                  position,
                  Messages.frameless(explanation.frameless()),
                  1,
                  0));
        if (explanation.mixedReturn()
            && kinds.contains(DiagnosticKind.NO_TYPED_ENTRY)
            && list.stream().noneMatch(f -> f.kind() == DiagnosticKind.NO_TYPED_ENTRY))
          list.add(
              new Finding(DiagnosticKind.NO_TYPED_ENTRY, position, Messages.MIXED_RETURN, 1, 0));
        if (list.isEmpty()) found.remove(code);
      }
    if (baseline) {
      if (kinds.contains(DiagnosticKind.KEPT_IN_BASELINE))
        unattributed.add(
            new Finding(DiagnosticKind.KEPT_IN_BASELINE, NOWHERE, Messages.BASELINE_MODE, 1, 0));
    }
    if (kinds.contains(DiagnosticKind.HEAP_SCOPE))
      for (Code code : names.keySet()) {
        if (code.pending() == null) continue;
        var kept = LocalLowering.keptReason(code);
        if (kept == null) continue;
        var position = registry.position(code, kept.pc(), registry.name(code, names));
        found
            .computeIfAbsent(code, k -> new ArrayList<>())
            .add(
                new Finding(
                    DiagnosticKind.HEAP_SCOPE, position, Messages.heapScope(kept.reason()), 1, 0));
      }
    if (!baseline) {
      for (Code code : codes) {
        var finding = TierReasons.of(this, code, registry.name(code, names));
        if (finding != null) found.computeIfAbsent(code, k -> new ArrayList<>()).add(finding);
      }
    }
    var time = times(starts);
    var reports = new ArrayList<FunctionReport>();
    var weights = new IdentityHashMap<FunctionReport, Long>();
    var functionCodes = Collections.newSetFromMap(new IdentityHashMap<Code, Boolean>());
    functionCodes.addAll(found.keySet());
    functionCodes.addAll(time.keySet());
    for (Code code : functionCodes) {
      var findings = found.getOrDefault(code, new ArrayList<>());
      String name = registry.name(code, names);
      var t = time.getOrDefault(code, new Time());
      var lines = new ArrayList<LineTime>();
      var byLine = new HashMap<Integer, Long>();
      t.lines.forEach(
          (pc, n) -> {
            var position = registry.position(code, pc, name);
            lines.add(new LineTime(position, n));
            byLine.merge(position.line(), n, Long::sum);
          });
      findings.sort(
          Comparator.comparingLong((Finding f) -> byLine.getOrDefault(f.position().line(), 0L))
              .thenComparingLong(Finding::count)
              .reversed()
              .thenComparing(Finding::kind)
              .thenComparing(f -> f.position().line())
              .thenComparing(f -> f.position().column()));
      lines.sort(
          Comparator.comparingLong(LineTime::samples)
              .reversed()
              .thenComparing(l -> l.position().line())
              .thenComparing(l -> l.position().column()));
      var report =
          new FunctionReport(
              registry.function(code, name),
              t.self,
              t.total,
              t.self == 0 ? 0 : (double) t.baseline / t.self,
              tier(code),
              lines.subList(0, Math.min(Limits.DIAGNOSTIC_LINES, lines.size())),
              findings);
      reports.add(report);
      weights.put(report, findings.stream().mapToLong(Finding::count).sum());
    }
    reports.sort(
        Comparator.comparingLong(FunctionReport::selfSamples)
            .thenComparingLong(FunctionReport::totalSamples)
            .thenComparingLong(weights::get)
            .reversed()
            .thenComparing(r -> r.function().source())
            .thenComparing(r -> r.function().line())
            .thenComparing(r -> r.function().column()));
    return new DiagnosticReport(
        Duration.ofNanos(end - started),
        counts == null ? 0 : counts.samples.sum(),
        counts == null ? 0 : counts.guestSamples.sum(),
        state,
        reports.subList(0, Math.min(functions, reports.size())),
        unattributed);
  }

  // The samples of one function.
  private static final class Time {
    long self, total, baseline;
    final Map<Integer, Long> lines = new HashMap<>();
  }

  // The samples of each function. A class of baseline code can serve more than one function. Then
  // the functions share its samples in equal parts.
  private Map<Code, Time> times(Map<Class<?>, List<SiteRecords.Start>> starts) {
    var time = new IdentityHashMap<Code, Time>();
    if (counts == null) return time;
    var byName = new HashMap<String, List<SiteRecords.Start>>();
    starts.forEach((owner, list) -> byName.put(owner.getName(), list));
    counts.self.forEach(
        (owner, n) ->
            share(
                byName.get(owner),
                n.sum(),
                time,
                (t, part) -> {
                  t.self += part;
                  if (SampleCounts.baseline(owner)) t.baseline += part;
                }));
    counts.total.forEach(
        (owner, n) -> share(byName.get(owner), n.sum(), time, (t, part) -> t.total += part));
    counts.lines.forEach(
        (line, n) -> {
          var list = byName.get(line.owner());
          if (list == null || SampleCounts.baseline(line.owner())) return;
          for (var start : list)
            time.computeIfAbsent(start.code(), k -> new Time())
                .lines
                .merge(start.pc() + line.pc(), n.sum(), Long::sum);
        });
    return time;
  }

  private interface Part {
    void add(Time time, long part);
  }

  private static void share(
      List<SiteRecords.Start> list, long samples, Map<Code, Time> time, Part part) {
    if (list == null) return;
    // A body can have more than one start in a class that it shares with itself.
    var seen = Collections.newSetFromMap(new IdentityHashMap<Code, Boolean>());
    var bodies = new ArrayList<Code>();
    for (var start : list) if (seen.add(start.code())) bodies.add(start.code());
    for (int k = 0; k < bodies.size(); k++) {
      long each = samples / bodies.size() + (k < samples % bodies.size() ? 1 : 0);
      if (each > 0) part.add(time.computeIfAbsent(bodies.get(k), c -> new Time()), each);
    }
  }

  // The text of a finding. The optimizer gives the cause of some findings. The report knows the
  // count of the functions of a call site only at this point.
  private String explained(
      Code code, Key key, Event event, String name, Map<Code, Explanation> explained) {
    String reason = key.reason();
    if (key.kind() == DiagnosticKind.POLYMORPHIC_CALL && reason.equals(Probes.SEVERAL_FUNCTIONS))
      return Messages.polymorphicCall(event.shapes);
    if (key.kind() == DiagnosticKind.NO_TYPED_ENTRY && reason.equals(Messages.NO_TYPED)) {
      var explanation = explain(code, explained);
      if (explanation != null && explanation.typed() != null)
        return reason + " " + Messages.typed(explanation.typed(), explanation.parameter());
    }
    if (key.kind() == DiagnosticKind.FRAME_HANDOVER
        && reason.equals(Messages.handover(code, key.pc(), null, null))) {
      var explanation = explain(code, explained);
      var why = explanation == null ? null : explanation.handovers().get(key.pc());
      if (why != null) {
        // A different finding at the same place, for example ELEMENT_DECLINED, tells more.
        if (why.cause() == Explanation.Cause.DECLINED && others(code, key)) return null;
        var at = registry.position(code, why.at(), name);
        return Messages.handover(code, key.pc(), why, at.line() + ":" + at.column());
      }
    }
    return reason;
  }

  // Puts the name lookups that each with statement makes slow in one finding at the statement.
  private static void withStatements(Code code, Map<Key, Event> byKey) {
    var names = new TreeMap<Integer, TreeMap<Integer, String>>();
    var counts = new HashMap<Integer, Long>();
    for (var it = byKey.entrySet().iterator(); it.hasNext(); ) {
      var entry = it.next();
      var key = entry.getKey();
      if (key.kind() != DiagnosticKind.NAME_CACHE_MISS || !key.reason().startsWith(Probes.WITH))
        continue;
      it.remove();
      int with = key.pc();
      var body = code.instructions();
      while (with >= 0 && !(body.get(with).op() == Op.ENTER && body.get(with).left() < 0)) with--;
      names
          .computeIfAbsent(with, k -> new TreeMap<>())
          .put(key.pc(), key.reason().substring(Probes.WITH.length()));
      counts.merge(with, entry.getValue().count, Math::max);
    }
    names.forEach(
        (with, byPc) -> {
          var event = new Event();
          event.count = counts.get(with);
          var unique = byPc.values().stream().distinct().toList();
          byKey.put(
              new Key(DiagnosticKind.NAME_CACHE_MISS, with, Messages.nameWith(unique)), event);
        });
  }

  // Whether the code has a finding of a different kind at the pc of the key.
  private boolean others(Code code, Key key) {
    var byKey = events.get(code);
    if (byKey == null) return false;
    for (var other : byKey.entrySet())
      if (other.getKey().pc() == key.pc()
          && other.getKey().kind() != key.kind()
          && other.getValue().count > 0) return true;
    return false;
  }

  // What the optimizer decided about the code that a function runs now, or null. A report asks
  // once for each function.
  private Explanation explain(Code code, Map<Code, Explanation> explained) {
    if (baseline || code.loweredInstructions() == null) return null;
    if (explained.containsKey(code)) return explained.get(code);
    var explanation = CompiledBody.of(code).level(exact).explain(code);
    explained.put(code, explanation);
    return explanation;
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
    if (baseline) return Messages.tier(true, false, false);
    var decisions = CompiledBody.of(code).level(exact).decisions(code);
    return Messages.tier(decisions.refused(), decisions.specialized(), decisions.generic());
  }
}
