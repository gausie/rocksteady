package ie.gaus.rocksteady;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The engine keeps only the data that the script can still reach. */
final class MemoryChecks {

  // Collects until each reference is clear, or stops after some attempts.
  private static boolean collected(List<WeakReference<Object>> refs) throws InterruptedException {
    for (int attempt = 0; attempt < 20; attempt++) {
      if (refs.stream().allMatch(ref -> ref.get() == null)) return true;
      System.gc();
      Thread.sleep(10);
    }
    return false;
  }

  // A function that keeps its bindings reads them through a name cache. The cache must not keep
  // the scope of a call that has returned. The function continues to exist, and the scope can
  // hold all the data of its last call.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void returnedScopeIsFree(ExecutionMode mode) throws InterruptedException {
    var kept = new ArrayList<WeakReference<Object>>();
    var realm = Realm.builder().execution(mode).build();
    realm.function(
        "keep",
        (context, args) -> {
          kept.add(new WeakReference<>(args.get(0)));
          return args.get(0);
        });
    realm.run(
        Engine.compile(
            """
            function work() {
              var data = keep({ items: [1, 2, 3] });
              var read = function () { return data; };
              var n = 0;
              for (var i = 0; i < 20; i++) if (data === read()) n++;
              return n;
            }
            """));
    Object work = realm.run(Engine.compile("work"));
    for (int i = 0; i < 300; i++) assertThat(realm.call(work)).isEqualTo(20.0);
    assertThat(collected(kept)).isTrue();
  }

  private static long live() throws InterruptedException {
    for (int i = 0; i < 3; i++) {
      System.gc();
      Thread.sleep(10);
    }
    return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
  }

  // Most functions of a large script never run, but the script can keep them all. A function that
  // has not run keeps its instructions and not the state of the parser or of the optimizer.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void functionsThatNeverRunAreSmall(ExecutionMode mode) throws InterruptedException {
    int count = 4000;
    var source = new StringBuilder("var kept = [];\n");
    for (int i = 0; i < count; i++)
      source
          .append("kept.push(function f")
          .append(i)
          .append("(a) { var b = a + ")
          .append(i)
          .append("; if (b > 2) { let c = b * 2; return c; } return b; });\n");
    var realm = Realm.builder().execution(mode).build();
    long before = live();
    realm.run(Engine.compile(source.toString()));
    long perFunction = (live() - before) / count;
    assertThat(realm.run(Engine.compile("kept.length"))).isEqualTo((double) count);
    // Each function keeps about 2,000 bytes: its closure, code, instructions and source. With the
    // parser state and the optimizer state, it kept about 2,700 bytes.
    assertThat(perFunction).isLessThan(2_400);
  }

  // The bytes that the current thread allocates for each call of run.
  private static long bytesPerCall(Realm realm, Object run, int calls) {
    var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    long best = Long.MAX_VALUE;
    for (int round = 0; round < 40; round++) {
      long before = bean.getCurrentThreadAllocatedBytes();
      realm.call(run);
      best = Math.min(best, bean.getCurrentThreadAllocatedBytes() - before);
    }
    return best / calls;
  }

  // Each new object of a constructor or a literal escapes, so the JVM must allocate it. The
  // values are strings, so that no number box adds to the bytes.
  @ParameterizedTest
  @EnumSource(
      value = ExecutionMode.class,
      names = {"TIERED", "EAGER"})
  void newObjectsAreSmall(ExecutionMode mode) {
    var realm = Realm.builder().execution(mode).build();
    realm.run(
        Engine.compile(
            """
            function Point(x, y) { this.x = x; this.y = y; }
            var kept;
            function constructs() {
              for (var i = 0; i < 10000; i++) kept = new Point("a", "b");
              return kept.x;
            }
            function literals() {
              for (var i = 0; i < 10000; i++) kept = { x: "a", y: "b" };
              return kept.y;
            }
            """));
    long constructed = bytesPerCall(realm, realm.run(Engine.compile("constructs")), 10000);
    long literal = bytesPerCall(realm, realm.run(Engine.compile("literals")), 10000);
    System.out.println(
        mode + " bytes per construction " + constructed + ", per literal " + literal);
    assertThat(constructed).isLessThanOrEqualTo(64);
    assertThat(literal).isLessThanOrEqualTo(64);
  }

  // A new function and a new regular expression keep length, name and lastIndex in their own
  // slots, without a map.
  @ParameterizedTest
  @EnumSource(
      value = ExecutionMode.class,
      names = {"TIERED", "EAGER"})
  void newFunctionsAreSmall(ExecutionMode mode) {
    var realm = Realm.builder().execution(mode).build();
    realm.run(
        Engine.compile(
            """
            var kept;
            function closures() {
              for (var i = 0; i < 10000; i++) kept = function () { return i; };
              return kept.length;
            }
            function patterns() {
              for (var i = 0; i < 10000; i++) kept = /a/g;
              return kept.lastIndex;
            }
            """));
    long closure = bytesPerCall(realm, realm.run(Engine.compile("closures")), 10000);
    long pattern = bytesPerCall(realm, realm.run(Engine.compile("patterns")), 10000);
    System.out.println(mode + " bytes per closure " + closure + ", per pattern " + pattern);
    // With a ShapedMap each, they took 240 and 435 bytes.
    assertThat(closure).isLessThanOrEqualTo(200);
    assertThat(pattern).isLessThanOrEqualTo(400);
  }
}
