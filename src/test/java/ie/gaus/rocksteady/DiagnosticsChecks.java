package ie.gaus.rocksteady;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import jdk.jfr.consumer.RecordingStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/// Checks of the diagnostic mode and its report.
final class DiagnosticsChecks {
  private static Realm diagnosed() {
    return diagnosed(ExecutionMode.TIERED);
  }

  private static Realm diagnosed(ExecutionMode mode) {
    return Realm.builder()
        .execution(mode)
        .diagnostics(Diagnostics.defaults().sampling(Duration.ZERO))
        .build();
  }

  private static final String PARAMETER_A =
      "Parameter `a` was a number on earlier calls and is now a string. The engine optimized the"
          + " function for numbers and must do the work again.";

  // The report of a script that runs in a new realm.
  private static DiagnosticReport report(ExecutionMode mode, String source) {
    var realm = diagnosed(mode);
    realm.run(Engine.compile(source, "t.js"));
    return realm.stopDiagnostics();
  }

  private static FunctionReport function(DiagnosticReport report, String name) {
    return report.functions().stream()
        .filter(f -> f.function().function().equals(name))
        .findFirst()
        .orElseThrow();
  }

  private static List<Finding> findings(FunctionReport function, DiagnosticKind kind) {
    return function.findings().stream().filter(f -> f.kind() == kind).toList();
  }

  @Test
  void reportNeedsTheDiagnosticMode() {
    var realm = new Realm();
    assertThatThrownBy(realm::diagnosticReport).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(realm::stopDiagnostics).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void emptyScriptGivesEmptyReport() {
    var realm = diagnosed();
    realm.run(Engine.compile("1 + 2"));
    var report = realm.diagnosticReport();
    assertThat(report.functions()).isEmpty();
    assertThat(report.unattributed()).isEmpty();
    assertThat(report.samples()).isZero();
    assertThat(report.window().isNegative()).isFalse();
  }

  @Test
  void stopKeepsTheFinalReport() throws Exception {
    var realm = diagnosed();
    var last = realm.stopDiagnostics();
    Thread.sleep(5);
    assertThat(realm.diagnosticReport().window()).isEqualTo(last.window());
    assertThat(realm.stopDiagnostics().window()).isEqualTo(last.window());
    assertThat(realm.run(Engine.compile("6 * 7"))).isEqualTo(42d);
  }

  @Test
  void reportBelongsToTheThreadOfTheRealm() throws Exception {
    var realm = diagnosed();
    var thread =
        new Thread(
            () ->
                assertThatThrownBy(realm::diagnosticReport)
                    .isInstanceOf(IllegalStateException.class));
    thread.start();
    thread.join();
  }

  @Test
  void settingsRejectBadValues() {
    var settings = Diagnostics.defaults();
    assertThatThrownBy(() -> settings.sampling(Duration.ofMillis(-1)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> settings.functions(0)).isInstanceOf(IllegalArgumentException.class);
    assertThat(settings.only(Set.of(DiagnosticKind.OPTIMIZED_EXIT)).kinds)
        .containsExactly(DiagnosticKind.OPTIMIZED_EXIT);
  }

  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void failedSpeculationNamesTheParameter(ExecutionMode mode) {
    var report =
        report(
            mode,
            """
            function add(a, b) { return a + b; }
            for (var i = 0; i < 3000; i++) add(i, 1);
            add("s", 1);
            """);
    if (mode == ExecutionMode.BASELINE) {
      assertThat(report.functions()).isEmpty();
      return;
    }
    var add = function(report, "add");
    assertThat(add.function()).isEqualTo(new JsFrame("t.js", "add", 1, 1));
    assertThat(add.findings())
        .containsExactly(
            new Finding(
                DiagnosticKind.SPECULATION_FAILED,
                new JsFrame("t.js", "add", 1, 1),
                PARAMETER_A,
                1,
                0));
  }

  @ParameterizedTest
  @EnumSource(
      value = ExecutionMode.class,
      names = {"TIERED", "EAGER"})
  void frameOfAFailedGuardIsNotAHandover(ExecutionMode mode) {
    var report =
        report(
            mode,
            """
            function g(x) { return x * 2; }
            function h(x) { return g(x) + 1; }
            for (var i = 0; i < 3000; i++) h(i);
            h("q");
            """);
    var g = function(report, "g");
    assertThat(findings(g, DiagnosticKind.SPECULATION_FAILED)).hasSize(1);
    assertThat(findings(g, DiagnosticKind.FRAME_HANDOVER)).isEmpty();
    // The caller has no frame, so it makes one when its callee leaves a frame.
    var handover = findings(function(report, "h"), DiagnosticKind.FRAME_HANDOVER);
    assertThat(handover).hasSize(1);
    assertThat(handover.getFirst().reason())
        .isEqualTo(
            "The function that this call calls changed to slower code, so this function also"
                + " continues in slower code after the call.");
    assertThat(handover.getFirst().position()).isEqualTo(new JsFrame("t.js", "h", 2, 25));
  }

  @ParameterizedTest
  @EnumSource(
      value = ExecutionMode.class,
      names = {"TIERED", "EAGER"})
  void exitNamesTheInstruction(ExecutionMode mode) {
    var report =
        report(
            mode,
            """
            function make(n) {
              var t = 0;
              for (var i = 0; i < n; i++) { class A {} t += i; }
              return t;
            }
            for (var i = 0; i < 300; i++) make(20);
            """);
    var exits = findings(function(report, "make"), DiagnosticKind.OPTIMIZED_EXIT);
    assertThat(exits).hasSize(1);
    assertThat(exits.getFirst().reason())
        .isEqualTo(
            "The engine cannot optimize the class, so the function continues in slower code from"
                + " here.");
    assertThat(exits.getFirst().position().line()).isEqualTo(3);
    assertThat(exits.getFirst().count()).isPositive();
  }

  @Test
  void countsAgreeWithTheCounters() {
    var realm = diagnosed(ExecutionMode.EAGER);
    realm.run(
        Engine.compile(
            """
            function add(a, b) { return a + b; }
            for (var i = 0; i < 300; i++) add(i, 1);
            add("s", 1);
            for (var i = 0; i < 300; i++) add(i, 1);
            add(1, "s");
            function make(n) { var t = 0; for (var i = 0; i < n; i++) { class A {} t++; } return t; }
            for (var i = 0; i < 50; i++) make(3);
            """));
    var counters = realm.diagnostics();
    var report = realm.stopDiagnostics();
    long failed = 0, exits = 0;
    for (var function : report.functions())
      for (var finding : function.findings()) {
        if (finding.kind() == DiagnosticKind.SPECULATION_FAILED) failed += finding.count();
        if (finding.kind() == DiagnosticKind.OPTIMIZED_EXIT) exits += finding.count();
      }
    assertThat(failed).isEqualTo(counters.get("deoptimizations")).isPositive();
    assertThat(exits).isEqualTo(counters.get("optimizedExits")).isPositive();
  }

  @Test
  void onlyRecordsTheChosenKinds() {
    var realm =
        Realm.builder()
            .execution(ExecutionMode.EAGER)
            .diagnostics(
                Diagnostics.defaults()
                    .sampling(Duration.ZERO)
                    .only(Set.of(DiagnosticKind.OPTIMIZED_EXIT)))
            .build();
    realm.run(
        Engine.compile(
            """
            function add(a, b) { return a + b; }
            for (var i = 0; i < 300; i++) add(i, 1);
            add("s", 1);
            """));
    assertThat(realm.stopDiagnostics().functions()).isEmpty();
  }

  @Test
  void reportKeepsTheFunctionLimit() {
    var realm =
        Realm.builder()
            .execution(ExecutionMode.EAGER)
            .diagnostics(Diagnostics.defaults().sampling(Duration.ZERO).functions(1))
            .build();
    realm.run(
        Engine.compile(
            """
            function a(x) { return x + 1; }
            function b(n) { var t = 0; for (var i = 0; i < n; i++) { class A {} t++; } return t; }
            for (var i = 0; i < 300; i++) { a(i); b(3); }
            a("s");
            """));
    var functions = realm.stopDiagnostics().functions();
    assertThat(functions).hasSize(1);
    assertThat(functions.getFirst().function().function()).isEqualTo("b");
  }

  @ParameterizedTest
  @EnumSource(
      value = ExecutionMode.class,
      names = {"TIERED", "EAGER"})
  void failedGuardsKeepGenericCode(ExecutionMode mode) {
    var source =
        new StringBuilder("function f(a, b, c, d, e, g) { return a + b + c + d + e + g; }\n");
    String warm = "for (var i = 0; i < 3000; i++) f(i, i, i, i, i, i);\n";
    String[] calls = {
      "f('s', 1, 1, 1, 1, 1);", "f(1, 's', 1, 1, 1, 1);", "f(1, 1, 's', 1, 1, 1);",
      "f(1, 1, 1, 's', 1, 1);", "f(1, 1, 1, 1, 's', 1);", "f(1, 1, 1, 1, 1, 's');"
    };
    for (String call : calls) source.append(warm).append(call).append('\n');
    source.append(warm);
    var f = function(report(mode, source.toString()), "f");
    assertThat(f.tier()).isEqualTo("optimized for all types");
    var kept = findings(f, DiagnosticKind.KEPT_GENERIC);
    assertThat(kept).hasSize(1);
    assertThat(kept.getFirst().position()).isEqualTo(new JsFrame("t.js", "f", 1, 1));
    assertThat(kept.getFirst().reason())
        .matches(
            "Values of new types reached the function many times, so the engine stopped after"
                + " \\d+ attempts and optimized it for all types\\. The values with new types: .*")
        .contains("parameter `a`", "parameter `b`");
  }

  @Test
  void largeFunctionStaysInBaseline() {
    var source = new StringBuilder("function big() {\n  var v0 = 0;\n");
    for (int k = 1; k < 1200; k++)
      source.append("  var v").append(k).append(" = v").append(k - 1).append(" + 1;\n");
    source.append("  return v1199;\n}\nfor (var i = 0; i < 3; i++) big();\n");
    var big = function(report(ExecutionMode.EAGER, source.toString()), "big");
    assertThat(big.tier()).isEqualTo("not optimized");
    var kept = findings(big, DiagnosticKind.KEPT_IN_BASELINE);
    assertThat(kept).hasSize(1);
    assertThat(kept.getFirst().reason())
        .matches(
            "The engine does not optimize the function, because it is too large \\(\\d+ units of"
                + " work, more than the limit of \\d+\\)\\. Split it into smaller functions\\.");
  }

  @Test
  void baselineModeIsOneFinding() {
    var report =
        report(
            ExecutionMode.BASELINE,
            """
            function add(a, b) { return a + b; }
            for (var i = 0; i < 3000; i++) add(i, 1);
            """);
    assertThat(report.functions()).isEmpty();
    assertThat(report.unattributed())
        .extracting(Finding::kind)
        .containsExactly(DiagnosticKind.KEPT_IN_BASELINE);
  }

  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void readOfSeveralShapesIsPolymorphic(ExecutionMode mode) {
    // All realms share the sites, so each mode reads its own key.
    String x = "x" + mode.ordinal();
    var report =
        report(
            mode,
            """
            function get(o) { return o.x; }
            function one(o) { return o.z; }
            var all = [{ x: 1 }, { a: 1, x: 2 }, { b: 1, x: 3 }];
            for (var i = 0; i < 3000; i++) { get(all[i % 3]); one({ z: i }); }
            """
                .replace("x", x));
    var found = findings(function(report, "get"), DiagnosticKind.POLYMORPHIC_PROPERTY);
    assertThat(found).hasSize(1);
    assertThat(found.getFirst().position()).isEqualTo(new JsFrame("t.js", "get", 1, 28));
    assertThat(found.getFirst().shapes()).isEqualTo(3);
    assertThat(found.getFirst().reason())
        .isEqualTo(
            "The read of property `"
                + x
                + "` sees objects of 3 different shapes. Give these objects the same properties in"
                + " the same order.");
    // A shared baseline site does not give the finding to a function with a different key.
    assertThat(report.functions()).noneMatch(f -> f.function().function().equals("one"));
  }

  // Each object keeps y in a different slot. A site that writes one slot of many shapes tests the
  // key in that slot, and is not slow.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void writeOfManyShapesIsMegamorphic(ExecutionMode mode) {
    String y = "y" + mode.ordinal();
    var report =
        report(
            mode,
            """
            function set(o) { o.y = 1; }
            var all = [];
            for (var k = 0; k < 8; k++) {
              var o = {};
              for (var j = 0; j <= k; j++) o["p" + j] = j;
              o.y = 0;
              all.push(o);
            }
            for (var i = 0; i < 3000; i++) set(all[i % 8]);
            """
                .replace("y", y));
    var found = findings(function(report, "set"), DiagnosticKind.MEGAMORPHIC_PROPERTY);
    assertThat(found).hasSize(1);
    assertThat(found.getFirst().position().line()).isEqualTo(1);
    assertThat(found.getFirst().shapes()).isEqualTo(8);
    assertThat(found.getFirst().count()).isGreaterThan(8);
    assertThat(found.getFirst().reason())
        .isEqualTo(
            "The write to property `"
                + y
                + "` sees objects of 8 different shapes. More than 4 shapes make it much slower."
                + " Give these objects the same properties in the same order.");
  }

  @ParameterizedTest
  @EnumSource(
      value = ExecutionMode.class,
      names = {"TIERED", "EAGER"})
  void readPastTheEndIsDeclined(ExecutionMode mode) {
    var report =
        report(
            mode,
            """
            function at(a, i) { return a[i]; }
            var all = [1, 2, 3];
            for (var i = 0; i < 3000; i++) at(all, i % 4);
            """);
    var found = findings(function(report, "at"), DiagnosticKind.ELEMENT_DECLINED);
    assertThat(found).hasSize(1);
    assertThat(found.getFirst().reason())
        .isEqualTo(
            "The read of an element is slow: the index is past the end of the array, or the array"
                + " has a hole there. Keep arrays without holes and stay within `length`.");
    assertThat(found.getFirst().position().line()).isEqualTo(1);
    assertThat(found.getFirst().count()).isPositive();
  }

  @ParameterizedTest
  @EnumSource(
      value = ExecutionMode.class,
      names = {"TIERED", "EAGER"})
  void writeWithAGapIsDeclined(ExecutionMode mode) {
    var report =
        report(
            mode,
            """
            function put(a, i) { a[i] = i; }
            for (var i = 0; i < 3000; i++) put([], 2);
            """);
    var found = findings(function(report, "put"), DiagnosticKind.ELEMENT_DECLINED);
    assertThat(found).hasSize(1);
    assertThat(found.getFirst().reason())
        .isEqualTo(
            "The write to an element is slow: the write makes a hole in the array. Add elements in"
                + " order, without gaps.");
    assertThat(found.getFirst().position().line()).isEqualTo(1);
    // The frame that the call makes tries the write again. That is not a second finding.
    if (mode == ExecutionMode.EAGER) assertThat(found.getFirst().count()).isEqualTo(3000);
  }

  // All realms share the call sites, so each mode compiles its own functions.
  private static DiagnosticReport calls(ExecutionMode mode) {
    return calls(mode, mode.ordinal() + 2);
  }

  // Each test that runs this script gives its own key, as a realm finds the sites that an earlier
  // realm filled.
  private static DiagnosticReport calls(ExecutionMode mode, int key) {
    return report(
        mode,
        """
        function a(x) { return x + 1; }
        function b(x) { return x + 2; }
        function c(x) { return x + 3; }
        function d(x) { return x + 4; }
        function e(x) { return x + 5; }
        function g(x) { return x + 6; }
        function call(f, x) { return f(x) + K; }
        function many(f, x) { return f(x) * K; }
        var some = [a, b, c], all = [a, b, c, d, e, g];
        for (var i = 0; i < 3000; i++) { call(some[i % 3], i); many(all[i % 6], i); }
        function keep(x) { return [x, K]; }
        function run(n) { var t = 0; for (var i = 0; i < n; i++) t += keep(i + 0.5).length; return t; }
        for (var i = 0; i < 200; i++) run(100);
        """
            .replace("K", String.valueOf(key)));
  }

  @ParameterizedTest
  @EnumSource(
      value = ExecutionMode.class,
      names = {"TIERED", "EAGER"})
  void callOfSeveralFunctionsIsPolymorphic(ExecutionMode mode) {
    var report = calls(mode);
    var found = findings(function(report, "call"), DiagnosticKind.POLYMORPHIC_CALL);
    assertThat(found).hasSize(1);
    assertThat(found.getFirst().position()).isEqualTo(new JsFrame("t.js", "call", 7, 31));
    assertThat(found.getFirst().shapes()).isEqualTo(3);
    assertThat(findings(function(report, "call"), DiagnosticKind.MEGAMORPHIC_CALL)).isEmpty();
    var many = findings(function(report, "many"), DiagnosticKind.MEGAMORPHIC_CALL);
    assertThat(many).hasSize(1);
    assertThat(many.getFirst().shapes()).isEqualTo(5);
    assertThat(many.getFirst().reason())
        .isEqualTo(
            "The call calls more than 4 different functions, so the engine stopped optimizing it."
                + " Call fewer different functions from one place.");
  }

  @ParameterizedTest
  @EnumSource(
      value = ExecutionMode.class,
      names = {"TIERED", "EAGER"})
  void numberToAnUntypedCalleeIsBoxed(ExecutionMode mode) {
    var report = calls(mode);
    var boxed = findings(function(report, "run"), DiagnosticKind.BOXED_CALL);
    assertThat(boxed).hasSize(1);
    assertThat(boxed.getFirst().position().line()).isEqualTo(12);
    assertThat(findings(function(report, "keep"), DiagnosticKind.NO_TYPED_ENTRY)).hasSize(1);
    assertThat(findings(function(report, "call"), DiagnosticKind.BOXED_CALL)).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(
      value = ExecutionMode.class,
      names = {"TIERED", "EAGER"})
  void missingTypedEntrySaysWhy(ExecutionMode mode) {
    var report = calls(mode, mode.ordinal() + 12);
    var found = findings(function(report, "keep"), DiagnosticKind.NO_TYPED_ENTRY);
    assertThat(found).hasSize(1);
    assertThat(found.getFirst().reason())
        .isEqualTo(
            "Calls pass numbers to this function, but the function cannot take them directly. So"
                + " each call allocates an object for each number. No parameter is always a"
                + " number, and the function does not always return a number.");
  }

  @ParameterizedTest
  @EnumSource(
      value = ExecutionMode.class,
      names = {"TIERED", "EAGER"})
  void handoverAtTheEntryNamesTheFirstFramedInstruction(ExecutionMode mode) {
    var report =
        report(
            mode,
            """
            function t(x) { try { return x + K; } catch (e) { return 0; } }
            function u(x) { return t(x) * 2; }
            for (var i = 0; i < 3000; i++) u(i);
            """
                .replace("K", String.valueOf(mode.ordinal() + 2)));
    var found = findings(function(report, "t"), DiagnosticKind.FRAME_HANDOVER);
    assertThat(found).hasSize(1);
    assertThat(found.getFirst().reason())
        .isEqualTo(
            "Each call to the function runs slower code, because of the `try` statement at 1:21:"
                + " a `try` statement needs slower code. Move hot code out of `try` blocks.");
  }

  @ParameterizedTest
  @EnumSource(
      value = ExecutionMode.class,
      names = {"TIERED", "EAGER"})
  void functionWithoutAFramelessEntrySaysWhy(ExecutionMode mode) {
    var report = report(mode, NAMES);
    // HEAP_SCOPE gives the cause of a scope on the heap, so that is the only finding.
    var keep = function(report, "keep");
    assertThat(findings(keep, DiagnosticKind.FRAME_HANDOVER)).isEmpty();
    assertThat(findings(keep, DiagnosticKind.HEAP_SCOPE)).hasSize(1);
    var mapped =
        report(
            mode,
            """
            function m(a) { return arguments.length + a; }
            for (var i = 0; i < 3000; i++) m(i + K);
            """
                .replace("K", String.valueOf(mode.ordinal() + 2)));
    var found = findings(function(mapped, "m"), DiagnosticKind.FRAME_HANDOVER);
    assertThat(found).hasSize(1);
    assertThat(found.getFirst().reason())
        .isEqualTo(
            "Each call to the function runs slower code, because the function uses `arguments` in"
                + " sloppy mode, so `arguments` and the parameters stay linked. Use rest parameters"
                + " (`...args`) or strict mode.");
    // Nothing calls the code of the script.
    assertThat(report.functions())
        .filteredOn(f -> f.function().function().isEmpty())
        .allMatch(f -> findings(f, DiagnosticKind.FRAME_HANDOVER).isEmpty());
  }

  @ParameterizedTest
  @EnumSource(
      value = ExecutionMode.class,
      names = {"TIERED", "EAGER"})
  void numberOrStringResultHasAFinding(ExecutionMode mode) {
    var report =
        report(
            mode,
            """
            function scale(v) { if (v < 0) return "negative"; return v * K; }
            function run(n) { var c = 0; for (var i = 0; i < n; i++) if (scale(i - 1) !== 0) c++; }
            for (var i = 0; i < 300; i++) run(100);
            """
                .replace("K", String.valueOf(mode.ordinal() + 2)));
    var found = findings(function(report, "scale"), DiagnosticKind.NO_TYPED_ENTRY);
    assertThat(found).hasSize(1);
    assertThat(found.getFirst().position()).isEqualTo(new JsFrame("t.js", "scale", 1, 1));
    assertThat(found.getFirst().reason())
        .isEqualTo(
            "The function returns a number on some paths and a value of a different type on"
                + " others, so its callers cannot get the number directly. Return values of one"
                + " type.");
  }

  @ParameterizedTest
  @EnumSource(
      value = ExecutionMode.class,
      names = {"TIERED", "EAGER"})
  void callFindingsCountFunctions(ExecutionMode mode) {
    var report = calls(mode, mode.ordinal() + 22);
    // A site that found too many functions has no second finding for its first few.
    assertThat(findings(function(report, "many"), DiagnosticKind.POLYMORPHIC_CALL)).isEmpty();
    assertThat(report.summary().lines())
        .contains(
            "  t.js:7:31 (3 functions) The call calls 3 different functions, which makes it"
                + " slower.",
            "  t.js:8:31 (5 functions) The call calls more than 4 different functions, so the"
                + " engine stopped optimizing it. Call fewer different functions from one place.");
  }

  @ParameterizedTest
  @EnumSource(
      value = ExecutionMode.class,
      names = {"TIERED", "EAGER"})
  void newDeclarationsGiveNoNameMiss(ExecutionMode mode) {
    var realm = diagnosed(mode);
    String g = "g" + mode.ordinal();
    realm.run(
        Engine.compile(
            "var G = 1;\nfunction reader() { return G; }\nfor (var i = 0; i < 3000; i++) reader();"
                .replace("G", g),
            "t.js"));
    // A new script declares new variables, which makes the engine find each name again.
    realm.run(Engine.compile("var other = 2;\nfor (var j = 0; j < 3000; j++) reader();", "u.js"));
    var report = realm.stopDiagnostics();
    assertThat(report.functions())
        .filteredOn(f -> f.function().function().equals("reader"))
        .allMatch(f -> findings(f, DiagnosticKind.NAME_CACHE_MISS).isEmpty());
  }

  @ParameterizedTest
  @EnumSource(
      value = ExecutionMode.class,
      names = {"TIERED", "EAGER"})
  void deleteOfAVariableNamesIt(ExecutionMode mode) {
    String g = "h" + mode.ordinal();
    var report =
        report(
            mode,
            """
            var G = 1;
            function reader() { return G; }
            for (var i = 0; i < 3000; i++) { reader(); t = i; delete t; }
            """
                .replace("G", g));
    assertThat(findings(function(report, "reader"), DiagnosticKind.NAME_CACHE_MISS))
        .extracting(Finding::reason)
        .contains(
            "A `delete` of the variable `t` makes the engine look for `"
                + g
                + "` again. Do not delete variables.");
  }

  @ParameterizedTest
  @EnumSource(
      value = ExecutionMode.class,
      names = {"TIERED", "EAGER"})
  void globalDeclaredAgainNamesIt(ExecutionMode mode) {
    var realm = diagnosed(mode);
    String g = "k" + mode.ordinal();
    realm.run(
        Engine.compile(
            "function G() { return 1; }\nfunction reader() { return G(); }\n".replace("G", g)
                + "for (var i = 0; i < 3000; i++) reader();",
            "t.js"));
    realm.run(
        Engine.compile(
            "function G() { return 2; }\n".replace("G", g)
                + "for (var j = 0; j < 3000; j++) reader();",
            "u.js"));
    var report = realm.stopDiagnostics();
    assertThat(findings(function(report, "reader"), DiagnosticKind.NAME_CACHE_MISS))
        .extracting(Finding::reason)
        .contains(
            "A script declared the global variable `"
                + g
                + "` again, so the engine must look for `"
                + g
                + "` again. Declare each global variable in one script only.");
  }

  @ParameterizedTest
  @EnumSource(
      value = ExecutionMode.class,
      names = {"TIERED", "EAGER"})
  void withStatementIsOneFinding(ExecutionMode mode) {
    String a = "a" + mode.ordinal();
    var report =
        report(
            mode,
            """
            var o = { A: 1, b: 2 };
            function w(n) { var s = 0; with (o) { s = A + b + A; } return s; }
            for (var i = 0; i < 3000; i++) w(i);
            """
                .replace("A", a));
    var found = findings(function(report, "w"), DiagnosticKind.NAME_CACHE_MISS);
    assertThat(found).hasSize(1);
    assertThat(found.getFirst().position()).isEqualTo(new JsFrame("t.js", "w", 2, 37));
    assertThat(found.getFirst().reason())
        .isEqualTo(
            "The `with` statement prevents fast lookup of `" + a + "` and `b`. Do not use `with`.");
  }

  private static final String NAMES =
      """
      var g = 1;
      function reader() { return g; }
      function keep(x) { var y = x; return function () { return y; }; }
      for (var i = 0; i < 3000; i++) { reader(); keep(i); }
      function scoped(o) { with (o) { return function () { return q; }; } }
      var inner = scoped({ q: 1 });
      for (var i = 0; i < 3000; i++) inner();
      """;

  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void heapScopeNamesTheCause(ExecutionMode mode) {
    var report = report(mode, NAMES);
    var kept = findings(function(report, "keep"), DiagnosticKind.HEAP_SCOPE);
    assertThat(kept).hasSize(1);
    assertThat(kept.getFirst().reason())
        .isEqualTo(
            "The engine keeps the variables of the function in an object, because a closure can"
                + " see the variables of the function. Access to the variables and calls to the"
                + " function are slower.");
    assertThat(kept.getFirst().position().line()).isEqualTo(3);
    // A function with register locals and the code of the script have no such finding.
    assertThat(report.functions())
        .filteredOn(
            f -> f.function().function().equals("reader") || f.function().function().isEmpty())
        .allMatch(f -> findings(f, DiagnosticKind.HEAP_SCOPE).isEmpty());
  }

  @ParameterizedTest
  @EnumSource(
      value = ExecutionMode.class,
      names = {"TIERED", "EAGER"})
  void nameCacheMissNamesTheCause(ExecutionMode mode) {
    var report = report(mode, NAMES);
    // A call of `keep` adds its variables to a new scope, so the lookup of `g` stays cached.
    assertThat(report.functions())
        .filteredOn(f -> f.function().function().equals("reader"))
        .flatMap(f -> f.findings())
        .noneMatch(f -> f.kind() == DiagnosticKind.NAME_CACHE_MISS);
    var with = findings(function(report, "<anonymous>"), DiagnosticKind.NAME_CACHE_MISS);
    assertThat(with).hasSize(1);
    assertThat(with.getFirst().reason())
        .isEqualTo("The `with` statement prevents fast lookup of `q`. Do not use `with`.");
    assertThat(with.getFirst().position().line()).isEqualTo(5);
  }

  private static final String HOT =
      """
      function hot(n) {
        var s = 0;
        for (var i = 0; i < n; i++) s += i % 7;
        return s;
      }
      function cold(n) { return n + 1; }
      var start = Date.now();
      while (Date.now() - start < 1000) { hot(10000); cold(1); }
      """;

  @Test
  void samplerRanksTheHotFunction() {
    var realm = Realm.builder().diagnostics(Diagnostics.defaults()).build();
    realm.run(Engine.compile(HOT, "t.js"));
    var report = realm.stopDiagnostics();
    assertThat(report.sampler()).startsWith("JFR takes a sample");
    assertThat(report.guestSamples()).isPositive().isLessThanOrEqualTo(report.samples());
    var hot = report.functions().getFirst();
    assertThat(hot.function().function()).isEqualTo("hot");
    assertThat(hot.selfSamples() * 2).isGreaterThan(report.guestSamples());
    assertThat(hot.totalSamples()).isGreaterThanOrEqualTo(hot.selfSamples());
    assertThat(hot.baselineShare()).isBetween(0.0, 1.0);
    assertThat(hot.hotLines()).isNotEmpty();
    assertThat(hot.hotLines().getFirst().position().line()).isEqualTo(3);
  }

  @Test
  void reportWithoutSamplerSaysWhy() {
    var realm = diagnosed();
    realm.run(Engine.compile("1 + 2"));
    var report = realm.stopDiagnostics();
    assertThat(report.sampler()).isEqualTo("sampling is off");
    assertThat(report.samples()).isZero();
  }

  // A JVM without the module jdk.jfr runs the diagnostic mode without samples.
  @Test
  void reportWithoutJfrSaysWhy() throws Exception {
    var process =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--limit-modules",
                "java.base",
                "-cp",
                System.getProperty("java.class.path"),
                WithoutJfr.class.getName())
            .redirectErrorStream(true)
            .start();
    String output = new String(process.getInputStream().readAllBytes());
    assertThat(process.waitFor()).as(output).isZero();
    assertThat(output).contains("sampling is not available", "jdk.jfr").contains("findings 1");
  }

  static final class WithoutJfr {
    public static void main(String[] args) {
      var realm = Realm.builder().diagnostics(Diagnostics.defaults()).build();
      realm.run(
          Engine.compile(
              "function f(n) { var t = 0; for (var i = 0; i < n; i++) { class A {} t++; } }\n"
                  + "for (var i = 0; i < 300; i++) f(3);",
              "t.js"));
      var report = realm.stopDiagnostics();
      System.out.println(report.sampler());
      System.out.println("findings " + report.functions().size());
    }
  }

  @Test
  void summaryHasABlockForEachFunction() {
    var realm = diagnosed(ExecutionMode.EAGER);
    realm.run(
        Engine.compile(
            """
            function add(a, b) { return a + b; }
            for (var i = 0; i < 300; i++) add(i, 1);
            add("s", 1);
            """,
            "t.js"));
    var report = realm.stopDiagnostics();
    var lines = report.summary().lines().toList();
    assertThat(lines.getFirst()).startsWith("Diagnostic report: ").endsWith("sampling is off.");
    assertThat(lines).anyMatch(l -> l.startsWith("add (t.js:1:1): "));
    assertThat(lines).contains("  t.js:1:1 " + PARAMETER_A);
    var baseline =
        report(ExecutionMode.BASELINE, "function f() {}\nf();").summary().lines().toList();
    assertThat(baseline)
        .containsSequence(
            "Findings without a function:",
            "  The realm does not optimize code, because it uses ExecutionMode.BASELINE.");
  }

  @Test
  void findingsGoToJfrEvents() throws Exception {
    var received = new CopyOnWriteArrayList<String>();
    try (var stream = new RecordingStream()) {
      stream.enable("ie.gaus.rocksteady.Finding");
      stream.onEvent(
          "ie.gaus.rocksteady.Finding",
          e ->
              received.add(
                  e.getString("kind") + " " + e.getInt("line") + " " + e.getString("reason")));
      stream.startAsync();
      var realm =
          Realm.builder()
              .execution(ExecutionMode.EAGER)
              .diagnostics(Diagnostics.defaults().sampling(Duration.ZERO).jfrEvents(true))
              .build();
      realm.run(
          Engine.compile(
              """
              function add(a, b) { return a + b; }
              for (var i = 0; i < 300; i++) add(i, 1);
              add("s", 1);
              """,
              "t.js"));
      var report = realm.stopDiagnostics();
      realm.stopDiagnostics();
      stream.stop();
      // One event for each finding, and a second stop writes no more events.
      var expected = new ArrayList<String>();
      for (var function : report.functions())
        for (var finding : function.findings())
          expected.add(finding.kind() + " " + finding.position().line() + " " + finding.reason());
      assertThat(received)
          .containsExactlyElementsOf(expected)
          .contains("SPECULATION_FAILED 1 " + PARAMETER_A);
    }
  }
}
