package scriptajav;

import static scriptajav.Engine.*;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.*;
import scriptajav.Engine.Error;

/**
 * FinalizationRegistry state. Java's GC only enqueues references. JavaScript runs on the realm
 * thread.
 */
final class Finalizers {
  private final ReferenceQueue<Object> collected = new ReferenceQueue<>();
  final Obj prototype;

  private static final class Registry extends Obj {
    final Object cleanup;
    final Map<Entry, Object> cells = new IdentityHashMap<>();

    Registry(Realm realm, Obj prototype, Object cleanup) {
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
    throw new Error("TypeError", "Expected FinalizationRegistry");
  }

  static boolean weakable(Object value) {
    return value instanceof Obj
        || value instanceof Host
        || value instanceof Symbol key && !key.registered;
  }

  Finalizers(Realm r) {
    prototype = new Obj(r, r.objectPrototype);
    Builtin ctor =
        new Builtin(
            r,
            "FinalizationRegistry",
            1,
            (s, a) -> {
              throw new Error("TypeError", "FinalizationRegistry requires new");
            });
    ctor.construct =
        (s, a) -> {
          Object cleanup = arg(a, 0);
          if (!typeOf(cleanup).equals("function"))
            throw new Error("TypeError", "Expected cleanup function");
          return new Registry(r, prototype, cleanup);
        };
    ctor.properties.put("prototype", prototype);
    ctor.setAttributes("prototype", Attributes.FIXED);
    prototype.properties.put("constructor", ctor);
    prototype.setAttributes("constructor", Attributes.METHOD);
    prototype.properties.put(r.tagKey, "FinalizationRegistry");
    prototype.setAttributes(r.tagKey, Attributes.INFO);
    r.method(
        prototype,
        "register",
        2,
        (s, a) -> {
          Registry registry = require(s);
          Object target = arg(a, 0), holding = arg(a, 1), token = arg(a, 2);
          if (!weakable(target) || target == holding || token != UNDEFINED && !weakable(token))
            throw new Error("TypeError", "Invalid finalization registration");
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
          if (!weakable(token)) throw new Error("TypeError", "Invalid unregister token");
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

  static boolean isRegistry(Obj o) {
    return o instanceof Registry;
  }

  void enqueue(Realm r, Deque<Runnable> jobs) {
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
