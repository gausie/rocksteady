package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler;

/// A compiled script, created by [Engine#compile(String)] or [Engine#compileTypeScript(String)].
///
/// A compiled script holds no realm state. Run it in any number of realms with [Realm#run]; each
/// run declares its globals in, and reads globals from, the realm it runs in. Instances are
/// immutable and safe to share between threads.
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
