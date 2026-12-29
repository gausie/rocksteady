package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;

import ie.gaus.rocksteady.internal.builtins.DisposableStack;
import ie.gaus.rocksteady.internal.ir.Instructions.Handler;
import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import ie.gaus.rocksteady.internal.modules.DynamicImport;
import ie.gaus.rocksteady.internal.modules.Origin;

/// The instructions that change the flow of control or the scope: jumps, `try`, `throw`, `return`,
/// calls, the exit of a loop through `finally`, and the entry and exit of a scope.
///
/// Generated code calls the `opNAME` method of an instruction through the target that
/// `BytecodeLinkage.operation` gives. Baseline code calls it for each instruction, and optimized
/// code for each instruction that it does not specialize. Each method takes the step of its
/// instruction with [RuntimeRealm#next]. The methods are static and take the realm first. Thus a
/// call has the same size as a call of a realm method, and the JIT inlines the same methods.
public final class ControlOps {
  private ControlOps() {}

  public static void opJUMP(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var data = i.data();
    Steps.jumpStep(realm, f, (Integer) data);
    f.pc = (Integer) data;
  }

  public static void opTRUE(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var data = i.data();
    var r = f.regs;

    if (truth(r[a])) {
      Steps.jumpStep(realm, f, (Integer) data);
      f.pc = (Integer) data;
    }
  }

  public static void opFALSE(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var data = i.data();
    var r = f.regs;

    if (!truth(r[a])) {
      Steps.jumpStep(realm, f, (Integer) data);
      f.pc = (Integer) data;
    }
  }

  public static void opOPTIONAL(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var b = i.right();
    var d = i.dest();
    var data = i.data();
    var r = f.regs;

    if (r[a] == null || r[a] == UNDEFINED) {
      r[d] = b == 1 ? true : UNDEFINED;
      Steps.jumpStep(realm, f, (Integer) data);
      f.pc = (Integer) data;
    }
  }

  public static void opPRESENT(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var data = i.data();
    var r = f.regs;

    if (r[a] != null && r[a] != UNDEFINED) {
      Steps.jumpStep(realm, f, (Integer) data);
      f.pc = (Integer) data;
    }
  }

  public static void opEXIT_LOOP(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    exitLoop(realm, f, i, i.right());
  }

  // A jump crosses only handlers between its source and its lexical target.
  // Each finally can suspend, or replace the jump with another completion.
  private static void exitLoop(RuntimeRealm realm, Frame f, Instruction jump, int handlers) {
    while (handlers > 0) {
      handlers--;
      ActiveTry t = f.active;
      if (t.pendingError instanceof HostAbort abort) throw abort;
      f.env = t.outer;
      if (!t.cleaning && t.handler.cleanup() >= 0) {
        t.cleaning = true;
        t.pendingJump = jump;
        t.remainingHandlers = handlers;
        t.completion = f.result;
        f.result = UNDEFINED;
        f.pc = t.handler.cleanup();
        return;
      }
      f.active = t.parent;
    }
    f.env = (Environment) f.regs[jump.left()];
    Steps.jumpStep(realm, f, (Integer) jump.data());
    f.pc = (Integer) jump.data();
  }

  public static void opTRY(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var data = i.data();

    f.active = new ActiveTry(f, (Handler) data);
    if (i.right() == 0) f.result = UNDEFINED;
  }

  public static void opTHROW(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var r = f.regs;
    // The compiler's own errors, such as a call as an assignment target in sloppy code.
    if (i.data() instanceof String message) throw new GuestException("ReferenceError", message);
    throw GuestException.guest(r[a]);
  }

  public static void opRESOURCE(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    f.regs[i.dest()] = DisposableStack.binding(realm, f.regs[i.left()], (boolean) i.data());
  }

  public static void opDISPOSE(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    f.regs[i.dest()] =
        ((DisposableStack) f.regs[i.left()])
            .dispose(f.active.pendingError instanceof GuestException guest ? guest : null);
  }

  public static void opCOMPLETE(RuntimeRealm realm, Frame f) {
    realm.next(f);
    Trampoline.unwind(realm, f, EMPTY, null);
  }

  public static void opRESUME(RuntimeRealm realm, Frame f) {
    realm.next(f);

    var t = f.active;
    f.active = t.parent;
    f.result = t.completion;
    f.env = t.outer;
    if (t.pendingError != null) throw t.pendingError;
    if (t.pendingJump != null) exitLoop(realm, f, t.pendingJump, t.remainingHandlers);
    else if (t.pendingReturn != EMPTY) Trampoline.unwind(realm, f, t.pendingReturn, null);
  }

  public static void opRESULT(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var r = f.regs;

    if (f.dest == Frame.SCRIPT) f.result = r[a];
  }

  public static void opRETURN(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var r = f.regs;

    Trampoline.unwind(realm, f, r[a], null);
  }

  public static void opEVAL(RuntimeRealm realm, Frame f) {
    if (realm.shadowPrototype == null) {
      Calls.invoke(realm, f);
      return;
    }
    // An exported function can construct a ShadowRealm long after its module links.
    // Its resolver and canonical importer still come from that function's module.
    Frame previous = realm.shadowCaller;
    realm.shadowCaller = f;
    try {
      Calls.invoke(realm, f);
    } finally {
      realm.shadowCaller = previous;
    }
  }

  public static void opIMPORT(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    BindingCell cell = f.env.find("@origin");
    DynamicImport.evaluate(realm, f.regs, i, cell == null ? null : (Origin) cell.value);
  }

  public static void opENTER(RuntimeRealm realm, Frame f) {
    Instruction i = realm.next(f);
    if (i.left() < 0) {
      f.env = new Environment(f.env, new WithScope(realm, realm.box(f.regs[i.right()])));
    } else Scopes.enter(realm, f, i);
  }

  public static void opLEAVE(RuntimeRealm realm, Frame f) {
    realm.next(f);

    f.env = f.env.parent;
  }

  public static void opREBIND(RuntimeRealm realm, Frame f) {
    realm.next(f);
    Environment copy = new Environment(f.env.parent);
    f.env.cells.forEach((key, c) -> copy.cells.put(key, new BindingCell(c.constant, c.value)));
    f.env = copy;
  }

  public static void opHOIST(RuntimeRealm realm, Frame f) {
    BlockFunctionVars.copy(realm, f, (String) realm.next(f).data());
  }

  public static void opINIT(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var data = i.data();
    var r = f.regs;
    f.env.cells.get(data).value = r[a];
  }

  public static void opSAVE_ENV(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var d = i.dest();
    var r = f.regs;
    r[d] = f.env;
  }
}
