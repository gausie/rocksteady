package ie.gaus.rocksteady.internal.bytecode;

import static org.assertj.core.api.Assertions.assertThat;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.ExecutionMode;
import ie.gaus.rocksteady.Realm;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import java.lang.ref.WeakReference;
import org.junit.jupiter.api.Test;

/// Generated classes live in metaspace, which the program does not see. These checks keep the
/// number and the size of the classes for a fixed script from growing again without notice.
final class CodeMemoryChecks {

  // Collects until the reference is clear, or gives up after some attempts.
  private static boolean collected(WeakReference<?> ref) throws InterruptedException {
    for (int attempt = 0; attempt < 20 && ref.get() != null; attempt++) {
      System.gc();
      Thread.sleep(10);
    }
    return ref.get() == null;
  }

  // A hot body runs its specialized code. The generic code that ran before it must not stay in
  // memory, because most hot bodies never go back to it.
  @Test
  void failedSpecializedCodeIsReleased() throws InterruptedException {
    var realm = Realm.builder().execution(ExecutionMode.TIERED).build();
    Object f =
        realm.run(
            Engine.compile(
                """
                function f(a, b) {
                  var s = 0;
                  for (var i = 0; i < a; i++) s += i * b;
                  return s;
                }
                f
                """));
    var body = CompiledBody.of(((Closure) f).code);
    for (int i = 0; i < TierPolicy.WARM + TierPolicy.HOT; i++) {
      assertThat(realm.call(f, 3, 2)).isEqualTo(6.0);
    }
    var specialized = new WeakReference<>(body.ready());
    assertThat(specialized.get()).isNotNull();
    // A string fails the guard on the type of b.
    assertThat(realm.call(f, 3, "x")).isEqualTo(Double.NaN);
    assertThat(body.ready()).isNotSameAs(specialized.get());
    assertThat(collected(specialized)).isTrue();
    assertThat(realm.call(f, 3, 2)).isEqualTo(6.0);
  }
}
