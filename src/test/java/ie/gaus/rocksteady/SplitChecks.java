package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.fails;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.*;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Functions whose optimized code is too large for one JVM method. The optimizer splits the code
 * into parts, and every mode still gives the same results, steps, stops and stacks.
 */
final class SplitChecks {

  // Statements on numbers in JVM locals, each with a call, a property write every few statements
  // and a call to the host now and then. Each call is an entry that unboxes the live locals. Thus,
  // the code of one statement is more than a kilobyte, and the analysis stays small enough.
  private static String statements(int from, int count) {
    var s = new StringBuilder();
    for (int k = from; k < from + count; k++) {
      int v = k % 32;
      s.append("a" + v + " = (a" + v + " * 3 + g(a" + (k + 5) % 32 + ")) % 1009;\n");
      if (k % 5 == 0) s.append("o.x = (o.x + a" + v + ") % 4099;\n");
      if (k % 4 == 1) s.append("mark(" + k + ");\n");
    }
    return s.toString();
  }

  private static final String LOCALS, VALUES;

  static {
    var locals = new StringJoiner(", ", "var ", ";\n");
    var values = new StringJoiner(", ", "[", ", o.x]");
    for (int k = 0; k < 32; k++) {
      locals.add("a" + k + " = " + (k + 1));
      values.add("a" + k);
    }
    LOCALS = locals.toString();
    VALUES = values.toString();
  }

  // The framed code of each function is well over 16 KB, several times the limit of one part. The
  // loops and the try statements are larger than a part, so jumps and throws go from one part to
  // another.
  private static final String SOURCE =
      "var o = {x: 1};\n"
          + "function g(x) { return x & 7; }\n"
          + "function loops(n) {\n"
          + LOCALS
          + "outer: for (var j = 0; j < 3; j++) {\n"
          + "  for (var i = 0; i < n; i++) {\n"
          + statements(0, 10)
          + "    if (i % 7 == 3) continue;\n"
          + statements(10, 10)
          + "    if (j == 1 && i == n - 2) continue outer;\n"
          + statements(20, 10)
          + "    if (j == 2 && i == 1) break outer;\n"
          + "  }\n"
          + "}\n"
          + "return "
          + VALUES
          + ".join();\n"
          + "}\n"
          + "function tries(n) {\n"
          + LOCALS
          + "var caught = '', done = 0;\n"
          + "try {\n"
          + statements(0, 8)
          + "  if (n > 0) throw new Error('late ' + a3);\n"
          + statements(8, 4)
          + "} catch (e) {\n"
          + "  caught = e.message;\n"
          + statements(12, 8)
          + "} finally { done++; }\n"
          + "for (var i = 0; i < n; i++) {\n"
          + "  try {\n"
          + statements(20, 6)
          + "    if (i == 1) null.x;\n"
          + statements(26, 4)
          + "  } catch (e) { caught += e instanceof TypeError ? '!' : '?'; continue; }\n"
          + "  done += 10;\n"
          + "}\n"
          + "return "
          + VALUES
          + ".join() + caught + done;\n"
          + "}\n"
          + "function* steps(n) {\n"
          + LOCALS
          + statements(0, 10)
          + "var got = yield a0;\n"
          + "for (var i = 0; i < n; i++) {\n"
          + statements(10, 10)
          + "  got = (yield a1 + i + got) || 0;\n"
          + "}\n"
          + statements(20, 10)
          + "yield a2 + got;\n"
          + "return "
          + VALUES
          + ".join();\n"
          + "}\n"
          + "function throws(n) {\n"
          + LOCALS
          + statements(0, 30)
          + "if (n >= 0) throw new Error('deep ' + a0);\n"
          + "return a1;\n"
          + "}\n"
          + "function nest(k) { return k == 0 ? throws(0) : nest(k - 1) + 1; }\n"
          + "function stack() { try { nest(4); } catch (e) { return e.stack; } }\n"
          + "function generate(n) {\n"
          + "  var g = steps(n), out = [], r = g.next();\n"
          + "  for (var k = 0; !r.done; k++) { out.push(r.value); r = g.next(k); }\n"
          + "  return out.join() + '|' + r.value;\n"
          + "}\n"
          + "function all(n) { return [loops(n), tries(n), generate(n), stack()].join('\\n'); }\n"
          + "function early(n) {\n"
          + "if (n < 0) return n * 2;\n"
          + LOCALS
          + statements(0, 30)
          + "return "
          + VALUES
          + ".join();\n"
          + "}\n"
          + "function fail(n) { if (n > 0) throw new Error('fail ' + n); return n; }\n"
          + "function late(n) {\n"
          + LOCALS
          + statements(0, 12)
          + "for (var i = 0; i < n; i++) {\n"
          + statements(12, 3)
          + "}\n"
          + statements(15, 12)
          + "a1 = a1 + fail(n - 5);\n"
          + statements(27, 3)
          + "return "
          + VALUES
          + ".join();\n"
          + "}\n"
          + "function lateCall(n) { return late(n) + '.'; }\n"
          + "function lateStack(n) { try { return lateCall(n); } catch (e) { return e.stack; } }\n";

  private static Realm realm(ExecutionMode mode, long budget, List<Object> marks) {
    var realm = Realm.builder().stepCounting(level).budget(budget).execution(mode).build();
    realm.function("mark", (context, args) -> marks.add(args.get(0)));
    // A host call in baseline mode can use optimized code that another realm made for the body.
    realm.run(Engine.compile(SOURCE));
    return realm;
  }

  // The step counting level of the realms that a test makes.
  private static StepCounting level = StepCounting.COARSE;

  // Runs a test at each step counting level.
  private static void levels(Runnable test) {
    try {
      for (var counting : StepCounting.values()) {
        level = counting;
        test.run();
      }
    } finally {
      level = StepCounting.COARSE;
    }
  }

  // Each mode must give the same answer. Returns the answer from each mode, in mode order.
  private static <T> List<T> each(Function<ExecutionMode, T> test) {
    var results = new ArrayList<T>();
    for (var mode : ExecutionMode.values()) results.add(test.apply(mode));
    for (var result : results) assertThat(result).isEqualTo(results.getFirst());
    return results;
  }

  // A function too large for one frameless method still runs its first instructions without a
  // frame, so a call that returns early makes no frame. Each mode gives the same results, and the
  // same stop for each budget.
  @Test
  void earlyReturnWithoutFrame() {
    levels(
        () ->
            each(
                mode -> {
                  var marks = new ArrayList<Object>();
                  var realm = realm(mode, 100_000_000, marks);
                  Object early = realm.run(Engine.compile("early"));
                  Object last = null;
                  for (int k = 0; k < 300; k++) last = realm.call(early, -k - 1);
                  long before = Checks.framed(realm);
                  for (int k = 0; k < 10; k++) last = realm.call(early, -k - 1);
                  assertThat(Checks.framed(realm) > before)
                      .isEqualTo(mode == ExecutionMode.BASELINE);
                  return List.of(last, realm.call(early, 3), marks);
                }));
    levels(
        () -> {
          for (long budget = 2000; budget < 2400; budget += 37) {
            long limit = budget;
            each(
                mode -> {
                  var marks = new ArrayList<Object>();
                  var realm = realm(mode, limit, marks);
                  Object early = realm.run(Engine.compile("early"));
                  int k = 0;
                  try {
                    for (; k < 1000; k++) realm.call(early, k % 50 == 49 ? 1 : -k);
                  } catch (JsException e) {
                    marks.add(e.kind());
                  }
                  marks.add(k);
                  return marks;
                });
          }
        });
  }

  // A function whose frameless code is too large for one method runs it in several methods. Thus,
  // a call that runs to the end without a frame makes no frame. Each mode gives the same results,
  // and the same stop for each budget.
  @Test
  void lateReturnWithoutFrame() {
    levels(
        () ->
            each(
                mode -> {
                  var marks = new ArrayList<Object>();
                  var realm = realm(mode, 100_000_000, marks);
                  Object late = realm.run(Engine.compile("late"));
                  Object last = null;
                  for (int k = 0; k < 300; k++) last = realm.call(late, k % 5);
                  long before = Checks.framed(realm);
                  for (int k = 0; k < 10; k++) last = realm.call(late, k % 5);
                  assertThat(Checks.framed(realm) > before)
                      .isEqualTo(mode == ExecutionMode.BASELINE);
                  return List.of(last, marks);
                }));
    levels(
        () -> {
          for (long budget = 3000; budget < 3400; budget += 37) {
            long limit = budget;
            each(
                mode -> {
                  var marks = new ArrayList<Object>();
                  var realm = realm(mode, limit, marks);
                  Object late = realm.run(Engine.compile("late"));
                  int k = 0;
                  try {
                    for (; k < 1000; k++) realm.call(late, k % 5);
                  } catch (JsException e) {
                    marks.add(e.kind());
                  }
                  marks.add(k);
                  return marks;
                });
          }
        });
  }

  // A call from a later method of a frameless entry takes its position from the JVM stack. Thus,
  // a realm that records stacks gives the same stack in each mode.
  @Test
  void lateStack() {
    levels(
        () ->
            each(
                mode -> {
                  var realm =
                      Realm.builder()
                          .stepCounting(level)
                          .budget(100_000_000)
                          .execution(mode)
                          .captureStack()
                          .build();
                  realm.function("mark", (context, args) -> null);
                  realm.run(Engine.compile(SOURCE));
                  Object stack = realm.run(Engine.compile("lateStack"));
                  Object last = null;
                  for (int k = 0; k < 300; k++) last = realm.call(stack, k % 5 + 3);
                  assertThat((String) realm.call(stack, 6)).contains("fail 1", "at late ");
                  return List.of(last, realm.call(stack, 7));
                }));
  }

  // A body with more than 256 locals of numbers, each used in one place only. Each part of the
  // framed code gives its locals slots in the order of first use, so a part uses few slots. The
  // results stay the same in each mode, and the body still runs optimized.
  @Test
  void manyLocalsInParts() {
    var source = new StringBuilder("function wide(n) {\n  var t = 0;\n");
    for (int k = 0; k < 300; k++) source.append("  var b" + k + " = n + " + k + ";\n");
    for (int k = 0; k < 300; k++)
      source.append(
          "  b"
              + k
              + " = (b"
              + k
              + " * 3 + g(b"
              + k
              + ")) % 1009; t = (t + b"
              + k
              + ") % 65521;\n  if ("
              + k
              + " % 25 == 0) mark(t);\n");
    source.append("  return t;\n}\n");
    levels(
        () ->
            each(
                mode -> {
                  var marks = new ArrayList<Object>();
                  var realm = realm(mode, 100_000_000, marks);
                  realm.run(Engine.compile(source.toString()));
                  long tooLarge = realm.diagnostics().get("tooLargeBodies");
                  Object wide = realm.run(Engine.compile("wide"));
                  Object result = null;
                  for (int k = 0; k < 100; k++) result = realm.call(wide, k);
                  assertThat(realm.diagnostics().get("tooLargeBodies")).isEqualTo(tooLarge);
                  assertThat(realm.diagnostics().get("optimizedRuns") > 0)
                      .isEqualTo(mode != ExecutionMode.BASELINE);
                  return List.of(result, marks);
                }));
  }

  // Loops whose frameless code is larger than one method. The code of one iteration goes over
  // several methods, and a jump back returns to the method that holds its target. The loops change
  // a parameter, numbers and booleans in JVM locals, and pass the arguments to apply. The
  // arguments of a strict function have no mapping to the parameters, so apply needs no frame.
  private static final String LOOPS =
      "function sum(a, b) { return a + b; }\n"
          + "function carry(n, p) {\n"
          + LOCALS
          + "var flag = false, x = 0.5, s = '';\n"
          + "for (var i = 0; i < n; i++) {\n"
          + statements(0, 12)
          + "  if (i % 3 == 1) continue;\n"
          + statements(12, 12)
          + "  p = p + i;\n"
          + "  flag = !flag;\n"
          + "  x = x * 1.5 + a3;\n"
          + "  s += flag ? 'y' : 'n';\n"
          + statements(24, 12)
          + "}\n"
          + "return "
          + VALUES
          + ".join() + '|' + p + flag + x + s;\n"
          + "}\n"
          + "function forward(n, m) {\n"
          + "'use strict';\n"
          + LOCALS
          + "var t = 0;\n"
          + "for (var i = 0; i < n; i++) {\n"
          + statements(0, 15)
          + "  t += sum.apply(null, arguments);\n"
          + statements(15, 15)
          + "}\n"
          + "return "
          + VALUES
          + ".join() + '|' + t;\n"
          + "}\n"
          + "function loopFail(n) {\n"
          + LOCALS
          + "for (var i = 0; i < n; i++) {\n"
          + statements(0, 15)
          + "  a1 = a1 + fail(i - 20);\n"
          + statements(15, 15)
          + "}\n"
          + "return "
          + VALUES
          + ".join();\n"
          + "}\n"
          + "function loopStack(n) { try { return loopFail(n); } catch (e) { return e.stack; } }\n"
          + "function each(n) { return [carry(n, 2), forward(n, 3), loops(n)].join('\\n'); }\n";

  // A loop larger than one method of frameless code still runs without a frame. Each mode gives
  // the same results, and the same stop for each budget.
  @Test
  void loopWithoutFrame() {
    levels(
        () ->
            each(
                mode -> {
                  var marks = new ArrayList<Object>();
                  var realm = realm(mode, 1_000_000_000, marks);
                  realm.run(Engine.compile(LOOPS));
                  Object each = realm.run(Engine.compile("each"));
                  Object last = null;
                  for (int k = 0; k < 300; k++) last = realm.call(each, k % 9);
                  long before = Checks.framed(realm);
                  for (int k = 0; k < 10; k++) last = realm.call(each, k % 9);
                  assertThat(Checks.framed(realm) > before)
                      .isEqualTo(mode == ExecutionMode.BASELINE);
                  return List.of(last, realm.call(each, 11), marks);
                }));
    levels(
        () -> {
          for (long budget = 30_000; budget < 34_000; budget += 397) {
            long limit = budget;
            each(
                mode -> {
                  var marks = new ArrayList<Object>();
                  var realm = realm(mode, limit, marks);
                  realm.run(Engine.compile(LOOPS));
                  Object each = realm.run(Engine.compile("each"));
                  int k = 0;
                  try {
                    for (; k < 1000; k++) realm.call(each, k % 9);
                  } catch (JsException e) {
                    marks.add(e.kind());
                  }
                  marks.add(k);
                  return marks;
                });
          }
        });
  }

  // A throw in a later method of a loop gives the same stack in each mode.
  @Test
  void loopStack() {
    levels(
        () ->
            each(
                mode -> {
                  var realm =
                      Realm.builder()
                          .stepCounting(level)
                          .budget(1_000_000_000)
                          .execution(mode)
                          .captureStack()
                          .build();
                  realm.function("mark", (context, args) -> null);
                  realm.run(Engine.compile(SOURCE));
                  realm.run(Engine.compile(LOOPS));
                  Object stack = realm.run(Engine.compile("loopStack"));
                  Object last = null;
                  for (int k = 0; k < 300; k++) last = realm.call(stack, k % 20);
                  assertThat((String) realm.call(stack, 25)).contains("fail 1", "at loopFail ");
                  return List.of(last, realm.call(stack, 23));
                }));
  }

  // The functions run optimized, as no function in the script is small enough for one method.
  @Test
  void splitResults() {
    levels(SplitChecks::splitResultsAtLevel);
  }

  private static void splitResultsAtLevel() {
    var results =
        each(
            mode -> {
              var marks = new ArrayList<Object>();
              var realm = realm(mode, 100_000_000, marks);
              long tooLarge = realm.diagnostics().get("tooLargeBodies");
              Object all = realm.run(Engine.compile("all"));
              Object result = null;
              for (int k = 0; k < 6; k++) result = realm.call(all, 5);
              assertThat(realm.diagnostics().get("tooLargeBodies")).isEqualTo(tooLarge);
              assertThat(realm.diagnostics().get("optimizedRuns") > 0)
                  .isEqualTo(mode != ExecutionMode.BASELINE);
              return List.of(result, marks);
            });
    String result = (String) results.getFirst().getFirst();
    var lines = result.split("\n");
    assertThat(lines[1]).contains("late ").endsWith("!41");
    assertThat(lines[2].split("\\|")[0].split(",")).hasSize(7);
    // The realm does not record stacks, so the stack has only the heading.
    assertThat(lines).hasSize(4);
    assertThat(lines[3]).startsWith("Error: deep ");
  }

  // The same step budget becomes empty at the same instruction in every mode: the host sees the
  // same marks, and the smallest budget that is enough is the same.
  @Test
  void splitSteps() {
    levels(SplitChecks::splitStepsAtLevel);
  }

  private static void splitStepsAtLevel() {
    long low = 1, high = 10_000_000;
    while (low < high) {
      long mid = (low + high) >>> 1;
      long budget = mid;
      var finished =
          each(
              mode -> {
                var realm = realm(mode, budget, new ArrayList<>());
                Object all = realm.run(Engine.compile("all"));
                try {
                  return realm.call(all, 3) != null;
                } catch (JsException e) {
                  assertThat(e.kind().jsName()).isEqualTo("Cancelled");
                  return false;
                }
              });
      if (finished.getFirst()) high = mid;
      else low = mid + 1;
    }
    long enough = low;
    for (long budget = enough - 1; budget > enough / 4; budget -= enough / 97) {
      long limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm = realm(mode, limit, marks);
            Object all = realm.run(Engine.compile("all"));
            fails("Cancelled", () -> realm.call(all, 3));
            return marks;
          });
    }
  }

  // A split function that recurses on the JVM stack counts twice towards the nesting limit. Thus,
  // deep recursion still stops with a RangeError that the script can catch. The thread has the
  // default stack of Linux, as functions with this many registers take large JVM frames.
  @Test
  void splitRecursion() {
    String source =
        "function depth(n) {\n"
            + LOCALS
            + statements(0, 30)
            + "return n === 0 ? a0 : 1 + depth(n - 1);\n"
            + "}\n"
            + "var o = {x: 1};\n"
            + "function g(x) { return x & 7; }\n"
            + "function mark() {}\n"
            + "var r; try { depth(100000); } catch (e) { r = e.name; }\n"
            + "r + ',' + depth(300);";
    levels(() -> splitRecursionAtLevel(source));
  }

  private static void splitRecursionAtLevel(String source) {
    each(
        mode -> {
          var outcome = new ArrayList<Object>();
          var worker =
              new Thread(
                  null,
                  () -> {
                    try {
                      outcome.add(
                          Realm.builder()
                              .stepCounting(level)
                              .budget(1_000_000_000)
                              .execution(mode)
                              .build()
                              .run(Engine.compile(source)));
                    } catch (RuntimeException | Error e) {
                      outcome.add(e);
                    }
                  },
                  "deep",
                  1024 * 1024);
          worker.start();
          try {
            worker.join();
          } catch (InterruptedException e) {
            throw new AssertionError(e);
          }
          assertThat(outcome).hasSize(1);
          return outcome;
        });
  }
}
