package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.objects.JsObject.EMPTY_PROPERTIES;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.Symbol;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm.Promise;
import java.util.*;

public final class DisposableStack extends JsObject {
  private record Task(Object method, Object receiver, Object[] args, boolean sync) {}

  private final boolean async;
  private boolean disposed;
  private Deque<Task> tasks = new ArrayDeque<>();

  private DisposableStack(RuntimeRealm realm, JsObject prototype, boolean async) {
    super(realm, prototype, EMPTY_PROPERTIES);
    this.async = async;
  }

  private static GuestException invalid() {
    return new GuestException("TypeError", "Invalid resource or receiver");
  }

  private static DisposableStack check(Object v, boolean async) {
    if (!(v instanceof DisposableStack stack) || stack.async != async) throw invalid();
    return stack;
  }

  private void active() {
    if (disposed) throw new GuestException("ReferenceError", "Resource stack disposed");
  }

  private void add(Object method, Object self, boolean sync, Object... args) {
    if (!typeOf(method).equals("function")) throw invalid();
    tasks.push(new Task(method, self, args, sync));
  }

  private static final Object OK = new Object();

  private Object combine(Object e, Object previous) {
    return previous == OK ? e : owner.suppress(e, previous);
  }

  private void drain(RuntimeRealm.Promise result, Object previous) {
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
      } catch (GuestException e) {
        if (e.kind() == JsException.Kind.CANCELLED) throw e;
        previous = combine(e.thrown, previous);
      }
    }
    if (result != null) result.resolve(previous == OK ? UNDEFINED : previous, previous != OK);
    else if (previous != OK) throw GuestException.guest(previous);
  }

  public static DisposableStack binding(RuntimeRealm r, Object value, boolean async) {
    DisposableStack stack = new DisposableStack(r, null, async);
    stack.register(value);
    return stack;
  }

  public Object dispose(GuestException previous) {
    RuntimeRealm.Promise promise = async ? owner.new Promise() : null;
    drain(promise, previous == null ? OK : previous.thrown);
    return promise;
  }

  private Object register(Object v) {
    RuntimeRealm r = owner;
    if (v == null || v == UNDEFINED) return v;
    JsObject obj = r.requireObject(v);
    Object method = async ? r.read(obj, r.asyncDisposeKey) : UNDEFINED;
    boolean sync = method == UNDEFINED || method == null;
    if (sync) method = r.read(obj, r.disposeKey);
    add(method, obj, sync);
    return obj;
  }

  public String intrinsicName() {
    return async ? "AsyncDisposableStack" : "DisposableStack";
  }

  public static void install(RuntimeRealm r) {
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
            RuntimeRealm.Promise promise = async ? r.new Promise() : null;
            try {
              DisposableStack stack = check(s, async);
              if (!stack.disposed) {
                stack.disposed = true;
                stack.drain(promise, OK);
              } else if (async) promise.resolve(UNDEFINED, false);
            } catch (GuestException e) {
              if (!async || e.kind() == JsException.Kind.CANCELLED) throw e;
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
