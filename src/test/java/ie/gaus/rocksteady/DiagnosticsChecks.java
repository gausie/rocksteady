package ie.gaus.rocksteady;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Set;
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
                "parameter a had type string, not number",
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
    assertThat(handover.getFirst().reason()).isEqualTo("the callee of CALL left a frame");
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
    assertThat(exits.getFirst().reason()).isEqualTo("optimized code gave CLASS to baseline code");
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
}
