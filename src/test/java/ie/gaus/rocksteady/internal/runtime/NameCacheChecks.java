package ie.gaus.rocksteady.internal.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.ExecutionMode;
import ie.gaus.rocksteady.Realm;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The cached name lookups of a realm stay valid while code only calls functions. */
public final class NameCacheChecks {
  // counter keeps its variables in an environment, because a nested function can read them.
  // shadow declares a var that hides a global for its nested function.
  private static final String SOURCE =
      """
      var x = 'global';
      function counter(n) {
        var t = 0;
        var f = function () { return t; };
        for (var i = 0; i < n; i++) t += i;
        return f();
      }
      function shadow(k) {
        var g = function () { return x; };
        var before = g();
        var x = k;
        return before + ':' + g();
      }
      """;

  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void callsKeepTheBindingEpoch(ExecutionMode mode) {
    var realm = Realm.builder().execution(mode).build();
    realm.run(Engine.compile(SOURCE));
    var counter = (Closure) realm.run(Engine.compile("counter"));
    var runtime = (RuntimeRealm) counter.owner;
    assertThat(realm.call(counter, 4)).isEqualTo(6d);
    long epoch = Scopes.bindingEpoch(runtime);
    // A call declares its variables in an environment that it makes, which no lookup has seen.
    for (int k = 0; k < 100; k++) assertThat(realm.call(counter, 4)).isEqualTo(6d);
    assertThat(Scopes.bindingEpoch(runtime)).isEqualTo(epoch);
  }

  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void varsStillHideGlobals(ExecutionMode mode) {
    var realm = Realm.builder().execution(mode).build();
    realm.run(Engine.compile(SOURCE));
    Object shadow = realm.run(Engine.compile("shadow"));
    for (int k = 0; k < 200; k++)
      assertThat(realm.call(shadow, "v" + k)).isEqualTo("undefined:v" + k);
    assertThat(realm.run(Engine.compile("x"))).isEqualTo("global");
  }
}
