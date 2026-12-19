package rocksteady.internal.bytecode;

import rocksteady.internal.compiler.Instructions.Code;

/** JVM methods shared by all activations of one code body, including runs in other realms. */
public final class CompiledBody {
  private volatile BaselineCompiler baseline;
  volatile NumericCompiler.Template numeric;
  volatile NumericTail nativeTail;

  public static BaselineCompiler baseline(Code code) {
    var methods = code.methods();
    var ready = methods.baseline;
    if (ready != null) return ready;
    synchronized (methods) {
      if (methods.baseline == null) methods.baseline = new BaselineCompiler(code);
      return methods.baseline;
    }
  }
}
