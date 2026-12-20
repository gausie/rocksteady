package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.compiler.ScriptCompiler;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.ModuleCode;

/**
 * A parsed ES module that can be linked in any realm. It contains no resolved dependencies, host
 * capabilities, export values or evaluation state.
 */
public final class CompiledModule {
  final ModuleCode code;

  CompiledModule(ScriptCompiler compiler) {
    code = compiler.module();
  }
}
