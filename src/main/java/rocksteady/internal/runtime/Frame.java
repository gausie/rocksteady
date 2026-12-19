package rocksteady.internal.runtime;

import static rocksteady.Engine.UNDEFINED;

import rocksteady.internal.bytecode.BaselineCompiler;
import rocksteady.internal.compiler.Instructions.Code;
import rocksteady.internal.compiler.Instructions.Instruction;
import rocksteady.internal.objects.JsObject;
import rocksteady.internal.runtime.Functions.Closure;

/** Suspended or running guest activation, including its registers and exception handlers. */
public final class Frame {
  Frame caller, child;
  BaselineCompiler program;

  public boolean hasChild() {
    return child != null;
  }

  public boolean leaveAfterCall() {
    return child != null || pc == code.instructions().size();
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
