package ie.gaus.rocksteady.internal.objects;

import static org.assertj.core.api.Assertions.assertThat;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.ExecutionMode;
import ie.gaus.rocksteady.Realm;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/// A function remembers how many properties its constructions got. Its next objects start with
/// slots of that size, so that the adds in the constructor do not copy the slots.
final class ConstructionSizeChecks {
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void constructionsStartWithTheirSize(ExecutionMode mode) {
    var realm = Realm.builder().execution(mode).build();
    realm.run(
        Engine.compile(
            """
            function P(n) {
              this.a = 1; this.b = 2; this.c = 3;
              if (n) { this.d = 4; this.e = 5; this.f = 6; }
            }
            var make = function (n) { return new P(n); };
            """));
    var script = Engine.compile("make(0)");
    JsObject last = null;
    for (int k = 0; k < 50; k++) last = (JsObject) realm.run(script);
    assertThat(last.shape.count).isEqualTo(3);
    assertThat(last.slots).hasSize(3);
    // A larger construction raises the size for the next objects.
    realm.run(Engine.compile("make(1)"));
    last = (JsObject) realm.run(Engine.compile("make(1)"));
    assertThat(last.shape.count).isEqualTo(6);
    assertThat(last.slots).hasSize(6);
  }
}
