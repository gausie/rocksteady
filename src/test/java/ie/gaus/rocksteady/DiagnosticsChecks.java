package ie.gaus.rocksteady;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.Test;

/// Checks of the diagnostic mode and its report.
final class DiagnosticsChecks {
  private static Realm diagnosed() {
    return Realm.builder().diagnostics(Diagnostics.defaults().sampling(Duration.ZERO)).build();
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
}
