package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler;

/// A compiled script. [Engine#compile(String)], [Engine#compileStrict(String)] and
/// [Engine#compileTypeScript(String)] create it.
///
/// The engine sets the mode of a script, sloppy or strict, when it compiles the script. The realm
/// that runs the script does not change the mode.
///
/// A compiled script holds no realm state. You can run it in many realms with [Realm#run]. Each run
/// declares its globals in the realm that it runs in, and reads globals from that realm. Instances
/// are immutable, and different threads can share them safely.
public final class CompiledScript {
  final Code code;
  final boolean dynamicImport;
  final String id;

  CompiledScript(ScriptCompiler compiler, String id) {
    this.code = compiler.compile();
    dynamicImport = compiler.dynamicImport;
    this.id = id;
  }
}
