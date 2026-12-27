package ie.gaus.rocksteady.internal.diagnostics;

import ie.gaus.rocksteady.DiagnosticReport;
import ie.gaus.rocksteady.Finding;
import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/// The JFR events of the diagnostic mode. Only this class and JfrSampler use the JFR API, and a
/// realm loads them only if the module jdk.jfr is present.
final class JfrFindings {
  private JfrFindings() {}

  @Name("ie.gaus.rocksteady.Finding")
  @Label("Rocksteady Finding")
  @Category("Rocksteady")
  @Description("A reason that a part of a script runs more slowly than it can")
  @StackTrace(false)
  static final class FindingEvent extends Event {
    @Label("Kind")
    String kind;

    @Label("Source")
    String source;

    @Label("Function")
    String function;

    @Label("Line")
    int line;

    @Label("Column")
    int column;

    @Label("Reason")
    String reason;

    @Label("Count")
    long count;

    @Label("Shapes")
    int shapes;
  }

  /// Commits one event for each finding of a report.
  static void emit(DiagnosticReport report) {
    for (var function : report.functions())
      for (Finding finding : function.findings()) commit(finding);
    for (Finding finding : report.unattributed()) commit(finding);
  }

  private static void commit(Finding finding) {
    var event = new FindingEvent();
    if (!event.isEnabled()) return;
    event.kind = finding.kind().name();
    event.source = finding.position().source();
    event.function = finding.position().function();
    event.line = finding.position().line();
    event.column = finding.position().column();
    event.reason = finding.reason();
    event.count = finding.count();
    event.shapes = finding.shapes();
    event.commit();
  }
}
