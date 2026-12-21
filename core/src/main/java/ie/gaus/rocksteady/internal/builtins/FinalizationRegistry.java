package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.Symbol;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.HostFunction;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.*;

/**
 * FinalizationRegistry state. Java's GC only enqueues references. JavaScript runs on the realm
 * thread.
 */
public final class FinalizationRegistry {
  private final ReferenceQueue<Object> collected = new ReferenceQueue<>();
  public final JsObject prototype;

  private static final class Registry extends JsObject {
    final Object cleanup;
    final Map<Entry, Object> cells = new IdentityHashMap<>();

    Registry(RuntimeRealm realm, JsObject prototype, Object cleanup) {
      super(realm, prototype);
      this.cleanup = cleanup;
    }
  }

  // A queued reference must not keep a dead registry or its holdings alive.
  private static final class Entry extends WeakReference<Object> {
    final WeakReference<Registry> registry;
    final WeakReference<Object> token;

    Entry(Registry registry, Object target, Object token, ReferenceQueue<Object> queue) {
      super(target, queue);
      this.registry = new WeakReference<>(registry);
      this.token = new WeakReference<>(token);
    }
  }

  private static Registry require(Object receiver) {
    if (receiver instanceof Registry registry) return registry;
    throw new GuestException("TypeError", "Expected FinalizationRegistry");
  }

  static boolean weakable(Object value) {
    return value instanceof JsObject
        || value instanceof HostFunction
        || value instanceof Symbol key && !key.registered;
  }

  public FinalizationRegistry(RuntimeRealm r) {
    prototype = new JsObject(r, r.objectPrototype);
    Builtin ctor =
        new Builtin(
            r,
            "FinalizationRegistry",
            1,
            (s, a) -> {
              throw new GuestException("TypeError", "FinalizationRegistry requires new");
            });
    ctor.construct =
        (s, a) -> {
          Object cleanup = arg(a, 0);
          if (!typeOf(cleanup).equals("function"))
            throw new GuestException("TypeError", "Expected cleanup function");
          return new Registry(r, prototype, cleanup);
        };
    ctor.properties.put("prototype", prototype);
    ctor.setAttributes("prototype", PropertyAttributes.FIXED);
    prototype.properties.put("constructor", ctor);
    prototype.setAttributes("constructor", PropertyAttributes.METHOD);
    prototype.properties.put(r.tagKey, "FinalizationRegistry");
    prototype.setAttributes(r.tagKey, PropertyAttributes.INFO);
    r.method(
        prototype,
        "register",
        2,
        (s, a) -> {
          Registry registry = require(s);
          Object target = arg(a, 0), holding = arg(a, 1), token = arg(a, 2);
          if (!weakable(target) || target == holding || token != UNDEFINED && !weakable(token))
            throw new GuestException("TypeError", "Invalid finalization registration");
          registry.cells.put(new Entry(registry, target, token, collected), holding);
          Reference.reachabilityFence(target);
          return UNDEFINED;
        });
    r.method(
        prototype,
        "unregister",
        1,
        (s, a) -> {
          Registry registry = require(s);
          Object token = arg(a, 0);
          if (!weakable(token)) throw new GuestException("TypeError", "Invalid unregister token");
          return registry
              .cells
              .keySet()
              .removeIf(
                  entry -> {
                    r.tick();
                    return entry.token.refersTo(token);
                  });
        });
    r.install("FinalizationRegistry", ctor);
  }

  public static boolean isRegistry(JsObject o) {
    return o instanceof Registry;
  }

  public void enqueue(RuntimeRealm r, Deque<Runnable> jobs) {
    while (collected.poll() instanceof Entry entry) {
      r.tick();
      Registry registry = entry.registry.get();
      if (registry != null)
        jobs.addLast(
            () -> {
              if (registry.cells.containsKey(entry))
                r.invokeCallback(registry.cleanup, UNDEFINED, registry.cells.remove(entry));
            });
    }
  }
}
