package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.runtime.Limits;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Set;

/// The settings of the diagnostic mode of a realm. The diagnostic mode tells which functions use
/// the most time, and why the engine runs them more slowly than it can. For example, it finds
/// failed speculations, property reads that see many object shapes and functions that stay in
/// baseline code.
///
/// The diagnostic mode does not change the code that the engine compiles. Thus the results apply to
/// the same realm without the diagnostic mode. A realm without the diagnostic mode does not pay for
/// it, because the checks for the mode are only on slow paths.
///
/// {@snippet :
/// var realm = Realm.builder().diagnostics(Diagnostics.defaults()).build();
/// realm.run(script);
/// DiagnosticReport report = realm.stopDiagnostics();
/// }
///
/// The report gives a block for each function, with its samples, its hot lines and its findings.
/// Each finding has a position in the source and a reason. [DiagnosticReport#summary()] gives the
/// report as text. With [#jfrEvents(boolean)], the realm also writes the findings as JFR events.
///
/// The realm samples its thread with JFR. Without the module jdk.jfr, the report has findings but
/// no samples, and it tells why. On the module path, add `--add-modules jdk.jfr`.
///
/// The settings are immutable. Each method returns new settings.
///
/// @see Realm.Builder#diagnostics(Diagnostics)
public final class Diagnostics {
  final Duration sampling;
  final Set<DiagnosticKind> kinds;
  final int functions;
  final boolean events;

  private Diagnostics(Duration sampling, Set<DiagnosticKind> kinds, int functions, boolean events) {
    this.sampling = sampling;
    this.kinds = kinds;
    this.functions = functions;
    this.events = events;
  }

  /// Gives the default settings: a sample each 10 milliseconds, all the kinds of findings, a
  /// maximum of 25 functions in a report, and no JFR events.
  ///
  /// @return the default settings
  public static Diagnostics defaults() {
    return new Diagnostics(
        Duration.ofMillis(Limits.DIAGNOSTIC_PERIOD_MILLIS),
        Set.copyOf(EnumSet.allOf(DiagnosticKind.class)),
        Limits.DIAGNOSTIC_FUNCTIONS,
        false);
  }

  /// Sets the time between two samples of the thread of the realm.
  ///
  /// @param period the time between samples. With [Duration#ZERO], the realm takes no samples. Then
  ///   a report puts the functions in sequence by the number of their findings.
  /// @return new settings with this period
  /// @throws IllegalArgumentException if the period is negative
  public Diagnostics sampling(Duration period) {
    if (period.isNegative()) throw new IllegalArgumentException("Negative sampling period");
    return new Diagnostics(period, kinds, functions, events);
  }

  /// Sets the kinds of findings that the realm records. The realm does not record other kinds.
  ///
  /// @param kinds the kinds to record
  /// @return new settings with these kinds
  public Diagnostics only(Set<DiagnosticKind> kinds) {
    return new Diagnostics(sampling, Set.copyOf(kinds), functions, events);
  }

  /// Sets the maximum number of functions in a report.
  ///
  /// @param limit the maximum number of functions. This value must be 1 or more.
  /// @return new settings with this limit
  /// @throws IllegalArgumentException if the limit is less than 1
  public Diagnostics functions(int limit) {
    if (limit < 1) throw new IllegalArgumentException("Function limit below 1");
    return new Diagnostics(sampling, kinds, limit, events);
  }

  /// Sets if the realm writes its findings as JFR events. When [Realm#stopDiagnostics()] stops the
  /// diagnostic mode, the realm commits one event of type `ie.gaus.rocksteady.Finding` for each
  /// finding of the final report. A JFR recording that enables that type keeps the events. Without
  /// the module jdk.jfr, the realm writes no events.
  ///
  /// @param emit true to write the events
  /// @return new settings with this choice
  public Diagnostics jfrEvents(boolean emit) {
    return new Diagnostics(sampling, kinds, functions, emit);
  }
}
