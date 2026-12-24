package ie.gaus.rocksteady;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

final class JobChecks {
  @Test
  void promiseJobs() {
    var unhandled = new ArrayList<>();
    var realm = Realm.builder().onUnhandledRejection(unhandled::add).build();
    assertThat(realm.await(realm.run(Engine.compile("(async () => 1 + await 41)()"))))
        .isEqualTo(42d);
    assertThat(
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
        """))))
        .isEqualTo("ok");
    assertThat(unhandled).isEqualTo(List.of("a", "b"));
    realm.drainJobs();
    assertThat(unhandled.size()).isEqualTo(2);
    unhandled.clear();
    Object plain = realm.run(Engine.compile("({get then(){throw 0}})"));
    assertThat(realm.await(plain)).isEqualTo(plain);
    for (Object reason : Arrays.asList(null, Engine.UNDEFINED, plain)) {
      var reject = realm.run(Engine.compile("x => Promise.resolve().then(() => {throw x})"));
      assertThatThrownBy(() -> realm.await(realm.call(reject, reason)))
          .isInstanceOfSatisfying(
              JsException.class,
              error -> {
                assertThat(error.hasThrownValue()).isTrue();
                assertThat(error.thrownValue()).isEqualTo(reason);
              });
    }
    Object pending = realm.run(Engine.compile("let done; new Promise(r => {done = r})"));
    assertThat(realm.isSettled(pending)).isFalse();
    assertThatThrownBy(() -> realm.await(pending)).isInstanceOf(IllegalStateException.class);
    realm.run(Engine.compile("done('ready')"));
    assertThat(realm.isSettled(pending)).isTrue();
    assertThat(realm.isSettled(1d)).isTrue();
    assertThat(realm.await(pending)).isEqualTo("ready");
    assertThat(unhandled).isEqualTo(List.of());
    var other = new Realm();
    // Guest handles cannot cross realms.
    assertThatThrownBy(() -> other.await(pending)).isInstanceOf(IllegalArgumentException.class);
    realm.function(
        "checkpoint",
        (context, args) -> {
          assertThatThrownBy(() -> realm.await(null)).isInstanceOf(IllegalStateException.class);
          return true;
        });
    assertThat(realm.run(Engine.compile("checkpoint()"))).isEqualTo(true);
    realm.run(Engine.compile("Promise.reject(null); Promise.reject(undefined)"));
    realm.drainJobs();
    assertThat(unhandled).isEqualTo(Arrays.asList(null, Engine.UNDEFINED));
  }

  // Another command can finish before the first script has attached its catch handler.
  @Test
  void independentRejections() {
    var reports = new ArrayList<>();
    var first = Realm.builder().onUnhandledRejection(reports::add).build();
    first.function(
        "otherCommand",
        (context, args) -> CompletableFuture.supplyAsync(JobChecks::otherCommand).join());
    var result =
        first.runCommand(
            """
            const pending = Promise.reject('handled');
            Promise.reject('A');
            const value = otherCommand();
            pending.catch(() => {});
            value
            """,
            "a.js");
    assertThat(reports).isEqualTo(List.of());
    assertThat(first.await(result)).isEqualTo(22d);
    assertThat(reports).isEqualTo(List.of("A"));
    first.drainJobs();
    assertThat(reports).isEqualTo(List.of("A"));
  }

  private static Object otherCommand() {
    var reports = new ArrayList<>();
    var second = Realm.builder().onUnhandledRejection(reports::add).build();
    var result = second.await(second.runCommand("Promise.reject('B'); 22", "b.js"));
    assertThat(reports).isEqualTo(List.of("B"));
    return result;
  }
}
