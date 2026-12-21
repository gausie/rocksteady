package ie.gaus.rocksteady.internal.bytecode;

import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.lang.invoke.MethodHandle;
import java.util.BitSet;

/**
 * One JVM method for a whole function body. It runs a frame from its entry, after a call that
 * pushed a child frame, or at a loop header, and leaves the frame exactly as baseline code would at
 * the same program counter. Code is shared by every closure and realm that runs the same body.
 */
public final class OptimizedCode {
  private final MethodHandle entry;
  private final BitSet entries;
  final boolean speculative;

  OptimizedCode(MethodHandle entry, BitSet entries, boolean speculative) {
    this.entry = entry;
    this.entries = entries;
    this.speculative = speculative;
  }

  public boolean enters(int pc) {
    return entries.get(pc);
  }

  /** Returns false without doing anything if this code cannot resume at the frame's pc. */
  public boolean run(RuntimeRealm realm, Frame f) {
    try {
      return (boolean) entry.invokeExact(realm, f);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  static OptimizedCode compile(Code code, long params, BitSet sites) {
    return new OptimizingCompiler(code, params, sites).compile();
  }
}
