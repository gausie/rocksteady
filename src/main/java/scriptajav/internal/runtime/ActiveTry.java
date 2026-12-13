package scriptajav.internal.runtime;

import static scriptajav.internal.runtime.Values.EMPTY;

import scriptajav.internal.compiler.Instructions.Handler;
import scriptajav.internal.compiler.Instructions.Instruction;

final class ActiveTry {
  final Handler handler;
  final Environment outer;
  final ActiveTry parent;
  boolean caught, cleaning;
  Object pendingReturn = EMPTY, completion;
  GuestException pendingError;
  Instruction pendingJump;
  int remainingHandlers;

  ActiveTry(Frame f, Handler h) {
    handler = h;
    outer = f.env;
    parent = f.active;
  }
}
