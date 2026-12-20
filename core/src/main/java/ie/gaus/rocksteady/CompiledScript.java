package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler;

/// A compiled script, created by [Engine#compile] or [Engine#compileTypeScript].
///
/// A compiled script holds no realm state. Run it in any number of realms with [Realm#run]; each
/// run declares its globals in, and reads globals from, the realm it runs in. Instances are
/// immutable and safe to share between threads.
public final class CompiledScript {
  final Code code;
  final boolean dynamicImport;

  CompiledScript(ScriptCompiler compiler) {
    this.code = compiler.compile();
    dynamicImport = compiler.dynamicImport;
  }

  /// Lists the engine's internal instructions for this script, for debugging. The format is not
  /// stable and may change in any release.
  ///
  /// @return one instruction per line
  public String disassemble() {
    return code.instructions().toString();
  }
}
