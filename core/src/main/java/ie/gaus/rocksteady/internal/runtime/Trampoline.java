package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.CALLBACK_BASE;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.COUNTERS;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.tooDeep;
import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;

import ie.gaus.rocksteady.ExecutionMode;
import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.internal.builtins.GeneratorBuiltins;
import ie.gaus.rocksteady.internal.builtins.JsPromise;
import ie.gaus.rocksteady.internal.bytecode.CompiledBody;
import ie.gaus.rocksteady.internal.ir.Instructions.Handler;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.Functions.DerivedThis;

/// The trampoline, which runs the chain of frames of a realm and unwinds frames.
///
/// A framed call does not call its callee on the JVM stack. It gives the callee to the caller as a
/// child frame, and the loop in [#execute] runs the child next. A call in tail position replaces
/// its caller. Thus deep recursion takes heap and not JVM stack, and the guest depth limit gives a
/// [RangeError] that the script can catch.
///
/// A throw goes from frame to frame through [#transfer], which runs the catch and finally blocks of
/// each frame. Optimized code calls [#caught] and [#unwind] to handle a throw in its own try
/// statements in the same way.
///
/// The methods are static and take the realm first. Thus a call has the same size as a call of a
/// realm method, and the JIT inlines the same methods.
public final class Trampoline {
  private Trampoline() {}

  public static Object execute(RuntimeRealm realm, Frame first) {
    if (realm.trace == null) return executeFrames(realm, first);
    var previous = GuestStack.CURRENT.get();
    GuestStack.CURRENT.set(realm.trace);
    int base = realm.trace.size;
    try {
      return executeFrames(realm, first);
    } finally {
      realm.trace.size = base;
      GuestStack.CURRENT.set(previous);
    }
  }

  private static Object executeFrames(RuntimeRealm realm, Frame first) {
    if (first.callee != null && first.callee.classConstructor && !first.constructing)
      throw new GuestException("TypeError", "Class requires new");
    Frame top = first;
    int depth = 1;
    // A frame that a frameless call from the host left can already have callees that wait.
    while (top.child != null) {
      Frame next = top.child;
      top.child = null;
      if (canTailCall(top)) {
        next.caller = top.caller;
        next.dest = top.dest;
      } else depth++;
      top = next;
    }
    // The entry of this trampoline in the guest stack, which holds its top frame.
    int slot = -1;
    while (true) {
      Frame f = top;
      if (realm.trace != null) {
        if (slot < 0) slot = realm.trace.push(f, 0);
        else realm.trace.entries[slot] = f;
      }

      try {
        // The callee has not started, so its caller is the first that can catch this.
        if (depth > Limits.GUEST_DEPTH) throw tooDeep();
        // Completion errors from a derived constructor belong to its caller.
        if (f.pc == f.code.instructions().size()) {
          Steps.instructionStep(realm);
          top = (Frame) f.caller;
          depth--;
          if (f.constructing
              && !(f.result instanceof JsObject
                  || f.result instanceof HostFunction
                  || f.result instanceof GuestException)) {
            if (f.callee.derived && f.result != UNDEFINED)
              throw new GuestException("TypeError", "Invalid derived constructor return")
                  .completionOf(f.callee);
            f.result = f.receiver instanceof DerivedThis binding ? binding.value : f.receiver;
            if (f.result instanceof JsObject made) f.callee.constructed(made);
            if (f.result == EMPTY)
              throw new GuestException("ReferenceError", "Missing super call")
                  .completionOf(f.callee);
          }
          if (top == null) return f.result;
          if (f.dest != Frame.DISCARD) top.regs[f.dest] = f.result;
          continue;
        }

        f.depth = depth;
        f.nesting =
            (realm.callbacks == 0 ? 0 : CALLBACK_BASE) + (f.opt != null ? f.opt.extraNesting : 0);
        if (f.program == null) f.program = CompiledBody.baseline(f.code);
        if (f.opt != null && f.opt.run(realm, f)) {
          if (COUNTERS) realm.optimizedRuns++;
        } else {
          f.opt = null;
          int from = f.pc;
          f.program.run(realm, f);
          // A chunk that stopped for optimized code has already counted its back edge.
          if (f.pc <= from
              && f.child == null
              && f.opt == null
              && realm.execution != ExecutionMode.BASELINE) Tiers.backEdge(realm, f);
        }
        if (f.yieldSlot >= 0) return f.regs[f.suspension().left()];
        if (f.child == f) f.child = null;
        // Optimized callers that ran callees directly may hand over a chain of suspended frames.
        while (f.child != null) {
          Frame next = f.child;
          f.child = null;
          if (canTailCall(f)) {
            next.caller = f.caller;
            next.dest = f.dest;
          } else depth++;
          f = next;
          top = next;
        }

      } catch (GuestException | HostAbort e) {
        if (e instanceof HostAbort abort) Steps.unwindAbort(realm, abort);
        else if (e.kind() == JsException.Kind.CANCELLED) throw e;
        if (realm.trace != null && e instanceof GuestException guest && guest.frames().isEmpty())
          guest.capture(realm.stackTrace());
        JsException pending = e;
        while (top != null) {
          pending = transfer(realm, top, EMPTY, pending);
          if (pending == null) break;
          top = (Frame) top.caller;
          depth--;
        }
        if (pending != null) throw pending;
      }
    }
  }

  private static boolean canTailCall(Frame f) {
    if (f.constructing || !f.program.tailCall(f.pc - 1)) return false;
    for (ActiveTry t = f.active; t != null; t = t.parent) {
      if (t.pendingError instanceof HostAbort
          || !t.cleaning && (!t.caught || t.handler.cleanup() >= 0)) return false;
    }
    return true;
  }

  // A cleanup can supersede a JavaScript completion but cannot suppress a host abort.
  private static JsException transfer(
      RuntimeRealm realm, Frame f, Object returned, JsException error) {
    while (f.active != null) {
      var t = f.active;
      Handler h = t.handler;
      f.env = t.outer;
      if (t.cleaning && t.pendingError instanceof HostAbort abort) error = abort;
      if (error instanceof GuestException guest && !t.cleaning && !t.caught && h.catcher() >= 0) {
        t.caught = true;
        f.pc = h.catcher();
        f.result = UNDEFINED;
        if (h.name() != null) {
          f.env = new Environment(f.env);
          f.env.catchClause = true;
          f.env.cells.put(h.name(), new BindingCell(false, realm.reason(guest)));
        }
        return null;
      }
      if (!t.cleaning && h.cleanup() >= 0) {
        t.cleaning = true;
        t.pendingReturn = returned;
        t.pendingError = error;
        t.completion = f.result;
        f.result = UNDEFINED;
        f.pc = h.cleanup();
        return null;
      }
      f.active = t.parent;
      if (returned == EMPTY && error == null) {
        f.pc = h.end();
        return null;
      }
    }
    if (error != null) return error;
    f.result = returned;
    f.pc = f.code.instructions().size();
    return null;
  }

  public static boolean unwind(RuntimeRealm realm, Frame f, Object returned, GuestException error) {
    JsException pending = transfer(realm, f, returned, error);
    if (pending instanceof HostAbort abort) throw abort;
    return pending == null;
  }

  // Optimized code handles a throw inside its own try statements as executeFrames would, but it
  // stays in its method. A throw that this method does not handle continues to the callers.
  public static void caught(RuntimeRealm realm, Frame f, JsException e) {
    if (e instanceof HostAbort abort) Steps.unwindAbort(realm, abort);
    else if (e.kind() == JsException.Kind.CANCELLED) throw e;
    if (realm.trace != null && e instanceof GuestException guest && guest.frames().isEmpty())
      guest.capture(realm.stackTrace());
    JsException pending = transfer(realm, f, EMPTY, e);
    if (pending != null) throw pending;
  }

  static Object start(RuntimeRealm realm, Frame f) {
    if (f.code.generator()) return GeneratorBuiltins.generator(realm, f);
    if (!f.code.async()) return execute(realm, f);
    JsPromise result = new JsPromise(realm);
    runAsync(realm, f, result);
    return result;
  }

  public static void runAsync(RuntimeRealm realm, Frame f, JsPromise result) {
    try {
      Object value = execute(realm, f);
      if (f.yieldSlot < 0) {
        result.resolve(value, false);
        return;
      }
      int dest = f.yieldSlot;
      f.yieldSlot = -1;
      JsPromise awaited = realm.resolved(value);
      awaited.observe(
          () -> {
            if (awaited.rejected) {
              if (!unwind(realm, f, EMPTY, GuestException.guest(awaited.result))) {
                result.resolve(awaited.result, true);
                return;
              }
            } else f.regs[dest] = awaited.result;
            runAsync(realm, f, result);
          });
    } catch (GuestException e) {
      realm.reject(result, e);
    }
  }
}
