package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.compiler.ScriptCompiler;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.ModuleCode;

/// A compiled ES module. [Engine#compileModule] and [Engine#compileTypeScriptModule] create it.
///
/// The module is not linked. It has no resolved imports, no export values and no evaluation state.
/// To link and evaluate it in a realm, use [Realm#runModule(String, CompiledModule,
/// ModuleResolver)]. Instances are immutable, and different threads can share them safely.
public final class CompiledModule {
  final ModuleCode code;

  CompiledModule(ScriptCompiler compiler) {
    code = compiler.module();
  }
}
