package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;

import ie.gaus.rocksteady.internal.bytecode.BaselineCompiler;
import ie.gaus.rocksteady.internal.bytecode.OptimizedCode;
import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.compiler.Instructions.Instruction;
import ie.gaus.rocksteady.internal.objects.JsObject;

/** Suspended or running guest activation, including its registers and exception handlers. */
public final class Frame extends Activation {
  Frame child;
  BaselineCompiler program;
  // Optimized code for this activation until it deoptimizes or exits to baseline.
  OptimizedCode opt;
  // Nested JVM calls between optimized activations since the last trampoline frame.
  public int nesting;
  int loops;
  // Name lookups from optimized code in a scope of this call, by site. See RuntimeRealm.cachedGet.
  Object[] names;

  // A frame that is its own child stops to run its instruction at pc again (see rerun in
  // RuntimeRealm). The code that runs the frame removes the mark when the frame stops.
  public boolean hasChild() {
    return child != null;
  }

  // The program counter already identifies the suspension and its live registers.
  public Instruction suspension() {
    return code.instructions().get(pc - 1);
  }

  ActiveTry active;
  // Nonnegative destinations name the caller register for a JS-to-JS call.
  public static final int DISCARD = -3;
  public static final int SCRIPT = -2;
  static final int HOST_CALL = -1;
  public final Code code;
  public final Object[] regs;
  int dest;
  Environment env;
  public int depth;
  Object result = UNDEFINED;
  JsObject evalHome;

  JsObject home() {
    return callee == null ? evalHome : callee.home;
  }

  public int yieldSlot = -1;
  boolean constructing;
  Object newTarget;
  public Object receiver = UNDEFINED;
  // The arguments of the guest call that made this frame, for the legacy fn.arguments. It is null
  // if the code does not keep them (CallEntry.kept) or if a host call made the frame.
  Object[] args;
  // The frame that ran direct eval code, which its own frame does not return to.
  Activation evalCaller;

  public Frame(Code code, Environment env, int dest) {
    this.code = code;
    this.env = env;

    this.dest = dest;
    regs = new Object[code.registers()];
  }
}
