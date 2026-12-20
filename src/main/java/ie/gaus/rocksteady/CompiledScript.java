package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler;

/** A reusable compiled script. Each run uses the globals of the receiving realm. */
public final class CompiledScript {
  final Code code;
  final boolean dynamicImport;

  CompiledScript(ScriptCompiler compiler) {
    this.code = compiler.compile();
    dynamicImport = compiler.dynamicImport;
  }

  public String disassemble() {
    return code.instructions().toString();
  }
}
