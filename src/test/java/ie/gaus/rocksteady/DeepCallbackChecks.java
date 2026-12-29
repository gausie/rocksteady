package ie.gaus.rocksteady;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/// Recursion through built-ins that call guest code. Each level nests on the JVM stack. Thus, the
/// realm must stop it with its own RangeError before the stack overflows, and the realm and the JVM
/// must work after that.
class DeepCallbackChecks {
  // Each function recurses through one kind of callback, without an end.
  static final List<String> CASES =
      List.of(
          "function f(n) { return [n].map(function (x) { return f(x + 1); })[0]; }",
          "function f(n) { var r; [n].forEach(function (x) { r = f(x + 1); }); return r; }",
          "function f(n) { var r; [n, n].sort(function () { r = f(n + 1); return 0; }); return r; }",
          "function f(n) { var o = { get v() { return f(n + 1); } }; return o.v; }",
          "function f(n) { return String({ toString: function () { return f(n + 1); } }); }",
          "function f(n) { return +{ valueOf: function () { return f(n + 1); } }; }",
          "function f(n) { return JSON.stringify({ toJSON: function () { return f(n + 1); } }); }",
          "function f(n) { return new Proxy({}, { get: function () { return f(n + 1); } }).x; }",
          "function f(n) { return f.call(null, n + 1); }",
          "function f(n) { return f.apply(null, [n + 1]); }",
          "function t(s, n) { return f(n + 1); } function f(n) { return t`a${n}`; }",
          "function f(n) { return 'ab'.replace(/a/, function () { return f(n + 1); }); }",
          "function f(n) { return [n].reduce(function (a, x) { return f(x + 1); }, 0); }",
          "function f(n) { return Reflect.apply(f, null, [n + 1]); }",
          "function f(n) { return ('a' + n).replace(new RegExp('a(' + n + ')'), function () {"
              + " return f(n + 1); }); }");

  static final String PROBE =
      " try { f(0); 'none' } catch (e) { e instanceof RangeError ? 'RangeError' : String(e) }";

  // Uses the same built-ins and new classes after the overflow.
  static final String AFTER =
      """
      var Point = class { constructor(k) { this.k = k; } get v() { return this.k; } };
      var p = new Proxy({}, { get: function (o, k) { return k; } });
      [3, 1, 2].sort(function (x, y) { return x - y; })
        .map(function (x) { return new Point(x).v; }).join()
        + JSON.stringify({ toJSON: function () { return p.q; } })
        + String({ toString: function () { return 'z'; } })
        + 'ab'.replace(/a/, function () { return 'c'; })
      """;

  static final String AFTER_RESULT = "1,2,3\"q\"zcb";

  // Runs every case in a new realm of each mode and level on a thread with this stack.
  static List<String> outcomes(long stack, ExecutionMode mode, StepCounting level) {
    var out = new ArrayList<String>();
    Throwable[] failure = new Throwable[1];
    Thread worker =
        new Thread(
            null,
            () -> {
              try {
                var realm = Realm.builder().execution(mode).stepCounting(level).build();
                for (String c : CASES) {
                  out.add(c + " -> " + realm.run(Engine.compile(c + PROBE)));
                  out.add("after -> " + realm.run(Engine.compile(AFTER)));
                }
              } catch (Throwable e) {
                failure[0] = e;
              }
            },
            "deep-callbacks",
            stack);
    worker.start();
    try {
      worker.join();
    } catch (InterruptedException e) {
      throw new AssertionError(e);
    }
    if (failure[0] != null) throw new AssertionError(mode + " " + level, failure[0]);
    return out;
  }

  static List<String> expected() {
    var out = new ArrayList<String>();
    for (String c : CASES) {
      out.add(c + " -> RangeError");
      out.add("after -> " + AFTER_RESULT);
    }
    return out;
  }

  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void smallStack(ExecutionMode mode) {
    for (var level : StepCounting.values())
      assertThat(outcomes(512 * 1024, mode, level)).isEqualTo(expected());
  }

  // Compilation recurses once for each level of groups. A deep pattern compiles where the stack
  // is large, and one too deep for any stack fails with the same error in every mode.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void deepPatterns(ExecutionMode mode) {
    var out = new ArrayList<Object>();
    Thread worker =
        new Thread(
            null,
            () -> {
              var realm = Realm.builder().execution(mode).build();
              for (int n : new int[] {1000, 4096, 4097})
                out.add(
                    realm.run(
                        Engine.compile(
                            "try { new RegExp('('.repeat(%d) + 'a' + ')'.repeat(%d)).test('a') }"
                                    .formatted(n, n)
                                + " catch (e) { String(e) }")));
            },
            "deep-patterns",
            512 * 1024);
    worker.start();
    try {
      worker.join();
    } catch (InterruptedException e) {
      throw new AssertionError(e);
    }
    assertThat(out).containsExactly(true, true, "RangeError: Pattern too deep");
  }

  // In a fresh JVM the deep callback is the first script. Thus, the JVM loads and links the
  // classes on the path to the RangeError only when the stack is nearly full.
  @Test
  void freshJvm() throws Exception {
    for (String stack : new String[] {"512", "1024"}) {
      var process =
          new ProcessBuilder(
                  Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                  "-cp",
                  System.getProperty("java.class.path"),
                  DeepCallbackChecks.class.getName(),
                  stack)
              .inheritIO()
              .start();
      assertThat(process.waitFor()).as(stack + " KB").isEqualTo(0);
    }
  }

  public static void main(String[] args) {
    long stack = Long.parseLong(args[0]) * 1024;
    for (var mode : ExecutionMode.values())
      for (var level : StepCounting.values()) {
        var got = outcomes(stack, mode, level);
        if (!got.equals(expected())) {
          System.err.println(mode + " " + level + " " + args[0] + " KB: " + got);
          System.exit(1);
        }
      }
  }
}
