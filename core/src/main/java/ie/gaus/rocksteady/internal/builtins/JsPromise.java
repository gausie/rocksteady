package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.internal.builtins.PromiseBuiltins.Capability;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/// A promise object. Its reactions run as jobs of the realm that owns it.
public final class JsPromise extends JsObject {
  final List<Runnable> reactions = new ArrayList<>();
  public boolean settled, rejected, locked;
  public Object result;

  public JsPromise(RuntimeRealm realm) {
    super(realm, realm.promisePrototype);
    if (realm.promiseConstructor == null) PromiseBuiltins.promises(realm);
  }

  public void observe(Runnable action) {
    if (rejected && owner.jobQueue.unhandled != null) owner.jobQueue.unhandled.remove(this);
    if (settled) owner.jobs.addLast(action);
    else reactions.add(action);
  }

  public void settle(Object value, boolean failed) {
    if (settled) return;
    settled = true;
    result = value;
    rejected = failed;
    if (failed && owner.jobQueue.unhandledRejection != null && reactions.isEmpty()) {
      if (owner.jobQueue.unhandled == null) owner.jobQueue.unhandled = new LinkedHashSet<>();
      owner.jobQueue.unhandled.add(this);
    }
    owner.jobs.addAll(reactions);
    reactions.clear();
  }

  public void resolve(Object value, boolean failed) {
    if (locked) return;
    locked = true;
    adopt(value, failed);
  }

  void adopt(Object value, boolean failed) {
    if (!failed && value == this) {
      settle(owner.reason(new GuestException("TypeError", "Promise cycle")), true);
      return;
    }
    if (!failed && value instanceof JsObject obj) {
      Object then;
      try {
        then = owner.read(obj, "then");
      } catch (GuestException e) {
        if (e.kind() == JsException.Kind.CANCELLED) throw e;
        settle(owner.reason(e), true);
        return;
      }
      if (typeOf(then).equals("function")) {
        owner.jobs.addLast(
            () -> {
              boolean[] used = {false};
              Builtin yes =
                  new Builtin(
                      owner,
                      "",
                      1,
                      (s, a) -> {
                        if (!used[0]) {
                          used[0] = true;
                          adopt(arg(a, 0), false);
                        }
                        return UNDEFINED;
                      });
              Builtin no =
                  new Builtin(
                      owner,
                      "",
                      1,
                      (s, a) -> {
                        if (!used[0]) {
                          used[0] = true;
                          settle(arg(a, 0), true);
                        }
                        return UNDEFINED;
                      });
              try {
                owner.invokeCallback(then, obj, yes, no);
              } catch (GuestException e) {
                if (e.kind() == JsException.Kind.CANCELLED) throw e;
                if (!used[0]) settle(owner.reason(e), true);
              }
            });
        return;
      }
    }
    settle(value, failed);
  }

  public Object chain(Object yes, Object no) {
    JsObject ctor = PromiseBuiltins.promiseSpecies(owner, this);
    JsPromise direct = ctor == owner.promiseConstructor ? new JsPromise(owner) : null;
    Capability custom = direct == null ? PromiseBuiltins.capability(owner, ctor) : null;
    observe(
        () -> {
          Object action = rejected ? no : yes;
          Object value = result;
          boolean failure = rejected;
          if (typeOf(action).equals("function")) {
            try {
              value = owner.callback(action, result);
              failure = false;
            } catch (GuestException e) {
              value = owner.reason(e);
              failure = true;
            }
          }
          if (direct != null) direct.resolve(value, failure);
          else owner.callback(failure ? custom.reject() : custom.resolve(), value);
        });
    return direct != null ? direct : custom.result();
  }
}
