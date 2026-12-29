package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.fails;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.*;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Non-strict code gives the same results, steps and stacks in every mode, and reaches the fast
 * tiers like strict code does.
 */
final class SloppyChecks {

  static CompiledScript sloppy(String source) {
    return Engine.compile(source);
  }

  private static Realm realm(ExecutionMode mode) {
    return Realm.builder().stepCounting(level).budget(10_000_000).execution(mode).build();
  }

  // Runs the sources in turn in each mode and checks the last result every time.
  private static void script(Object expected, String... sources) {
    each(
        mode -> {
          var realm = realm(mode);
          Object result = null;
          for (String source : sources) result = realm.run(sloppy(source));
          assertThat(result).isEqualTo(expected);
          return result;
        });
  }

  // The step counting level of the realms that a test makes. each sets it for each level.
  private static StepCounting level = StepCounting.EXACT;

  // At each step counting level, each mode must give the same answer. Returns the answer from
  // each mode at the exact level, in mode order.
  private static <T> List<T> each(Function<ExecutionMode, T> test) {
    var results = new ArrayList<T>();
    try {
      for (var counting : List.of(StepCounting.COARSE, StepCounting.EXACT)) {
        level = counting;
        results.clear();
        for (var mode : ExecutionMode.values()) results.add(test.apply(mode));
        for (var result : results)
          assertThat(result).as("%s", counting).isEqualTo(results.getFirst());
      }
    } finally {
      level = StepCounting.EXACT;
    }
    return results;
  }

  // A hot loop moves to the fast tiers half way, so the answer covers both.
  private static final String HOT = "for (var i = 0; i < 300; i++) check(); check()";

  @Test
  void receivers() {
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

  @Test
  void implicitGlobals() {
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

  @Test
  void silentFailures() {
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
  @Test
  void evalDeclarations() {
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
    assertThat(commands.runCommand("eval('var kept = 1'); kept", "first")).isEqualTo(1d);
    assertThat(commands.runCommand("typeof kept", "second")).isEqualTo("undefined");
  }

  @Test
  void deletion() {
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
  @Test
  void argumentsObjects() {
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
          for (int i = 0; i < 300; i++) assertThat(realm.call(fn, 1)).isEqualTo("host");
          return realm.call(fn, 2);
        });
  }

  @Test
  void names() {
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
  @Test
  void classes() {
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

  @Test
  void earlyErrors() {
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
            "(function* yield() {})",
            "for (a = 0 in {};;) ;",
            "for (a = () => 0 in {};;) ;",
            "for (a += 0 in {};;) ;")) fails("SyntaxError", () -> sloppy(source));
    script(
        3d,
        "function* g() { var f = () => { var yield = 3; return yield; }; yield f(); }",
        "g().next().value");
    script(1d, "try { throw [1] } catch ([let]) { let }");
    script(2d, "a: b: function f() { return 2; }", "f()");
  }

  // A function declared in a block of sloppy code also sets a var of the same name when the
  // declaration runs. This does not occur if a var there would be an early error (Annex B.3.3).
  @Test
  void blockFunctions() {
    script(
        "301 undefined:function a b 1 2 inner 123 undefined undefined",
        """
        function count(n) { if (n) { function step() { return 1; } } return step; }
        function check() { var t = 0; for (var i = 0; i < 2; i++) if (count(i)) t += count(i)(); return t; }
        var total = 0;
        for (var i = 0; i < 300; i++) total += check();
        total += check();
        function before() { var seen = typeof g; { function g() {} } return seen + ':' + typeof g; }
        function twice() { { function h() { return 'a'; } } var x = h(); { function h() { return 'b'; } } return x + ' ' + h(); }
        function shadowed() { { function k() { return 1; } } { let k; { function k() { return 2; } } } return k(); }
        function inIf() { if (true) function m() { return 2; } return m(); }
        function param(p = 123) { { function p() {} } return p; }
        function lexical() { let q = 'inner'; { function q() {} } return q; }
        function blocked() { { function r() {} } let r; }
        [total, before(), twice(), shadowed(), inIf(), lexical(), param(),
         typeof (function () { try { blocked(); } catch (e) { return 1; } })(),
         typeof s].join(' ')
        """);
    // Global code, then direct and indirect eval code.
    script(
        "undefined function false function number function true",
        """
        var early = typeof g1;
        { function g1() {} }
        var kept = Object.getOwnPropertyDescriptor(globalThis, 'g1').configurable;
        function direct() { eval('{ function e1() {} }'); return typeof e1; }
        function caught() { try { throw 0; } catch (e2) { eval('{ function e2() {} }'); return typeof e2; } }
        (0, eval)('{ function e3() {} }');
        [early, typeof g1, kept, direct(), caught(),
         typeof e3, Object.getOwnPropertyDescriptor(globalThis, 'e3').configurable].join(' ')
        """);
    // The var causes an error when a later script declares the name with let.
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(sloppy("{ function g() {} }"));
          fails("SyntaxError", () -> realm.run(sloppy("let g")));
          return null;
        });
    // Strict code keeps such functions in their blocks, and repeats in a block are errors.
    script("undefined", "(function () { 'use strict'; { function f() {} } return typeof f; })()");
    for (String source :
        List.of(
            "'use strict'; { function f() {} function f() {} }",
            "{ function f() {} function* f() {} }",
            "{ async function f() {} function f() {} }",
            "{ let f; function f() {} }")) fails("SyntaxError", () -> sloppy(source));
    script(2d, "{ function f() { return 1; } function f() { return 2; } }", "f()");
    // The copy to the var keeps such a function in the fast tiers.
    String source =
        """
        function count(n) { var r = 0; if (n) { function step() { return n; } r = step(); } return r; }
        function check() { var s = 0; for (var i = 0; i < 50; i++) s += count(i); return s; }
        """;
    for (var mode : List.of(ExecutionMode.TIERED, ExecutionMode.EAGER)) {
      var framed = new ArrayList<Long>();
      for (boolean strict : List.of(true, false)) {
        var realm = realm(mode);
        realm.run(strict ? Engine.compileStrict(source) : sloppy(source));
        for (int i = 0; i < 200; i++) assertThat(realm.run(sloppy("check()"))).isEqualTo(1225d);
        long before = Checks.framed(realm);
        for (int i = 0; i < 20; i++) realm.run(sloppy("check()"));
        framed.add(Checks.framed(realm) - before);
      }
      assertThat(framed.getLast()).isEqualTo(framed.getFirst());
    }
  }

  // Initializers in for-in heads, and calls as assignment targets that fail only when they run.
  @Test
  void legacyTargets() {
    script(
        "0 1 ReferenceError:1 ReferenceError:2 ReferenceError:3",
        """
        var calls = 0, stored;
        function f() { calls++; return {}; }
        function attempt(code) { try { code(); } catch (e) { return e.name + ':' + calls; } }
        for (var a = 0 in stored = a, { x: 1 }) ;
        [stored, a == 'x' ? 1 : 0, attempt(function () { f() = 1; }),
         attempt(function () { f()++; }), attempt(function () { for (f() in [1]) ; })].join(' ')
        """);
    for (String source :
        List.of(
            "'use strict'; for (var a = 0 in {}) ;",
            "for (var [a] = 0 in {}) ;",
            "for (var a = 0, b in {}) ;",
            "for (let a = 0 in {}) ;",
            "'use strict'; f() = 1",
            "f() &&= 1",
            "[f()] = []",
            "f`` = 1")) fails("SyntaxError", () -> sloppy(source));
  }

  // Each use of a name in a with body asks the object again, in the order that the spec gives. A
  // call through the object passes it as this.
  @Test
  void withStatements() {
    script(
        "303 has:y,get:Symbol(Symbol.unscopables),has:y,get:y,has:y,set:y outer true,true,false",
        """
        var o = { x: 1, f: function () { return this === o; } };
        function check() { var s = 0; with (o) { s = x + (f() ? 1 : 0); x = x + 1; } return s; }
        """
            + HOT,
        """
        var log = [];
        var p = new Proxy({ y: 1 }, {
          has(t, k) { log.push('has:' + String(k)); return k in t; },
          get(t, k) { log.push('get:' + String(k)); return t[k]; },
          set(t, k, v) { log.push('set:' + k); t[k] = v; return true; } });
        with (p) y += 1;
        var u = { z: 1, [Symbol.unscopables]: { z: true } }, z = 'outer', r;
        with (u) r = z;
        function called() {
          var t = { m: function () { return this === t; } };
          with (t) return [m(), (m)(), (0, m)()];
        }
        [check(), log.join(), r, called()].join(' ')
        """);
    script(
        "2 global 2 global ReferenceError numberundefined 3,number, true,false undefined",
        """
        var del = { a: 1 }, a = 'global';
        with (del) a = (delete del.a, 2);
        var gone = { b: 1 }, b = 'global';
        with (gone) b += (delete gone.b, 1);
        function strictRead() {
          var q = { c: 1 };
          with (q) return (function () {
            'use strict'; delete q.c; try { return c; } catch (e) { return e.name; } })();
        }
        function strictTypeof() {
          var q = { c: 1 };
          with (q) return (function () { 'use strict'; return typeof c + typeof nope; })();
        }
        function inEval() {
          var q = { v: 1 };
          with (q) eval('v = 3; var made = 4');
          return [q.v, typeof made, q.made];
        }
        function deleteIn() { var q = { v: 1 }, r; with (q) r = delete v; return [r, 'v' in q]; }
        [del.a, a, gone.b, b, strictRead(), strictTypeof(), inEval(), deleteIn(),
         String(eval('1; with ({}) {}'))].join(' ')
        """);
    // A with object has no part in the declarations of eval code. Only real names reach it.
    script(
        "number eval,made",
        """
        var log = [];
        var p = new Proxy({}, { has(t, k) { log.push(String(k)); return false; } });
        function declare() { with (p) eval('var made = 4'); return typeof made; }
        [declare(), log.join()].join(' ')
        """);
  }

  // A reference resolves once, before the right side runs, even when a sloppy direct eval there
  // adds or deletes the binding.
  @Test
  void references() {
    script(
        "5,3 1,7,number 10,2 4,2",
        """
        function evalVar() {
          var w = 1;
          function g() { w += (eval('var w = 5'), 2); return w; }
          return [g(), w];
        }
        function evalDelete() {
          eval('var e1 = 1'); var before = e1; e1 = (delete e1, 7); return [before, e1, typeof e1];
        }
        var x2;
        function evalShadow() {
          var res = []; x2 = 1;
          (function () { x2 += (eval('var x2 = 10'), 1); res.push(x2); })();
          res.push(x2);
          return res;
        }
        function update() {
          var n = 1;
          return (function () { n++; var r = n; eval('var n = 4'); n++; return [n - 1, r]; })();
        }
        [evalVar(), evalDelete(), evalShadow(), update()].join(' ')
        """);
  }

  // fn.caller and fn.arguments of a sloppy function, from the stack (legacy function reflection).
  @Test
  void legacyReflection() {
    script(
        "true true true 3:2 true , true TypeError",
        """
        function inner() { return inner.caller; }
        function outer() { return inner(); }
        function viaEval() { return eval('inner()'); }
        function args() { return args.arguments.length + ':' + args.arguments[1]; }
        function gen() { return function* () { yield inner(); }().next().value === null; }
        function after() { return [args.arguments, args.caller]; }
        function strictAsk() {
          'use strict'; try { return strictAsk.caller; } catch (e) { return e.name; } }
        function check() { return outer() === outer && viaEval() === viaEval; }
        """
            + HOT,
        """
        [check(), outer() === outer, viaEval() === viaEval, args(1, 2, 3), gen(), after(),
         [0].map(inner)[0] === null, strictAsk()].join(' ')
        """);
  }

  // A read of fn.caller or fn.arguments can occur deep in calls that run without frames. It sees
  // the same callers and arguments as in baseline, at the first read and after it.
  @Test
  void legacyReflectionDepth() {
    script(
        "down,2,9,0,23|down,2,9,0,63|down,2,9,0,2003|upper|down,2,9,0,63|true",
        """
        function leaf(x, y) {
          return [leaf.caller.name, leaf.arguments.length, y,
                  down.arguments[0], down.arguments[1]].join();
        }
        function calm(x, y) { return x + y; }
        function down(n, x, f) {
          return n === 0 ? f(x, 9) + arguments.length : down(n - 1, x, f) + '';
        }
        function top(n, f) { return down(n, n * 2, f || leaf); }
        function asks() { return asks.caller.name; }
        function check() { return top(3, calm); }
        """
            + HOT,
        """
        function again() { return top(3); }
        function upper() { return asks() + '|' + again(); }
        [top(1), top(3), top(100), upper(), Object.is(top.caller, null)].join('|')
        """);
  }

  // The optimizer compiles sloppy code with var and this, and the code runs without frames as
  // often as strict code.
  @Test
  void tiers() {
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
        for (int i = 0; i < 200; i++)
          assertThat(realm.run(sloppy("check()"))).isEqualTo(strict ? 1350d : 1300d);
        long before = Checks.framed(realm);
        for (int i = 0; i < 20; i++) realm.run(sloppy("check()"));
        framed.add(Checks.framed(realm) - before);
        assertThat(realm.diagnostics().get("optimizedRuns") > 0).isTrue();
      }
      assertThat(framed.getLast()).isEqualTo(framed.getFirst());
    }
  }

  // The same steps in every mode, and the same steps as the strict copy of the same code.
  @Test
  void budgets() {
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
                  var realm =
                      Realm.builder().stepCounting(level).budget(limit).execution(mode).build();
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
      assertThat(marks.subList(split + 1, marks.size() - 1)).isEqualTo(marks.subList(0, split));
    }
  }

  @Test
  void stacks() {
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
          var realm =
              Realm.builder()
                  .stepCounting(level)
                  .budget(10_000_000)
                  .execution(mode)
                  .captureStack()
                  .build();
          realm.function(
              "here",
              (context, args) -> {
                traces.add(context.stackTrace());
                return null;
              });
          realm.run(Engine.compile(source, "stack.js"));
          Object outer = realm.run(sloppy("outer"));
          for (int i = 0; i < 100; i++) assertThat(realm.call(outer, 1)).isEqualTo(8d);
          assertThat(realm.call(outer, 3)).isEqualTo(16d);
          assertThatThrownBy(() -> realm.call(outer, 4))
              .isInstanceOfSatisfying(
                  JsException.class,
                  e -> {
                    assertThat(e.kind().jsName()).isEqualTo("ReferenceError");
                    traces.add(e.frames());
                  });
          return traces;
        });
  }

  // A call of a function that keeps its variables in a scope object makes a new scope. No cached
  // name lookup can use a scope that did not exist, so the call must not make the name
  // caches of the realm stale.
  @Test
  void callsWithScopeObjectsKeepNameCaches() {
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(
              sloppy(
                  """
                  var g = 1;
                  function make(x) { var y = x; return function () { return y; }; }
                  function reader() { return g; }
                  for (var i = 0; i < 1000; i++) { make(i); reader(); }
                  """));
          assertThat(realm.diagnostics().get("bindingChanges")).as("%s", mode).isLessThan(100L);
          return true;
        });
  }

  // The global scope has no outer scope, so a new global variable cannot hide a variable that a
  // cached lookup found. Later scripts and host globals that only add variables must not make the
  // name caches of the realm stale. One stale lookup in hot code makes C2 compile a slow path.
  @Test
  void newGlobalsKeepNameCaches() {
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(sloppy("var g = 1; function reader() { return g; } reader();"));
          long before = realm.diagnostics().get("bindingChanges");
          realm.run(sloppy("var a = 1; let b = 2; const c = 3; function d() {} class E {}"));
          realm.run(sloppy("{ function blockFunction() {} }"));
          realm.run(sloppy("made = 1;"));
          realm.function("hostFunction", (context, args) -> 1.0);
          assertThat(realm.diagnostics().get("bindingChanges")).as("%s", mode).isEqualTo(before);
          return realm.run(sloppy("reader() + a + b + c + made + hostFunction()"));
        });
  }

  // A later script that declares a function again replaces the variable that cached lookups found,
  // so each lookup after it must find the new function.
  @Test
  void globalsDeclaredAgainReachCachedLookups() {
    script(
        "old,new",
        """
        function f() { return "old"; }
        function r() { return f(); }
        var before;
        for (var i = 0; i < 300; i++) before = r();
        """,
        "function f() { return 'new'; }",
        "before + ',' + r()");
    script(
        "object,number",
        """
        function r() { return typeof Math; }
        var before;
        for (var i = 0; i < 300; i++) before = r();
        """,
        "let Math = 1;",
        "before + ',' + r()");
  }

  // These changes add or remove a variable in a scope that a cached lookup can use. Thus, each
  // lookup after them must find the new variable.
  @Test
  void changesOfVariablesReachCachedLookups() {
    // A direct eval declares a var in the scope of the function.
    script(
        "global,local",
        """
        var x = "global";
        function f(code) {
          var g = function () { return x; };
          var before = "";
          for (var i = 0; i < 300; i++) before = g();
          eval(code);
          return before + "," + g();
        }
        for (var k = 0; k < 50; k++) f("");
        f("var x = 'local'");
        """);
    // A later script declares a global that shadows a property of the global object.
    script(
        2.0,
        "globalThis.x = 1; function r() { return x; } for (var i = 0; i < 300; i++) r();",
        "let x = 2; r()");
    // A delete removes the var that eval made, so the lookup finds the global again.
    script(
        "inner,outer",
        """
        var x = "outer";
        function f() {
          eval("var x = 'inner'");
          var g = function () { return x; };
          var before = "";
          for (var i = 0; i < 300; i++) before = g();
          delete x;
          return before + "," + g();
        }
        for (var k = 0; k < 50; k++) f();
        f()
        """);
    // A sloppy assignment makes a global that a lookup did not find before.
    script(
        "none,made",
        """
        function r() { return typeof made === "undefined" ? "none" : made; }
        var before;
        for (var i = 0; i < 300; i++) before = r();
        made = "made";
        before + "," + r()
        """);
    // A function in a block makes a var in the function (Annex B).
    script(
        "none,block",
        """
        var h = function () { return "outer"; };
        function f(flag) {
          var g = function () { return typeof h === "function" ? h() : "none"; };
          var before = "";
          for (var i = 0; i < 300; i++) before = g();
          if (flag) { function h() { return "block"; } }
          return before + "," + g();
        }
        for (var k = 0; k < 50; k++) f(false);
        f(true)
        """);
    // The scope of a call is new for each call, and the closures of each call see their own
    // variables.
    script(
        "0,1,2,3",
        """
        function make(x) { var y = x; return function () { return y; }; }
        var fns = [];
        for (var i = 0; i < 300; i++) fns.push(make(i));
        [fns[0](), fns[1](), fns[2](), fns[3]()].join()
        """);
    // A default parameter sees the scope of the parameters, not the vars of the body.
    script(
        "outer",
        """
        var x = "outer";
        function f(a = () => x) { var x = "inner"; return a(); }
        var r;
        for (var i = 0; i < 300; i++) r = f();
        r
        """);
  }
}
