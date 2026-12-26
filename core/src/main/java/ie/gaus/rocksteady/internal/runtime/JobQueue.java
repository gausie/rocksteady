package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;

import ie.gaus.rocksteady.internal.builtins.JsPromise;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The host's side of the realm's job queue: checkpoints, awaiting a promise and reporting
 * rejections nobody handled. Jobs themselves are queued on {@link RuntimeRealm#jobs}, where promise
 * reactions add them without going through here.
 */
public final class JobQueue {
  private final RuntimeRealm realm;

  JobQueue(RuntimeRealm realm) {
    this.realm = realm;
  }

  public Consumer<Object> unhandledRejection;

  public Set<JsPromise> unhandled;

  public Object await(Object result) {
    realm.check();
    var value = realm.importValue(result);
    var promise = value instanceof JsPromise p ? p : null;
    checkpoint(promise);
    if (promise == null) return value;
    if (!promise.settled) throw new IllegalStateException("Promise is still pending");
    if (promise.rejected)
      throw GuestException.guest(promise.result).capture(realm.errorStack(promise.result));
    return promise.result;
  }

  public boolean isSettled(Object value) {
    realm.check();
    return !(realm.importValue(value) instanceof JsPromise promise) || promise.settled;
  }

  /** Runs a complete FIFO microtask checkpoint on the owning thread. */
  public void drainJobs() {
    checkpoint(null);
  }

  private void checkpoint(JsPromise awaited) {
    realm.check();
    if (realm.nesting != 0) throw new IllegalStateException("Checkpoint during evaluation");
    var jobs = realm.jobs;
    realm.boundary(
        () -> {
          if (realm.finalizers != null) realm.finalizers.enqueue(realm, jobs);
          do {
            while (!jobs.isEmpty()) {
              realm.tick();
              jobs.removeFirst().run();
            }
          } while (realm.binary != null && realm.binary.pollWaiters());
          if (realm.keptTargets != null) realm.keptTargets.clear();
          var bindings = realm.hostBridge.nativeBindings;
          if (bindings != null) bindings.trimWrappers();
          if (unhandled != null) {
            // Detach before calling the host. Any new rejections belong to the next checkpoint.
            var pending = unhandled;
            unhandled = null;
            for (JsPromise p : pending) {
              if (p != awaited) unhandledRejection.accept(p.result);
            }
          }
          return UNDEFINED;
        });
  }
}
