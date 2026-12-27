package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;

import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.internal.builtins.JsPromise;
import ie.gaus.rocksteady.internal.objects.JsObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

/// The instructions of the iterator protocol: `for-in` and `for-of` loops, spread, the steps of
/// array destructuring, delegation from `yield*` and the suspension of a generator at `yield`.
///
/// Generated code calls the `opNAME` method of an instruction through the target that
/// `BytecodeLinkage.operation` gives. Baseline code calls it for each instruction, and optimized
/// code for each instruction that it does not specialize. Each method takes the step of its
/// instruction with [RuntimeRealm#next]. The methods are static and take the realm first, so that a
/// call has the same size as a call of a realm method, and the JIT inlines the same methods.
public final class IterationOps {
  private IterationOps() {}

  public static void opITER(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    f.regs[i.dest()] = new Cursor(realm, f.regs[i.left()], i.right() != 0);
  }

  public static void opPULL(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    Cursor it = (Cursor) f.regs[i.left()];
    it.stepping = true;
    String op = it.operation;
    it.operation = null;
    JsObject item;
    boolean returning = "return".equals(op);
    if ("delegate".equals(i.data())) {
      f.regs[i.right()] = returning;
      // The first delegated next receives one explicit undefined argument.
      if (op == null) {
        op = "next";
        it.input = UNDEFINED;
      }
    }
    if (returning) {
      Object fn = it.iterator == null ? UNDEFINED : realm.read(it.iterator, "return");
      if (it.async && !it.asyncFromSync && (fn == null || fn == UNDEFINED)) {
        JsPromise input = realm.resolved(it.input), completion = new JsPromise(realm);
        input.observe(
            () ->
                completion.resolve(
                    input.rejected ? input.result : realm.iteration(input.result, true),
                    input.rejected));
        f.regs[i.dest()] = completion;
        return;
      }
      item =
          fn == null || fn == UNDEFINED
              ? realm.iteration(it.input, true)
              : realm.requireObject(realm.invokeCallback(fn, it.iterator, it.input));
    } else if ("throw".equals(op)) {
      Object fn = it.iterator == null ? UNDEFINED : realm.read(it.iterator, "throw");
      if (fn == null || fn == UNDEFINED) {
        it.close();
        throw new GuestException("TypeError", "Missing delegated throw");
      }
      item = realm.requireObject(realm.invokeCallback(fn, it.iterator, it.input));
    } else if (it.iterator == null) item = realm.iteration(it.step(false), it.done);
    else
      item =
          realm.requireObject(
              op == null
                  ? realm.invokeCallback(it.advance, it.iterator)
                  : realm.invokeCallback(it.advance, it.iterator, it.input));
    if (it.asyncFromSync) {
      boolean done = truth(realm.read(item, "done"));
      JsPromise value, wrapped = new JsPromise(realm);
      Object raw = realm.read(item, "value");
      try {
        value = realm.resolved(raw);
      } catch (GuestException error) {
        if (!done && !returning && error.kind() != JsException.Kind.CANCELLED)
          it.closeAfterFailure();
        realm.reject(wrapped, error);
        f.regs[i.dest()] = wrapped;
        return;
      }
      value.observe(
          () -> {
            if (value.rejected && !done && !returning) it.closeAfterFailure();
            wrapped.resolve(
                value.rejected ? value.result : realm.iteration(value.result, done),
                value.rejected);
          });
      f.regs[i.dest()] = wrapped;
    } else f.regs[i.dest()] = item;
  }

  record Spread(List<Object> values) {}

  public static void opSPREAD(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var it = new Cursor(realm, f.regs[i.left()], false);
    var args = new ArrayList<Object>();
    while (!it.done) {
      var v = it.step(false);
      if (!it.done) args.add(v);
    }
    f.regs[i.dest()] = new Spread(args);
  }

  public static void opSTEP(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    f.regs[i.dest()] = ((Cursor) f.regs[i.left()]).step(i.right() != 0);
  }

  public static void opREST(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    Cursor it = (Cursor) f.regs[i.left()];
    List<Object> values = new ArrayList<>();
    while (!it.done) {
      Object v = it.step(false);
      if (!it.done) values.add(v);
    }
    f.regs[i.dest()] = realm.elements(values.toArray());
  }

  public static void opITER_READY(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    ((Cursor) f.regs[i.left()]).stepping = false;
  }

  public static void opCLOSE(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    Cursor cursor = (Cursor) f.regs[i.left()];
    // A failed next/done/value operation does not trigger IteratorClose.
    if (cursor.stepping) return;
    try {
      cursor.close();
    } catch (GuestException error) {
      if (error.kind() == JsException.Kind.CANCELLED || f.active.pendingError == null) throw error;
    }
  }

  public static void opKEYS(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var d = i.dest();
    var r = f.regs;
    r[d] =
        r[a] == null || r[a] == UNDEFINED
            ? Collections.emptyIterator()
            : realm.box(r[a]).enumerate();
  }

  public static void opNEXT(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    Object source = f.regs[i.left()];
    if (source instanceof Cursor values) {
      f.regs[i.dest()] = values.step(false);
      if (values.done) {
        Steps.jumpStep(realm, f, (int) i.data());
        f.pc = (int) i.data();
      }
    } else {
      Iterator<?> keys = (Iterator<?>) source;
      if (keys.hasNext()) f.regs[i.dest()] = keys.next();
      else {
        Steps.jumpStep(realm, f, (int) i.data());
        f.pc = (int) i.data();
      }
    }
  }

  public static void opYIELD(RuntimeRealm realm, Frame f) {
    for (var handler = f.active; handler != null; handler = handler.parent)
      if (handler.pendingError instanceof HostAbort abort) throw abort;
    f.yieldSlot = realm.next(f).dest();
  }
}
