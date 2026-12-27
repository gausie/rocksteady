package ie.gaus.rocksteady.internal.diagnostics;

import ie.gaus.rocksteady.DiagnosticKind;
import ie.gaus.rocksteady.Finding;
import ie.gaus.rocksteady.internal.bytecode.CompiledBody;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import java.util.ArrayList;

/// The findings that a report reads from the decisions of the tiers, without a hook. The bodies and
/// their optimized code are for all realms, so these findings can come from runs in other realms.
final class TierReasons {
  private TierReasons() {}

  /// The reason that a body stays in baseline code or keeps its generic code.
  ///
  /// @param probe the records of the realm
  /// @param code a body with lowered instructions
  /// @param name the name of the function
  /// @return the finding, or null if the tiers did what they can
  static Finding of(RealmProbe probe, Code code, String name) {
    if (code.loweredInstructions() == null) return null;
    var decisions = CompiledBody.of(code).level(probe.exact).decisions(code);
    var position = probe.registry.function(code, name);
    if (decisions.refused()) {
      if (!probe.kinds.contains(DiagnosticKind.KEPT_IN_BASELINE)) return null;
      String reason =
          decisions.analysisCost() > decisions.maxAnalysisCost()
              ? Messages.tooLarge(decisions.analysisCost(), decisions.maxAnalysisCost())
              : Messages.JVM_TOO_LARGE;
      return new Finding(DiagnosticKind.KEPT_IN_BASELINE, position, reason, 1, 0);
    }
    // A body that did not try to specialize had nothing to guard, which is not a problem.
    if (!decisions.settled()
        || decisions.specialized()
        || !decisions.generic()
        || decisions.attempts() == 0
        || !probe.kinds.contains(DiagnosticKind.KEPT_GENERIC)) return null;
    var guards = new ArrayList<String>();
    decisions.failedParameters().stream().forEach(k -> guards.add(parameter(code, k)));
    decisions.failedSites().stream().forEach(pc -> guards.add(result(probe, code, pc)));
    String reason =
        Messages.keptGeneric(
            decisions.attempts(), decisions.attempts() >= decisions.attemptLimit(), guards);
    return new Finding(DiagnosticKind.KEPT_GENERIC, position, reason, 1, 0);
  }

  private static String parameter(Code code, int k) {
    return Messages.guardParameter(k < code.params().size() ? code.params().get(k) : "#" + k);
  }

  private static String result(RealmProbe probe, Code code, int pc) {
    var at = probe.registry.position(code, pc, "");
    return Messages.guardResult(code, pc, at.line() + ":" + at.column());
  }
}
