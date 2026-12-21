package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;

import ie.gaus.rocksteady.internal.bytecode.BaselineCompiler;
import ie.gaus.rocksteady.internal.bytecode.OptimizedCode;
import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.compiler.Instructions.Instruction;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;

/** Suspended or running guest activation, including its registers and exception handlers. */
public final class Frame {
  Frame caller, child;
  BaselineCompiler program;
  // Optimized code for this activation until it deoptimizes or exits to baseline.
  OptimizedCode opt;
  // Nested JVM calls between optimized activations since the last trampoline frame.
  int nesting;
  int loops;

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
  public int pc;
  int depth;
  Object result = UNDEFINED;
  public Closure callee;
  JsObject evalHome;

  JsObject home() {
    return callee == null ? evalHome : callee.home;
  }

  public int yieldSlot = -1;
  boolean constructing;
  Object newTarget;
  public Object receiver = UNDEFINED;

  public Frame(Code code, Environment env, int dest) {
    this.code = code;
    this.env = env;

    this.dest = dest;
    regs = new Object[code.registers()];
  }
}
