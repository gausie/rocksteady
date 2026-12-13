package scriptajav;

import static scriptajav.Engine.UNDEFINED;

import scriptajav.Functions.Closure;
import scriptajav.Instructions.Code;
import scriptajav.Instructions.Instruction;

/** Suspended or running guest activation, including its registers and exception handlers. */
final class Frame {
  Frame caller, child;
  BaselineCompiler program;

  // The program counter already identifies the suspension and its live registers.
  Instruction suspension() {
    return code.instructions().get(pc - 1);
  }

  ActiveTry active;
  // Nonnegative destinations name the caller register for a JS-to-JS call.
  static final int DISCARD = -3;
  static final int SCRIPT = -2;
  static final int HOST_CALL = -1;
  final Code code;
  final Object[] regs;
  int dest;
  Environment env;
  int pc;
  int depth;
  Object result = UNDEFINED;
  Closure callee;
  JsObject evalHome;

  JsObject home() {
    return callee == null ? evalHome : callee.home;
  }

  int yieldSlot = -1;
  boolean constructing;
  Object newTarget;
  Object receiver = UNDEFINED;

  Frame(Code code, Environment env, int dest) {
    this.code = code;
    this.env = env;

    this.dest = dest;
    regs = new Object[code.registers()];
  }
}
