package scriptajav;

import scriptajav.internal.compiler.ScriptCompiler;
import scriptajav.internal.compiler.ScriptCompiler.ModuleCode;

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
