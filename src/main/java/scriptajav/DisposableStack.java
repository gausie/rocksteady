package scriptajav;

import static scriptajav.Engine.UNDEFINED;
import static scriptajav.JsObject.EMPTY_PROPERTIES;
import static scriptajav.Values.arg;
import static scriptajav.Values.typeOf;

import java.util.*;
import scriptajav.Functions.Builtin;
import scriptajav.Realm.Promise;

final class DisposableStack extends JsObject {
  private record Task(Object method, Object receiver, Object[] args, boolean sync) {}

  private final boolean async;
  private boolean disposed;
  private Deque<Task> tasks = new ArrayDeque<>();

  private DisposableStack(Realm realm, JsObject prototype, boolean async) {
    super(realm, prototype, EMPTY_PROPERTIES);
    this.async = async;
  }

  private static JsException invalid() {
    return new JsException("TypeError", "Invalid resource or receiver");
  }

  private static DisposableStack check(Object v, boolean async) {
    if (!(v instanceof DisposableStack stack) || stack.async != async) throw invalid();
    return stack;
  }

  private void active() {
    if (disposed) throw new JsException("ReferenceError", "Resource stack disposed");
  }

  private void add(Object method, Object self, boolean sync, Object... args) {
    if (!typeOf(method).equals("function")) throw invalid();
    tasks.push(new Task(method, self, args, sync));
  }

  private static final Object OK = new Object();

  private Object combine(Object e, Object previous) {
    return previous == OK ? e : owner.suppress(e, previous);
  }

  private void drain(Realm.Promise result, Object previous) {
    while (!tasks.isEmpty()) {
      owner.tick();
      Task t = tasks.pop();
      try {
        Object v =
            t.method == null ? UNDEFINED : owner.invokeCallback(t.method, t.receiver, t.args);
        if (async) {
          var promise = owner.resolved(t.sync ? UNDEFINED : v);
          Object prior = previous;
          promise.observe(
              () -> drain(result, promise.rejected ? combine(promise.result, prior) : prior));
          return;
        }
      } catch (JsException e) {
        if (e.kind.equals("Cancelled")) throw e;
        previous = combine(e.thrown, previous);
      }
    }
    if (result != null) result.resolve(previous == OK ? UNDEFINED : previous, previous != OK);
    else if (previous != OK) throw JsException.guest(previous);
  }

  static DisposableStack binding(Realm r, Object value, boolean async) {
    DisposableStack stack = new DisposableStack(r, null, async);
    stack.register(value);
    return stack;
  }

  Object dispose(JsException previous) {
    Realm.Promise promise = async ? owner.new Promise() : null;
    drain(promise, previous == null ? OK : previous.thrown);
    return promise;
  }

  private Object register(Object v) {
    Realm r = owner;
    if (v == null || v == UNDEFINED) return v;
    JsObject obj = r.requireObject(v);
    Object method = async ? r.read(obj, r.asyncDisposeKey) : UNDEFINED;
    boolean sync = method == UNDEFINED || method == null;
    if (sync) method = r.read(obj, r.disposeKey);
    add(method, obj, sync);
    return obj;
  }

  String intrinsicName() {
    return async ? "AsyncDisposableStack" : "DisposableStack";
  }

  static void install(Realm r) {
    for (boolean async : List.of(false, true)) {
      String name = async ? "AsyncDisposableStack" : "DisposableStack",
          dispose = async ? "disposeAsync" : "dispose";
      JsObject proto = new JsObject(r, r.objectPrototype);
      r.recordPrototype(name, proto);
      Builtin ctor =
          new Builtin(
              r,
              name,
              0,
              (s, a) -> {
                throw invalid();
              });
      ctor.construct = (s, a) -> new DisposableStack(r, proto, async);
      r.install(name, ctor);
      ctor.properties.put("prototype", proto);
      proto.properties.put("constructor", ctor);
      proto.setAttributes("constructor", PropertyAttributes.METHOD);
      proto.properties.put(r.tagKey, name);
      proto.setAttributes(r.tagKey, PropertyAttributes.INFO);
      proto.properties.put(
          "disposed",
          new PropertyAccessor(
              new Builtin(r, "get disposed", 0, (s, a) -> check(s, async).disposed), null));
      proto.setAttributes("disposed", PropertyAttributes.INFO);
      r.method(
          proto,
          dispose,
          0,
          (s, a) -> {
            Realm.Promise promise = async ? r.new Promise() : null;
            try {
              DisposableStack stack = check(s, async);
              if (!stack.disposed) {
                stack.disposed = true;
                stack.drain(promise, OK);
              } else if (async) promise.resolve(UNDEFINED, false);
            } catch (JsException e) {
              if (!async || e.kind.equals("Cancelled")) throw e;
              promise.resolve(e.thrown, true);
            }
            return async ? promise : UNDEFINED;
          });
      Symbol sym = async ? r.asyncDisposeKey : r.disposeKey;
      proto.properties.put(sym, proto.get(dispose));
      proto.setAttributes(sym, PropertyAttributes.METHOD);
      r.method(
          proto,
          "move",
          0,
          (s, a) -> {
            DisposableStack stack = check(s, async);
            stack.active();
            DisposableStack other = new DisposableStack(r, proto, async);
            other.tasks = stack.tasks;
            stack.tasks = new ArrayDeque<>();
            stack.disposed = true;
            return other;
          });
      r.method(
          proto,
          "defer",
          1,
          (s, a) -> {
            DisposableStack stack = check(s, async);
            stack.active();
            stack.add(arg(a, 0), UNDEFINED, false);
            return UNDEFINED;
          });
      r.method(
          proto,
          "adopt",
          2,
          (s, a) -> {
            DisposableStack stack = check(s, async);
            stack.active();
            stack.add(arg(a, 1), UNDEFINED, false, arg(a, 0));
            return arg(a, 0);
          });
      r.method(
          proto,
          "use",
          1,
          (s, a) -> {
            DisposableStack stack = check(s, async);
            stack.active();
            Object v = arg(a, 0);
            if (async && (v == null || v == UNDEFINED)) {
              stack.tasks.push(new Task(null, UNDEFINED, null, false));
              return v;
            }
            return stack.register(v);
          });
    }
  }
}
