package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;

import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.internal.compiler.Instructions.Handler;
import ie.gaus.rocksteady.internal.compiler.Instructions.Instruction;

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
