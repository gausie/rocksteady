package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.fails;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The coarse level counts loop iterations, calls and built-in work, the same in each mode. */
final class StepCountingChecks {
  // The smallest budget with which the script completes, in each mode.
  private static List<Long> needed(StepCounting level, String source) {
    var script = Engine.compile(source);
    var result = new ArrayList<Long>();
    for (var mode : ExecutionMode.values()) {
      long low = 1, high = 1L << 32;
      while (low < high) {
        long mid = (low + high) / 2;
        var realm = Realm.builder().stepCounting(level).budget(mid).execution(mode).build();
        boolean done;
        try {
          realm.run(script);
          done = true;
        } catch (JsException e) {
          assertThat(e.kind()).isEqualTo(JsException.Kind.CANCELLED);
          done = false;
        }
        if (done) high = mid;
        else low = mid + 1;
      }
      result.add(low);
    }
    return result;
  }

  private static void steps(long expected, String source) {
    assertThat(needed(StepCounting.COARSE, source)).containsOnly(expected);
  }

  @Test
  void countsLoopIterationsAndCalls() {
    steps(10, "for (var i = 0; i < 10; i++);");
    steps(10, "for (let i = 0; i < 10; i++) { if (i % 2) continue; }");
    steps(10, "var i = 0; while (i < 10) i++;");
    steps(9, "var i = 0; do i++; while (i < 10);");
    steps(
        465,
        """
        outer: for (var i = 0; i < 30; i++) {
          for (var j = 0; j < 30; j++) {
            if (j == i) continue outer;
            try { if (j % 7 == 0) continue; } finally { j += 0; }
          }
        }
        """);
    // fib(20) makes 21891 calls and has no loop.
    steps(21891, "function fib(n) { return n < 2 ? n : fib(n - 1) + fib(n - 2); } fib(20);");
    // Each getter call is a call, also when no call instruction makes it.
    steps(
        2000, "var o = { get x() { return 1; } }, t = 0; for (var i = 0; i < 1000; i++) t += o.x;");
    // A ShadowRealm takes its steps from the budget of the realm that calls it.
    steps(9000, "new ShadowRealm().evaluate('for (var i = 0; i < 9000; i++);');");
  }

  // The same scripts take the same steps in each mode, at each level.
  @ParameterizedTest
  @EnumSource(StepCounting.class)
  void sameStepsInEachMode(StepCounting level) {
    for (String source :
        List.of(
            """
            function Box(v) { this.v = v; }
            Box.prototype.get = function () { return this.v; };
            function sum(list) { var t = 0; for (var k = 0; k < list.length; k++) t += list[k].get(); return t; }
            var list = []; for (var i = 0; i < 300; i++) list.push(new Box(i));
            var t = 0; for (var r = 0; r < 50; r++) t += sum(list); t;
            """,
            """
            var a = []; for (var i = 0; i < 2000; i++) a.push((i * 7919) % 2003);
            a.sort(function (x, y) { return x - y; });
            a.map(function (x) { return x + 1; }).reduce(function (s, x) { return s + x; }, 0);
            """,
            """
            function add(a, b) { return a + b; }
            function viaApply(n) { var t = 0; for (var i = 0; i < n; i++) t += add.apply(null, [i, 1]); return t; }
            function viaCall(n) { var t = 0; for (var i = 0; i < n; i++) t += add.call(null, i, 2); return t; }
            viaApply(500) + viaCall(500);
            """,
            """
            'use strict';
            function tail(n, acc) { return n === 0 ? acc : tail(n - 1, acc + 1); }
            var t = 0; for (var i = 0; i < 100; i++) t += tail(50, 0); t;
            """,
            """
            function* gen(n) { for (var i = 0; i < n; i++) yield i; }
            var t = 0; for (var x of gen(300)) t += x;
            for (var k in { a: 1, b: 2, c: 3 }) t += k.length;
            for (var y of [1, 2, 3]) t += y;
            t;
            """,
            """
            var o = { valueOf() { return 2; } };
            function count(list, v) {
              var n = 0;
              for (var k = 0; k < list.length; k++) {
                var x = list[k];
                if (x != null && x == v) n++;
                if (x == undefined) n += 2;
              }
              return n;
            }
            var list = [1, null, '2', o, undefined, 2, 'a'];
            var t = 0; for (var r = 0; r < 300; r++) t += count(list, 2) + count(list, o); t;
            """,
            """
            function bump(a, k) { ++a[k]; a[k] += 2; return a[k]-- + a.length; }
            var typed = new Uint8Array(4), plain = [0, 0, 0, 0], keys = [0, 1, '2', 3];
            var t = 0;
            for (var r = 0; r < 600; r++) t += bump(typed, keys[r & 3]) + bump(plain, r & 3);
            t + bump(plain, { toString() { return '1'; } });
            """)) {
      assertThat(new HashSet<>(needed(level, source))).hasSize(1);
    }
  }

  // A body with more registers times instructions than the optimizer once accepted. Tiered and
  // eager modes run it optimized, and it takes the same steps as in baseline.
  @ParameterizedTest
  @EnumSource(StepCounting.class)
  void sameStepsInEachModeForALargeBody(StepCounting level) {
    var source = new StringBuilder("function big(a, b, n) {\n  var s = 0;\n");
    source.append("  for (var i = 0; i < n; i++) {\n");
    for (int k = 0; k < 70; k++)
      source
          .append("    s = s + (a * ")
          .append(k)
          .append(" + b) * (i - ")
          .append(k)
          .append(") / (a + ")
          .append(k + 1)
          .append(");\n");
    source.append("  }\n  return s;\n}\n");
    source.append("var t = 0; for (var r = 0; r < 600; r++) t += big(1.5, 2, r % 4); t;");
    assertThat(new HashSet<>(needed(level, source.toString()))).hasSize(1);
  }

  // The step budget becomes empty at the same loop iteration or call in each mode, with the same
  // stack.
  @Test
  void stopsAtTheSamePointInEachMode() {
    String source =
        """
        function Box(v) { this.v = v; this.w = v + 1; }
        function inner(i) { var t = 0; for (var j = 0; j < i % 5; j++) t += new Box(j).w; return t; }
        function work() { for (let i = 0; ; i++) mark(inner(i)); }
        """;
    for (int budget = 2000; budget < 2060; budget++) {
      int limit = budget;
      var results = new ArrayList<List<Object>>();
      for (var mode : ExecutionMode.values()) {
        var marks = new ArrayList<Object>();
        var realm = Realm.builder().budget(limit).execution(mode).captureStack().build();
        realm.function("mark", (context, args) -> marks.add(args.get(0)));
        realm.run(Engine.compile(source, "work.js"));
        try {
          realm.run(Engine.compile("work()"));
        } catch (JsException e) {
          assertThat(e.kind()).isEqualTo(JsException.Kind.CANCELLED);
          marks.add(e.frames());
        }
        results.add(marks);
      }
      assertThat(results).containsOnly(results.getFirst());
    }
  }

  // At the exact level, a thread interrupt stops the script at the next loop iteration or call.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void exactInterruptAtNextIterationOrCall(ExecutionMode mode) {
    try {
      for (String source :
          List.of(
              "for (var i = 0; ; i++) { mark(i); if (i == 5) stop(); }",
              "function f() { mark(9); } mark(0); stop(); f();",
              "function g(n) { mark(n); if (n == 5) stop(); g(n + 1); } g(0);")) {
        var marks = new ArrayList<Object>();
        var realm = interrupting(StepCounting.EXACT, mode, marks);
        fails("Cancelled", () -> realm.run(Engine.compile(source)));
        assertThat(Thread.interrupted()).isTrue();
        assertThat(marks.getLast()).isIn(5.0, 0.0);
        assertThat(marks).doesNotContain(9.0, 6.0);
      }
    } finally {
      Thread.interrupted();
    }
  }

  // At the coarse level, a thread interrupt stops the script within 8,192 steps. Each iteration
  // here takes at least one step. A budget or a host predicate makes the realm count its steps.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void coarseInterruptWithinSlice(ExecutionMode mode) {
    try {
      for (String source :
          List.of(
              "for (var i = 0; ; i++) { mark(i); if (i == 5) stop(); }",
              "function g(n) { mark(n); if (n == 5) stop(); } for (var i = 0; ; i++) g(i);")) {
        for (var builder :
            List.of(
                Realm.builder().budget(1L << 40),
                Realm.builder().interruptWhen(() -> false),
                Realm.builder())) {
          var marks = new ArrayList<Object>();
          var realm = interrupting(builder.execution(mode), marks);
          fails("Cancelled", () -> realm.run(Engine.compile(source)));
          assertThat(Thread.interrupted()).isTrue();
          assertThat((Double) marks.getLast()).isBetween(5.0, 5.0 + 8192);
        }
      }
    } finally {
      Thread.interrupted();
    }
  }

  // A coarse realm with no budget and no host predicate has no steps to count. Thus, it checks for
  // a thread interrupt at each loop iteration and call, also in a loop with no calls and in calls
  // with no loop.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void uncountedInterruptAtNextIterationOrCall(ExecutionMode mode) {
    try {
      for (String source :
          List.of(
              "for (var i = 0; ; i++) { mark(i); if (i == 5) stop(); }",
              "for (var i = 0; ; i++) { if (i == 5) { mark(i); stop(); } }",
              "function f() { mark(9); } mark(0); stop(); f();",
              "function g(n) { return n + 1; }"
                  + " for (var i = 0; ; i = g(i)) if (i == 5) { mark(i); stop(); }",
              "function h(n) { if (n == 5) { mark(n); stop(); } h(n + 1); } h(0);")) {
        var script = Engine.compile(source);
        // The script runs again in new realms as its code gets warm. A stop retires the realm.
        for (int round = 0; round < 20; round++) {
          var marks = new ArrayList<Object>();
          var realm = interrupting(StepCounting.COARSE, mode, marks);
          fails("Cancelled", () -> realm.run(script));
          assertThat(Thread.interrupted()).isTrue();
          assertThat(marks.getLast()).as(source).isIn(5.0, 0.0);
          assertThat(marks).as(source).doesNotContain(9.0, 6.0);
        }
      }
    } finally {
      Thread.interrupted();
    }
  }

  // A host predicate is a poll each time a slice becomes empty. Thus, the realm counts its steps
  // and polls at the same steps in each mode.
  @Test
  void predicatePollsAtTheSameStepsInEachMode() {
    var polls = new ArrayList<Integer>();
    for (var mode : ExecutionMode.values()) {
      int[] count = {0};
      var realm =
          Realm.builder()
              .execution(mode)
              .interruptWhen(
                  () -> {
                    count[0]++;
                    return false;
                  })
              .build();
      realm.run(
          Engine.compile(
              "function g(n) { return n + 1; }"
                  + " var t = 0; for (var i = 0; i < 100000; i++) t = g(t);"));
      polls.add(count[0]);
    }
    assertThat(polls).containsOnly(polls.getFirst());
    assertThat(polls.getFirst()).isGreaterThan(200000 / 8192);
  }

  private static Realm interrupting(StepCounting level, ExecutionMode mode, List<Object> marks) {
    return interrupting(Realm.builder().stepCounting(level).execution(mode), marks);
  }

  private static Realm interrupting(Realm.Builder builder, List<Object> marks) {
    var realm = builder.build();
    realm.function("mark", (context, args) -> marks.add(args.get(0)));
    realm.function(
        "stop",
        (context, args) -> {
          Thread.currentThread().interrupt();
          return null;
        });
    return realm;
  }

  // Without a budget, another thread can stop a loop that makes no calls, and a recursion that has
  // no loop.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void otherThreadStops(ExecutionMode mode) throws Exception {
    for (String source :
        List.of(
            "for (;;) {}",
            "var i = 0; while (true) i++;",
            "function f(n) { if (n > 0) { f(n - 1); f(n - 1); } } f(60);",
            "/(a+)+b/.test('aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa');",
            "var a = []; for (var i = 0; i < 1e6; i++) a.push(-i); for (;;) a.sort();",
            "new ShadowRealm().evaluate('for (;;) {}');",
            "new ShadowRealm().evaluate("
                + "'function f(n) { if (n > 0) { f(n - 1); f(n - 1); } } f(60);');")) {
      try (var executor = Executors.newSingleThreadExecutor()) {
        var started = new CountDownLatch(1);
        Future<JsException> run =
            executor.submit(
                () -> {
                  var realm = Realm.builder().execution(mode).build();
                  realm.function(
                      "started",
                      (context, args) -> {
                        started.countDown();
                        return null;
                      });
                  try {
                    realm.run(Engine.compile("started();" + source));
                    return null;
                  } catch (JsException e) {
                    return e;
                  } finally {
                    Thread.interrupted();
                  }
                });
        assertThat(started.await(30, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(50);
        run.cancel(true);
        executor.shutdown();
        assertThat(executor.awaitTermination(30, TimeUnit.SECONDS)).as(source).isTrue();
      }
    }
  }

  // Built-ins charge for their work, so a budget stops long work in one built-in call.
  @Test
  void builtInWorkTakesSteps() {
    String sort = "var a = []; for (var i = 0; i < 5000; i++) a.push(5000 - i); a.sort(); a[0];";
    assertThat(needed(StepCounting.COARSE, sort).getFirst()).isGreaterThan(20000);
    for (var mode : ExecutionMode.values()) {
      var realm = Realm.builder().budget(10000).execution(mode).build();
      fails("Cancelled", () -> realm.run(Engine.compile(sort)));
      var regex = Realm.builder().budget(100_000).execution(mode).build();
      fails(
          "Cancelled",
          () -> regex.run(Engine.compile("/(a+)+b/.test('aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa');")));
    }
  }

  // By default a realm has no budget and counts coarse steps.
  @Test
  void noBudgetByDefault() {
    var realm = new Realm();
    assertThat(realm.run(Engine.compile("var t = 0; for (var i = 0; i < 3e6; i++) t++; t;")))
        .isEqualTo(3e6);
    assertThat(needed(StepCounting.EXACT, "for (var i = 0; i < 10; i++);")).containsOnly(120L);
  }

  // Deep recursion gives a RangeError that the script can catch at each level.
  @ParameterizedTest
  @EnumSource(StepCounting.class)
  void deepRecursionIsCatchable(StepCounting level) throws Exception {
    for (var mode : ExecutionMode.values()) {
      var result = new CompletableFuture<Object>();
      var thread =
          new Thread(
              null,
              () -> {
                try {
                  var realm = Realm.builder().stepCounting(level).execution(mode).build();
                  result.complete(
                      realm.run(
                          Engine.compile(
                              "function down(n) { return down(n + 1) + 1; }"
                                  + " try { down(0); } catch (e) { e.name; }")));
                } catch (Throwable e) {
                  result.completeExceptionally(e);
                }
              },
              "small-stack",
              512 * 1024);
      thread.start();
      assertThat(result.get(60, TimeUnit.SECONDS)).isEqualTo("RangeError");
    }
  }
}
