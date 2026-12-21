package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.eq;
import static ie.gaus.rocksteady.Checks.fails;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/** Optimized code is only faster: every mode gives the same results, steps, stops and stacks. */
final class OptimizedChecks {
  static void run() throws Exception {
    typeChangeInLoop();
    typeChangeInRecursion();
    budgetParity();
    interruptInLoop();
    stacks();
    redefinedCallee();
    deepRecursion();
    shapeGuards();
    localObjects();
    cachedGlobals();
    numberCalls();
    longLoopHandover();
  }

  // Runs a script in each mode and checks it gives the expected value every time.
  private static void script(String expected, String... sources) {
    each(
        mode -> {
          var realm = realm(mode);
          Object result = null;
          for (String source : sources) result = realm.run(Engine.compile(source));
          eq(expected, result);
          return result;
        });
  }

  private static Realm realm(ExecutionMode mode) {
    return Realm.builder().budget(10_000_000).execution(mode).build();
  }

  // Each mode must give the same answer. Returns the answer from each mode, in mode order.
  private static <T> List<T> each(Function<ExecutionMode, T> test) {
    var results = new ArrayList<T>();
    for (var mode : ExecutionMode.values()) results.add(test.apply(mode));
    for (var result : results) eq(results.getFirst(), result);
    return results;
  }

  private static void deoptimized(ExecutionMode mode, Realm realm) {
    eq(mode != ExecutionMode.BASELINE, realm.diagnostics().get("deoptimizations") > 0);
    eq(mode != ExecutionMode.BASELINE, realm.diagnostics().get("optimizedRuns") > 0);
  }

  private static void typeChangeInLoop() {
    each(
        mode -> {
          var realm = realm(mode);
          Object sum =
              realm.run(
                  Engine.compile(
                      """
                  (function(list) {
                    let total = 0;
                    for (let i = 0; i < list.length; i++) total = total + list[i] * 2;
                    return total;
                  })
                  """));
          Object numbers = realm.run(Engine.compile("Array.from({length: 40}, (_, i) => i)"));
          for (int i = 0; i < 100; i++) eq(1560d, realm.call(sum, numbers));
          // The element turns into a string half way through one run of the loop.
          Object mixed =
              realm.run(
                  Engine.compile(
                      "Array.from({length: 40}, (_, i) => i === 20 ? '7' : i === 30 ? 'x' : i)"));
          Object result = realm.call(sum, mixed);
          eq(Double.NaN, result);
          eq(
              1520d,
              realm.call(
                  sum,
                  realm.run(Engine.compile("[...Array(40).keys()].map(i => i === 20 ? '0' : i)"))));
          deoptimized(mode, realm);
          // Concatenation after a guard fails mid-loop keeps every earlier addition.
          Object join =
              realm.run(
                  Engine.compile(
                      """
                  (function(list) {
                    let text = 0;
                    for (let i = 0; i < list.length; i++) text = text + list[i];
                    return text;
                  })
                  """));
          for (int i = 0; i < 100; i++) realm.call(join, numbers);
          return List.of(result, realm.call(join, mixed));
        });
  }

  private static void typeChangeInRecursion() {
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(
              Engine.compile(
                  "function sum(list, i) { return i === list.length ? 0 : list[i] * 1 + sum(list, i + 1); }"));
          Object sum = realm.run(Engine.compile("sum"));
          Object numbers = realm.run(Engine.compile("[1, 2, 3, 4, 5, 6, 7, 8, 9, 10]"));
          for (int i = 0; i < 100; i++) eq(55d, realm.call(sum, numbers, 0));
          // The guard fails eight optimized activations deep, with their callers on the JVM stack.
          Object deep = realm.run(Engine.compile("[1, 2, 3, 4, 5, 6, 7, 8, 'a', 10]"));
          Object result = realm.call(sum, deep, 0);
          eq(Double.NaN, result);
          Object text =
              realm.run(Engine.compile("[1, 2, 3, 4, 5, 6, 7, {valueOf() { return 'b'; }}, 9]"));
          Object concatenated =
              realm.run(
                  Engine.compile(
                      "function cat(list, i) { return i === list.length ? '' : list[i] + cat(list, i + 1); } cat"));
          for (int i = 0; i < 100; i++) eq("12345678910", realm.call(concatenated, numbers, 0));
          deoptimized(mode, realm);
          return List.of(result, realm.call(concatenated, text, 0), realm.call(sum, numbers, 0));
        });
  }

  // Exhaustion stops at the same instruction in every mode, whatever the budget.
  private static void budgetParity() {
    String source =
        """
        function step(x) { return (x * 3 + 1) % 11; }
        function work() {
          let x = 0, y = 1;
          for (let i = 0; ; i++) {
            x = step(x);
            if (x > 5) y = y * 2 % 1000; else y++;
            mark(i, x, y);
          }
        }
        """;
    for (int budget = 2000; budget < 2080; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm = Realm.builder().budget(limit).execution(mode).build();
            realm.function("mark", (context, args) -> marks.add(args.get(0) + ":" + args.get(2)));
            realm.run(Engine.compile(source));
            fails("Cancelled", () -> realm.run(Engine.compile("work()")));
            return marks;
          });
    }
    // A cleanup reserve applies to optimized code exactly as to baseline code.
    for (int budget = 3000; budget < 3040; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm = Realm.builder().budget(limit, 400).execution(mode).build();
            realm.function("mark", (context, args) -> marks.add(args.get(0) + ":" + args.get(2)));
            realm.run(Engine.compile(source));
            fails(
                "Cancelled",
                () ->
                    realm.run(
                        Engine.compile(
                            "try { work() } finally { for (let i = 0; ; i++) mark(-i, 0, 0) }")));
            return marks;
          });
    }
  }

  private static void interruptInLoop() {
    each(
        mode -> {
          var polls = new AtomicInteger();
          var realm =
              Realm.builder()
                  .execution(mode)
                  .interruptWhen(() -> polls.incrementAndGet() >= 4)
                  .build();
          var seen = new ArrayList<Object>();
          realm.function("mark", (context, args) -> seen.add(args.get(0)));
          realm.run(
              Engine.compile(
                  "function spin() { let i = 0, n = 0; while (true) { n = (n + i * i) % 97; i++; if (i % 5000 === 0) mark(i); } }"));
          fails("Aborted", () -> realm.run(Engine.compile("spin()")));
          return List.of(polls.get(), seen);
        });
  }

  private static void stacks() {
    String source =
        """
        function inner(x) {
          if (x === 3) here();
          if (x === 4) throw new RangeError('deep');
          return x + 1;
        }
        function middle(x) { return inner(x) * 2; }
        function outer(x) { let t = 0; for (let i = 0; i < 2; i++) t = t + middle(x); return t; }
        """;
    each(
        mode -> {
          var traces = new ArrayList<Object>();
          var realm = Realm.builder().budget(10_000_000).execution(mode).captureStack().build();
          realm.function(
              "here",
              (context, args) -> {
                traces.add(context.stackTrace());
                return null;
              });
          realm.run(Engine.compile(source, "stack.js"));
          Object outer = realm.run(Engine.compile("outer"));
          for (int i = 0; i < 100; i++) eq(8d, realm.call(outer, 1));
          eq(16d, realm.call(outer, 3));
          try {
            realm.call(outer, 4);
            throw new AssertionError("Expected RangeError");
          } catch (JsException e) {
            eq("RangeError", e.kind().jsName());
            traces.add(e.frames());
          }
          eq(3, traces.size());
          return traces;
        });
    // Without stack capture, an error records the names of its callers.
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(
              Engine.compile(
                  "function a(x) { return x === 0 ? new Error('e').stack : b(x - 1); }"
                      + " function b(x) { return a(x) + ''; }"));
          Object a = realm.run(Engine.compile("a"));
          for (int i = 0; i < 100; i++) realm.call(a, 4);
          return realm.call(a, 6);
        });
  }

  private static void redefinedCallee() {
    each(
        mode -> {
          var realm = realm(mode);
          realm.function("hosted", (context, args) -> "h" + args.get(0));
          Object caller =
              realm.run(
                  Engine.compile(
                      "var target = function(x) { return x + 1; }; (function(x) { return target(x) * 2; })"));
          for (int i = 0; i < 100; i++) eq(4d, realm.call(caller, 1));
          realm.run(Engine.compile("target = function(x) { return x + 10; }"));
          var results = new ArrayList<Object>();
          results.add(realm.call(caller, 1));
          realm.run(Engine.compile("target = function(x) { return 'v' + x; }"));
          results.add(realm.call(caller, 1));
          realm.run(Engine.compile("target = hosted"));
          results.add(realm.call(caller, 1));
          realm.run(Engine.compile("target = 5"));
          fails("TypeError", () -> realm.call(caller, 1));
          realm.run(Engine.compile("target = function(x) { return x - 1; }"));
          for (int i = 0; i < 100; i++) eq(2d, realm.call(caller, 2));
          eq(22d, results.getFirst());
          return results;
        });
  }

  // Direct JVM calls stop well short of the guest limit, which still applies unchanged.
  private static void deepRecursion() throws Exception {
    String source = "function depth(n) { return n === 0 ? 0 : 1 + depth(n - 1); }";
    each(
        mode -> {
          var outcome = new ArrayList<Object>();
          var worker =
              new Thread(
                  null,
                  () -> {
                    var realm = realm(mode);
                    realm.run(Engine.compile(source));
                    Object depth = realm.run(Engine.compile("depth"));
                    for (int i = 0; i < 100; i++) realm.call(depth, 50);
                    outcome.add(realm.call(depth, 4000));
                    try {
                      realm.call(depth, 100_000);
                    } catch (JsException e) {
                      outcome.add(e.kind().jsName() + ": " + e.detail());
                    }
                  },
                  "deep",
                  512 * 1024);
          worker.start();
          try {
            worker.join();
          } catch (InterruptedException e) {
            throw new AssertionError(e);
          }
          eq(2, outcome.size());
          return outcome;
        });
  }

  // Property sites cached on a hot shape must notice every change that makes the slot unsafe.
  private static void shapeGuards() {
    String reader =
        """
        function read(o) { return o.x; }
        function write(o, v) { o.x = v; return o.x; }
        const out = [];
        function warm() { for (let i = 0; i < 300; i++) { read({x: i, y: 1}); write({x: 0, y: 1}, i); } }
        warm();
        """;
    // A getter defined on a hot shape, then a setter.
    script(
        "1,g,s:5,8",
        reader
            + """
            const o = {x: 1, y: 1};
            out.push(read(o));
            Object.defineProperty(o, 'x', {get() { return 'g'; }, configurable: true});
            out.push(read(o));
            let seen;
            Object.defineProperty(o, 'x', {get() { return 8; }, set(v) { seen = 's:' + v; }});
            write(o, 5);
            out.push(seen, read(o));
            out.join();
            """);
    // Deleting the property falls back to the prototype, including a getter added to it later.
    script(
        "1,,p,q,2",
        reader
            + """
            const o = {x: 1, y: 1};
            out.push(read(o));
            delete o.x;
            out.push(read(o));
            Object.prototype.x = 'p';
            out.push(read(o));
            Object.defineProperty(Object.prototype, 'x', {get() { return 'q'; }, configurable: true});
            out.push(read(o));
            Object.defineProperty(o, 'x', {value: 2, writable: true, configurable: true});
            out.push(read(o));
            delete Object.prototype.x;
            out.join();
            """);
    // Frozen, sealed and non-writable slots reject the cached write, which strict code reports.
    script(
        "TypeError:1,s2,TypeError:3,TypeError:4,TypeError:false",
        reader
            + """
            function attempt(o, v) { try { return write(o, v); } catch (e) { return e.name + ':' + o.x; } }
            const frozen = {x: 1, y: 1};
            Object.freeze(frozen);
            out.push(attempt(frozen, 9));
            const sealed = {x: 1, y: 1};
            Object.seal(sealed);
            out.push(attempt(sealed, 's2'));
            const fixed = {x: 3, y: 1};
            Object.defineProperty(fixed, 'x', {writable: false});
            out.push(attempt(fixed, 9));
            const shut = {x: 4, y: 1};
            Object.preventExtensions(shut);
            write(shut, 4);
            delete shut.x;
            out.push(attempt(shut, 9).replace('undefined', '4'));
            out.push(attempt(Object.freeze({x: false, y: 1}), true));
            out.join();
            """);
    // Same keys in another order, and a prototype that is not Object.prototype.
    script(
        "1,2,3,4",
        reader
            + """
            out.push(read({y: 0, x: 1}), read(Object.assign(Object.create({x: 9}), {x: 2})));
            out.push(read(Object.create({x: 3})), read(new (class { x = 4; y = 1; })()));
            out.join();
            """);
  }

  // Objects kept in locals behave as real ones wherever they escape or are read through.
  private static void localObjects() {
    script(
        "3,10,2,x,3,1",
        """
        let kept;
        function point(i) {
          const p = {x: i, y: i + 1, z: {w: i + 2}};
          return p.x + p.z.w - p.y;
        }
        function escapes(i) {
          const p = {x: i, y: 2};
          if (i === 7) kept = p;
          return p.x * p.y;
        }
        function proto(i) { const p = {x: i}; return p.toString === Object.prototype.toString ? p.x : -1; }
        function shadow(i) { const p = {x: i, x: 'x'}; return p.x; }
        function mixed(i) { const p = {x: i, y: 1}; return p.x + p.y * 1; }
        let total = 0;
        for (let i = 0; i < 500; i++) total = point(i) + escapes(i) + proto(i);
        kept.y = 1;
        [point(2), escapes(5), proto(2), shadow(1), mixed(2), kept.y].join();
        """);
    // A literal field that turns into a string part way through one run of the loop.
    script(
        "999,NaN",
        """
        function sum(list) {
          let t = 0;
          for (let i = 0; i < list.length; i++) { const p = {v: list[i], k: 1}; t = t + p.v * p.k; }
          return t;
        }
        const nums = Array.from({length: 1000}, () => 1);
        for (let i = 0; i < 20; i++) sum(nums);
        [sum(nums.slice(1)), sum([1, 'x'].map(v => v === 'x' ? 'x' : v)) + ''].join();
        """);
  }

  // Cached global reads follow every later change to the bindings they found. Intrinsics are
  // global bindings that later scripts can shadow or delete.
  private static void cachedGlobals() {
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(
              Engine.compile(
                  """
                  function callM() { return Math.abs(-1); }
                  function readJ() { try { return JSON.stringify(2); } catch (e) { return e.name; } }
                  function readLater() { try { return later; } catch (e) { return e.name; } }
                  for (let i = 0; i < 300; i++) { callM(); readJ(); readLater(); }
                  """));
          var results = new ArrayList<Object>();
          results.add(realm.run(Engine.compile("callM() + ':' + readJ()")));
          results.add(realm.run(Engine.compile("let Math = {abs: () => 'shadow'}; callM()")));
          results.add(realm.run(Engine.compile("delete globalThis.JSON; readJ()")));
          results.add(
              realm.run(Engine.compile("const before = readLater(); let later = 5; before")));
          results.add(realm.run(Engine.compile("readLater()")));
          results.add(realm.run(Engine.compile("globalThis.JSON = {stringify: () => 3}; readJ()")));
          eq(List.of("1:2", "shadow", "ReferenceError", "ReferenceError", 5d, 3d), results);
          return results;
        });
  }

  // Unboxed arguments and results between optimized functions, and every way out of that.
  private static void numberCalls() {
    script(
        "55,NaN,a,6,3,10,8,x1",
        """
        function add(a, b) { return a + b; }
        function sometimes(n) { return n === 3 ? 'a' : n; }
        function rest(a, b) { return arguments.length + a; }
        function three(a, b, c) { return a + b + (c === undefined ? 0 : c); }
        function bad(n) { return n > 100 ? n.x.y : n * 2; }
        let t = 0;
        for (let i = 0; i < 1000; i++) t = add(t, sometimes(i % 3)) % 1000;
        const out = [];
        let s = 0;
        for (let i = 0; i <= 10; i++) s = add(s, i);
        out.push(s, add(1), sometimes(3));
        out.push(three(1, 2, 3, 4), three(1, 2), rest(8, 9, 10) - 1);
        let caught = 0;
        for (let i = 0; i < 300; i++) { try { bad(i); } catch (e) { caught++; } }
        out.push(rest(5) + 2, 'x' + add(1, 0));
        out.join();
        """);
  }

  // Generic code that loops long enough hands over to specialized code at the loop header.
  private static void longLoopHandover() {
    String source =
        """
        function work() {
          let x = 0, y = 1;
          for (let i = 0; ; i++) {
            x = (x * 3 + 1) % 11;
            if (x > 5) y = y * 2 % 1000; else y++;
            if (i % 500 === 0) mark(i, x, y);
          }
        }
        """;
    for (int budget = 60_000; budget < 60_040; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm = Realm.builder().budget(limit).execution(mode).build();
            realm.function("mark", (context, args) -> marks.add(args.get(0) + ":" + args.get(2)));
            realm.run(Engine.compile(source));
            fails("Cancelled", () -> realm.run(Engine.compile("work()")));
            return marks;
          });
    }
    script(
        "200000",
        "function count() { let n = 0; for (let i = 0; i < 100000; i++) n = n + 2; return n; } count() + ''");
  }
}
