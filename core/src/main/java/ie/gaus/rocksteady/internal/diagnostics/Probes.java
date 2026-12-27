package ie.gaus.rocksteady.internal.diagnostics;

import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;

/// The hooks of the diagnostic mode. The engine calls them only from slow paths, and only after it
/// finds a probe in the realm:
///
/// ```
/// if (realm.probe != null) Probes.root(realm, code, id, false);
/// ```
///
/// Each hook is a separate method, so that the code that calls it stays small. ProbeSiteChecks
/// lists the methods that can call a hook.
public final class Probes {
  private Probes() {}

  /// Records the source ID of a script, a module or a command that starts to run.
  ///
  /// @param realm the realm, which has a probe
  /// @param code the top-level code
  /// @param id the source ID that a stack trace gives
  /// @param wrapped true for a CommonJS module, whose code has one line more at the start
  public static void root(RuntimeRealm realm, Code code, String id, boolean wrapped) {
    realm.probe.registry.root(code, id, wrapped);
  }
}
