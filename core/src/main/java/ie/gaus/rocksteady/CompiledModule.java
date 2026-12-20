package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.compiler.ScriptCompiler;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.ModuleCode;

/// A compiled ES module, created by [Engine#compileModule] or [Engine#compileTypeScriptModule].
///
/// The module is not linked: it has no resolved imports, export values or evaluation state. Link
/// and evaluate it in a realm with [Realm#runModule(String, CompiledModule, ModuleResolver)].
/// Instances are immutable and safe to share between threads.
public final class CompiledModule {
  final ModuleCode code;

  CompiledModule(ScriptCompiler compiler) {
    code = compiler.module();
  }
}
