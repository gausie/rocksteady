package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.eq;
import static ie.gaus.rocksteady.Checks.fails;

import java.util.*;
import java.util.function.Function;

/**
 * Non-strict code gives the same results, steps and stacks in every mode, and reaches the fast
 * tiers like strict code does.
 */
final class SloppyChecks {
  static void run() {
    receivers();
    implicitGlobals();
    silentFailures();
    evalDeclarations();
    deletion();
    argumentsObjects();
    names();
    classes();
    earlyErrors();
    tiers();
    budgets();
    stacks();
  }

  static CompiledScript sloppy(String source) {
    return Engine.compile(source);
  }

  private static Realm realm(ExecutionMode mode) {
    return Realm.builder().budget(10_000_000).execution(mode).build();
  }

  // Runs the sources in turn in each mode and checks the last result every time.
  private static void script(Object expected, String... sources) {
    each(
        mode -> {
          var realm = realm(mode);
          Object result = null;
          for (String source : sources) result = realm.run(sloppy(source));
          eq(expected, result);
          return result;
        });
  }

  private static <T> List<T> each(Function<ExecutionMode, T> test) {
    var results = new ArrayList<T>();
    for (var mode : ExecutionMode.values()) results.add(test.apply(mode));
    for (var result : results) eq(results.getFirst(), result);
    return results;
  }

  // A hot loop makes the tiers take over half way, so the answer covers both.
  private static final String HOT = "for (var i = 0; i < 300; i++) check(); check()";

  private static void receivers() {
    script(
        "true true object true true",
        """
        function self() { return this; }
        function check() { return self() === globalThis; }
        """
            + HOT,
        """
        function boxed() { return typeof this; }
        function same() { var a = () => this; return a() === a() && a() === this; }
        function evaluated() { return eval('this') === this; }
        var mapped = [1, 2].map(function () { return this; }, 5);
        [check(), self.call(null) === globalThis, boxed.call(5), same.call(5),
         evaluated.call('s') && mapped[0] !== mapped[1]].join(' ')
        """);
    // A built-in that keeps one activation for its callback still boxes each call afresh.
    script(
        "true 1 true",
        """
        var list = Array.from({ length: 200 }, function (_, i) { return i; });
        var r = list.map(function (x) { return this; }, 'k');
        var g = list.map(function () { return this; });
        [new Set(r).size == 200, list.filter(function (x) { return this == x; }, 1).length,
         g.every(function (x) { return x === globalThis; })].join(' ')
        """);
  }

  private static void implicitGlobals() {
    script(
        "301 true true undefined 2:1",
        """
        function store(v) { counter = v; }
        function check() { store(typeof counter == 'number' ? counter + 1 : 1); return counter; }
        """
            + HOT,
        """
        var d = Object.getOwnPropertyDescriptor(globalThis, 'counter');
        var seen = [counter, d.configurable && d.enumerable && d.writable];
        seen.push(delete counter, typeof counter);
        shadowed = 1;
        """,
        // A configurable global property does not stop a later script's lexical declaration.
        "let shadowed = 2; seen.join(' ') + ' ' + shadowed + ':' + globalThis.shadowed");
  }

  private static void silentFailures() {
    script(
        "1 1 1 undefined undefined 1 2 0",
        """
        var frozen = Object.freeze({ x: 1 });
        var fixed = Object.defineProperty({}, 'x', { value: 1 });
        var getter = { get x() { return 1; } };
        var sealed = Object.preventExtensions({});
        function check() {
          frozen.x = 2; fixed.x = 2; getter.x = 2; sealed.y = 2; 's'.y = 2;
          return frozen.x + fixed.x;
        }
        """
            + HOT,
        """
        var proxy = new Proxy({}, { set: function () { return false; } });
        proxy.x = 1;
        var named = (function f() { f = 1; return typeof f; })();
        var array = Object.freeze([1]);
        array[0] = 2; array.push = 3;
        [frozen.x, fixed.x, getter.x, String(sealed.y), String(proxy.x), array[0], check(),
         named == 'function' ? 0 : 1].join(' ')
        """);
    // Array lengths, read-only globals and redefined global properties fail silently too.
    script(
        "2 3 undefined NaN 1 1",
        """
        var short = [1, 2];
        Object.defineProperty(short, 'length', { writable: false });
        short[5] = 1;
        var pinned = [0, 1, 2];
        Object.defineProperty(pinned, '2', { value: 2, configurable: false });
        pinned.length = 1;
        undefined = 1; NaN = 1;
        implicit = 1;
        Object.defineProperty(this, 'implicit', { writable: false, configurable: true });
        implicit = 2;
        var declared = 1;
        Object.defineProperty(this, 'declared', { writable: false });
        declared = 2;
        [short.length, pinned.length, typeof undefined, NaN, implicit, declared].join(' ')
        """);
    fails(
        "TypeError",
        () ->
            realm(ExecutionMode.TIERED)
                .run(
                    sloppy(
                        "var v = 1; Object.defineProperty(this, 'v', { writable: false });"
                            + " (function () { 'use strict'; v = 2; })();")));
  }

  // Sloppy eval code declares var and function names in its caller's variable scope.
  private static void evalDeclarations() {
    script(
        "1 true undefined 3 2 f SyntaxError SyntaxError SyntaxError",
        """
        function declares() { eval('var x = 1'); return x; }
        function deletes() { eval('var x = 1'); return delete x && typeof x; }
        function nested() { eval("eval('var y = 3')"); return y; }
        function inBlock() { { eval('var z = 2'); } return z; }
        function hoisted() { eval('function f() { return "f"; }'); return f(); }
        function lexical() { let x; try { eval('var x'); } catch (e) { return e.name; } }
        function parameters(a = eval('var arguments')) {}
        function caught() { try { throw 0; } catch (e) { eval('var e = 1'); return e; } }
        let globalLet;
        var shadow;
        try { parameters(); } catch (e) { shadow = e.name; }
        var globalError;
        try { eval('var globalLet'); } catch (e) { globalError = e.name; }
        [declares(), deletes() === 'undefined', typeof x, nested(), inBlock(), hoisted(),
         lexical(), shadow, globalError].join(' ') + (caught() === 1 ? '' : ' catch')
        """);
    script(
        "true true number undefined",
        """
        (0, eval)('var indirect = 1; function made() {}');
        var fn = Object.getOwnPropertyDescriptor(globalThis, 'made').configurable;
        var both = Object.getOwnPropertyDescriptor(globalThis, 'indirect').configurable && fn;
        var kind = typeof indirect;
        delete indirect;
        [both, fn, kind, typeof indirect].join(' ')
        """);
    script(
        "undefined",
        """
        function strictEval() { 'use strict'; eval('var x = 1'); return typeof x; }
        strictEval()
        """);
    // A command keeps its own vars, and so does eval code that it runs.
    var commands = realm(ExecutionMode.TIERED);
    eq(1d, commands.runCommand("eval('var kept = 1'); kept", "first"));
    eq("undefined", commands.runCommand("typeof kept", "second"));
  }

  private static void deletion() {
    script(
        "false false false false true true false",
        """
        var declared = 1;
        var proxy = new Proxy({}, { deleteProperty: function () { return false; } });
        implicit = 1;
        [delete Object.prototype, delete 'abc'[0], delete [].length, delete proxy.x,
         delete implicit, delete missing, delete declared].join(' ')
        """);
  }

  // Sloppy functions with simple parameters share them with the arguments object, in every tier.
  private static void argumentsObjects() {
    script(
        "10,20,2|10,,1|5|7|3,4|2,2,3|1|g|true,true,5|2,3|second|1|2:2|0,1,length,callee",
        """
        function lowered(a, b) { a = 10; arguments[1] = 20; return [arguments[0], b, arguments.length]; }
        function captured(a) { var h = function () { return a; }; arguments[0] = 5; return h(); }
        function assigned(a) { (function () { a = 7; })(); return arguments[0]; }
        function pair(a) { return [arguments, function (v) { if (v !== undefined) a = v; return a; }]; }
        function defined(a) {
          Object.defineProperty(arguments, '0', { value: 2 });
          var x = a;
          Object.defineProperty(arguments, '0', { writable: false });
          a = 3;
          return [x, arguments[0], a];
        }
        function deleted(a) { delete arguments[0]; arguments[0] = 9; return a; }
        function accessor(a) {
          Object.defineProperty(arguments, '0', { get: function () { return 'g'; } });
          a = 2;
          return arguments[0];
        }
        function callee() { return arguments.callee === callee; }
        function strict() { 'use strict'; try { arguments.callee; } catch (e) { return e instanceof TypeError; } }
        function defaulted(a = 1) { a = 2; try { arguments.callee; } catch (e) { return arguments[0]; } }
        function* gen(a) { arguments[0] = 2; yield a; a = 3; yield arguments[0]; }
        function duplicate(a, a) { arguments[0] = 'first'; arguments[1] = 'second'; return a; }
        function frozen(a) { Object.freeze(arguments); a = 2; return arguments[0]; }
        function shifted(a, b) { [].shift.call(arguments); return a + ':' + b; }
        function names(a, b) { return Object.getOwnPropertyNames(arguments); }
        function check() {
          var p = pair(1);
          p[0][0] = 3;
          var x = p[1]();
          p[1](4);
          return [lowered(1, 2), lowered(1), captured(1), assigned(1), [x, p[0][0]], defined(1),
            deleted(1), accessor(1), [callee(), strict(), defaulted(5)], [...gen(1)],
            duplicate(1, 2), frozen(1), shifted(1, 2), names(1, 2)].join('|');
        }
        """
            + HOT);
    // Optimized code must not keep a parameter in a local while a callee writes it.
    script(
        "x2 x2 x",
        """
        function touch(args) { args[0] = 'x'; }
        function num(a, b) { touch(arguments); return a + b; }
        function loop(a) { for (var i = 0; i < 3; i++) { a = a + 1; touch(arguments); } return a; }
        function check() { return [num(1, 2), num(1.5, 2) == 'x2' ? 'x2' : 'no', loop(0)].join(' '); }
        """
            + HOT);
    each(
        mode -> {
          var realm = realm(mode);
          Object fn = realm.run(sloppy("(function (a) { arguments[0] = 'host'; return a; })"));
          for (int i = 0; i < 300; i++) eq("host", realm.call(fn, 1));
          return realm.call(fn, 2);
        });
  }

  private static void names() {
    script(
        "8 65 8 1 2 7 3 6 7 4",
        """
        function dup(a, a) { return a; }
        function check() { return dup(1, 2) + own(7); }
        function own(arguments) { return arguments; }
        var eval2 = function (eval) { return eval; };
        var arrow = (eval, arguments) => eval + arguments;
        var let = 1, static = 2, yield = 3, implements = 4;
        """
            + HOT,
        """
        [010, '\\101'.charCodeAt(0), 08, ({ 010: 1 })[8], dup(1, 2), own(7), arrow(1, 2),
         let + static + yield, eval2(7), implements].join(' ')
        """);
  }

  // A class heritage or computed key runs in the sloppy function's frame but is strict code.
  private static void classes() {
    script(
        "TypeError TypeError TypeError object",
        """
        var sealed = Object.preventExtensions({});
        function attempt(f) { try { f(); return 'ok'; } catch (e) { return e.name; } }
        function key() { var x; class C { [sealed.p = 1]() {} } }
        function heritage() { class C extends (sealed.p = 1, Object) {} }
        function check() { sealed.p = 1; var C = class { [typeof this]() {} }; return C; }
        """
            + HOT,
        """
        var arrow = () => 1;
        [attempt(key), attempt(heritage), attempt(function () { return arrow.caller; }),
         Object.getOwnPropertyNames(check().prototype)[1]].join(' ')
        """);
  }

  private static void earlyErrors() {
    for (String source :
        List.of(
            "if (1) l: function f() {}",
            "while (0) l: function f() {}",
            "for (;;) l: function f() {}",
            "with ({}) l: function f() {}",
            "if (1) l: m: function f() {}",
            "let let = 1",
            "let [let] = []",
            "for (let let of []) ;",
            "for (const let in {}) ;",
            "function* g() { (yield) => 1 }",
            "function* g() { (x = yield) => 1 }",
            "(function* yield() {})")) fails("SyntaxError", () -> sloppy(source));
    script(
        3d,
        "function* g() { var f = () => { var yield = 3; return yield; }; yield f(); }",
        "g().next().value");
    script(1d, "try { throw [1] } catch ([let]) { let }");
    script(2d, "a: b: function f() { return 2; }", "f()");
  }

  // Sloppy code with var and this is optimized and runs without frames as often as strict code.
  private static void tiers() {
    String source =
        """
        function Vec(x, y) { this.x = x; this.y = y; }
        Vec.prototype.dot = function (o) { var s = this.x * o.x; return s + this.y * o.y; };
        function len(v) { var d = v.dot(v); return d; }
        function plain() { var t = this; return t === undefined ? 2 : t === globalThis ? 1 : 0; }
        var v = new Vec(3, 4);
        function check() {
          var s = 0;
          for (var i = 0; i < 50; i++) s += len(v) + plain();
          return s;
        }
        """;
    for (var mode : List.of(ExecutionMode.TIERED, ExecutionMode.EAGER)) {
      var framed = new ArrayList<Long>();
      for (boolean strict : List.of(true, false)) {
        var realm = realm(mode);
        realm.run(strict ? Engine.compileStrict(source) : sloppy(source));
        for (int i = 0; i < 200; i++) eq(strict ? 1350d : 1300d, realm.run(sloppy("check()")));
        long before = Checks.framed(realm);
        for (int i = 0; i < 20; i++) realm.run(sloppy("check()"));
        framed.add(Checks.framed(realm) - before);
        eq(true, realm.diagnostics().get("optimizedRuns") > 0);
      }
      eq(framed.getFirst(), framed.getLast());
    }
  }

  // The same steps in every mode, and the same steps as the strict copy of the same code.
  private static void budgets() {
    String source =
        """
        function step(x) { var y = x * 3 + 1; return y % 11; }
        function Box(v) { this.v = v; }
        Box.prototype.next = function () { this.v = step(this.v); return this; };
        function work() {
          var b = new Box(0), y = 1;
          for (var i = 0; ; i++) {
            b.next();
            if (b.v > 5) y = y * 2 % 1000; else y++;
            mark(i, b.v, y);
          }
        }
        """;
    for (int budget = 2000; budget < 2060; budget++) {
      int limit = budget;
      var runs =
          each(
              mode -> {
                var marks = new ArrayList<Object>();
                for (boolean strict : List.of(true, false)) {
                  var realm = Realm.builder().budget(limit).execution(mode).build();
                  realm.function(
                      "mark", (context, args) -> marks.add(args.get(0) + ":" + args.get(2)));
                  realm.run(strict ? Engine.compileStrict(source) : sloppy(source));
                  fails(
                      "Cancelled",
                      () -> realm.run(strict ? Engine.compileStrict("work()") : sloppy("work()")));
                  marks.add("|");
                }
                return marks;
              });
      var marks = runs.getFirst();
      int split = marks.indexOf("|");
      eq(marks.subList(0, split), marks.subList(split + 1, marks.size() - 1));
    }
  }

  private static void stacks() {
    String source =
        """
        function inner(x) {
          if (x === 3) here();
          if (x === 4) undeclared.y = 1;
          return x + 1;
        }
        function middle(x) { var t = this; return inner(x) * 2; }
        function outer(x) { var t = 0; for (var i = 0; i < 2; i++) t = t + middle(x); return t; }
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
          Object outer = realm.run(sloppy("outer"));
          for (int i = 0; i < 100; i++) eq(8d, realm.call(outer, 1));
          eq(16d, realm.call(outer, 3));
          try {
            realm.call(outer, 4);
            throw new AssertionError("Expected ReferenceError");
          } catch (JsException e) {
            eq("ReferenceError", e.kind().jsName());
            traces.add(e.frames());
          }
          return traces;
        });
  }
}
