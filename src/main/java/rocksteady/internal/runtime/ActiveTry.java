package rocksteady.internal.runtime;

import static rocksteady.internal.runtime.Values.EMPTY;

import rocksteady.JsException;
import rocksteady.internal.compiler.Instructions.Handler;
import rocksteady.internal.compiler.Instructions.Instruction;

final class ActiveTry {
  final Handler handler;
  final Environment outer;
  final ActiveTry parent;
  boolean caught, cleaning;
  Object pendingReturn = EMPTY, completion;
  JsException pendingError;
  Instruction pendingJump;
  int remainingHandlers;

  ActiveTry(Frame f, Handler h) {
    handler = h;
    outer = f.env;
    parent = f.active;
  }
}
