package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;

import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.objects.ArgumentsObject;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import java.util.Map;

/**
 * The steps of a call entry that are necessary only for some code: the this value of sloppy code,
 * the arguments object and the arguments that the legacy fn.arguments reads. Each step first tests
 * a flag of the {@link Code}. Thus a call of strict code without arguments does one test for each
 * step and nothing more.
 */
final class CallEntry {
  private CallEntry() {}

  /** The arguments that a frame keeps for the legacy fn.arguments, or null. */
  static Object[] kept(Code code, Object[] args, int dest) {
    // A host call gives values that the realm did not import yet.
    return code.keepsArguments() && dest != Frame.HOST_CALL ? args : null;
  }

  /** Makes the this value of sloppy code an object. The frame keeps the box for the call. */
  static void boxThis(RuntimeRealm realm, Frame f) {
    Object receiver = f.receiver;
    if (receiver instanceof JsObject || !f.code.boxesThis()) return;
    f.receiver =
        receiver == null || receiver == UNDEFINED ? realm.globalObject : realm.box(receiver);
  }

  /**
   * The this value that code sees, if it is the same object for all calls: the receiver, or the
   * global object for a missing receiver. {@link RuntimeRealm#DECLINED} if sloppy code must box a
   * primitive receiver again for each call.
   */
  static Object stableThis(RuntimeRealm realm, boolean boxes, Object receiver) {
    if (!boxes || receiver instanceof JsObject) return receiver;
    return receiver == null || receiver == UNDEFINED ? realm.globalObject : RuntimeRealm.DECLINED;
  }

  /** Puts the arguments object of a call after its parameters in registers, if the code uses it. */
  static void arguments(
      RuntimeRealm realm, Closure c, Object[] args, boolean host, Object[] regs, int base) {
    Code code = c.code;
    if (code.usesArguments())
      regs[base + code.params().size()] =
          ArgumentsObject.create(realm, c, args, host, regs, base, null);
  }

  /**
   * Gives a call the binding arguments in its parameter scope, if the code uses it and no parameter
   * or top-level lexical binding has that name.
   */
  static void arguments(
      RuntimeRealm realm, Closure c, Object[] args, boolean host, Environment params) {
    Code code = c.code;
    if (!code.arrow()
        && code.usesArguments()
        && !params.cells.containsKey("arguments")
        && !((Map<?, ?>) code.instructions().getFirst().data()).containsKey("arguments")) {
      var arguments = ArgumentsObject.create(realm, c, args, host, null, 0, params.cells);
      params.cells.put("arguments", new BindingCell(false, arguments));
    }
  }
}
