package ie.gaus.rocksteady.internal.diagnostics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import ie.gaus.rocksteady.Diagnostics;
import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.JsFrame;
import ie.gaus.rocksteady.Realm;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.RealmAccess;
import java.time.Duration;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;

/// A report gives positions from a body and a pc. They must agree with the positions of a stack
/// trace, which reads the same tables.
final class CodeRegistryChecks {
  private static Realm realm() {
    return Realm.builder()
        .captureStack()
        .diagnostics(Diagnostics.defaults().sampling(Duration.ZERO))
        .build();
  }

  private static CodeRegistry registry(Realm realm) {
    return RealmAccess.runtime(realm).probe.registry;
  }

  @Test
  void positionsAgreeWithStackTraces() {
    var realm = realm();
    var boom =
        (Closure)
            realm.run(
                Engine.compile("let a = 1;\nfunction boom() {\n  return null.x;\n}\nboom", "f.js"));
    var thrown = catchThrowableOfType(JsException.class, () -> realm.call(boom));
    JsFrame top = thrown.frames().getFirst();
    assertThat(top.source()).isEqualTo("f.js");
    var registry = registry(realm);
    assertThat(registry.codes()).containsEntry(boom.code, "boom");
    var positions = new ArrayList<JsFrame>();
    for (int pc = 0; pc < boom.code.instructions().size(); pc++)
      positions.add(registry.position(boom.code, pc, "boom"));
    assertThat(positions).contains(top);
    assertThat(registry.function(boom.code, "boom")).isEqualTo(new JsFrame("f.js", "boom", 2, 1));
  }

  @Test
  void walkDoesNotLowerPendingBodies() {
    var realm = realm();
    realm.run(
        Engine.compile(
            "function outer() { function inner() { var a = 1; return a + 1; } return inner; }"));
    var codes = registry(realm).codes();
    var outer = codes.entrySet().stream().filter(e -> e.getValue().equals("outer")).toList();
    assertThat(outer).hasSize(1);
    assertThat(outer.getFirst().getKey().loweredInstructions()).isNull();
    // The walk cannot see into a pending body.
    assertThat(codes).doesNotContainValue("inner");
  }

  @Test
  void unknownSourcesGetTheScriptId() {
    var realm = realm();
    var fn = (Closure) realm.run(Engine.compile("(function named() {})"));
    assertThat(registry(realm).function(fn.code, "named").source()).isEqualTo("<script>");
  }
}
