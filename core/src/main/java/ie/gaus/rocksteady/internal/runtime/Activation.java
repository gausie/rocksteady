package ie.gaus.rocksteady.internal.runtime;

import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;

/**
 * A call on the guest stack. An optimized function called without a frame keeps its registers in
 * JVM locals and has only this much on the heap, which is all a stack trace or a walk up the
 * callers reads. It gets a {@link Frame} if it ever needs one.
 */
public class Activation {
  Activation caller;
  public Closure callee;
  public int pc;

  Activation() {}

  Activation(Closure callee, Activation caller) {
    this.callee = callee;
    this.caller = caller;
  }

  Code body() {
    return this instanceof Frame f ? f.code : callee.code;
  }

  // A function without a frame has not entered a scope of its own.
  Environment scope() {
    return this instanceof Frame f ? f.env : callee.outer;
  }
}
