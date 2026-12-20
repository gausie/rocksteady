package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.eq;
import static ie.gaus.rocksteady.Checks.fails;

import java.util.*;
import java.util.concurrent.CompletableFuture;

final class JobChecks {
  static void run() {
    var unhandled = new ArrayList<>();
    var realm = Engine.realm().onUnhandledRejection(unhandled::add).build();
    eq(42d, realm.await(realm.run(Engine.compile("(async () => 1 + await 41)()"))));
    eq(
        "ok",
        realm.await(
            realm.run(
                Engine.compile(
                    """
        const later = Promise.reject('handled before the checkpoint');
        Promise.resolve().then(() => later.catch(() => {}));
        Promise.reject('a');
        Promise.reject('b').then(() => 42);
        Promise.resolve().then(() => {throw 'c'}).catch(() => {});
        (async () => { try { await Promise.reject('d'); } catch {} })();
        'ok'
        """))));
    eq(List.of("a", "b"), unhandled);
    realm.drainJobs();
    eq(2, unhandled.size());
    unhandled.clear();
    Object plain = realm.run(Engine.compile("({get then(){throw 0}})"));
    eq(plain, realm.await(plain));
    for (Object reason : Arrays.asList(null, Engine.UNDEFINED, plain)) {
      var reject = realm.run(Engine.compile("x => Promise.resolve().then(() => {throw x})"));
      try {
        realm.await(realm.call(reject, reason));
        throw new AssertionError("Expected rejection");
      } catch (JsException error) {
        eq(true, error.hasThrownValue());
        eq(reason, error.thrownValue());
      }
    }
    Object pending = realm.run(Engine.compile("let done; new Promise(r => {done = r})"));
    fails("PendingPromise", () -> realm.await(pending));
    realm.run(Engine.compile("done('ready')"));
    eq("ready", realm.await(pending));
    eq(List.of(), unhandled);
    var other = new Realm();
    try {
      other.await(pending);
      throw new AssertionError("Accepted foreign promise");
    } catch (IllegalArgumentException expected) {
      // Guest handles cannot cross realms.
    }
    realm.export(
        "checkpoint",
        args -> {
          try {
            realm.await(null);
            throw new AssertionError("Nested checkpoint");
          } catch (IllegalStateException expected) {
            return true;
          }
        });
    eq(true, realm.run(Engine.compile("checkpoint()")));
    realm.run(Engine.compile("Promise.reject(null); Promise.reject(undefined)"));
    realm.drainJobs();
    eq(Arrays.asList(null, Engine.UNDEFINED), unhandled);
    independentRejections();
  }

  // Another command can finish before the first script has attached its catch handler.
  private static void independentRejections() {
    var reports = new ArrayList<>();
    var first = Engine.realm().onUnhandledRejection(reports::add).build();
    first.export(
        "otherCommand", args -> CompletableFuture.supplyAsync(JobChecks::otherCommand).join());
    var result =
        first.evaluate(
            """
            const pending = Promise.reject('handled');
            Promise.reject('A');
            const value = otherCommand();
            pending.catch(() => {});
            value
            """,
            "a.js");
    eq(List.of(), reports);
    eq(22d, first.await(result));
    eq(List.of("A"), reports);
    first.drainJobs();
    eq(List.of("A"), reports);
  }

  private static Object otherCommand() {
    var reports = new ArrayList<>();
    var second = Engine.realm().onUnhandledRejection(reports::add).build();
    var result = second.await(second.evaluate("Promise.reject('B'); 22", "b.js"));
    eq(List.of("B"), reports);
    return result;
  }
}
