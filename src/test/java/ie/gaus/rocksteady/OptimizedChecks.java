package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.fails;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ie.gaus.rocksteady.nativeapi.NativeModule;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** Optimized code is only faster: every mode gives the same results, steps, stops and stacks. */
final class OptimizedChecks {

  // A call with new runs without a frame and gives the result a framed construction gives: the
  // new object, or an object the constructor returns. A constructor that needs a frame part way
  // continues as a construction. Steps and stack traces stay the same.
  @Test
  void framelessConstructs() {
    String source =
        """
        function Point(x, y) { this.x = x; this.y = y; }
        Point.prototype.sum = function () { return this.x + this.y; };
        function Other(x) { this.x = x; return { other: x }; }
        function Primitive(x) { this.x = x; return 7; }
        function Target(x) { this.x = x; this.target = new.target === Target; }
        function Late(x) { this.x = x; var f = () => this.x; this.f = f; }
        function Fails(x) { if (x === 3) throw new Error('at ' + x); this.x = x; }
        function Lost() { this.v = 1; }
        Lost.prototype = 5;
        function Setter(x) { this.s = x; }
        Object.defineProperty(Setter.prototype, 's', { set(v) { this.seen = v; } });
        function Frozen(x) { Object.preventExtensions(this); this.x = x; }
        function Arrow() {}
        var arrow = () => 1;
        function builtins(i) {
          return new Array(3).length + new Array(i, 1).length + new Object().constructor.length
            + new Date(i).getTime() + new Map([[1, 2]]).size;
        }
        function run(n) {
          var out = 0, text = '';
          for (var i = 0; i < n; i++) {
            var p = new Point(i, 1);
            out += p.sum() + new Other(i).other + new Primitive(i).x;
            var t = new Target(i);
            out += t.target ? 1 : 0;
            out += new Late(i).f();
            try { new Fails(i); } catch (e) { text = e.message; }
            out += Object.getPrototypeOf(new Lost()) === Object.prototype ? 1 : 0;
            var s = new Setter(i);
            out += s.seen + (s.hasOwnProperty('s') ? 100 : 0);
            out += new Frozen(i).x === undefined ? 1 : 0;
            try { new arrow(); } catch (e) { text += e.name; }
            out += builtins(i);
            try { new Math.max(1); } catch (e) { text += e.name; }
          }
          return out + text + Object.keys(new Point(1, 2)).join();
        }
        """;
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(Engine.compile(source));
          Object run = realm.run(Engine.compile("run"));
          for (int i = 0; i < 100; i++) realm.call(run, 5);
          frameless(mode, realm);
          return realm.call(run, 20);
        });
    // Once warm, a construction that adds properties needs no frame at all.
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(Engine.compile(source));
          Object make =
              realm.run(Engine.compile("(function (n) { return new Point(n, 1).sum(); })"));
          for (int i = 0; i < 200; i++) realm.call(make, i);
          long before = Checks.framed(realm);
          Object result = realm.call(make, 4);
          assertThat(Checks.framed(realm) > before).isEqualTo(mode == ExecutionMode.BASELINE);
          return result;
        });
    // The step budget becomes empty at the same step of the same construction in each mode.
    for (int budget = 4000; budget < 4060; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm = Realm.builder().stepCounting(level).budget(limit).execution(mode).build();
            realm.function("mark", (context, args) -> marks.add(args.get(0)));
            realm.run(
                Engine.compile(
                    """
                    function Box(v) { this.v = v; this.w = v + 1; }
                    function work() { for (let i = 0; ; i++) mark(new Box(i).w); }
                    """));
            fails("Cancelled", () -> realm.run(Engine.compile("work()")));
            return marks;
          });
    }
    // An error made in a constructor names the same callers in each mode.
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(
              Engine.compile(
                  """
                  function Inner(n) { this.stack = new Error('made').stack; }
                  function outer(n) { return new Inner(n).stack; }
                  """,
                  "constructs.js"));
          Object outer = realm.run(Engine.compile("outer"));
          for (int i = 0; i < 100; i++) realm.call(outer, i);
          frameless(mode, realm);
          return realm.call(outer, 1);
        });
  }

  // A construction without a frame is a construction only for its own call. A call one deeper
  // with the same receiver, a call of the receiver after its constructor threw, and the
  // construction that the current one interrupted each get the right new.target and result when
  // they need a frame.
  @Test
  void framelessConstructionsNest() {
    String source =
        """
        var leaked;
        function Leaky(x) {
          this.x = x;
          leaked = this;
          if (new.target === undefined) return 'plain';
          if (x % 2) throw new Error('odd');
        }
        Leaky.prototype.m = function () { return new.target === undefined; };
        function kind() { return new.target === undefined ? 'p' : 'n'; }
        function Outer(x) {
          this.a = new Leaky(2 * x).x;
          this.kind = kind.call(this);
          this.method = this.m();
          this.target = new.target === Outer;
          return 1;
        }
        Outer.prototype.m = function () { return new.target === undefined ? 2 : 0; };
        function run(n) {
          var out = '';
          for (var i = 0; i < n; i++) {
            var o = new Outer(i);
            out += o.a + o.kind + o.method + o.target + ',';
            try {
              new Leaky(2 * i + 1);
            } catch (e) {
              out += leaked.m() + ':' + Leaky.call(leaked, 2) + ';';
            }
          }
          return out;
        }
        """;
    var results =
        each(
            mode -> {
              var realm = realm(mode);
              realm.run(Engine.compile(source));
              Object run = realm.run(Engine.compile("run"));
              for (int i = 0; i < 100; i++) realm.call(run, 3);
              frameless(mode, realm);
              return realm.call(run, 2);
            });
    assertThat(results.getFirst()).isEqualTo("0p2true,true:plain;2p2true,true:plain;");
  }

  // Code without a frame can call built-ins with up to three arguments and the methods of
  // strings. These calls give the same values and steps as the framed calls.
  @Test
  void framelessBuiltins() {
    String source =
        """
        function pick(s, i) {
          return s.charCodeAt(i) + s.indexOf('c', 0) + Math.max(i, 2, 1) + s.slice(1, 3).length
            + [].concat().length + s.substring(0) .length + Math.random.length;
        }
        function run(n) { var t = 0; for (var i = 0; i < n; i++) t += pick('abcdef', i % 6); return t; }
        """;
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(Engine.compile(source));
          Object run = realm.run(Engine.compile("run"));
          for (int i = 0; i < 100; i++) realm.call(run, 10);
          frameless(mode, realm);
          return realm.call(run, 50);
        });
    for (int budget = 3000; budget < 3040; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm = Realm.builder().stepCounting(level).budget(limit).execution(mode).build();
            realm.function("mark", (context, args) -> marks.add(args.get(0)));
            realm.run(Engine.compile(source));
            fails(
                "Cancelled",
                () ->
                    realm.run(
                        Engine.compile("for (let i = 0; ; i++) mark(pick('abcdef', i % 6))")));
            return marks;
          });
    }
  }

  // A read of a captured or global variable needs no frame, and the generated class keeps no state
  // of a realm. A read that the cache cannot answer hands over: the temporal dead zone, a built-in
  // that fills its binding on the first read, a new closure and a binding that a later script adds.
  @Test
  void framelessNameReads() {
    var script =
        Engine.compile(
            """
            var base = 0;
            function make(k) { return function (x) { return x + k + base; }; }
            var inner = make(1);
            function read(x) { return inner(x) + base; }
            function run(n) { var t = 0; for (var i = 0; i < n; i++) t += read(i); return t; }
            function sorted(bias) {
              return [3, 1, 2].sort(function (x, y) { return x - y + bias * 0; }).join('');
            }
            function early() { return later; }
            function lazy() { return typeof DisposableStack; }
            function dead() { return tdz; }
            var out = [];
            for (var i = 0; i < 200; i++) {
              try { out.length < 1 && out.push(dead()); } catch (e) { out.push(e.name); }
              try { early(); } catch (e) { out.length < 2 && out.push(e.name); }
              out.length < 3 && out.push(sorted(i));
            }
            let tdz = 'live';
            out.push(dead(), lazy());
            """,
            "reads.js");
    each(
        mode -> {
          var results = new ArrayList<Object>();
          // Two realms share the generated classes, but each reads its own bindings.
          for (int r = 1; r <= 2; r++) {
            var realm = realm(mode);
            realm.run(script);
            realm.run(Engine.compile("base = " + r));
            Object run = realm.run(Engine.compile("run"));
            for (int i = 0; i < 100; i++) realm.call(run, 10);
            long framed = Checks.framed(realm);
            results.add(realm.call(run, 50));
            if (mode != ExecutionMode.BASELINE) assertThat(Checks.framed(realm)).isEqualTo(framed);
            realm.run(Engine.compile("let later = 'added'; inner = make(10);"));
            results.add(realm.run(Engine.compile("out.join() + ',' + early() + ',' + run(3)")));
          }
          assertThat(results)
              .containsExactly(
                  1375.0,
                  "ReferenceError,ReferenceError,123,live,function,added,39",
                  1475.0,
                  "ReferenceError,ReferenceError,123,live,function,added,45");
          return results;
        });
  }

  // An assignment to a captured or global variable needs no frame. A write that a cached cell
  // cannot do the same way hands over before any effect: the temporal dead zone, a constant, a
  // name that resolves to nothing, a with object and a binding that eval adds. Values, errors,
  // stacks and steps stay the same.
  @Test
  void framelessNameWrites() {
    String source =
        """
        var count = 0, last;
        let shared = 0;
        const fixed = 1;
        function make() {
          var hidden = 0;
          return function (x) { ++hidden; return hidden + x; };
        }
        var inner = make();
        function step(x) {
          ++count;
          last = null;
          shared = x;
          return inner(x) + count;
        }
        function run(k) { var t = 0; for (var i = 0; i < k; i++) t = step(i); return t + shared; }
        function toConstant() { fixed = 2; }
        function strictMissing() { 'use strict'; missing = 3; }
        function sloppyMissing(v) { created = v; }
        function viaWith(o) { with (o) { return function (v) { w = v; return w; }; } }
        function viaEval(code) {
          var f = function (v) { e = v; return e; };
          for (var i = 0; i < 200; i++) f(i);
          eval(code);
          return [f(6), e, globalThis.e].join();
        }
        function setGlobal(v) { g = v; }
        function bump(o) { o.n++; return --o.m; }
        """;
    var answers =
        each(
            mode -> {
              var realm = realm(mode);
              realm.run(Engine.compile(source, "writes.js"));
              Object run = realm.run(Engine.compile("run"));
              for (int i = 0; i < 100; i++) realm.call(run, 10);
              long framed = Checks.framed(realm);
              Object result = realm.call(run, 50);
              if (mode != ExecutionMode.BASELINE)
                assertThat(Checks.framed(realm)).isEqualTo(framed);
              var out = new ArrayList<Object>();
              out.add(result);
              out.add(realm.run(Engine.compile("count + ',' + last + ',' + shared")));
              // Each warm function meets the case that it cannot do without a frame.
              Object other =
                  realm.run(
                      Engine.compile(
                          """
                      var out = [];
                      for (var i = 0; i < 200; i++) {
                        sloppyMissing(i);
                        delete globalThis.created;
                        try { toConstant(); } catch (e) { out.length < 1 && out.push(e.name); }
                        try { strictMissing(); } catch (e) { out.length < 2 && out.push(e.name); }
                      }
                      sloppyMissing(5);
                      out.push(created);
                      var o = {w: 1}, withWrite = viaWith(o);
                      for (var i = 0; i < 200; i++) withWrite(i);
                      out.push(o.w, typeof globalThis.w);
                      delete o.w;
                      out.push(withWrite(7), globalThis.w);
                      out.push(viaEval(''), viaEval('var e = 0'));
                      globalThis.g = 0;
                      for (var i = 0; i < 200; i++) setGlobal(i);
                      var seen = [];
                      Object.defineProperty(globalThis, 'g', {set(v) { seen.push(v); }});
                      setGlobal(8);
                      out.push(seen.join());
                      Object.defineProperty(globalThis, 'g', {value: 1, writable: false});
                      setGlobal(9);
                      out.push(g);
                      for (var i = 0; i < 200; i++) bump({n: i, m: i});
                      var calls = 0, o = {n: 1n, m: {valueOf() { calls++; return '5'; }}};
                      out.push(bump(o), o.n, calls, bump({n: '7', m: 2n}));
                      out.join('|');
                      """));
              out.add(other);
              // A write in the temporal dead zone throws from a warm function, with the same stack.
              realm = Realm.builder().stepCounting(level).execution(mode).captureStack().build();
              Object stack =
                  realm.run(
                      Engine.compile(
                          """
                      function touch(v) { if (v > 0) later = v; return v; }
                      for (var i = 0; i < 200; i++) touch(0);
                      var trace;
                      try { touch(1); } catch (e) { trace = e.stack; }
                      let later = 0;
                      trace;
                      """,
                          "tdz.js"));
              out.add(stack);
              return out;
            });
    assertThat(answers.getFirst().get(2))
        .isEqualTo("TypeError|ReferenceError|5|199|undefined|7|7|6,6,6|6,6,199|8|1|4|2|1|1");
    assertThat(answers.getFirst().get(3).toString()).startsWith("ReferenceError: Uninitialized");
    for (int budget = 3000; budget < 3040; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm = Realm.builder().stepCounting(level).budget(limit).execution(mode).build();
            realm.function("mark", (context, args) -> marks.add(args.get(0)));
            realm.run(Engine.compile(source));
            fails(
                "Cancelled",
                () -> realm.run(Engine.compile("for (let i = 0; ; i++) mark(step(i))")));
            return marks;
          });
    }
  }

  // An array element that holds null is an element, not a hole. Code without a frame reads and
  // writes it as any other element. A hole still reads through the prototype chain, and the
  // operations that find own elements see no change.
  @Test
  void framelessNullElements() {
    String source =
        """
        function fill(n) { var a = []; for (var i = 0; i < n; i++) a.push(i % 3 ? null : [i]); return a; }
        function walk(a) {
          var t = 0;
          for (var i = 0; i < a.length; i++) {
            var x = a[i];
            if (x === null) { t++; a[i] = null; } else a[i] = x;
          }
          return t;
        }
        function at(a, i) { return a[i]; }
        function run(k) { var a = fill(k), t = 0; for (var j = 0; j < 5; j++) t += walk(a); return t; }
        """;
    var answers =
        each(
            mode -> {
              var realm = realm(mode);
              realm.run(Engine.compile(source));
              Object run = realm.run(Engine.compile("run"));
              for (int i = 0; i < 100; i++) realm.call(run, 30);
              long framed = Checks.framed(realm);
              Object result = realm.call(run, 60);
              if (mode != ExecutionMode.BASELINE)
                assertThat(Checks.framed(realm)).isEqualTo(framed);
              Object other =
                  realm.run(
                      Engine.compile(
                          """
                          var holes = [null, , null, , 5];
                          holes.length = 7;
                          for (var i = 0; i < 300; i++) for (var k = 0; k < 7; k++) at(holes, k);
                          var out = [];
                          for (var k = 0; k < 7; k++) out.push(String(at(holes, k)));
                          Array.prototype[1] = 'p1';
                          Object.prototype[3] = 'o3';
                          Array.prototype[6] = 'p6';
                          for (var k = 0; k < 7; k++) out.push(String(at(holes, k)));
                          out.push(0 in holes, 1 in holes, 3 in holes, holes.hasOwnProperty(0),
                            holes.hasOwnProperty(1), holes.hasOwnProperty(6));
                          var keys = [];
                          for (var key in holes) keys.push(key);
                          out.push(keys.join(':'));
                          out.push(holes.join('-'), holes.indexOf(null), holes.lastIndexOf(null),
                            holes.includes(undefined), holes.map(function (v) { return v === null; }).join());
                          delete Array.prototype[1]; delete Object.prototype[3]; delete Array.prototype[6];
                          var nulls = [null, null];
                          nulls[1] = 7; nulls[0] = null;
                          out.push(walk(nulls), nulls.join(), nulls.pop(), nulls.pop(), nulls.length);
                          out.join('|');
                          """));
              return result + "/" + other;
            });
    assertThat(answers.getFirst())
        .isEqualTo(
            "200.0/null|undefined|null|undefined|5|undefined|undefined"
                + "|null|p1|null|o3|5|undefined|p6"
                + "|true|true|true|true|false|false|0:2:4:1:6:3"
                + "|-p1--o3-5--p6|0|2|true|true,false,true,false,false,,false|1|,7|7||0");
    for (int budget = 3000; budget < 3040; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm = Realm.builder().stepCounting(level).budget(limit).execution(mode).build();
            realm.function("mark", (context, args) -> marks.add(args.get(0)));
            realm.run(Engine.compile(source));
            fails(
                "Cancelled",
                () ->
                    realm.run(
                        Engine.compile(
                            "var a = fill(9); for (let i = 0; ; i++) mark(walk(a) + at(a, i % 9))")));
            return marks;
          });
    }
  }

  // typeof of a parameter or var needs no frame. A let in its temporal dead zone still throws.
  @Test
  void framelessTypeofLocal() {
    String source =
        """
        function isNumber(n) { return typeof n === 'number'; }
        function kinds(x) { var v = x; return typeof v + typeof x; }
        function early() { var t = typeof later; let later = 1; return t; }
        function run(k) {
          var t = 0;
          for (var i = 0; i < k; i++) t += isNumber(i) + isNumber('a') + kinds(i).length;
          return t;
        }
        """;
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(Engine.compile(source));
          Object run = realm.run(Engine.compile("run"));
          for (int i = 0; i < 100; i++) realm.call(run, 10);
          long framed = Checks.framed(realm);
          Object result = realm.call(run, 50);
          if (mode != ExecutionMode.BASELINE) assertThat(Checks.framed(realm)).isEqualTo(framed);
          assertThat(result).isEqualTo(650.0);
          fails("ReferenceError", () -> realm.run(Engine.compile("early()")));
          return result;
        });
  }

  // void needs no frame. Its operand still runs once, with its effects and errors.
  @Test
  void framelessVoid() {
    String source =
        """
        var calls = 0;
        function touch() { calls++; return 5; }
        function pick(x) { if (x === void 0) return 1; return void touch() === undefined ? x : 0; }
        function run(k) { var t = 0; for (var i = 0; i < k; i++) t += pick(i % 2 ? i : undefined); return t; }
        """;
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(Engine.compile(source));
          Object run = realm.run(Engine.compile("run"));
          for (int i = 0; i < 100; i++) realm.call(run, 10);
          long framed = Checks.framed(realm);
          Object result = realm.call(run, 50);
          if (mode != ExecutionMode.BASELINE) assertThat(Checks.framed(realm)).isEqualTo(framed);
          assertThat(result).isEqualTo(650.0);
          assertThat(realm.run(Engine.compile("calls"))).isEqualTo(525.0);
          fails("ReferenceError", () -> realm.run(Engine.compile("void missing")));
          return result;
        });
  }

  // Objects whose first keys all differ must not consume the shapes of every later object. A
  // literal made after hundreds of them keeps its shape, and writes to it need no frame.
  @Test
  void shapesAfterManyFirstKeys() {
    String source =
        """
        var many = [];
        for (var i = 0; i < 300; i++) { var o = {}; o['firstKey' + i] = i; many.push(o); }
        function make() { return {qShapeA: 0, qShapeB: 1}; }
        function bump(o, v) { o.qShapeA = v; o.qShapeB = v + 1; return o.qShapeA + o.qShapeB; }
        function run(k) { var t = 0, o = make(); for (var i = 0; i < k; i++) t += bump(o, i); return t; }
        """;
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(Engine.compile(source));
          Object run = realm.run(Engine.compile("run"));
          for (int i = 0; i < 100; i++) realm.call(run, 10);
          long framed = Checks.framed(realm);
          Object result = realm.call(run, 50);
          if (mode != ExecutionMode.BASELINE) assertThat(Checks.framed(realm)).isEqualTo(framed);
          assertThat(result).isEqualTo(2500.0);
          return result;
        });
  }

  // A function that deletes a property keeps its variables in registers, so a call that does not
  // reach the delete needs no frame. A delete of a name still sees the bindings of the scope.
  @Test
  void framelessWithPropertyDelete() {
    String source =
        """
        function clean(o, drop) { var n = o.n; if (drop) delete o.n; return n + ('n' in o ? 1 : 0); }
        function run(k) { var t = 0; for (var i = 0; i < k; i++) t += clean({n: i}, false); return t; }
        var g = 1;
        function names() { var local = 2; return [delete local, delete g, local].join(); }
        """;
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(Engine.compile(source));
          Object run = realm.run(Engine.compile("run"));
          for (int i = 0; i < 100; i++) realm.call(run, 10);
          long framed = Checks.framed(realm);
          Object result = realm.call(run, 50);
          if (mode != ExecutionMode.BASELINE) assertThat(Checks.framed(realm)).isEqualTo(framed);
          assertThat(result).isEqualTo(1275.0);
          assertThat(realm.run(Engine.compile("[clean({n: 3}, true), names()].join('|')")))
              .isEqualTo("3|false,false,2");
          return result;
        });
  }

  // A method call reads its callee from the prototype of an object, a string or an array. The
  // read sees each later change to the prototype, an own property that hides the method, and a
  // getter, in each mode. The step budget becomes empty at the same call in each mode.
  @Test
  void methodReadsOnPrototypes() {
    String source =
        """
        function P(v) { this.v = v; }
        P.prototype.get = function () { return this.v; };
        P.prototype.twice = function () { return this.get() * 2; };
        function run(k, o) {
          var t = 0, list = [], s = 'abc';
          for (var i = 0; i < k; i++) {
            t += o.twice() + s.charCodeAt(i % 3);
            list.push(i);
            t += list.pop();
          }
          return t;
        }
        """;
    String changes =
        """
        var p = new P(1), out = [run(5, p)];
        P.prototype.get = function () { return this.v + 10; };
        out.push(run(5, p));
        p.get = function () { return 100; };
        out.push(run(5, p));
        Object.defineProperty(P.prototype, 'twice', { get: function () { return () => 7; } });
        out.push(run(5, new P(2)));
        String.prototype.charCodeAt = function () { return 1; };
        Array.prototype.push = function (x) { this[this.length] = x * 3; };
        out.push(run(5, new P(2)));
        Object.setPrototypeOf(p, { twice: function () { return -1; } });
        out.push(run(5, p));
        out.join()
        """;
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(Engine.compile(source));
          Object run = realm.run(Engine.compile("run"));
          Object p = realm.run(Engine.compile("new P(3)"));
          for (int i = 0; i < 100; i++) realm.call(run, 10, p);
          long framed = Checks.framed(realm);
          Object result = realm.call(run, 10, p);
          if (mode != ExecutionMode.BASELINE) assertThat(Checks.framed(realm)).isEqualTo(framed);
          assertThat(result).isEqualTo(1084.0);
          assertThat(realm.run(Engine.compile(changes))).isEqualTo("509,609,1499,534,210,90");
          return result;
        });
    for (int budget = 6000; budget < 6040; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm = Realm.builder().stepCounting(level).budget(limit).execution(mode).build();
            realm.function("mark", (context, args) -> marks.add(args.get(0)));
            realm.run(Engine.compile(source));
            fails(
                "Cancelled",
                () -> realm.run(Engine.compile("for (let i = 0; ; i++) mark(run(3, new P(i)));")));
            return marks;
          });
    }
  }

  // A call site tests its linked callees in one dispatch method. The site must follow a callee
  // whose body changes its code, take other callees after it closes, and give the same steps.
  @Test
  void dispatchedCallSites() {
    String source =
        """
        function add(a, b) { return a + b; }
        function one(a) { return a * 2; }
        function rest() { return arguments.length; }
        function f0(x) { return x + 1; } function f1(x) { return x + 2; } function f2(x) { return x + 3; }
        function f3(x) { return x + 4; } function f4(x) { return x + 5; } function f5(x) { return x + 6; }
        var fs = [f0, f1, f2, f3, f4, f5];
        function deep(n) { return n == 0 ? 0 : 1 + deep(n - 1); }
        function run(k, s) {
          var t = 0;
          for (var i = 0; i < k; i++) {
            t += add(i, 1) + one(i, 9) + rest(i, i) + (add(i) | 0);
            t += fs[i % (s ? 6 : 2)](i);
            t += deep(5);
          }
          if (s) t += add('a', i).length;
          return t;
        }
        """;
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(Engine.compile(source));
          Object run = realm.run(Engine.compile("run"));
          for (int i = 0; i < 100; i++) realm.call(run, 10, false);
          assertThat(realm.call(run, 10, false)).isEqualTo(275.0);
          assertThat(realm.call(run, 50, true)).isEqualTo(5474.0);
          for (int i = 0; i < 100; i++) realm.call(run, 10, false);
          Object result = realm.call(run, 10, false);
          assertThat(result).isEqualTo(275.0);
          return result;
        });
    for (int budget = 4000; budget < 4040; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm = Realm.builder().stepCounting(level).budget(limit).execution(mode).build();
            realm.function("mark", (context, args) -> marks.add(args.get(0)));
            realm.run(Engine.compile(source));
            fails(
                "Cancelled",
                () -> realm.run(Engine.compile("for (var j = 0; ; j++) mark(run(3, j > 20));")));
            return marks;
          });
    }
  }

  // The receiver of a call is the same for the whole call, so code without a frame finds the value
  // of this once. A primitive receiver of sloppy code, a missing receiver and this before super
  // give the same values in each mode. The step budget becomes empty at the same step.
  @Test
  void thisOncePerCall() {
    String source =
        """
        var g = globalThis;
        function kind() { return this === g ? 'g' : typeof this; }
        function P(v) { this.v = v; }
        P.prototype.sum = function (n) { var t = 0; for (var i = 0; i < n; i++) t += this.v + i; return t; };
        P.prototype.later = function () { var self = this; return [1, 2].map(x => x * this.v + self.v); };
        class A { constructor(v) { this.a = v; } }
        class B extends A { constructor(v) { var before = typeof v; super(v); this.b = this.a + before.length; } }
        function strictKind() { 'use strict'; return this === undefined ? 'u' : typeof this; }
        function run(k) {
          var t = 0, p = new P(2);
          for (var i = 0; i < k; i++) {
            t += p.sum(3) + new B(i).b + p.later()[1];
            t += kind.call(i).length + kind.call(undefined).length + kind.call(p).length;
            t += strictKind.call(i).length + strictKind.call(undefined).length;
          }
          return t;
        }
        """;
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(Engine.compile(source));
          Object run = realm.run(Engine.compile("run"));
          for (int i = 0; i < 100; i++) realm.call(run, 10);
          assertThat(realm.call(run, 10)).isEqualTo(455.0);
          Object result = realm.call(run, 50);
          assertThat(result).isEqualTo(3275.0);
          return result;
        });
    for (int budget = 5000; budget < 5040; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm = Realm.builder().stepCounting(level).budget(limit).execution(mode).build();
            realm.function("mark", (context, args) -> marks.add(args.get(0)));
            realm.run(Engine.compile(source));
            fails("Cancelled", () -> realm.run(Engine.compile("for (;;) mark(run(2));")));
            return marks;
          });
    }
  }

  // Code without a frame finds this once per call. These cases each see the same this as in a
  // frame, before and after warm-up: a derived constructor, an arrow function, a primitive or
  // missing receiver of sloppy code, a call that continues in a frame, a generator and an async
  // function.
  @Test
  void thisInEachKindOfCall() {
    String source =
        """
        var g = globalThis, out = [];
        function O(k) { this.k = k; }
        O.prototype.own = function () { var a = this, b = this; return a === b && a === this && this.k; };
        O.prototype.mid = function (o) { var a = this; var v = o.g; return (a === this) + ':' + (this.k + v); };
        O.prototype.arrow = function () { return [1, 2].map(x => this.k + x).join('/'); };
        O.prototype.gen = function* () { yield this.k; yield this.k + 1; };
        O.prototype.later = async function () { await null; out.push('async' + this.k); };
        function same() { var a = this, b = this; return typeof a + (a === b) + (a === g); }
        function id() { return this; }
        class A { constructor(v) { this.a = v; } }
        class B extends A {
          constructor(v, early) {
            var f = () => this.a * 10;
            if (early) { try { this.x = 1; } catch (e) { out.push(e.name); } }
            super(v);
            this.b = f() + this.a;
          }
        }
        var getter = { get g() { return 5; } };
        function run(k) {
          var t = '';
          for (var i = 0; i < k; i++) {
            var o = new O(i);
            t = [o.own(), o.mid(getter), o.mid({ g: 1 }), o.arrow(), [...o.gen()].join('/'),
              same.call(i), same.call(undefined), same.call(null), same.call('s'), id.call(i) !== id.call(i),
              new B(i, i === k - 1).b].join(',');
          }
          return t;
        }
        var r = run(3);
        new O(7).later();
        """;
    String warm =
        "9,true:14,true:10,10/11,9/10,objecttruefalse,objecttruetrue,objecttruetrue,"
            + "objecttruefalse,true,99";
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(Engine.compile(source));
          Object first = realm.run(Engine.compile("r + '|' + run(10)"));
          assertThat(first)
              .isEqualTo(
                  "2,true:7,true:3,3/4,2/3,objecttruefalse,objecttruetrue,objecttruetrue,"
                      + "objecttruefalse,true,22|"
                      + warm);
          realm.drainJobs();
          for (int i = 0; i < 100; i++) realm.run(Engine.compile("run(3)"));
          assertThat(
                  realm.run(Engine.compile("run(10) + '|' + out.length + out.indexOf('async7')")))
              .isEqualTo(warm + "|1042");
          return first;
        });
    for (int budget = 9000; budget < 9040; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm = Realm.builder().stepCounting(level).budget(limit).execution(mode).build();
            realm.function("mark", (context, args) -> marks.add(args.get(0)));
            realm.run(Engine.compile(source));
            fails("Cancelled", () -> realm.run(Engine.compile("for (;;) mark(run(2));")));
            return marks;
          });
    }
  }

  // Runs a script in each mode and checks it gives the expected value every time.
  private static void script(String expected, String... sources) {
    each(
        mode -> {
          var realm = realm(mode);
          Object result = null;
          for (String source : sources) result = realm.run(Engine.compile(source));
          assertThat(result).isEqualTo(expected);
          return result;
        });
  }

  // Many live variables make the frameless entry larger than the framed entry, as each cold path
  // passes them all. The framed entry must stay optimized with a frameless entry that only hands
  // over.
  @Test
  void largeFramelessEntry() {
    var source = new StringBuilder("function wide(o) { var s;");
    for (int k = 0; k < 40; k++) source.append("var a" + k + " = o.x;");
    for (int k = 0; k < 18; k++) source.append("s = o.y;");
    source.append("return [s");
    for (int k = 0; k < 40; k++) source.append(", a" + k);
    source.append(
        "].length; }\nvar t = 0; for (var i = 0; i < 200; i++) t += wide({x: 1, y: 2}); t");
    each(
        mode -> {
          var realm = realm(mode);
          long before = realm.diagnostics().get("tooLargeBodies");
          Object result = realm.run(Engine.compile(source.toString()));
          assertThat(result).isEqualTo(8200.0);
          assertThat(realm.diagnostics().get("tooLargeBodies")).isEqualTo(before);
          return result;
        });
  }

  // Loose equality with null or undefined, or of two values that need no conversion, runs inline.
  // A comparison that converts an object still calls valueOf or toString, and an error from it
  // has the same stack in each mode.
  @Test
  void looseEquality() {
    String source =
        """
        var calls = 0;
        var o = { valueOf() { calls++; return 1; } };
        var s = { toString() { calls++; return 'a'; } };
        var values = [null, undefined, 0, -0, 1, NaN, '', '0', '1', 'a', true, false,
          o, s, [], {}, 1n, Symbol.iterator];
        function isNull(x) { return x == null; }
        function notUndefined(x) { return x != undefined; }
        function nullLeft(x) { return null == x ? 1 : 0; }
        function eq(a, b) { return a == b; }
        function ne(a, b) { return a != b; }
        function branch(a, b) { if (a == b) return 1; return 0; }
        function run() {
          var out = '';
          for (var i = 0; i < values.length; i++) {
            var x = values[i];
            out += (isNull(x) ? 1 : 0) + '' + (notUndefined(x) ? 1 : 0) + nullLeft(x);
            for (var j = 0; j < values.length; j++) {
              var y = values[j];
              out += (eq(x, y) ? 1 : 0) + '' + (ne(x, y) ? 1 : 0) + branch(x, y);
            }
          }
          return out + ':' + calls;
        }
        """;
    var answers =
        each(
            mode -> {
              var realm = realm(mode);
              realm.run(Engine.compile(source));
              Object run = realm.run(Engine.compile("run"));
              for (int i = 0; i < 20; i++) realm.call(run);
              return realm.call(run);
            });
    // Baseline code calls the same helper as before, so the other modes compare with it.
    assertThat(answers.getFirst().toString()).startsWith("101101").doesNotEndWith(":0");
    each(
        mode -> {
          var realm = Realm.builder().stepCounting(level).execution(mode).captureStack().build();
          return realm.run(
              Engine.compile(
                  """
                  var bad = { valueOf() { throw new Error('bad'); } };
                  function eq(a, b) { return a == b; }
                  function run(a, b) { try { return eq(a, b); } catch (e) { return e.stack; } }
                  for (var i = 0; i < 200; i++) run(i, i % 3 ? null : 'x');
                  [run(bad, 1), run('1', bad), run(bad, null), run(bad, bad)].join('|');
                  """,
                  "loose.js"));
        });
  }

  private static Realm realm(ExecutionMode mode) {
    return Realm.builder().stepCounting(level).budget(10_000_000).execution(mode).build();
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

  private static void deoptimized(ExecutionMode mode, Realm realm) {
    assertThat(realm.diagnostics().get("deoptimizations") > 0)
        .isEqualTo(mode != ExecutionMode.BASELINE);
    assertThat(realm.diagnostics().get("optimizedRuns") > 0)
        .isEqualTo(mode != ExecutionMode.BASELINE);
  }

  @Test
  void typeChangeInLoop() {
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
          for (int i = 0; i < 100; i++) assertThat(realm.call(sum, numbers)).isEqualTo(1560d);
          // The element turns into a string half way through one run of the loop.
          Object mixed =
              realm.run(
                  Engine.compile(
                      "Array.from({length: 40}, (_, i) => i === 20 ? '7' : i === 30 ? 'x' : i)"));
          Object result = realm.call(sum, mixed);
          assertThat(result).isEqualTo(Double.NaN);
          assertThat(
                  realm.call(
                      sum,
                      realm.run(
                          Engine.compile("[...Array(40).keys()].map(i => i === 20 ? '0' : i)"))))
              .isEqualTo(1520d);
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

  @Test
  void typeChangeInRecursion() {
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(
              Engine.compile(
                  "function sum(list, i) { return i === list.length ? 0 : list[i] * 1 + sum(list, i + 1); }"));
          Object sum = realm.run(Engine.compile("sum"));
          Object numbers = realm.run(Engine.compile("[1, 2, 3, 4, 5, 6, 7, 8, 9, 10]"));
          for (int i = 0; i < 100; i++) assertThat(realm.call(sum, numbers, 0)).isEqualTo(55d);
          // The guard fails eight optimized activations deep, with their callers on the JVM stack.
          Object deep = realm.run(Engine.compile("[1, 2, 3, 4, 5, 6, 7, 8, 'a', 10]"));
          Object result = realm.call(sum, deep, 0);
          assertThat(result).isEqualTo(Double.NaN);
          Object text =
              realm.run(Engine.compile("[1, 2, 3, 4, 5, 6, 7, {valueOf() { return 'b'; }}, 9]"));
          Object concatenated =
              realm.run(
                  Engine.compile(
                      "function cat(list, i) { return i === list.length ? '' : list[i] + cat(list, i + 1); } cat"));
          for (int i = 0; i < 100; i++)
            assertThat(realm.call(concatenated, numbers, 0)).isEqualTo("12345678910");
          deoptimized(mode, realm);
          return List.of(result, realm.call(concatenated, text, 0), realm.call(sum, numbers, 0));
        });
  }

  // A comparison for equality with a string, or a + with a string literal, does not make the
  // optimizer guard for a number. Such a guard fails and costs a build.
  @Test
  void stringOperands() {
    each(
        mode -> {
          var realm = realm(mode);
          Object count =
              realm.run(
                  Engine.compile(
                      """
                  (function(list, kind) {
                    let n = 0;
                    for (let i = 0; i < list.length; i++) if (list[i].kind === kind) n++;
                    return n;
                  })
                  """));
          Object list =
              realm.run(
                  Engine.compile(
                      "Array.from({length: 20}, (_, i) => ({kind: i % 3 ? 'a' : 'b', n: i % 3}))"));
          for (int i = 0; i < 100; i++) assertThat(realm.call(count, list, "b")).isEqualTo(7d);
          assertThat(realm.diagnostics().get("deoptimizations")).isZero();
          // A comparison with a number constant still speculates, and its guard holds.
          Object zeros =
              realm.run(
                  Engine.compile(
                      """
                  (function(list) {
                    let n = 0;
                    for (let i = 0; i < list.length; i++) if (list[i].n == 0) n++;
                    return n;
                  })
                  """));
          for (int i = 0; i < 100; i++) assertThat(realm.call(zeros, list)).isEqualTo(7d);
          Object tag =
              realm.run(Engine.compile("(function(o) { return '<em>' + o.kind + '</em>'; })"));
          Object item = realm.run(Engine.compile("({kind: 'a'})"));
          for (int i = 0; i < 100; i++) assertThat(realm.call(tag, item)).isEqualTo("<em>a</em>");
          assertThat(realm.diagnostics().get("deoptimizations")).isZero();
          return realm.call(count, list, "a");
        });
  }

  // An activation of earlier code can fail a guard that the current code does not have. The body
  // keeps its current code, so the failure does not cost a build.
  @Test
  void staleGuardFailure() {
    each(
        mode -> {
          var realm = realm(mode);
          Object f =
              realm.run(
                  Engine.compile(
                      """
                  function f(o, d) {
                    if (d > 0) f(o, d - 1);
                    var r = o.x * 2;
                    if (d >= 0) f(o, -1);
                    return r;
                  }
                  f
                  """));
          Object numbers = realm.run(Engine.compile("({x: 1})"));
          for (int i = 0; i < 100; i++) assertThat(realm.call(f, numbers, 4)).isEqualTo(2d);
          Object text = realm.run(Engine.compile("({x: 'a'})"));
          long before = realm.diagnostics().get("optimizerBuilds");
          // Each activation fails the guard on o.x. Only the first failure needs a new build.
          Object result = realm.call(f, text, 4);
          assertThat(realm.diagnostics().get("optimizerBuilds") - before)
              .isEqualTo(mode == ExecutionMode.BASELINE ? 0L : 1L);
          for (int i = 0; i < 10; i++) assertThat(realm.call(f, numbers, 4)).isEqualTo(2d);
          return result;
        });
  }

  // A compound assignment or an update to an element keeps a number key as a number, so the read
  // and the write use the elements. Other keys convert once, in order, and a nullish base throws
  // before the key converts.
  @Test
  void numberKeyUpdates() {
    String source =
        """
        function bump(a, i, v) { a[i] += v; a[i]++; ++a[i + 1]; a[i] *= 2; return a[i]; }
        function keys(base, key) {
          var log = [];
          try { base[key] += 1; } catch (e) { log.push(e.name); }
          try { base[key]++; } catch (e) { log.push(e.name); }
          return log.join();
        }
        function run() {
          var out = [], seen = [];
          var a = [1, 2, 3, 4];
          for (var i = 0; i < 50; i++) bump(a, i % 3, 1);
          out.push(a.join());
          var counted = { toString() { seen.push('s'); return 'k'; },
                          valueOf() { seen.push('v'); return 0; } };
          var o = { k: 1 };
          out.push(keys(o, counted), o.k);
          var sym = Symbol('s');
          var withSym = { [sym]: 1 };
          out.push(keys(withSym, sym), withSym[sym]);
          var bad = { toString() { seen.push('bad'); throw new SyntaxError('key'); } };
          out.push(keys(o, bad), keys(null, bad), keys(undefined, 1));
          var t = {};
          t[-0] = 1; t[-0] += 1; t[1.5] = 1; t[1.5]++; t[NaN] = 1; t[NaN] += 1; t[1e21] = 1; t[1e21]++;
          out.push(JSON.stringify(t));
          var order = [];
          var target = new Proxy({}, { get(o, k) { order.push('get ' + String(k)); return 1; },
                                       set(o, k, v) { order.push('set ' + String(k)); return true; } });
          target[2] += 1; target[2.5]++;
          out.push(order.join(), seen.join());
          var s = 'abc';
          out.push(keys(s, 1), s);
          return out.join('|');
        }
        """;
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(Engine.compile(source));
          Object run = realm.run(Engine.compile("run"));
          for (int i = 0; i < 100; i++) realm.call(run);
          return realm.call(run);
        });
    // A nullish base throws the same error with the same stack in each mode.
    each(
        mode -> {
          var realm = Realm.builder().stepCounting(level).execution(mode).captureStack().build();
          realm.run(
              Engine.compile(
                  """
                  function touch(o, i) { o[i] += 1; return o[i]; }
                  function run(o) { try { return touch(o, 0); } catch (e) { return e.stack; } }
                  """));
          Object run = realm.run(Engine.compile("run"));
          Object a = realm.run(Engine.compile("[1]"));
          for (int i = 0; i < 200; i++) realm.call(run, a);
          return realm.call(run, (Object) null);
        });
  }

  // Exhaustion stops at the same instruction in every mode, whatever the budget.
  @Test
  void budgetParity() {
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
            var realm = Realm.builder().stepCounting(level).budget(limit).execution(mode).build();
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
            var realm =
                Realm.builder().stepCounting(level).budget(limit, 400).execution(mode).build();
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

  // A function makes a new array and new objects at each evaluation of a constant literal. A
  // literal charges the same steps in each mode.
  @Test
  void literalsInFunctions() {
    String source =
        """
        function leaf(k) {
          return { array: [0, 1, 2, 3, 4, 5, 6, 7, 8, 9], pair: [{a: k}, {a: 1, b: 2}, 3, 4, 5,
            6, 7, {c: null}], small: [k, k + 1, , k + 3] };
        }
        function work() { for (let i = 0; ; i++) mark(i, leaf(i).array.length); }
        """;
    each(
        mode -> {
          var realm = realm(mode);
          realm.function("mark", (context, args) -> null);
          realm.run(Engine.compile(source));
          Object result =
              realm.run(
                  Engine.compile(
                      """
                  const a = leaf(1), b = leaf(2);
                  a.array[0] = 9; a.pair[1].a = 7; a.array.push(10);
                  for (let i = 0; i < 300; i++) leaf(i);
                  const c = leaf(3);
                  [a !== b, a.array !== b.array, b.array[0], b.array.length, c.pair[1].a,
                    c.pair[0].a, c.small.length, 2 in c.small, c.small[3],
                    Object.keys(c.pair[7]).join()].join();
                  """));
          assertThat(result).isEqualTo("true,true,0,10,1,3,4,false,6,c");
          return result;
        });
    for (int budget = 3000; budget < 3060; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm = Realm.builder().budget(limit).execution(mode).build();
            realm.function("mark", (context, args) -> marks.add(args.get(0)));
            realm.run(Engine.compile(source));
            fails("Cancelled", () -> realm.run(Engine.compile("work()")));
            return marks;
          });
    }
  }

  // Built-ins charge a callback the same steps whether it runs with a frame or without, and
  // whether it is compared or visited. The callbacks count, and the cleanup reports the count.
  @Test
  void callbackBudgetParity() {
    String source =
        """
        var count = 0;
        function walk() {
          var list = [];
          for (var i = 0; i < 40; i++) list.push((i * 7) % 13);
          var words = list.map(String);
          for (var k = 0; ; k++) {
            list.map(function (x) { count = count + 1; return x * 2; });
            list.reduce(function (a, b) { count = count + 1; return a + b; }, k);
            list.slice().sort(function (a, b) { count = count + 1; return a < b ? -1 : a > b ? 1 : 0; });
            list.slice().sort(function (a, b) { return b - a; });
            list.forEach(x => { count = count + x; });
            list.filter(function (x, i) { return x > i % 13; }, {});
            words.filter(function (x) { return x.includes('1'); });
          }
        }
        """;
    for (int budget = 30000; budget < 30060; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm =
                Realm.builder().stepCounting(level).budget(limit, 400).execution(mode).build();
            realm.function("mark", (context, args) -> marks.add(args.get(0)));
            realm.run(Engine.compile(source));
            fails(
                "Cancelled",
                () -> realm.run(Engine.compile("try { walk() } finally { mark(count) }")));
            return marks;
          });
    }
  }

  @Test
  void interruptInLoop() {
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

  @Test
  void stacks() {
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
          Object outer = realm.run(Engine.compile("outer"));
          for (int i = 0; i < 100; i++) assertThat(realm.call(outer, 1)).isEqualTo(8d);
          assertThat(realm.call(outer, 3)).isEqualTo(16d);
          assertThatThrownBy(() -> realm.call(outer, 4))
              .isInstanceOfSatisfying(
                  JsException.class,
                  e -> {
                    assertThat(e.kind().jsName()).isEqualTo("RangeError");
                    traces.add(e.frames());
                  });
          assertThat(traces.size()).isEqualTo(3);
          return traces;
        });
    // Without stack capture, the stack of an error is its heading only.
    var headings =
        each(
            mode -> {
              var realm = realm(mode);
              realm.run(
                  Engine.compile(
                      "function a(x) { return x === 0 ? new Error('e').stack : b(x - 1); }"
                          + " function b(x) { return a(x) + ''; }"
                          + " function c(x) { try { return x === 0 ? null.f : c(x - 1); }"
                          + " catch (e) { return e.stack; } }"
                          + " function d() { return new RangeError().stack; }"));
              Object a = realm.run(Engine.compile("a"));
              Object c = realm.run(Engine.compile("c"));
              Object d = realm.run(Engine.compile("d"));
              for (int i = 0; i < 100; i++) {
                realm.call(a, 4);
                realm.call(c, 4);
              }
              return List.of(realm.call(a, 6), realm.call(c, 6), realm.call(d));
            });
    assertThat(headings.getFirst().get(0)).isEqualTo("Error: e");
    assertThat(headings.getFirst().get(1).toString()).startsWith("TypeError: ");
    assertThat(headings.getFirst().get(2)).isEqualTo("RangeError");
  }

  @Test
  void redefinedCallee() {
    each(
        mode -> {
          var realm = realm(mode);
          realm.function("hosted", (context, args) -> "h" + args.get(0));
          Object caller =
              realm.run(
                  Engine.compile(
                      "var target = function(x) { return x + 1; }; (function(x) { return target(x) * 2; })"));
          for (int i = 0; i < 100; i++) assertThat(realm.call(caller, 1)).isEqualTo(4d);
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
          for (int i = 0; i < 100; i++) assertThat(realm.call(caller, 2)).isEqualTo(2d);
          assertThat(results.getFirst()).isEqualTo(22d);
          return results;
        });
  }

  // Direct JVM calls stop well short of the guest limit, which still applies unchanged.
  @Test
  void deepRecursion() throws Exception {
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
          assertThat(outcome.size()).isEqualTo(2);
          return outcome;
        });
  }

  // Recursion through built-ins that call closures is guest recursion, not host nesting: it goes
  // as deep as plain recursion and stops with a RangeError a script can catch, at the same point
  // and with the same steps and stack in every mode. The thread has room for the deepest it may
  // go.
  @Test
  void builtinRecursion() {
    String source =
        """
        function viaCall(n) { return n === 0 ? 0 : 1 + viaCall.call(null, n - 1); }
        function viaApply(n) { return n === 0 ? 0 : 1 + viaApply.apply(null, [n - 1]); }
        function viaReflect(n) { return n === 0 ? 0 : 1 + Reflect.apply(viaReflect, null, [n - 1]); }
        function viaMap(n) { return n === 0 ? 0 : [n - 1].map(viaMap)[0] + 1; }
        function plain(n) { return n === 0 ? 0 : 1 + plain(n - 1); }
        var count = 0, out = [];
        function deep(f) {
          for (var i = 0; i < 30; i++) f(20);
          out.push(f(1000));
          try { f(1e6); out.push('no limit'); }
          catch (e) { out.push(e instanceof RangeError, e.message, e.stack.split('\\n').slice(0, 3)); }
        }
        """;
    for (String f : List.of("viaCall", "viaApply", "viaReflect", "viaMap", "plain")) {
      each(
          mode -> {
            var outcome = new ArrayList<Object>();
            var worker =
                new Thread(
                    null,
                    () -> {
                      var realm =
                          Realm.builder()
                              .stepCounting(level)
                              .budget(50_000_000, 400)
                              .execution(mode)
                              .captureStack()
                              .build();
                      realm.function("mark", (context, args) -> outcome.add(args.get(0)));
                      realm.run(Engine.compile(source));
                      fails(
                          "Cancelled",
                          () ->
                              realm.run(
                                  Engine.compile(
                                      "try { deep("
                                          + f
                                          + "); for (;;) count++; } finally { mark(out.join() +"
                                          + " ' ' + count); }")));
                    },
                    "deep",
                    256L * 1024 * 1024);
            worker.start();
            try {
              worker.join();
            } catch (InterruptedException e) {
              throw new AssertionError(e);
            }
            assertThat(outcome.size()).isEqualTo(1);
            assertThat(outcome.getFirst().toString().startsWith("1000,true,Maximum call stack"))
                .isTrue();
            return outcome;
          });
    }
  }

  // Property sites cached on a hot shape must notice every change that makes the slot unsafe.
  @Test
  void shapeGuards() {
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
        "'use strict';"
            + reader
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
  @Test
  void localObjects() {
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
  @Test
  void cachedGlobals() {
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
          assertThat(results)
              .isEqualTo(List.of("1:2", "shadow", "ReferenceError", "ReferenceError", 5d, 3d));
          return results;
        });
  }

  // Unboxed arguments and results between optimized functions, and every way out of that.
  @Test
  void numberCalls() {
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
  @Test
  void longLoopHandover() {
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
    for (int budget = 400_000; budget < 400_040; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm = Realm.builder().stepCounting(level).budget(limit).execution(mode).build();
            realm.function("mark", (context, args) -> marks.add(args.get(0) + ":" + args.get(2)));
            realm.run(Engine.compile(source));
            fails("Cancelled", () -> realm.run(Engine.compile("work()")));
            return marks;
          });
    }
    script(
        "200000",
        "function count() { let n = 0; for (let i = 0; i < 100000; i++) n = n + 2; return n; } count() + ''");
    // The back edges of this loop stay in one baseline chunk. The realm must still count them.
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(
              Engine.compile(
                  "function spin() { let n = 0; for (let i = 0; i < 100000; i++) n += i & 3; return n; }"));
          Object result = realm.run(Engine.compile("spin()"));
          assertThat(realm.diagnostics().get("optimizedRuns") > 0)
              .isEqualTo(mode != ExecutionMode.BASELINE);
          return result;
        });
  }

  // Dense array fast paths step aside for frozen, sealed and subclassed arrays, holes, getters,
  // indexed prototype properties, replaced methods, proxies and typed arrays.
  @Test
  void arrayGuards() {
    script(
        "3|TypeError|TypeError|TypeError|1-9|2|1--3|-1|true|1-g-3|1|7|3|false|0-p-2|5-p-6|2|0,1,length|4,5|2|true|1,2,3",
        """
        const out = [];
        function fill(a, n) { for (let i = 0; i < n; i++) a.push(i); return a.length; }
        function attempt(f) { try { return String(f()); } catch (e) { return e.name; } }
        for (let i = 0; i < 50; i++) fill([], 20);
        out.push(fill([], 3), attempt(() => fill(Object.freeze([1]), 1)), attempt(() => fill(Object.seal([1]), 1)));
        const fixed = [1, 2];
        Object.defineProperty(fixed, 'length', {writable: false});
        out.push(attempt(() => fill(fixed, 1)));
        const shrunk = [1, 2, 3, 4];
        shrunk.length = 1;
        shrunk.push(9);
        out.push(shrunk.join('-'), shrunk.length);
        const holes = [1, , 3];
        out.push(holes.join('-'), holes.indexOf(undefined), holes.includes(undefined));
        const got = [1, 2, 3];
        Object.defineProperty(got, 1, {get() { return 'g'; }});
        out.push(got.join('-'), got.indexOf('g'));
        let seen = [];
        Object.defineProperty(Array.prototype, 2, {set(v) { seen.push(v); }, configurable: true});
        const viaSetter = [0, 1];
        viaSetter.push(7);
        out.push(seen.join(), viaSetter.length, Object.hasOwn(viaSetter, 2));
        delete Array.prototype[2];
        Object.prototype[1] = 'p';
        out.push([0, , 2].join('-'), [5, , 6].map(x => x).join('-'));
        delete Object.prototype[1];

        const original = Array.prototype.push;
        Array.prototype.push = function (v) { return original.call(this, v + 1); };
        const replaced = [];
        replaced.push(1);
        Array.prototype.push = original;
        out.push(replaced.join());
        const proxied = new Proxy([], {set(t, k, v) { seen.push(String(k)); t[k] = v; return true; }});
        seen = [];
        proxied.push(4, 5);
        out.push(seen.join(), proxied.join());
        class List extends Array {}
        const list = new List();
        list.push(1, 2);
        out.push(list.length, list instanceof List);
        const typed = new Uint8Array([3, 1, 2]);
        typed.sort();
        out.push(typed.join());
        out.join('|');
        """);
  }

  // Built-ins call a callback through its frameless entry once it has one, with new frames while
  // it warms up, and through one reused frame if it keeps needing one. Each gives the same values,
  // receivers, coercions and stacks, and recursion through them still stops cleanly.
  @Test
  void callbackPaths() throws Exception {
    script(
        "316200|24,26,NaN,30,32,0,2,4,6,8,10,12,8,16|1179x1516012345648910111213141516"
            + "0123456789101112131415160123456789101112|0,1,2,3,4,4,[object Object],5,5,6,6,7,"
            + "8,8,9,9,10,10,11,12,13,x,11,12,13,14,15,15,16,16|RangeError: at 190"
            + "|0,1,2,3,4,5,6,7,8,9|true|false|16",
        """
        const out = [];
        const nums = [];
        for (let i = 0; i < 200; i++) nums.push(i % 17);
        let total = 0;
        for (let r = 0; r < 5; r++) {
          total += nums.map(x => x * 2)[7] + nums.reduce((a, b) => a + b, 0);
          total += nums.reduce((a, b, i, arr) => a + i + arr.length, 0);
          total += nums.map(function (x) { return this.k + x; }, {k: 3})[5];
          total += nums.filter((x, i) => x > i % 5).length;
          total += nums.slice().sort((a, b) => a < b ? -1 : a > b ? 1 : 0)[100];
          nums.forEach(x => { total += x; });
        }
        out.push(total);
        const mixed = nums.slice();
        mixed[150] = 'x';
        mixed[160] = {valueOf() { return 4; }};
        out.push(mixed.map(x => x * 2).slice(148, 162).join(), mixed.reduce((a, b) => a + b, 0));
        out.push(mixed.slice(140, 170).sort((a, b) => a < b ? -1 : a > b ? 1 : 0).join());
        try {
          nums.map(function boom(x, i) { if (i === 190) throw new RangeError('at ' + i); return x; });
        } catch (e) { out.push(e.stack); }
        out.push(nums.slice(0, 10).sort((a, b) => String(a - b)).join());
        out.push(nums.some(x => x === 16), nums.every(x => x < 16), nums.findLast(x => x > 15));
        out.join('|');
        """);
    each(
        mode -> {
          var outcome = new ArrayList<Object>();
          var worker =
              new Thread(
                  null,
                  () -> {
                    var realm = realm(mode);
                    realm.run(
                        Engine.compile(
                            "function deep(n) {"
                                + " return n === 0 ? 0 : [n].map(x => deep(x - 1))[0] + 1; }"));
                    Object deep = realm.run(Engine.compile("deep"));
                    for (int i = 0; i < 100; i++) realm.call(deep, 5);
                    outcome.add(realm.call(deep, 40));
                    try {
                      realm.call(deep, 100_000);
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
          assertThat(outcome.size()).isEqualTo(2);
          return outcome;
        });
  }

  // Sorting through the frameless entry, a reused activation or a recognised subtraction keeps the
  // general order, stability, coercion and exception behaviour.
  @Test
  void sortCalls() {
    script(
        "1,2,3,4,5|3,2,1|1,9,10|1,2,|-1,[object Object],1|true|0|29|RangeError|3,2,1|4|true|false|undefined|100,20,3|a,b|1,2,3|TypeError",
        """
        const out = [];
        function byNumber(a, b) { return a - b; }
        const nums = [5, 1, 4, 2, 3];
        for (let i = 0; i < 20; i++) nums.slice().sort(byNumber);
        out.push(nums.sort(byNumber).join(), [3, 1, 2].sort((a, b) => b - a).join());
        out.push(['10', '9', '1'].sort((a, b) => a - b).join(), [2, undefined, 1].sort((a, b) => a - b).join());
        out.push([1, {valueOf() { return 0; }}, -1].sort((a, b) => a - b).map(String).join());
        const people = [];
        for (let i = 0; i < 30; i++) people.push({k: i % 3, i});
        people.sort((a, b) => a.k - b.k);
        let stable = true;
        for (let i = 1; i < people.length; i++)
          if (people[i - 1].k === people[i].k && people[i - 1].i > people[i].i) stable = false;
        out.push(stable, people[0].i, people[29].i);
        const unchanged = [3, 2, 1];
        try { unchanged.sort(() => { throw new RangeError('x'); }); } catch (e) { out.push(e.name); }
        out.push(unchanged.join());
        const holey = [3, , 1, undefined];
        holey.sort((a, b) => a - b);
        out.push(holey.length, 1 in holey, 3 in holey, String(holey[2]));
        out.push([3, 20, 100].sort().join(), ['b', 'a'].toSorted((x, y) => x < y ? -1 : 1).join());
        out.push([3, 1, 2].sort((a, b, c) => c === undefined ? a - b : 9).join());
        const frozen = Object.freeze([2, 1]);
        try { frozen.sort((a, b) => a - b); } catch (e) { out.push(e.name); }
        out.join('|');
        """);
  }

  // JSON parsing into shaped objects and dense arrays, and stringify straight into one buffer.
  @Test
  void jsonPaths() {
    script(
        "7||true|1500|12345678901234567000|2|true|1|3|__proto__,b|SyntaxError|SyntaxError|SyntaxError|SyntaxError|SyntaxError|SyntaxError|SyntaxError|SyntaxError|{\"a\":[1,null,0,1500,12345678901234567000,\"é\\n\",{\"__proto__\":1,\"b\":3}],\"c\":true}|[1,null,3]|{\"2\":\"two\",\"x\":1,\"y\":2}|[null,null,null]|{\"d\":\"1970-01-01T00:00:00.000Z\",\"t\":\"k:t\"}|9|{\"a\":1,\"c\":3}|{\"b\":2}|\"😀 \\ud800 \\\"q\\\" \\\\\"|{\"a\":1}|[[],{},[[]]]|plain|42",
        """
        const out = [];
        const text = '{"a":[1,null,-0,1.5e3,12345678901234567890,"\\\\u00e9\\\\n",{"__proto__":1,"b":2,"b":3}],"c":true}';
        for (let i = 0; i < 20; i++) JSON.parse(text);
        const value = JSON.parse(text);
        out.push(value.a.length, value.a[1], Object.is(value.a[2], -0), value.a[3], value.a[4], value.a[5].length);
        out.push(Object.getPrototypeOf(value.a[6]) === Object.prototype, value.a[6].__proto__, value.a[6].b, Object.keys(value.a[6]).join());
        for (const bad of ['01', '1.', '-', '[1,]', '{"a" 1}', '"\\\\x"', '1e', '"\\t"'])
          try { JSON.parse(bad); out.push('ok ' + bad); } catch (e) { out.push(e.name); }
        out.push(JSON.stringify(value));
        const holes = [1, , 3];
        const withGetter = {x: 1, get y() { return 2; }, z: undefined, f() {}, 2: 'two', s: Symbol('q')};
        out.push(JSON.stringify(holes), JSON.stringify(withGetter), JSON.stringify([undefined, () => 1, Symbol()]));
        out.push(JSON.stringify({d: new Date(0), t: {toJSON(k) { return 'k:' + k; }}}));
        out.push(JSON.stringify({a: 1, b: [1, {c: 2}]}, null, 2).split('\\n').length);
        out.push(JSON.stringify({a: 1, b: 2, c: 3}, (k, v) => k === 'b' ? undefined : v), JSON.stringify({a: 1, b: 2}, ['b']));
        out.push(JSON.stringify('😀 \\ud800 "q" \\\\'), JSON.stringify(Object.defineProperty({a: 1}, 'h', {value: 2})));
        out.push(JSON.stringify(JSON.parse('[[],{},[[]]]')), JSON.parse('"plain"'), JSON.parse(' 42 '));
        out.join('|');
        """);
  }

  // String reads and built-in calls from optimized code, with replaced prototype methods.
  @Test
  void stringPaths() {
    script(
        "4|97,55357,56832,98|8|128512|true|xD|S|14|a,S|<a>.<b>.|AB.AB.|a.b.|NaN|true|3|5|4|0|a",
        """
        const out = [];
        const text = 'a😀b';
        function codes(s) { let t = []; for (let i = 0; i < s.length; i++) t.push(s.charCodeAt(i)); return t.join(); }
        function chars(s) { let t = ''; for (let i = 0; i < s.length; i++) t += s.charAt(i) + '.'; return t; }
        for (let i = 0; i < 50; i++) { codes('abc'); chars('abc'); }
        out.push(text.length, codes(text), chars(text).length, text.codePointAt(1), text.slice(1, 3) === '😀');
        const prim = {[Symbol.toPrimitive](hint) { return hint === 'default' ? 'D' : hint === 'string' ? 'S' : 7; }};
        out.push('x' + prim, `${prim}`, prim * 2, ['a', prim].join());
        const original = String.prototype.charAt;
        String.prototype.charAt = function (i) { return '<' + original.call(this, i) + '>'; };
        out.push(chars('ab'));
        String.prototype.charAt = String.prototype.toUpperCase;
        out.push(chars('ab'));
        String.prototype.charAt = original;
        out.push(chars('ab'), 'abc'.charCodeAt(9), 'abc'.charAt(-1) === '', 'x'.repeat(3).split('').length);
        const parts = [];
        for (let i = 0; i < 5; i++) parts.push('item' + i);
        out.push(parts.join(',').split(',').length, 'a,b,,c'.split(',').length, ''.split('').length, 'ab'.split('', 1).join());
        out.join('|');
        """);
  }

  // One-argument host calls from optimized code pick the same overload, receiver, errors and
  // steps as the general call path.
  @Test
  void hostCalls() {
    each(
        mode -> {
          var module =
              NativeModule.builder()
                  .function("pick", 1, (ctx, args) -> "one:" + args.get(0))
                  .function("pick", 2, (ctx, args) -> "two:" + args.get(1))
                  .function("all", (ctx, args) -> args.size())
                  .function(
                      "fail",
                      1,
                      (ctx, args) -> {
                        throw new IllegalStateException("host");
                      })
                  .build();
          var realm = realm(mode).nativeGlobals(module).numericFunction("twice", x -> x * 2);
          Object result =
              realm.run(
                  Engine.compile(
                      """
                      const out = [];
                      function run(i) {
                        return pick(i) + ',' + pick(i, i + 1) + ',' + all(i) + ',' + twice(i)
                          + ',' + pick(...[i]) + ',' + Math.abs(-i) + ',' + 'abc'.charAt(i % 3);
                      }
                      for (let i = 0; i < 200; i++) run(i);
                      out.push(run(4));
                      try { fail(1); } catch (e) { out.push(e.name); }
                      try { pick(); } catch (e) { out.push(e.name); }
                      out.push(twice('3'), twice(), typeof all);
                      out.join('|');
                      """));
          assertThat(result)
              .isEqualTo("one:4.0,two:5.0,1,8,one:4.0,4,b|Error|TypeError|6|NaN|function");
          return result;
        });
    // Exhaustion lands on the same call in every mode.
    for (int budget = 3000; budget < 3040; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm = Realm.builder().stepCounting(level).budget(limit).execution(mode).build();
            realm.function("mark", (context, args) -> marks.add(args.get(0)));
            realm.run(
                Engine.compile(
                    "function spin() { for (let i = 0; ; i++) { mark(i); 'ab'.charAt(i % 2); } }"));
            fails("Cancelled", () -> realm.run(Engine.compile("spin()")));
            return marks;
          });
    }
  }

  // A read-only length stops every way of adding an index past it, and pop still deletes the
  // last element before it throws.
  @Test
  void readOnlyLength() {
    script(
        "TypeError|2|1-2|false|TypeError|2|false|undefined|9-2|TypeError|2|TypeError|9-2|TypeError|9-|TypeError|1|TypeError|TypeError|0|1|TypeError|0",
        """
        "use strict";
        const out = [];
        function attempt(f) { try { return String(f()); } catch (e) { return e.name; } }
        const fixed = [1, 2];
        Object.defineProperty(fixed, 'length', {writable: false});
        out.push(attempt(() => fixed.push(3)), fixed.length, fixed.join('-'), Object.hasOwn(fixed, 2));
        out.push(attempt(() => { fixed[5] = 1; }), fixed.length, Object.hasOwn(fixed, 5));
        out.push(attempt(() => { fixed[0] = 9; }), fixed.join('-'));
        out.push(attempt(() => Object.defineProperty(fixed, 2, {value: 1})), fixed.length);
        out.push(attempt(() => fixed.unshift(0)), fixed.join('-'));
        out.push(attempt(() => fixed.pop()), fixed.join('-'));
        const frozenLength = Object.freeze([1]);
        out.push(attempt(() => frozenLength.push(2)), frozenLength.length);
        const empty = [];
        Object.defineProperty(empty, 'length', {writable: false});
        out.push(attempt(() => empty.push()), attempt(() => empty.push(1)), empty.length, attempt(() => Array.prototype.concat.call(empty, [1]).length));
        out.push(attempt(() => Array.from.call(function () { return empty; }, [1])), empty.length);
        out.join('|');
        """);
  }

  // Generator bodies run optimized and resume after each yield, including a return or throw
  // part way through a loop and a guard that fails after resuming.
  @Test
  void generators() {
    script(
        "1333333000|89700|{\"value\":7,\"done\":true}|{\"done\":true}|closed@299|201|{\"value\":21900,\"done\":true}|{\"done\":true}|boom|{\"done\":true}|2495055|249505511|NaN|200|0,1,3,6,10",
        """
        const out = [];
        function* count(n) { let s = 0; for (let i = 0; i < n; i++) { s += i; yield s; } return s; }
        let total = 0;
        for (const v of count(2000)) total += v;
        out.push(total);
        // return mid-loop runs the finally once and finishes the generator
        function* guarded(log) { let i = 0; try { while (true) { yield i * 2; i++; } } finally { log.push('closed@' + i); } }
        const log = [];
        const g = guarded(log);
        let acc = 0;
        for (let k = 0; k < 300; k++) acc += g.next().value;
        out.push(acc, JSON.stringify(g.return(7)), JSON.stringify(g.next()), log.join());
        // throw mid-loop, caught inside the loop, then one that ends it
        function* catcher() { let n = 0; for (let i = 0; i < 1e6; i++) { try { n += yield i; } catch (e) { n += 1000; if (e === 'stop') return n; } } }
        const c = catcher(); c.next();
        for (let k = 0; k < 200; k++) c.next(k);
        out.push(c.throw('again').value);
        out.push(JSON.stringify(c.throw('stop')), JSON.stringify(c.next()));
        // an uncaught throw mid-loop ends the generator
        function* plain() { for (let i = 0; ; i++) yield i; }
        const p = plain(); for (let k = 0; k < 100; k++) p.next();
        try { p.throw(new Error('boom')); } catch (e) { out.push(e.message); }
        out.push(JSON.stringify(p.next()));
        // numbers for a while, then a string arrives through next()
        function* summing() { let s = 0; while (true) { const x = yield s; s = s + x * 1 + x; } }
        const sg = summing(); sg.next();
        for (let k = 0; k < 500; k++) sg.next(k);
        out.push(sg.next('5').value, sg.next(1).value);
        // a loop variable kept unboxed across the yield, then a guard fails after resuming
        function* scaled(list) { let t = 0; for (let i = 0; i < list.length; i++) { t = t + list[i] * 2; yield t; } }
        let last; for (const v of scaled(Array.from({length: 300}, (_, i) => i === 250 ? 'x' : i))) last = v;
        out.push(last);
        function* outer() { for (let i = 0; i < 50; i++) yield* count(3); }
        let d = 0; for (const v of outer()) d += v;
        out.push(d);
        const spread = [...count(5)];
        out.push(spread.join());
        out.join('|');
        """);
  }

  // Async functions resume after each await, and a rejected await lands in the catch block.
  @Test
  void asyncFunctions() {
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(
              Engine.compile(
                  """
        const out = [];
        async function add(a, b) { return a + b; }
        async function chain(n) { let s = 0; for (let i = 0; i < n; i++) s = await add(s, i); return s; }
        async function fails(i) { if (i % 7 === 3) throw new Error('bad' + i); return i; }
        async function guarded(n) {
          let ok = 0, bad = 0;
          for (let i = 0; i < n; i++) {
            try { ok += await fails(i); } catch (e) { bad += e.message.length; } finally { ok++; }
          }
          return ok + ':' + bad;
        }
        async function rejected() {
          let names = [];
          for (let i = 0; i < 20; i++) {
            try { await Promise.reject(new TypeError('no' + i)); names.push('unreached'); } catch (e) { names.push(e.message); }
          }
          return names.join();
        }
        async function early(log) { for (let i = 0; ; i++) { try { if (await i === 5) return i; } finally { log.push(i); } } }
        async function uncaught() { let i = 0; while (true) { await i; if (++i === 50) throw new RangeError('at ' + i); } }
        const log = [];
        Promise.all([chain(500), guarded(200), rejected(), early(log), uncaught().catch(e => e.message)])
          .then(v => { out.push(...v, log.join()); });
                  """));
          realm.drainJobs();
          Object result = realm.run(Engine.compile("out.join('|')"));
          assertThat(result)
              .isEqualTo(
                  "124750|17171:159|no0,no1,no2,no3,no4,no5,no6,no7,no8,no9,no10,no11,no12,no13,no14,no15,no16,no17,no18,no19|5|at 50|0,1,2,3,4,5");
          return result;
        });
  }

  // Catch and finally blocks inside optimized loops, including early return, break and continue
  // through finally, rethrow, and a throw from a directly called function.
  @Test
  void tryStatements() {
    script(
        "48985200|84|43|41|850|3500|3|80600|f5|54|closed61|TypeError|-124251last|NaN|12.5",
        """
        const out = [];
        function hot(n) { let s = 0; for (let i = 0; i < n; i++) { try { if (i % 100 === 99) throw i; s += i; } catch (e) { s -= e; } } return s; }
        out.push(hot(10000));
        function early(log) { for (let i = 0; i < 100; i++) { try { if (i === 42) return i * 2; } finally { log.push(i); } } return -1; }
        const log = []; out.push(early(log), log.length, log[41]);
        function breaks() {
          let s = 0;
          outer: for (let i = 0; i < 50; i++) {
            for (const x of [1, 2, 3]) {
              try { if (x === 2) continue outer; if (i === 40) break outer; s += x; } finally { s += 10; }
            }
          }
          return s;
        }
        out.push(breaks());
        function nested(n) {
          let r = 0;
          for (let i = 0; i < n; i++) {
            try { try { if (i & 1) throw new Error('odd'); r += 2; } finally { r += 1; } } catch (e) { r += e.message.length; }
          }
          return r;
        }
        out.push(nested(1000));
        function override() { for (let i = 0; ; i++) { try { return i; } finally { if (i < 3) continue; } } }
        out.push(override());
        function thrower(x) { if (x > 2) throw new RangeError('x' + x); return x; }
        function caller(n) { let t = 0; for (let i = 0; i < n; i++) { try { t += thrower(i % 5); } catch (e) { t += e.message.length * 100; } } return t; }
        for (let k = 0; k < 50; k++) caller(10);
        out.push(caller(1000));
        function finallyThrows() {
          try { for (let i = 0; i < 10; i++) { try { if (i === 5) throw 1; } finally { if (i === 5) throw 'f' + i; } } } catch (e) { return e; }
        }
        out.push(finallyThrows());
        let s2 = 0; for (const v of [1, 2, 3]) { for (const w of [4, 5]) s2 += v * w; }
        out.push(s2);
        const it = { [Symbol.iterator]() { let i = 0; return { next: () => ({ value: i++, done: i > 100 }), return: () => { out.push('closed' + i); return {}; } }; } };
        for (const v of it) if (v === 60) break;
        function catchNames() { const r = []; for (let i = 0; i < 300; i++) { try { null.x; } catch ({ name }) { if (i === 299) r.push(name); } } return r.join(); }
        out.push(catchNames());
        function rethrow(n) { let k = 0; try { for (let i = 0; i < n; i++) { try { if (i === n - 1) throw new Error('last'); k += i; } catch (e) { k = -k; throw e; } } } catch (e) { return k + e.message; } }
        out.push(rethrow(500));
        function sum(list) { let t = 0; try { for (let i = 0; i < list.length; i++) t = t + list[i] * 2; } finally { t += 0.5; } return t; }
        for (let k = 0; k < 100; k++) sum([1, 2, 3]);
        out.push(sum([1, 2, 'x', 4]), sum([1, 2, 3]));
        out.join('|');
        """);
    // Functions with try, for-of, generators and async functions keep their variables in
    // registers. A catch parameter hides a register of the same name only in its block.
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(
              Engine.compile(
                  """
        const out = [];
        function shadow() {
          let e = 5, r = [];
          for (let i = 0; i < 3; i++) { try { throw i; } catch (e) { r.push(e); e = 'x'; r.push(e); } }
          r.push(e);
          try { throw 1; } catch (e) { try { throw 2; } catch (e) { r.push(e); } r.push(e); }
          try { throw 3; } catch (e) { { let e = 9; r.push(e); } r.push(e); }
          try { throw 4; } catch (err) { r.push(e + err); }
          return r.join();
        }
        out.push(shadow());
        function patterns() {
          let r = 0;
          for (let i = 0; i < 100; i++) { try { throw {a: i, b: [i, 2]}; } catch ({a, b: [c, d]}) { r += a + c + d; } }
          return r;
        }
        out.push(patterns());
        function closures() {
          const fns = [];
          for (let i = 0; i < 3; i++) { try { throw i * 10; } catch (e) { fns.push(() => e + i); } }
          return fns.map(f => f()).join();
        }
        out.push(closures());
        function* params(a, b = a * 2, ...rest) { let t = a + b; for (const x of rest) t += yield x * t; return t; }
        const pg = params(1, undefined, 5, 6, 7);
        const seen = [pg.next().value, pg.next(1).value, pg.next(2).value, JSON.stringify(pg.next(3))];
        out.push(seen.join());
        function* args() { let t = 0; for (let i = 0; i < arguments.length; i++) t += yield arguments[i]; return t; }
        const ag = args(4, 5, 6); ag.next(); ag.next(1); ag.next(2); out.push(JSON.stringify(ag.next(3)));
        const arrow = async (n) => { let t = 0; for (let i = 0; i < n; i++) t += await i; return t; };
        let arrowResult; arrow(10).then(v => { arrowResult = v; });
        function forOf(list) { let t = 0; for (const [k, v] of list) { if (k === 'stop') break; t += v; } return t; }
        out.push(forOf([['a', 1], ['b', 2], ['stop', 3], ['c', 4]]));
        function letLoop() { const fs = []; for (const x of [1, 2, 3]) { let y = x * 2; fs.push(() => x + y); } return fs.map(f => f()).join(); }
        out.push(letLoop());
        function tdz() { try { x; } catch (e) { return e.name; } let x = 1; }
        out.push(tdz());
        function constCatch() { const c = 1; try { c = 2; } catch (e) { return e.name + c; } }
        out.push(constCatch());
        function finallyValue() { let v = 'a'; try { v += 'b'; return v; } finally { v += 'c'; } }
        out.push(finallyValue());
        function catchVar() { try { throw 'z'; } catch (e) { var hoisted = e; } return hoisted; }
        out.push(catchVar());
                  """));
          realm.drainJobs();
          Object result = realm.run(Engine.compile("out.push(arrowResult); out.join('|')"));
          assertThat(result)
              .isEqualTo(
                  "0,x,1,x,2,x,5,2,1,9,3,9|10100|0,11,22|15,24,42,{\"value\":9,\"done\":true}|{\"value\":6,\"done\":true}|3|3,6,9|ReferenceError|TypeError1|ab|z|45");
          return result;
        });
  }

  // The bodies of generators, async functions and functions with try run in the optimizing tier
  // rather than baseline.
  @Test
  void suspendingCode() {
    String source =
        """
        function* numbers(n) { for (let i = 0; i < n; i++) yield i * 2; }
        async function waits(n) { let t = 0; for (let i = 0; i < n; i++) t += await i; return t; }
        function guarded(n) { let t = 0; for (let i = 0; i < n; i++) { try { t += i; } finally { t++; } } return t; }
        """;
    for (String run : List.of("[...numbers(50)].length", "waits(20)", "guarded(50)"))
      each(
          mode -> {
            var realm = realm(mode);
            realm.run(Engine.compile(source));
            long before = realm.diagnostics().get("optimizedRuns");
            Object result = realm.run(Engine.compile(run));
            realm.drainJobs();
            assertThat(realm.diagnostics().get("optimizedRuns") > before)
                .isEqualTo(mode != ExecutionMode.BASELINE);
            assertThat(realm.diagnostics().get("optimizedExits")).isEqualTo(0L);
            return result instanceof Double ? result : "promise";
          });
  }

  // Exhaustion and interrupts stop at the same instruction whether the generator is running or
  // suspended, and the cleanup reserve runs the same finally blocks with the same values.
  @Test
  void suspendedStops() {
    String source =
        """
        function* gen() {
          let x = 0;
          try { for (let i = 0; ; i++) { x = (x * 3 + 1) % 11; yield x; } } finally { mark(-1, x); }
        }
        function work() {
          const it = gen();
          try { for (let i = 0; ; i++) { const v = it.next().value; if (v > 5) mark(i, v); } }
          finally { mark(-2, 0); it.return(); }
        }
        """;
    int[] cleaned = {0};
    for (int reserve : new int[] {0, 400})
      for (int budget = 3000; budget < 3040; budget++) {
        int limit = budget;
        var marks =
            each(
                mode -> {
                  var seen = new ArrayList<Object>();
                  var builder = Realm.builder().execution(mode);
                  var realm =
                      (reserve == 0
                              ? builder.stepCounting(level).budget(limit)
                              : builder.budget(limit, reserve))
                          .build();
                  realm.function(
                      "mark", (context, args) -> seen.add(args.get(0) + ":" + args.get(1)));
                  realm.run(Engine.compile(source));
                  fails("Cancelled", () -> realm.run(Engine.compile("work()")));
                  return seen;
                });
        if (marks.getFirst().toString().contains("-1.0:")) cleaned[0]++;
      }
    assertThat(cleaned[0] > 0).isTrue();
    each(
        mode -> {
          var polls = new AtomicInteger();
          var seen = new ArrayList<Object>();
          var realm =
              Realm.builder()
                  .execution(mode)
                  .interruptWhen(() -> polls.incrementAndGet() >= 4)
                  .build();
          realm.function("mark", (context, args) -> seen.add(args.get(0) + ":" + args.get(1)));
          realm.run(
              Engine.compile(
                  source.replace("if (v > 5) mark(i, v)", "if (i % 5000 === 0) mark(i, v)")));
          fails("Aborted", () -> realm.run(Engine.compile("work()")));
          return List.of(polls.get(), seen);
        });
    each(
        mode -> {
          var polls = new AtomicInteger();
          var seen = new ArrayList<Object>();
          var realm =
              Realm.builder()
                  .execution(mode)
                  .interruptWhen(() -> polls.incrementAndGet() >= 6)
                  .build();
          realm.function("mark", (context, args) -> seen.add(args.get(0) + ":" + args.get(1)));
          realm.run(
              Engine.compile(
                  """
                  async function spin() {
                    let n = 0;
                    try {
                      for (let i = 0; ; i++) { n = (n + await i) % 97; if (i % 500 === 0) mark(i, n); }
                    } finally { mark(-1, n); }
                  }
                  spin();
                  """));
          fails("Aborted", realm::drainJobs);
          return List.of(polls.get(), seen);
        });
  }

  // Generator and async bodies keep their variables in registers like plain functions, but the
  // shortcuts for plain functions (frameless calls, array callbacks, comparators, string tests)
  // must
  // still call them as generators and async functions.
  @Test
  void notPlainFunctions() {
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(
              Engine.compile(
                  """
                  const out = [];
                  function* g() { return 23; }
                  async function twice(x) { return x * 2; }
                  let kinds = new Set();
                  for (let i = 0; i < 100; i++) { kinds.add(typeof g().next); kinds.add(twice(i) instanceof Promise); }
                  out.push(JSON.stringify(g().next()), [...kinds].join());
                  const mapped = [1, 2, 3].map(async x => x * 2);
                  out.push(mapped.every(p => p instanceof Promise));
                  out.push([1, 2].map(function* (x) { yield x; }).map(it => it.next().value).join());
                  let sorted;
                  for (let i = 0; i < 100; i++) sorted = [3, 1, 2].sort(async (x, y) => x - y);
                  out.push(sorted.join());
                  let kept;
                  for (let i = 0; i < 100; i++) kept = ['ab', 'b', 'ac'].filter(async s => s.startsWith('a'));
                  out.push(kept.join());
                  let reduced;
                  for (let i = 0; i < 100; i++) reduced = [1, 2, 3].reduce(async (a, b) => (await a) + b, 0);
                  reduced.then(v => out.push(v));
                  Promise.all(mapped).then(v => out.push(v.join()));
                  """));
          realm.drainJobs();
          Object result = realm.run(Engine.compile("out.join('|')"));
          assertThat(result)
              .isEqualTo(
                  "{\"value\":23,\"done\":true}|function,true|true|1,2|3,1,2|ab,b,ac|2,4,6|6");
          return result;
        });
  }

  private static void frameless(ExecutionMode mode, Realm realm) {
    assertThat(realm.diagnostics().get("framelessCalls") > 0)
        .isEqualTo(mode != ExecutionMode.BASELINE);
  }

  // Runs a script that warms itself up, and checks its calls ran without frames.
  private static void recursion(String expected, String source) {
    each(
        mode -> {
          var realm = realm(mode);
          Object result = realm.run(Engine.compile(source));
          assertThat(result).isEqualTo(expected);
          frameless(mode, realm);
          return result;
        });
  }

  // Calls between optimized functions keep objects and strings in JVM locals as well as numbers.
  @Test
  void framelessRecursion() {
    recursion(
        "316:63:63:<<-n1->n2<-n1->>",
        """
        function make(d) { return d === 0 ? null : { v: 'n' + d, l: make(d - 1), r: make(d - 1) }; }
        function show(n) { return n === null ? '-' : '<' + show(n.l) + n.v + show(n.r) + '>'; }
        function count(n) { return n === null ? 0 : 1 + count(n.l) + count(n.r); }
        function names(n, out) { if (n !== null) { names(n.l, out); out.push(n.v); names(n.r, out); } return out; }
        var t = make(6), last;
        for (var i = 0; i < 200; i++) last = show(t).length + ':' + count(t) + ':' + names(t, []).length;
        last + ':' + show(make(2));
        """);
    // Computed keys, characters, array elements, missing and extra arguments.
    recursion(
        "two|8|desserts|10.5|ab1|xundefined|done|321",
        """
        function pick(o, k, n) { return n === 0 ? o[k] : pick(o, k, n - 1); }
        function chars(s, i) { return i === s.length ? '' : chars(s, i + 1) + s[i]; }
        function total(a, i) { return i === a.length ? 0 : a[i] + total(a, i + 1); }
        function args(a, b, c) { return a === 0 ? String(b) + String(c) : args(a - 1, b); }
        function extra(a) { return a === 0 ? 'done' : extra(a - 1, order.push(a)); }
        var order = [], out = [];
        for (var i = 0; i < 200; i++) {
          order.length = 0;
          out = [pick({a: 1, b: 'two'}, 'b', 5), pick([7, 8, 9], 1, 5), chars('stressed', 0), total([1, 2, 3, 4.5], 0),
                 total(['a', 'b', 1], 0), args(3, 'x', 'y'), extra(3), order.join('')];
        }
        out.join('|');
        """);
    // A read the cache cannot answer gets a frame part way through the call.
    recursion(
        "aGc|xP|TypeError|1|abc",
        """
        function walk(n) { return n === null ? '' : n.name + walk(n.next); }
        var calls = 0;
        var plain = { name: 'a', next: { name: 'b', next: { name: 'c', next: null } } };
        for (var i = 0; i < 200; i++) walk(plain);
        var tricky = { name: 'a', next: { get name() { calls++; return 'G'; }, next: { name: 'c', next: null } } };
        var proto = Object.create({ name: 'P', next: null });
        var a = walk(tricky), b = walk({ name: 'x', next: proto }), c;
        try { c = walk({ name: 'y', next: undefined }); } catch (e) { c = e.constructor.name; }
        [a, b, c, calls, walk(plain)].join('|');
        """);
    // The callee is looked up on every call.
    recursion(
        "z12345|zz12345|new1.3|TypeError|strict1",
        """
        "use strict";
        function leaf(n) { return n; }
        function rec(n) { return n === 0 ? leaf('z') : rec(n - 1) + n; }
        var out = [];
        for (var i = 0; i < 200; i++) rec(5);
        out.push(rec(5));
        leaf = function (n) { return n + n; };
        out.push(rec(5));
        var old = rec;
        rec = function (n) { return n === 0 ? 'new' : old(n - 1) + '.'; };
        out.push(old(3));
        rec = old; leaf = 7;
        try { rec(2); } catch (e) { out.push(e.constructor.name); }
        leaf = function () { return this === undefined ? 'strict' : 'sloppy'; };
        out.push(rec(1));
        out.join('|');
        """);
    // A throw passes through calls that have no frame to a catch several levels up, and a try
    // part way down the recursion catches what its frameless callees throw.
    recursion(
        "bottom0|bottom1|bottom9|c4bottom....|c8bottom|c1bottom.......|f0f1f9",
        """
        var log = [];
        function fall(n) { if (n === 0) throw new RangeError('bottom'); return fall(n - 1) + 1; }
        function guard(n) { try { return fall(n); } catch (e) { return e.message + n; } finally { log.push('f' + n); } }
        function mid(n, at) { if (n === at) { try { return mid(n - 1, at) + 'u'; } catch (e) { return 'c' + n + e.message; } } return n === 0 ? fall(3) : mid(n - 1, at) + '.'; }
        var out = [];
        for (var i = 0; i < 200; i++) { log.length = 0; out = [guard(0), guard(1), guard(9), mid(8, 4), mid(8, 8), mid(8, 1)]; }
        out.join('|') + '|' + log.join('');
        """);
    // Deeper than the JVM calls go: every frameless caller gets a frame for the trampoline.
    recursion(
        "1500:1500",
        """
        function link(n) { return n === 0 ? null : { next: link(n - 1), tag: 't' }; }
        function len(l) { return l === null ? 0 : 1 + len(l.next); }
        function tags(l) { return l === null ? '' : l.tag + tags(l.next); }
        var l = link(1500), out;
        for (var i = 0; i < 80; i++) out = len(l) + ':' + tags(l).length;
        out;
        """);
    // A guard that fails deep in the recursion, on a property, an argument and a result.
    each(
        mode -> {
          var realm = realm(mode);
          Object result =
              realm.run(
                  Engine.compile(
                      """
                  function sum(n) { return n === null ? 0 : n.v + sum(n.l) + sum(n.r); }
                  function make(d, odd) { return d === 0 ? null : { v: d === odd ? 'x' : d, l: make(d - 1, odd), r: make(d - 1, 0) }; }
                  function scale(x, n) { return n === 0 ? x : scale(x, n - 1) * 2; }
                  var out = [], t = make(7, 0);
                  for (var i = 0; i < 200; i++) { sum(t); scale(1.5, 6); }
                  out.push(sum(t), sum(make(7, 2)), sum(t), scale(1.5, 6), scale('3', 6), scale({ valueOf: function () { return 2; } }, 3), scale(undefined, 2), scale(1.5, 6));
                  out.join('|');
                  """));
          assertThat(result).isEqualTo("247|76543x114112657120|247|96|192|16|NaN|96");
          frameless(mode, realm);
          deoptimized(mode, realm);
          return result;
        });
  }

  // A call without a frame is in every stack a call with one would be in, at the same position.
  @Test
  void framelessStacks() {
    // Strict, as only strict code has tail calls.
    String source =
        """
        'use strict';
        function down(n, what) {
          if (n === 0) return what === 'here' ? here() : what === 'throw' ? fail() : new Error('made').stack;
          return down(n - 1, what) + '';
        }
        function fail() { throw new TypeError('thrown'); }
        function top(n, what) { return down(n, what) + ''; }
        """;
    var captured =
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
                    return "seen";
                  });
              realm.run(Engine.compile(source, "frames.js"));
              Object top = realm.run(Engine.compile("top"));
              for (int i = 0; i < 100; i++)
                assertThat(realm.call(top, 3, "here")).isEqualTo("seen");
              traces.clear();
              realm.call(top, 5, "here");
              assertThatThrownBy(() -> realm.call(top, 5, "throw"))
                  .isInstanceOfSatisfying(JsException.class, e -> traces.add(e.frames()));
              traces.add(realm.call(top, 5, "stack"));
              // More callers than a trace keeps.
              realm.call(top, 60, "here");
              frameless(mode, realm);
              return traces;
            });
    // Six activations of down and one of top, or fail in place of the last down, then the cap.
    var traces = captured.getFirst();
    assertThat(traces.size()).isEqualTo(4);
    assertThat(((List<?>) traces.get(0)).size()).isEqualTo(7);
    assertThat(((List<?>) traces.get(1)).size()).isEqualTo(7);
    assertThat(((List<?>) traces.get(3)).size()).isEqualTo(32);
    // Without stack capture the stack of an error is its heading only.
    var named =
        each(
            mode -> {
              var realm = realm(mode);
              realm.run(Engine.compile(source));
              Object top = realm.run(Engine.compile("top"));
              for (int i = 0; i < 100; i++) realm.call(top, 3, "stack");
              frameless(mode, realm);
              return realm.call(top, 4, "stack");
            });
    assertThat(named.getFirst()).isEqualTo("Error: made");
  }

  // Each kind of call path gives the same trace in each mode: a tail call, a function that needs
  // a frame part way, a callback of a built-in and of a getter, a generator, a typed entry, and
  // more callers than a trace keeps.
  @Test
  void callPathTraces() {
    String source =
        """
        'use strict';
        function leaf(n, what) {
          if (what === 'here') return here();
          if (what === 'throw') return null[n];
          if (what === 'error') return new Error('made ' + n).stack;
          return n;
        }
        function tail(n, what) { return leaf(n, what); }
        function guarded(n, what) { try { return leaf(n, what) + ''; } finally { n++; } }
        function closes(n, what) { var k = n; var f = () => k; k = leaf(n, what); return f() + ''; }
        function mapped(n, what) { return [n].map(function each(x) { return leaf(x, what); })[0] + ''; }
        function getter(n, what) { var o = { get g() { return leaf(n, what); } }; return o.g + ''; }
        function* gen(n, what) { yield leaf(n, what); }
        function generated(n, what) { return gen(n, what).next().value + ''; }
        function typed(x, y, what) { return what === 'num' ? x * y : leaf(x + y, what) + ''; }
        function viaTyped(n, what) { return typed(n, 2, what) + typed(n, 3, 'num'); }
        function down(k, f, n, what) { return k === 0 ? f(n, what) : down(k - 1, f, n, what) + ''; }
        var routes = [tail, guarded, closes, mapped, getter, generated, viaTyped];
        function warm() { for (var r = 0; r < routes.length; r++) down(2, routes[r], r, 'none'); }
        """;
    each(
        mode -> {
          var traces = new ArrayList<Object>();
          var realm =
              Realm.builder()
                  .stepCounting(level)
                  .budget(100_000_000)
                  .execution(mode)
                  .captureStack()
                  .build();
          realm.function(
              "here",
              (context, args) -> {
                traces.add(context.stackTrace());
                return "seen";
              });
          realm.run(Engine.compile(source, "paths.js"));
          Object warm = realm.run(Engine.compile("warm"));
          Object down = realm.run(Engine.compile("down"));
          Object routes = realm.run(Engine.compile("routes"));
          for (int i = 0; i < 150; i++) realm.call(warm);
          for (int route = 0; route < 7; route++) {
            Object f = realm.run(Engine.compile("routes[" + route + "]"));
            for (int k : new int[] {1, 40}) {
              traces.add(realm.call(down, k, f, route, "here"));
              traces.add(realm.call(down, k, f, route, "error"));
              int depth = k;
              assertThatThrownBy(() -> realm.call(down, depth, f, 1, "throw"))
                  .isInstanceOfSatisfying(JsException.class, e -> traces.add(e.frames()));
            }
          }
          assertThat(routes).isNotNull();
          return traces;
        });
  }

  // A script recurses until the RangeError and catches it there. It sees the error at the same
  // depth in each mode, also on a thread with a small stack.
  @Test
  void recursionLimitPoint() {
    String source =
        """
        function deepest(n) { try { return deepest(n + 1); } catch (e) { return n; } }
        function strict(n) { 'use strict'; try { return strict(n + 1) + 0; } catch (e) { return n; } }
        function warm(n) { return n === 0 ? 0 : 1 + warm(n - 1); }
        for (var i = 0; i < 200; i++) warm(20);
        """;
    each(
        mode -> {
          var outcome = new ArrayList<Object>();
          var worker =
              new Thread(
                  null,
                  () -> {
                    var realm = realm(mode);
                    realm.run(Engine.compile(source));
                    outcome.add(realm.run(Engine.compile("deepest(0)")));
                    outcome.add(realm.run(Engine.compile("strict(0)")));
                    outcome.add(realm.run(Engine.compile("deepest(0) + strict(0)")));
                  },
                  "limit",
                  512 * 1024);
          worker.start();
          try {
            worker.join();
          } catch (InterruptedException e) {
            throw new AssertionError(e);
          }
          assertThat(outcome.size()).isEqualTo(3);
          return outcome;
        });
  }

  // Steps and the host's interrupt polls are those of the same calls made with frames: a stop
  // lands on the same instruction of the same activation in every mode.
  @Test
  void framelessStops() {
    String source =
        """
        function grow(n) { return n === 0 ? null : { next: grow(n - 1), v: n }; }
        var list = grow(30);
        function size(l) { return l === null ? 0 : 1 + size(l.next); }
        function text(l) { return l === null ? '' : text(l.next) + l.v; }
        function guarded(l) { try { return l === null ? 0 : 1 + inner(l.next); } finally { mark(-1, l === null ? 0 : l.v); } }
        function inner(l) { return l === null ? 0 : 1 + guarded(l.next); }
        function work() { let r = 0; for (let i = 0; ; i++) { r = r + size(list) + text(list).length; mark(i, r); } }
        function careful() { let r = 0; for (let i = 0; ; i++) { r = r + guarded(list) + size(list); mark(i, r); } }
        for (let i = 0; i < 150; i++) { size(list); text(list); }
        """;
    boolean[] inside = {false};
    for (int budget = 400_000; budget < 400_060; budget++) {
      int limit = budget;
      var stops =
          each(
              mode -> {
                var marks = new ArrayList<Object>();
                // With a cleanup reserve the stop records where it happened.
                var realm =
                    Realm.builder()
                        .stepCounting(level)
                        .budget(limit, 5)
                        .execution(mode)
                        .captureStack()
                        .build();
                realm.function(
                    "mark", (context, args) -> marks.add(args.get(0) + ":" + args.get(1)));
                realm.run(Engine.compile(source, "stops.js"));
                frameless(mode, realm);
                assertThatThrownBy(() -> realm.run(Engine.compile("work()")))
                    .isInstanceOfSatisfying(
                        JsException.class,
                        e -> {
                          assertThat(e.kind().jsName()).isEqualTo("Cancelled");
                          marks.add(e.frames());
                        });
                return marks;
              });
      if (((List<?>) stops.getFirst().getLast()).size() > 4) inside[0] = true;
    }
    // Some budget became empty several calls down.
    assertThat(inside[0]).isTrue();
    // The cleanup reserve runs the finally blocks of the frames between the frameless calls.
    int[] cleaned = {0};
    for (int budget = 400_000; budget < 400_040; budget++) {
      int limit = budget;
      var stops =
          each(
              mode -> {
                var marks = new ArrayList<Object>();
                var realm =
                    Realm.builder().stepCounting(level).budget(limit, 300).execution(mode).build();
                realm.function(
                    "mark", (context, args) -> marks.add(args.get(0) + ":" + args.get(1)));
                realm.run(Engine.compile(source));
                frameless(mode, realm);
                fails("Cancelled", () -> realm.run(Engine.compile("careful()")));
                return marks;
              });
      if (stops.getFirst().getLast().toString().startsWith("-1")) cleaned[0]++;
    }
    assertThat(cleaned[0] > 0).isTrue();
    // The host's predicate is asked at the same steps.
    for (int after : new int[] {3, 4, 9}) {
      each(
          mode -> {
            var polls = new AtomicInteger();
            boolean[] armed = {false};
            var marks = new ArrayList<Object>();
            var realm =
                Realm.builder()
                    .execution(mode)
                    .interruptWhen(() -> armed[0] && polls.incrementAndGet() >= after)
                    .build();
            realm.function("mark", (context, args) -> marks.add(args.get(0) + ":" + args.get(1)));
            realm.run(Engine.compile(source, "stops.js"));
            armed[0] = true;
            assertThatThrownBy(() -> realm.run(Engine.compile("work()")))
                .isInstanceOfSatisfying(
                    JsException.class,
                    e -> {
                      assertThat(e.kind().jsName()).isEqualTo("Aborted");
                      marks.add(e.frames());
                    });
            marks.add(polls.get());
            return marks;
          });
    }
    // An interrupted thread stops before the next call, wherever that is.
    for (int at : new int[] {1, 2, 5}) {
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm =
                Realm.builder().stepCounting(level).budget(10_000_000).execution(mode).build();
            realm.function(
                "mark",
                (context, args) -> {
                  marks.add(args.get(0) + ":" + args.get(1));
                  if (marks.size() == at) Thread.currentThread().interrupt();
                  return null;
                });
            realm.run(Engine.compile(source));
            try {
              realm.run(Engine.compile("work()"));
              throw new AssertionError("Missing stop");
            } catch (JsException e) {
              marks.add(e.kind().jsName());
            } finally {
              assertThat(Thread.interrupted()).isTrue();
            }
            return marks;
          });
    }
    // Code without a frame looks for an interrupt as it enters a function or goes round a loop,
    // so nothing is called after one. A thread already interrupted on entry runs nothing.
    String spinning =
        """
        var o = { v: 1 };
        function down(n) { mark(n); return n === 0 ? 0 : 1 + down(n - 1); }
        function loop() { for (let i = 0; ; i++) mark(i); }
        function recurse() { for (;;) down(20); }
        function spin(limit) { var s = 0; for (var i = 0; i !== limit; i++) s += o.v; return s; }
        function quiet(limit) { return spin(limit) + 1; }
        for (let i = 0; i < 150; i++) { down(20); quiet(10); }
        """;
    for (String entry : new String[] {"loop()", "recurse()"}) {
      for (int at : new int[] {0, 1, 500, 9000}) {
        var after =
            each(
                mode -> {
                  int[] seen = {0, 0};
                  boolean[] armed = {false};
                  var realm =
                      Realm.builder()
                          .stepCounting(level)
                          .budget(10_000_000)
                          .execution(mode)
                          .build();
                  realm.function(
                      "mark",
                      (context, args) -> {
                        if (!armed[0]) return null;
                        if (seen[0]++ == at) Thread.currentThread().interrupt();
                        else if (seen[0] > at) seen[1]++;
                        return null;
                      });
                  realm.run(Engine.compile(spinning));
                  frameless(mode, realm);
                  armed[0] = true;
                  if (at == 0) Thread.currentThread().interrupt();
                  try {
                    realm.run(Engine.compile(entry));
                    throw new AssertionError("Missing stop");
                  } catch (JsException e) {
                    assertThat(e.kind().jsName()).isEqualTo("Cancelled");
                  } finally {
                    assertThat(Thread.interrupted()).isTrue();
                  }
                  return seen[1];
                });
        assertThat(after.getFirst()).isEqualTo(0);
      }
    }
    // A loop that calls nothing is stopped too, with far more budget than it could use.
    for (var mode : ExecutionMode.values()) {
      var realm = Realm.builder().budget(Long.MAX_VALUE / 2).execution(mode).build();
      realm.function("mark", (context, args) -> null);
      realm.run(Engine.compile(spinning));
      frameless(mode, realm);
      Thread runner = Thread.currentThread();
      Thread stopper =
          new Thread(
              () -> {
                try {
                  Thread.sleep(100);
                } catch (InterruptedException e) {
                  return;
                }
                runner.interrupt();
              });
      stopper.start();
      try {
        realm.run(Engine.compile("quiet(-1)"));
        throw new AssertionError("Missing stop");
      } catch (JsException e) {
        assertThat(e.kind().jsName()).isEqualTo("Cancelled");
      } finally {
        assertThat(Thread.interrupted()).isTrue();
      }
    }
  }

  // Numbers pass between frameless calls as doubles. Anything else a call is given or returns
  // takes the boxed way, and the NaN that marks it is still an ordinary NaN to a script.
  @Test
  void framelessNumbers() {
    recursion(
        "610|40|7|NaN|-Infinity|-Infinity|8|1536|2|1.5625|1.5|8|number2|text|null|undefined|1|13|true|3000|a111|7|16|a|4|NaN|number|NaN|undefined|2|260.5|-3|55|numberNaN",
        """
        function fib(n) { return n < 2 ? n : fib(n - 1) + fib(n - 2); }
        function down(n) { return n === 0 ? 0 : 1 + down(n - 1); }
        function odd(n, what) { return n === 0 ? what : odd(n - 1, what); }
        function nan(n) { return n === 0 ? 0 / 0 : nan(n - 1) + 1; }
        function zero(n) { return n === 0 ? -0 : zero(n - 1); }
        function inf(n) { return n === 0 ? 1 / 0 : -inf(n - 1); }
        function mixed(o, n) { return n < 1 ? o.v : mixed(o, n - 1) + 1; }
        function scale(x, k) { return k === 0 ? x : scale(x * 2, k - 1); }
        function pick(n, a, b) { return n === 0 ? a : pick(n - 1, b, a); }
        function half(n) { return n < 1 ? n : half(n / 2) + 0.25; }
        var dv = new DataView(new ArrayBuffer(8));
        dv.setBigUint64(0, 0x7ff8000070617373n);
        var odd1 = dv.getFloat64(0);
        function carry(x, n) { return n === 0 ? x : carry(x, n - 1); }
        function sum(x, n) { return n === 0 ? x : sum(x, n - 1) + x; }
        function keep(x, n) { return n === 0 ? x * 1 : keep(x, n - 1) * 1; }
        function probe(x) { var r = keep(x, 3); return typeof r + String(r); }
        var out;
        for (var i = 0; i < 200; i++)
          out = [fib(15), down(40), odd(5, 7), nan(3), 1 / zero(4), inf(3), mixed({ v: 2 }, 6), scale(1.5, 10), pick(3, 1, 2), half(9), carry(1.5, 3), sum(2, 3), probe(2)];
        out.push(odd(5, 'text'), odd(4, null), String(odd(3)), odd(2, { v: 1 }).v, fib('7'), fib(true), down(3000), mixed({ v: 'a' }, 3), mixed({ get v() { return 5; } }, 2),
          scale("2", 3), pick(2, 'a', 4), pick(3, 'a', 4), carry(odd1, 5), typeof carry(odd1, 5), sum(odd1, 4), carry(undefined, 3), carry(1n, 2) + 1n, fib(12.5), fib(-3), fib(10), probe(odd1));
        out.map(String).join('|');
        """);
    // A budget becomes empty at the same step of the same call, with numbers passed either way.
    String source =
        """
        function fib(n) { return n < 2 ? n : fib(n - 1) + fib(n - 2); }
        function scale(x, k) { return k === 0 ? x : scale(x * 1.5, k - 1); }
        function work() { for (let i = 0; ; i++) mark(i, fib(12) + scale(i, 9)); }
        for (let i = 0; i < 150; i++) { fib(8); scale(i, 4); }
        """;
    boolean[] inside = {false};
    for (int budget = 300_000; budget < 300_040; budget++) {
      int limit = budget;
      var stops =
          each(
              mode -> {
                var marks = new ArrayList<Object>();
                var realm =
                    Realm.builder()
                        .stepCounting(level)
                        .budget(limit, 5)
                        .execution(mode)
                        .captureStack()
                        .build();
                realm.function(
                    "mark", (context, args) -> marks.add(args.get(0) + ":" + args.get(1)));
                realm.run(Engine.compile(source, "numbers.js"));
                frameless(mode, realm);
                assertThatThrownBy(() -> realm.run(Engine.compile("work()")))
                    .isInstanceOfSatisfying(
                        JsException.class,
                        e -> {
                          assertThat(e.kind().jsName()).isEqualTo("Cancelled");
                          marks.add(e.frames());
                        });
                return marks;
              });
      if (((List<?>) stops.getFirst().getLast()).size() > 4) inside[0] = true;
    }
    assertThat(inside[0]).isTrue();
  }

  // Instructions the frameless code leaves to a frame: scopes, closures, loops that call, and
  // callees that suspend. Methods, inherited properties, writes and built-ins it does itself,
  // until a proxy, an accessor or a frozen object needs the full operation.
  @Test
  void framelessHandovers() {
    // The same instructions, but an arrow function's receiver is not the call's.
    recursion(
        "true|true",
        """
        "use strict";
        function plain() { return this; }
        var o = { m: function () { return () => this; } };
        var arrow = o.m(), out;
        function both() { return (plain() === undefined) + '|' + (arrow() === o); }
        for (var i = 0; i < 200; i++) out = both();
        out;
        """);
    recursion(
        "57|31|200|30|1-2-3|oldoldold|desserts|number|21|97,98,99|9|p|kind|G|TypeError|3|kind,set2,set1|oldoldold",
        """
        "use strict";
        class Node {
          constructor(v, l, r) { this.v = v; this.l = l; this.r = r; this.seen = 0; }
          sum() { return this.v + (this.l === null ? 0 : this.l.sum()) + (this.r === null ? 0 : this.r.sum()); }
          visit(out) { this.seen = this.seen + 1; out.push(this.v); if (this.l !== null) this.l.visit(out); if (this.r !== null) this.r.visit(out); return out; }
          get twice() { return this.v * 2; }
          doubled() { return this.twice + (this.l === null ? 0 : this.l.doubled()); }
        }
        function build(d) { return d === 0 ? null : new Node(d, build(d - 1), build(d - 1)); }
        function Old(v, next) { this.v = v; this.next = next; }
        Old.prototype.join = function (sep) { return this.next === null ? '' + this.v : this.v + sep + this.next.join(sep); };
        Old.prototype.kind = 'old';
        function kinds(o) { return o === null ? '' : o.kind + kinds(o.next); }
        String.prototype.rev = function () { return this.length < 2 ? '' + this : this.slice(1).rev() + this[0]; };
        Number.prototype.down = function () { return this <= 0 ? typeof this : (this - 1).down(); };
        function memo(n, cache) { if (cache.n === n) return cache.v; cache.n = n; cache.v = n < 2 ? n : memo(n - 1, cache) + n; return cache.v; }
        function codes(s, i, out) { if (i === s.length) return out; out.push(s.charCodeAt(i)); return codes(s, i + 1, out); }
        function maxOf(a, i) { return i === a.length ? -Infinity : Math.max(a[i], maxOf(a, i + 1)); }
        var tree = build(5), list = new Old(1, new Old(2, new Old(3, null))), out;
        for (var i = 0; i < 200; i++)
          out = [tree.sum(), tree.visit([]).length, tree.seen, tree.doubled(), list.join('-'), kinds(list), 'stressed'.rev(), (3).down(),
                 memo(6, { n: -1, v: 0 }), codes('abc', 0, []).join(), maxOf([3, 9, 4], 0)];
        var trap = [];
        var proxied = Object.create(new Proxy({ kind: 'p' }, { get(t, k) { trap.push(String(k)); return t[k]; } }));
        proxied.next = null;
        var frozen = Object.freeze({ n: -1, v: 0 });
        var late = new Old(9, null);
        Object.defineProperty(late, 'kind', { get() { return 'G'; } });
        var writes;
        try { memo(3, frozen); } catch (e) { writes = e.constructor.name; }
        var setter = { set n(x) { trap.push('set' + x); }, get n() { return -1; }, v: 0 };
        out.push(kinds(proxied), trap.join(), kinds(late), writes, memo(2, setter), trap.join(), kinds(list));
        out.join('|');
        """);
    recursion(
        "6|c3c2c1|o.o.o.|6|3,2,1|10|g2g1g0|25",
        """
        function counter(n) { let seen = 0; const bump = () => ++seen; if (n === 0) return 0; bump(); return seen + counter(n - 1) + 1; }
        function closing(n) { return n === 0 ? '' : (() => 'c' + n)() + closing(n - 1); }
        var o = { tag: 'o', path(n) { return n === 0 ? '' : this.tag + '.' + this.path(n - 1); } };
        var sink = { total: 0 };
        function writes(n) { if (n === 0) return sink.total; sink.total = sink.total + n; return writes(n - 1); }
        function pushes(n, out) { if (n === 0) return out; out.push(n); return pushes(n - 1, out); }
        function loops(n) { if (n === 0) return 0; let t = 0; for (let i = 0; i < n; i++) t = t + 1; return t + loops(n - 1); }
        function* gen(n) { yield 'g' + n; if (n > 0) yield* gen(n - 1); }
        function drain(n) { return n === 0 ? 0 : [...gen(1)].length + n + drain(n - 1); }
        var out;
        for (var i = 0; i < 200; i++) {
          sink.total = 0;
          out = [counter(3), closing(3), o.path(3), writes(3), pushes(3, []).join(), loops(4), [...gen(2)].join(''), drain(5)];
        }
        out.join('|');
        """);
  }

  // Separate methods of the generated class hold what frameless code does when a guess fails.
  // They deoptimize, hand over to a frame, adopt a suspended callee, run a built-in that the site
  // calls itself, or hold the last block, which also pays for the return. The test examines each
  // path at several depths.
  @Test
  void framelessColdPaths() {
    String source =
        """
        function grow(x, n, k) { return n === 0 ? x : grow(n === k ? String(x) : x, n - 1, k) + 1; }
        function twice(o, n) { return n === 0 ? o.v : twice(o, n - 1) * 2; }
        function shut(n, k) { if (n === 0) return 0; if (n === k) { const f = () => n; return f() + shut(n - 1, k); } return n + shut(n - 1, k); }
        function gen(n, k) { if (n === 0) return 0; if (n === k) { let s = 0; for (const v of [1, 2]) s += v; return s + gen(n - 1, k); } return 1 + gen(n - 1, k); }
        function same(a, b, n) { return n === 0 ? (a === b) + '' + (a !== b) : same(a, b, n - 1); }
        function abs(x, n) { return n === 0 ? Math.abs(x) : abs(x, n - 1) + Math.abs(-1); }
        var o = { v: 3 };
        """;
    recursion(
        "7|96|21|6|truefalse|truefalse|falsetrue|6|7|x|21|6|1111111|2|21|8|1111111|24|21|8|1111111|384|21|8|2501|3126250|2502|2.1430172143725346e+301|falsetrue|falsetrue|falsetrue|truefalse|truefalse|8|m-2m-1m-1m-1|TypeError",
        source
            + """
            var out;
            for (var i = 0; i < 200; i++)
              out = [grow(1, 6, -1), twice(o, 5), shut(6, -1), gen(6, -1), same(o, o, 3), same('a', 'a', 2), same(1, '1', 2), abs(-2, 4)];
            for (var k of [0, 1, 3, 6])
              out.push(grow(1, 6, k), twice({ v: k === 0 ? 'x' : String(k) }, k), shut(6, k), gen(6, k));
            out.push(String(grow(1, 2500, 1200)).length, shut(2500, 2000), gen(2500, 1700), twice({ v: '2' }, 1000));
            out.push(same(o, { v: 3 }, 3), same(null, undefined, 4), same(NaN, NaN, 1), same(-0, 0, 2), same(1n, 1n, 2), abs('-5', 3));
            Math.abs = function (x) { return 'm' + x; };
            out.push(abs(-2, 3));
            Math.abs = 4;
            try { abs(1, 3); } catch (e) { out.push(e.constructor.name); }
            out.map(String).join('|');
            """);
    // A stop lands on the same step whichever of those paths it is in.
    String work =
        source
            + """
            function work() {
              let r = 0;
              for (let i = 0; ; i++) {
                const k = i % 5;
                r = r + grow(1, 6, k) + shut(5, k) + gen(4, k) + twice({ v: k === 2 ? '2' : 2 }, 3) + abs(-k, 2) + same(o, k === 1 ? o : null, 2);
                mark(i, String(r).length);
              }
            }
            for (let i = 0; i < 150; i++) { grow(1, 6, -1); shut(5, -1); gen(4, -1); twice(o, 3); abs(-1, 2); same(o, o, 2); }
            """;
    boolean[] inside = {false};
    for (int budget = 200_000; budget < 200_120; budget++) {
      int limit = budget;
      var stops =
          each(
              mode -> {
                var marks = new ArrayList<Object>();
                var realm =
                    Realm.builder()
                        .stepCounting(level)
                        .budget(limit, 5)
                        .execution(mode)
                        .captureStack()
                        .build();
                realm.function(
                    "mark", (context, args) -> marks.add(args.get(0) + ":" + args.get(1)));
                realm.run(Engine.compile(work, "cold.js"));
                frameless(mode, realm);
                assertThatThrownBy(() -> realm.run(Engine.compile("work()")))
                    .isInstanceOfSatisfying(
                        JsException.class,
                        e -> {
                          assertThat(e.kind().jsName()).isEqualTo("Cancelled");
                          marks.add(e.frames());
                        });
                return marks;
              });
      if (((List<?>) stops.getFirst().getLast()).size() > 4) inside[0] = true;
    }
    assertThat(inside[0]).isTrue();
    // Stacks through calls that handed over or deoptimized part way down, with tail calls.
    String stacks =
        """
        'use strict';
        function deep(n, k, what) {
          if (n === 0) return what === 'throw' ? fail() : what === 'here' ? here() : new Error('made').stack;
          if (n === k) (() => 1)();
          return deep(n === k + 1 ? String(n - 1) * 1 : n - 1, k, what) + '';
        }
        function fail() { throw new TypeError('thrown'); }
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
                return "seen";
              });
          realm.run(Engine.compile(stacks, "cold.js"));
          Object deep = realm.run(Engine.compile("deep"));
          for (int i = 0; i < 100; i++) realm.call(deep, 5, -1, "here");
          traces.clear();
          for (int k : new int[] {-1, 0, 2, 4}) {
            realm.call(deep, 6, k, "here");
            traces.add(realm.call(deep, 6, k, "stack"));
            assertThatThrownBy(() -> realm.call(deep, 6, k, "throw"))
                .isInstanceOfSatisfying(JsException.class, e -> traces.add(e.frames()));
          }
          frameless(mode, realm);
          assertThat(((List<?>) traces.getFirst()).size()).isEqualTo(7);
          assertThat(((List<?>) traces.get(2)).size()).isEqualTo(7);
          return traces;
        });
  }

  // A function that reads arguments without a mapping to its parameters runs without a frame, and
  // so do call and apply from optimized code. Results, steps and stacks stay as with frames.
  @Test
  void argumentsAndCallThrough() {
    String source =
        """
        var Class = {
          create: function () { return function () { this.initialize.apply(this, arguments); }; }
        };
        var Point = Class.create();
        Point.prototype.initialize = function (x, y) {
          this.x = x; this.y = y === undefined ? -1 : y;
        };
        function sum() {
          var s = 0; for (var i = 0; i < arguments.length; i++) s += arguments[i]; return s;
        }
        function count() { return arguments.length; }
        function strictArgs(a) { 'use strict'; a = 5; return arguments[0]; }
        function mapped(a) { a = 5; return arguments[0]; }
        function own(o, k) { return Object.prototype.hasOwnProperty.call(o, k); }
        function add(a, b) { return a + b; }
        function callAdd(x) { return add.call(null, x, 1); }
        function applyAdd(x) { return add.apply(null, [x, 2]); }
        function applyArgs() { return add.apply(null, arguments); }
        function maxOf(list) { return Math.max.apply(Math, list); }
        function self() { return typeof this; }
        function guarded() {
          try { return arguments.length + arguments[1]; } catch (e) { return e; }
        }
        function kept() { return arguments; }
        function written() { arguments[0] = 9; return arguments[0] + arguments.length; }
        function run(i) {
          var p = new Point(i, i + 1), q = new Point(i);
          return [p.x + p.y, q.y, sum(i, 1, 2), count(), count(1, 2, 3), strictArgs(i), own(p, 'x'),
            own(p, 'z'), callAdd(i), applyAdd(i), applyArgs(i, 3, 99), maxOf([i, 7, 3]),
            self.call(p), kept(i, 2).length, kept().callee === kept, add.call(), add.apply(null),
            add.apply(null, null)].join();
        }
        // These take a frame for each call.
        function framed(i) {
          return [self.call(5), self.apply('s', []), guarded(i, 4), written(i)].join();
        }
        var out = [];
        for (var i = 0; i < 300; i++) out.push(run(i % 10), framed(i % 10));
        out.push(mapped(3), add.apply(null, [, 1]), add.apply(null, { length: 2, 0: 'a', 1: 'b' }));
        try { add.apply(null, 1); } catch (e) { out.push(e.name); }
        """;
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(Engine.compile(source, "through.js"));
          long framed = Checks.framed(realm);
          Object result =
              realm.run(Engine.compile("for (var i = 0; i < 100; i++) run(i); out.join('|')"));
          // Only the first calls in baseline and the warm-up of new sites take frames.
          assertThat(Checks.framed(realm) - framed < 100).isEqualTo(mode != ExecutionMode.BASELINE);
          return result;
        });
    // A step budget becomes empty at the same step, with the same frames, as apply reads its list.
    String work =
        source
            + """
            function work() { for (let i = 0; ; i++) mark(i, run(i % 10)); }
            """;
    for (int budget = 400_000; budget < 400_040; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var builder = Realm.builder().stepCounting(level).budget(limit, 5).execution(mode);
            if (limit % 2 == 0) builder.captureStack();
            var realm = builder.build();
            realm.function("mark", (context, args) -> marks.add(args.get(0) + ":" + args.get(1)));
            realm.run(Engine.compile(work, "through.js"));
            assertThatThrownBy(() -> realm.run(Engine.compile("work()")))
                .isInstanceOfSatisfying(
                    JsException.class,
                    e -> {
                      assertThat(e.kind().jsName()).isEqualTo("Cancelled");
                      marks.add(e.frames());
                    });
            return marks;
          });
    }
  }

  // A function that passes its arguments object only to apply makes no arguments object while
  // apply is the built-in. The results, the steps and the stacks stay as with frames, also when
  // a script replaces apply part way, and when the function uses arguments in other ways.
  @Test
  void applyOfArguments() {
    String source =
        """
        var Class = {
          create: function () { return function () { this.initialize.apply(this, arguments); }; }
        };
        var Point = Class.create(), Named = Class.create(), Bad = Class.create();
        Point.prototype.initialize = function (x, y) {
          this.x = x; this.y = y; this.n = arguments.length;
        };
        Named.prototype.initialize = function (name) { this.name = 'n' + name; };
        Bad.prototype.initialize = function (x) {
          if (x === 7) throw new Error('bad ' + x); this.x = x;
        };
        function add(a, b, c) { return a + b + (c === undefined ? 0 : c); }
        function forward() { return add.apply(null, arguments); }
        function strictForward(a, b) { 'use strict'; a = 10; return add.apply(this, arguments); }
        function twice() {
          var s = add.apply(null, arguments); return s + add.apply(null, arguments);
        }
        function mappedForward(a) { a = 3; return add.apply(null, arguments); }
        function spread() { return add(...arguments); }
        function also() { var n = arguments.length; return n + add.apply(null, arguments); }
        function pushAll() {
          var list = [0]; Array.prototype.push.apply(list, arguments); return list;
        }
        function maxAll() { return Math.max.apply(Math, arguments); }
        function bound() { return Function.prototype.bind.apply(add, arguments); }
        function notApply(f) { return f.call(null, 1, arguments); }
        function run(i) {
          var p = new Point(i, i + 1), q = new Named(i), b = bound(null, i, 1);
          var r = [p.x + p.y, p.n, q.name, forward(i, 2), forward(i), forward(),
            forward(i, 1, 2, 3), strictForward(i, 4), twice(i, 1, 1), mappedForward(i, 1),
            spread(i, 2), also(i, 2, 3), pushAll(i, 'a').join(), maxAll(i, 4, 2), b(3), b(4),
            notApply(function (a, l) { return a + l.length; }, 9)];
          try { new Bad(i % 8); } catch (e) { r.push(e.message); }
          return r.join();
        }
        var out = [];
        for (var i = 0; i < 300; i++) out.push(run(i % 10));
        """;
    String replaced =
        """
        var seen = [];
        var original = Function.prototype.apply;
        Function.prototype.apply = function (self, list) {
          seen.push(list.length, Object.prototype.toString.call(list), list === seen.last);
          seen.last = list;
          return Reflect.apply(this, self, list);
        };
        var after = [];
        for (var i = 0; i < 20; i++) after.push(run(i % 10));
        Function.prototype.apply = original;
        for (var i = 0; i < 20; i++) after.push(run(i % 10));
        [out.join('|'), after.join('|'), seen.join()].join('#')
        """;
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(Engine.compile(source, "apply.js"));
          return realm.run(Engine.compile(replaced, "replaced.js"));
        });
    // The arguments of one call are one object, so twice gives the replaced apply the same list.
    var realm = realm(ExecutionMode.EAGER);
    realm.run(Engine.compile(source, "apply.js"));
    assertThat(
            realm.run(
                Engine.compile(
                    """
                    var lists = [];
                    Function.prototype.apply = function (self, list) { lists.push(list); return 1; };
                    twice(1, 2);
                    [lists.length, lists[0] === lists[1], typeof lists[0], lists[0].length,
                      lists[0][1]].join()
                    """)))
        .isEqualTo("2,true,object,2,2");
    // Stacks of a callee that throws are the same in each mode.
    each(
        mode -> {
          var traced = Realm.builder().stepCounting(level).execution(mode).captureStack().build();
          traced.run(Engine.compile(source, "apply.js"));
          return traced.run(
              Engine.compile(
                  """
                  var traces = [];
                  for (var i = 0; i < 200; i++)
                    try { new Bad(i % 8); } catch (e) { if (i % 8 === 7) traces.push(e.stack); }
                  traces.slice(-2).join('|')
                  """,
                  "traces.js"));
        });
    // A step budget becomes empty at the same step, with the same frames, as apply reads the
    // arguments.
    String work =
        source
            + """
            function work() { for (let i = 0; ; i++) mark(i, run(i % 10)); }
            """;
    for (int budget = 600_000; budget < 600_030; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var builder = Realm.builder().stepCounting(level).budget(limit, 5).execution(mode);
            if (limit % 2 == 0) builder.captureStack();
            var budgeted = builder.build();
            budgeted.function(
                "mark", (context, args) -> marks.add(args.get(0) + ":" + args.get(1)));
            budgeted.run(Engine.compile(work, "apply.js"));
            assertThatThrownBy(() -> budgeted.run(Engine.compile("work()")))
                .isInstanceOfSatisfying(
                    JsException.class,
                    e -> {
                      assertThat(e.kind().jsName()).isEqualTo("Cancelled");
                      marks.add(e.frames());
                    });
            return marks;
          });
    }
  }

  // Framed optimized code calls in tail position without a frame for the callee. The callee
  // takes the place of the frame as the trampoline would give it.
  @Test
  void framedTailCalls() {
    String source =
        """
        'use strict';
        function add(a, b) { return a + b; }
        function fail(x) { if (x % 7 === 3) throw new Error('bad' + x); return x; }
        function framed(x, k) {
          var s = 0;
          try { s = add(x, 1); } catch (e) { s = -1; }
          if (k === 0) return add(s, x);
          if (k === 1) return fail(x);
          if (k === 2) return Math.max(s, x);
          return framed(x - 1, x > 0 ? 3 : 0);
        }
        function stackOf(i) { return new Error('s' + i).stack; }
        function framedStack(i) { try { i++; } catch (e) {} return stackOf(i); }
        function loop(n) {
          var s = 0;
          for (var i = 0; i < n; i++) try { s += framed(i, i % 3); } catch (e) { s -= 1; }
          return s;
        }
        function work() { for (let i = 0; ; i++) mark(i, loop(20), framedStack(i)); }
        for (let i = 0; i < 150; i++) loop(20);
        var deep = framed(20000, 3);
        """;
    each(
        mode -> {
          var realm = realm(mode);
          realm.function("mark", (context, args) -> null);
          realm.run(Engine.compile(source, "tail.js"));
          long framed = Checks.framed(realm);
          Object result =
              realm.run(
                  Engine.compile("var s = 0; for (var i = 0; i < 100; i++) s += loop(20); s"));
          // Each call of framed needs a frame of its own, but its callees do not.
          assertThat(Checks.framed(realm) - framed <= 2400)
              .isEqualTo(mode != ExecutionMode.BASELINE);
          return List.of(result, realm.run(Engine.compile("deep")));
        });
    for (int budget = 1_000_000; budget < 1_000_040; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var builder = Realm.builder().stepCounting(level).budget(limit, 5).execution(mode);
            if (limit % 2 == 0) builder.captureStack();
            var realm = builder.build();
            realm.function(
                "mark",
                (context, args) -> marks.add(args.get(0) + ":" + args.get(1) + ":" + args.get(2)));
            realm.run(Engine.compile(source, "tail.js"));
            assertThatThrownBy(() -> realm.run(Engine.compile("work()")))
                .isInstanceOfSatisfying(
                    JsException.class,
                    e -> {
                      assertThat(e.kind().jsName()).isEqualTo("Cancelled");
                      marks.add(e.frames());
                    });
            return marks;
          });
    }
  }

  // Code without a frame reads the methods and lastIndex of a regular expression and sets
  // lastIndex. An accessor or a read-only lastIndex takes the general path.
  @Test
  void regExpWithoutFrames() {
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(
              Engine.compile(
                  """
                  var ws = /\\s*/g, odd = /a/g, frozen = Object.freeze(/b/g);
                  Object.defineProperty(odd, 'exec', {
                    get: function () { return function () { return ['zz']; }; }
                  });
                  function skip(re, s, pos) {
                    re.lastIndex = pos; var m = re.exec(s); return pos + m[0].length + re.lastIndex;
                  }
                  function strictSkip(re, pos) {
                    'use strict';
                    try { re.lastIndex = pos; return re.lastIndex; } catch (e) { return e.name; }
                  }
                  var out = [];
                  for (var i = 0; i < 300; i++)
                    out.push(skip(ws, 'a   b', i % 4), skip(odd, 'aaa', 1),
                      strictSkip(frozen, 2), strictSkip(ws, 3));
                  """));
          long framed = Checks.framed(realm);
          Object result =
              realm.run(
                  Engine.compile(
                      "var s = 0; for (var i = 0; i < 100; i++) s += skip(ws, 'a   b', i % 4);"
                          + " [s, out.join()].join(';')"));
          assertThat(Checks.framed(realm) - framed < 50).isEqualTo(mode != ExecutionMode.BASELINE);
          return result;
        });
  }

  // An assignment without a frame adds an own property over a prototype's data property that
  // permits writes. A setter or a read-only property on a prototype takes the general path.
  @Test
  void shadowedDefaults() {
    each(
        mode -> {
          var realm = realm(mode);
          long framed;
          realm.run(
              Engine.compile(
                  """
                  function Color(r) { this.red = r; this.green = r + 1; }
                  Color.prototype = { red: 0, green: 0 };
                  var log = [];
                  function Odd(v) { this.seen = v; this.fixed = v; }
                  Odd.prototype = { set seen(v) { log.push(v); } };
                  Object.defineProperty(Odd.prototype, 'fixed', { value: 'kept', writable: false });
                  function StrictOdd(v) { 'use strict'; this.fixed = v; }
                  StrictOdd.prototype = Odd.prototype;
                  function make(i) {
                    var c = new Color(i), o = new Odd(i), error = null;
                    try { new StrictOdd(i); } catch (e) { error = e.name; }
                    return [c.red, c.green, Object.keys(c).join('/'), o.fixed,
                      Object.keys(o).length, error].join();
                  }
                  var out = [];
                  for (var i = 0; i < 300; i++) out.push(make(i % 7));
                  """));
          framed = Checks.framed(realm);
          Object result =
              realm.run(
                  Engine.compile(
                      "var c; for (var i = 0; i < 100; i++) c = new Color(i);"
                          + " [out.join('|'), log.length, c.red, Color.prototype.red].join(';')"));
          assertThat(Checks.framed(realm) - framed < 50).isEqualTo(mode != ExecutionMode.BASELINE);
          return result;
        });
  }

  // A call site keeps its linked callees when it also calls a built-in that it cannot link. A
  // site with more callees than it links still calls each of them without a frame.
  @Test
  void siteCalleesStayFrameless() {
    String source =
        """
        function add(a, b) { return a + b; }
        var mixed = [Math.max, add];
        var many = [0, 1, 2, 3, 4, 5].map(k => new Function('a', 'b', 'return a * b + ' + k));
        function mix(n) {
          var s = 0;
          for (var i = 0; i < n; i++) s = (s + mixed[i % 2](i, 1)) % 1000;
          return s;
        }
        function poly(n) {
          var s = 0;
          for (var i = 0; i < n; i++) s = (s + many[i % 6](i, 1)) % 1000;
          return s;
        }
        for (var k = 0; k < 40; k++) { mix(100); poly(100); }
        """;
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(Engine.compile(source));
          long framed = Checks.framed(realm);
          Object result = realm.run(Engine.compile("[mix(3000), poly(3000)].join()"));
          assertThat(result).isEqualTo("1,0");
          assertThat(Checks.framed(realm) - framed < 100).isEqualTo(mode != ExecutionMode.BASELINE);
          return result;
        });
  }

  // The first entry of a site answers reads of an own slot and of a method on the first
  // prototype. These reads take their step at the same place as other reads. In a realm that
  // pays each step, such reads skip the short test and go to the full lookup of the site.
  @Test
  void firstEntryReadsTakeTheSameSteps() {
    String source =
        """
        function P(v) { this.v = v; this.w = v * 2; }
        P.prototype.get = function () { return this.v + this.w; };
        function sum(p) { return p.v + p.w + p.get(); }
        function work() { var p = new P(1); for (let i = 0; ; i++) { p.v = i; mark(sum(p)); } }
        for (var k = 0; k < 200; k++) sum(new P(k));
        """;
    for (int budget = 30_000; budget < 30_040; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm = Realm.builder().stepCounting(level).budget(limit).execution(mode).build();
            realm.function("mark", (context, args) -> marks.add(args.get(0)));
            realm.run(Engine.compile(source));
            fails("Cancelled", () -> realm.run(Engine.compile("work()")));
            return marks;
          });
    }
  }

  // A constant array literal takes its steps in one charge, as many as its elements and their
  // objects take one at a time. The budget stops it at the same place in each mode.
  @Test
  void constantArraysTakeTheSameSteps() {
    String source =
        """
        function make(i) {
          return [i, [0, 1, 2, 3, 4, 5, 6, 7, 8, 9], [{a: 1, b: 2}, 1, 2, 3, 4, 5, 6, {c: 3}]];
        }
        function work() { for (let i = 0; ; i++) mark(make(i)[2][7].c + make(i)[1][9]); }
        for (var k = 0; k < 200; k++) make(k);
        """;
    for (int budget = 30_000; budget < 30_040; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm = Realm.builder().stepCounting(level).budget(limit).execution(mode).build();
            realm.function("mark", (context, args) -> marks.add(args.get(0)));
            realm.run(Engine.compile(source));
            fails("Cancelled", () -> realm.run(Engine.compile("work()")));
            return marks;
          });
    }
  }

  // A condition on a value of each kind gives the same truth in each mode, from the optimized
  // test of truth too.
  @Test
  void truthOfEachKind() {
    String source =
        """
        function t(v) { return v ? 1 : 0; }
        var values = [{}, [], new String(''), new Boolean(false), function () {}, true, false,
          0, -0, NaN, 1, -1, '', 'a', '0', null, undefined, 0n, 1n, -1n, Symbol(),
          'ab'.concat('c')];
        var out;
        for (var k = 0; k < 300; k++) {
          out = '';
          for (var i = 0; i < values.length; i++) out += t(values[i]);
        }
        out;
        """;
    each(
        mode -> {
          Object result = realm(mode).run(Engine.compile(source));
          assertThat(result).isEqualTo("1111110000110110001111");
          return result;
        });
  }

  // A literal with plain keys starts with all of its keys. Each key must still get its value in
  // order, as if each definition added it. No step of the literal may show the object early.
  @Test
  void literalsWithPlainKeys() {
    String source =
        """
        var seen = [];
        Object.defineProperty(Object.prototype, 'b', {
          set: function (v) { seen.push('setter'); }, configurable: true });
        function make(x, f) {
          return { a: x, b: f(x), c: x + 1, m() { return this.a; }, x };
        }
        function twice(x) { return { d: x, e: x, d: x * 2 }; }
        function partial(f) {
          var o;
          try { o = { p: 1, q: f(), r: 3 }; } catch (e) { return 'thrown ' + (o === undefined); }
          return Object.keys(o).join();
        }
        function* gen() { var o = { s: 1, t: yield 'y', u: 3 }; return JSON.stringify(o); }
        var out;
        for (var k = 0; k < 300; k++) {
          var o = make(k, function (v) { return v * 3; });
          var g = gen();
          g.next();
          out = [Object.keys(o).join(), JSON.stringify(o), o.m(), o.b,
            Object.getOwnPropertyDescriptor(o, 'c').writable, partial(function () { return 2; }),
            partial(function () { throw 1; }), g.next(9).value, seen.length,
            JSON.stringify(twice(k))].join('|');
        }
        out;
        """;
    each(
        mode -> {
          Object result = realm(mode).run(Engine.compile(source));
          assertThat(result)
              .isEqualTo(
                  "a,b,c,m,x|{\"a\":299,\"b\":897,\"c\":300,\"x\":299}|299|897|true|p,q,r"
                      + "|thrown true|{\"s\":1,\"t\":9,\"u\":3}|0|{\"d\":598,\"e\":299}");
          return result;
        });
  }

  // The pop shortcut removes the last element of a packed array without a general delete. The
  // length, the keys and later pushes and index writes must see the same array as the built-in.
  @Test
  void popKeepsLengthInStep() {
    String source =
        """
        function drain(n) {
          var a = [], out = [];
          for (var i = 0; i < n; i++) a.push(i);
          for (var j = 0; j < 3; j++) out.push(a.pop());
          out.push(a.length, Object.keys(a).join(), a.push(9), a.join());
          a.pop(); a.pop();
          a[a.length] = 'x';
          out.push(a.length, a.join(), JSON.stringify(Object.getOwnPropertyDescriptor(a, 'length')));
          while (a.length) a.pop();
          out.push(a.length, a.pop(), a.length, a.push(1, 2), a.join());
          return out.join('|');
        }
        var result;
        for (var k = 0; k < 200; k++) result = drain(6);
        result;
        """;
    each(
        mode -> {
          Object result = realm(mode).run(Engine.compile(source));
          assertThat(result)
              .isEqualTo(
                  "5|4|3|3|0,1,2|4|0,1,2,9|3|0,1,x"
                      + "|{\"value\":3,\"writable\":true,\"enumerable\":false,"
                      + "\"configurable\":false}|0||0|2|1,2");
          return result;
        });
  }

  // A call site runs charCodeAt, push and pop itself for a string or a plain array, and calls
  // the built-in for all other receivers. It also calls a built-in with up to 5 arguments without
  // a frame. Steps and frames stay the same.
  @Test
  void builtinShortcuts() {
    String source =
        """
        function codes(s) {
          var t = 0;
          for (var i = -1; i <= s.length; i++) { var c = s.charCodeAt(i); t = (t * 31 + (c !== c ? 7 : c)) | 0; }
          return t;
        }
        function code(s, k) { return s.charCodeAt(k); }
        function fill(n) {
          var a = [], s = 0, x;
          for (var i = 0; i < n; i++) a.push(i % 3 ? i : 'z');
          while ((x = a.pop()) !== undefined) s += x === 'z' ? 100 : x;
          return s + a.length;
        }
        function wide(n) { var a = []; for (var i = 0; i < n; i++) a.push(i, 1, 2, 3, 4); return a.length; }
        function pushOne(a, v) { return a.push(v); }
        function popOne(a) { return a.pop(); }
        function work() { for (let i = 0; ; i++) mark(i, codes('abc') + fill(i % 7) + wide(2)); }
        for (var k = 0; k < 200; k++) { codes('h\\u00e9llo'); code('ab', 1); fill(20); wide(10); pushOne([], k); popOne([k]); }
        """;
    String probes =
        """
        var acc = [1, 2];
        Object.defineProperty(acc, 1, { get() { return 'g'; }, configurable: true });
        var frozen = Object.freeze([1]), held = [1, 2, 3];
        var other = { charCodeAt: String.prototype.charCodeAt, toString() { return 'xyz'; } };
        var out = [codes('h\\u00e9llo'), fill(20), wide(10), codes(new String('ab')),
          code('abc', '1'), code('abc', 1.7), code('abc', -0.5), code('abc', NaN), code('abc', 3),
          code(other, 2), pushOne(held, 4), held.join(), popOne(held), popOne(held), held.length,
          popOne(acc), acc.length, popOne([1, null]), popOne([1, , 3]), popOne([]), popOne([1, ,]),
          pushOne({ length: 1, push: Array.prototype.push }, 7)];
        try { pushOne(frozen, 2); } catch (e) { out.push(e.name, frozen.length); }
        try { popOne(frozen); } catch (e) { out.push(e.name, frozen.length); }
        out.map(String).join('|');
        """;
    each(
        mode -> {
          var realm = realm(mode);
          realm.function("mark", (context, args) -> null);
          realm.run(Engine.compile(source));
          Object result = realm.run(Engine.compile(probes));
          assertThat(result)
              .isEqualTo(
                  "818527936|827|50|304799|98|98|97|97|NaN|122|4|1,2,3,4|4|3|2|g|1|null|3|undefined"
                      + "|undefined|2|TypeError|1|TypeError|1");
          return result;
        });
    for (int budget = 1_000_000; budget < 1_000_040; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var builder = Realm.builder().budget(limit, 5).execution(mode);
            if (limit % 2 == 0) builder.captureStack();
            var realm = builder.build();
            realm.function("mark", (context, args) -> marks.add(args.get(0) + ":" + args.get(1)));
            realm.run(Engine.compile(source, "shortcuts.js"));
            assertThatThrownBy(() -> realm.run(Engine.compile("work()")))
                .isInstanceOfSatisfying(
                    JsException.class,
                    e -> {
                      assertThat(e.kind().jsName()).isEqualTo("Cancelled");
                      marks.add(e.frames());
                    });
            return marks;
          });
    }
  }

  // A call site that passes numbers runs slice, substring, substr and String.fromCharCode itself
  // for a string, and calls the built-in for all other receivers and arguments. Results, steps
  // and frames stay the same.
  @Test
  void textShortcuts() {
    String source =
        """
        function dd(s, a, b) { a = +a; b = +b; return s.slice(a, b) + '/' + s.substring(a, b) + '/' + s.substr(a, b); }
        function dx(s, a, b) { a = +a; return s.slice(a, b) + '/' + s.substring(a, b) + '/' + s.substr(a, b); }
        function xd(s, a, b) { b = +b; return s.slice(a, b) + '/' + s.substring(a, b) + '/' + s.substr(a, b); }
        function chr(c) { c = +c; return String.fromCharCode(c); }
        function on(f, s, a, b) { a = +a; b = +b; return f.call(s, a, b); }
        function tail(s, a, b) { a = +a; return a < 0 ? s.substr(a, b) : a > 2 ? s.substring(b, a) : s.slice(a, b); }
        function scan(s) {
          var t = 0;
          for (var i = 0; i < s.length; i++) t += s.slice(i, i + 2).length + s.substr(i, 2).length + s.substring(i + 1, i).length + chr(65 + i).charCodeAt(0);
          return t;
        }
        function work() { for (let i = 0; ; i++) mark(i, scan('abcdef') + dd('hello', i % 4, 3).length); }
        for (var k = 0; k < 300; k++) { dd('hello', k % 7 - 2, 3); dx('hello', 1, k % 2 ? 3 : undefined); xd('hello', k % 3, 2); chr(k); scan('abc'); on(''.slice, 'abc', 1, 2); tail('hello', k % 5 - 1, k % 3); }
        """;
    String probes =
        """
        var rope = 'abc'; for (var i = 0; i < 40; i++) rope += 'xy';
        var other = { slice: String.prototype.slice, substr: String.prototype.substr,
          substring: String.prototype.substring, toString() { return 'wxyz'; } };
        var seen = [];
        var tricky = { valueOf() { seen.push('v'); return 1; } };
        var nums = [0, -0, 1, 1.7, -0.5, -1, -2.5, 3, 5, 9, NaN, Infinity, -Infinity,
          2147483648, -2147483649, 4294967297];
        var out = [];
        for (var a of nums) for (var b of nums) out.push(dd('hello', a, b));
        for (var a of nums) out.push(tail('hello', a, 2), tail('hello', a), tail(rope, a, '1'));
        for (var a of nums) out.push(dx('hello', a, undefined), dx('hello', a, null), dx('hello', a, '2'),
          xd('hello', undefined, a), xd('hello', null, a), xd('hello', '1', a));
        out.push(dd(rope, 40, 44), dx(rope, -3), xd(rope, 2, 5), dd(new String('hello'), 1, 3),
          dx(other, 1, tricky), xd(other, tricky, 2), seen.join(''),
          on(''.slice, 12345, 1, 3), on(''.substr, true, 1, 3), on(''.substring, 'abc', 2, 0));
        for (var c of [65, 65.9, -1, 65601, NaN, Infinity, -0, 1e10, 0x10041]) out.push(chr(c));
        try { on(''.substring, undefined, 1, 2); } catch (e) { out.push(e.name); }
        String.prototype.slice = function (a, b) { return 'own' + a + b; };
        out.push(dd('hello', 1, 2), dx('hello', 1), xd('hello', 1, 2));
        out.join('|');
        """;
    var results =
        each(
            mode -> {
              var realm = realm(mode);
              realm.function("mark", (context, args) -> null);
              realm.run(Engine.compile(source));
              return realm.run(Engine.compile(probes));
            });
    assertThat((String) results.getFirst())
        .startsWith("//|//|h/h/h|h/h/h|//|hell//|")
        .contains("|yxyx/yxyx/yxyx", "|cxy/cxy/cxyxy|el/el/ell|")
        .endsWith("|own12/e/el|own1undefined/ello/ello|own12/e/el");
    for (int budget = 1_000_000; budget < 1_000_040; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var builder = Realm.builder().budget(limit, 5).execution(mode);
            if (limit % 2 == 0) builder.captureStack();
            var realm = builder.build();
            realm.function("mark", (context, args) -> marks.add(args.get(0) + ":" + args.get(1)));
            realm.run(Engine.compile(source, "text.js"));
            assertThatThrownBy(() -> realm.run(Engine.compile("work()")))
                .isInstanceOfSatisfying(
                    JsException.class,
                    e -> {
                      assertThat(e.kind().jsName()).isEqualTo("Cancelled");
                      marks.add(e.frames());
                    });
            return marks;
          });
    }
  }

  // Optimized code calls numeric functions through the frameless call site, with numbers unboxed,
  // as invoke would call them: same step, same position, same fallbacks.
  @Test
  void numericCallees() {
    String source =
        """
        function add(a, b) { return a + b; }
        function twice(x) { return add(x, x); }
        function sq(x) { return x * x; }
        function none() { return 7; }
        function loop(n, k) { var s = 0; for (var i = 0; i < n; i++) s = add(s, twice(i === k ? '1' : i)) % 1000; return s; }
        function walk(n) { return n === 0 ? sq(3) + none() : walk(n - 1) + add(n, 0.5); }
        """;
    each(
        mode -> {
          var realm = realm(mode);
          Object result =
              realm.run(
                  Engine.compile(
                      source
                          + """
                          var dv = new DataView(new ArrayBuffer(8));
                          dv.setBigUint64(0, 0x7ff8000070617373n);
                          var odd = dv.getFloat64(0);
                          var out;
                          for (var i = 0; i < 300; i++) out = [loop(50, -1), walk(10), add(1, 2), twice(4), sq(-3)];
                          out.push(loop(50, 7), loop(50, 0), add(odd, 1), typeof add(odd, 1), twice(odd), add('a', 1), add(1), add(1, 2, 3), sq(odd));
                          var saved = add;
                          add = function (a, b) { return a * b; };
                          out.push(twice(5), loop(10, -1), walk(3));
                          add = saved;
                          out.push(twice(5), loop(10, -1), walk(3));
                          out.map(String).join('|');
                          """));
          assertThat(result)
              .isEqualTo("450|76|3|8|9|605|461|NaN|number|NaN|a1|NaN|3|NaN|25|0|19|10|90|23.5");
          // Baseline makes about 54,000 calls in frames here; warm-up and fallbacks a few hundred.
          assertThat(realm.diagnostics().get("framedCalls") < 1000)
              .isEqualTo(mode != ExecutionMode.BASELINE);
          return result;
        });
    // A budget becomes empty at the same step, inside or outside frameless code, with and without
    // a frame around the call. Frameless calls only happen where stacks are not captured, so odd
    // budgets check the steps and even ones the frames.
    String work =
        source
            + """
            function work() { for (let i = 0; ; i++) mark(i, loop(20, i % 9) + walk(6)); }
            for (let i = 0; i < 150; i++) { loop(20, -1); walk(6); }
            """;
    for (int budget = 300_000; budget < 300_060; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var builder = Realm.builder().stepCounting(level).budget(limit, 5).execution(mode);
            if (limit % 2 == 0) builder.captureStack();
            var realm = builder.build();
            realm.function("mark", (context, args) -> marks.add(args.get(0) + ":" + args.get(1)));
            realm.run(Engine.compile(work, "numeric.js"));
            assertThatThrownBy(() -> realm.run(Engine.compile("work()")))
                .isInstanceOfSatisfying(
                    JsException.class,
                    e -> {
                      assertThat(e.kind().jsName()).isEqualTo("Cancelled");
                      marks.add(e.frames());
                    });
            return marks;
          });
    }
    // The host's predicate is asked at the same steps.
    for (int after : new int[] {2, 5}) {
      each(
          mode -> {
            var polls = new AtomicInteger();
            boolean[] armed = {false};
            var marks = new ArrayList<Object>();
            var realm =
                Realm.builder()
                    .execution(mode)
                    .interruptWhen(() -> armed[0] && polls.incrementAndGet() >= after)
                    .build();
            realm.function("mark", (context, args) -> marks.add(args.get(0) + ":" + args.get(1)));
            realm.run(Engine.compile(work, "numeric.js"));
            armed[0] = true;
            assertThatThrownBy(() -> realm.run(Engine.compile("work()")))
                .isInstanceOfSatisfying(
                    JsException.class,
                    e -> {
                      assertThat(e.kind().jsName()).isEqualTo("Aborted");
                      marks.add(e.frames());
                    });
            marks.add(polls.get());
            return marks;
          });
    }
    // A numeric function calling another keeps checking that the name still refers to it.
    each(
        mode -> {
          Object result =
              realm(mode)
                  .run(
                      Engine.compile(
                          """
                          var add3 = function (a, b) { return a + b; };
                          function thrice(x) { return add3(x, x); }
                          for (var i = 0; i < 300; i++) thrice(i);
                          var out = [thrice(2)];
                          add3 = function (a, b) { return a - b; };
                          out.push(thrice(5));
                          add3 = 'no';
                          try { out.push(thrice(1)); } catch (e) { out.push(e.name); }
                          out.join('|');
                          """));
          assertThat(result).isEqualTo("4|0|TypeError");
          return result;
        });
    // Calls at the guest depth limit take the general path, which reports it.
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(
              Engine.compile(
                  source
                      + """
                      function deep(n) { return n === 0 ? add(1, 2) : 1 + deep(n - 1); }
                      for (var i = 0; i < 200; i++) deep(20);
                      """));
          var results = new ArrayList<Object>();
          for (int n = 4088; n < 4098; n++) {
            try {
              results.add(realm.call(realm.run(Engine.compile("deep")), n));
            } catch (JsException e) {
              results.add(e.kind().jsName());
            }
          }
          return results;
        });
  }

  // Baseline replaces the frame at a call in tail position, so the caller's remaining steps and
  // its exit are never charged and depth does not grow. Every mode must agree on where a budget
  // becomes empty, on what the stops saw, and on the frames of the exception, with and without
  // stack capture, for tail calls between numeric, property-reading, recursive and throwing
  // functions.
  @Test
  void tailCalls() {
    String source =
        """
        function add(a, b) { return a + b; }
        function twice(x) { return add(x, x); }
        function pick(o, k) { return k ? read(o) : twice(o.v); }
        function read(o) { return o.v; }
        function deep(n, acc) { return n === 0 ? acc : deep(n - 1, add(acc, n)); }
        function thrower(x) { return fail(x); }
        function fail(x) { if (x % 7 === 3) throw new Error('bad' + x); return x; }
        function loop(n, k) {
          var s = 0, o = { v: 2 };
          for (var i = 0; i < n; i++) {
            s = add(s, twice(i === k ? '1' : i)) % 1000;
            s = s + pick(o, i % 2) + deep(i % 5, 0);
            try { s += thrower(i); } catch (e) { s -= 1; }
          }
          return s;
        }
        function work() { for (let i = 0; ; i++) mark(i, loop(20, i % 9), new Error('x').stack); }
        for (let i = 0; i < 150; i++) loop(20, -1);
        var big = deep(300, 0);
        """;
    for (int budget = 2_000_000; budget < 2_000_040; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var builder = Realm.builder().stepCounting(level).budget(limit, 5).execution(mode);
            if (limit % 2 == 0) builder.captureStack();
            var realm = builder.build();
            realm.function(
                "mark",
                (context, args) -> marks.add(args.get(0) + ":" + args.get(1) + ":" + args.get(2)));
            realm.run(Engine.compile(source, "tail.js"));
            marks.add(realm.run(Engine.compile("big")));
            assertThatThrownBy(() -> realm.run(Engine.compile("work()")))
                .isInstanceOfSatisfying(
                    JsException.class,
                    e -> {
                      assertThat(e.kind().jsName()).isEqualTo("Cancelled");
                      marks.add(e.frames());
                    });
            return marks;
          });
    }
  }

  // Strict code that returns f.call(...) replaces its frame with the frame of f, as a tail call
  // does. Optimized code makes the same call with no frame, with the same steps, stops and frames,
  // also when f is a built-in or throws.
  @Test
  void tailCallsThrough() {
    String source =
        """
        "use strict";
        var has = Object.prototype.hasOwnProperty;
        function add(a, b) { return a + b; }
        function finish(node, kind) { node.kind = kind; return add(node.n, kind.length); }
        function done(node, kind) { return finish.call(this, node, kind); }
        function owns(o, k) { return has.call(o, k); }
        function fail(x) { if (x % 7 === 3) throw new Error('bad' + x); return x; }
        function thrower(x) { return fail.call(null, x); }
        function loop(n, k) {
          var s = 0, node = { n: 1, kind: '' };
          for (var i = 0; i < n; i++) {
            s = (s + done(node, i === k ? 'long' : 'id')) % 1000;
            if (owns(node, i % 2 ? 'n' : 'x')) s++;
            try { s += thrower(i); } catch (e) { s -= 1; }
          }
          return s;
        }
        function quiet(n) {
          var s = 0, node = { n: 1, kind: '' };
          for (var i = 0; i < n; i++) s = (s + done(node, 'id') + (owns(node, 'n') ? 1 : 0)) % 1000;
          return s;
        }
        function where() { return new Error('w').stack; }
        function tail() { return where.call(null); }
        function work() { for (let i = 0; ; i++) mark(i, loop(20, i % 9), new Error('x').stack); }
        for (let i = 0; i < 150; i++) loop(20, -1), quiet(20);
        """;
    // Once warm, the calls need no frame.
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(Engine.compile(source, "through.js"));
          Object quiet = realm.run(Engine.compile("quiet"));
          long before = Checks.framed(realm);
          Object result = realm.call(quiet, 20);
          assertThat(Checks.framed(realm) > before).isEqualTo(mode == ExecutionMode.BASELINE);
          return result;
        });
    for (int budget = 2_000_000; budget < 2_000_040; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var builder = Realm.builder().stepCounting(level).budget(limit, 5).execution(mode);
            if (limit % 2 == 0) builder.captureStack();
            var realm = builder.build();
            realm.function(
                "mark",
                (context, args) -> marks.add(args.get(0) + ":" + args.get(1) + ":" + args.get(2)));
            realm.run(Engine.compile(source, "through.js"));
            marks.add(realm.run(Engine.compile("tail()")));
            assertThatThrownBy(() -> realm.run(Engine.compile("work()")))
                .isInstanceOfSatisfying(
                    JsException.class,
                    e -> {
                      assertThat(e.kind().jsName()).isEqualTo("Cancelled");
                      marks.add(e.frames());
                    });
            return marks;
          });
    }
  }

  // Objects with many keys keep shapes. Shapes that share a long prefix of keys, then differ,
  // keep their own keys. Order, deletion and JSON output stay as with a hash table.
  @Test
  void largeShapes() {
    script(
        "7140|120|k0,k1,k2|k61|61|false|-1||-1||60|z|p68,p69,y|false|133,134,NaN,133",
        """
        const o = {};
        for (let k = 0; k < 120; k++) o['k' + k] = k;
        function readAll(o) { let s = 0; for (let k = 0; k < 120; k++) s += o['k' + k]; return s; }
        const out = [readAll(o), Object.keys(o).length, Object.keys(o).slice(0, 3).join()];
        delete o.k60;
        out.push(Object.keys(o)[60], o.k61, 'k60' in o);
        function make(n, tag) { const o = {}; for (let k = 0; k < n; k++) o['p' + k] = k; o[tag] = -1; return o; }
        const a = make(70, 'x'), b = make(70, 'y'), c = make(50, 'z'), d = make(70, 'x');
        function pick(o) { return o.p65 + o.p69 + (o.x === undefined ? 0 : o.x); }
        let t = [];
        for (let i = 0; i < 300; i++) t = [pick(a), pick(b), pick(c), pick(d)];
        out.push(a.x, b.x, b.y, c.p60, c.z === -1 ? 60 : 0, Object.keys(c)[50]);
        out.push(Object.keys(b).slice(68).join(), 'y' in a, t.map(String).join());
        out.join('|');
        """);
    // A frameless function that writes a field of an object with 300 fields needs no frame.
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(
              Engine.compile(
                  """
                  function Big() { for (let k = 0; k < 300; k++) this['f' + k] = k; }
                  const big = new Big();
                  function touch(o) { o.f250 = o.f250 + 1; return o.f10 + o.f299 + o.f250; }
                  function many() { let r = 0; for (let i = 0; i < 100; i++) r = touch(big); return r; }
                  for (let i = 0; i < 5; i++) many();
                  """));
          long before = Checks.framed(realm);
          Object result = realm.run(Engine.compile("many()"));
          assertThat(result).isEqualTo(10d + 299 + 850);
          // Only the call of many from the script can need a frame.
          if (mode != ExecutionMode.BASELINE)
            assertThat(Checks.framed(realm)).isLessThanOrEqualTo(before + 1);
          return result;
        });
  }

  // A site that remembers a property of a prototype sees each later change on the way to it.
  @Test
  void prototypeHits() {
    String classes =
        """
        function P() { this.a = 1; }
        P.prototype.m = function () { return 'm1'; };
        P.prototype.v = 10;
        function Q() { P.call(this); this.b = 2; }
        Q.prototype = Object.create(P.prototype);
        Q.prototype.n = function () { return 'n1'; };
        function R() { Q.call(this); }
        R.prototype = Object.create(Q.prototype);
        function readP(o) { return o.m() + ':' + o.v; }
        function read(o) { return o.m() + ':' + o.v + ':' + o.n(); }
        const p = new P(), q = new Q(), r = new R();
        // A write to a captured variable makes the call need a frame, so this reads in a frame.
        let framedCalls = 0;
        function readF(o) { framedCalls++; return o.m() + ':' + o.v + ':' + o.n(); }
        const out = [];
        function warm() { for (let i = 0; i < 300; i++) { readP(p); read(q); read(r); readF(q); readF(r); } }
        function all() {
          warm();
          const framed = readF(q) + readF(r);
          out.push(readP(p) + '/' + read(q) + '/' + read(r) + (framed === read(q) + read(r) ? '' : '!' + framed));
        }
        all();
        """;
    script(
        "m1:10/m1:10:n1/m1:10:n1|m2:10/m2:10:n1/m2:10:n1|m2:10/mq:10:n1/mq:10:n1"
            + "|m2:g/mq:g:n1/mq:g:n1|m2:g/m2:g:n1/m2:g:n1|m2:g/m2:g:n1/own:g:n1"
            + "|m2:g/swap:5:sn/own:g:n1|m2:g/swap:5:sn/own:7:n1|A,B,A,B|,late,late",
        classes
            + """
            P.prototype.m = function () { return 'm2'; };
            all();
            Q.prototype.m = function () { return 'mq'; };
            all();
            Object.defineProperty(P.prototype, 'v', { get() { return 'g'; }, configurable: true });
            all();
            delete Q.prototype.m;
            all();
            r.m = () => 'own';
            all();
            Object.setPrototypeOf(q, { m() { return 'swap'; }, v: 5, n() { return 'sn'; } });
            all();
            Object.defineProperty(Q.prototype, 'v', { value: 7, writable: true, configurable: true });
            all();
            const A = { k: 'A' }, B = { k: 'B' };
            function rk(o) { return o.k; }
            const ka = Object.create(A), kb = Object.create(B);
            let ks = [];
            for (let i = 0; i < 300; i++) ks = [rk(ka), rk(kb), rk(Object.create(A)), rk(Object.create(B))];
            out.push(ks.join());
            function rz(o) { return o.zz; }
            const zs = [];
            for (let i = 0; i < 300; i++) rz(p);
            zs.push(rz(p));
            Object.prototype.zz = 'late';
            zs.push(rz(p), rz({}));
            delete Object.prototype.zz;
            out.push(zs.join());
            out.join('|');
            """);
    // An add that a cache knows must still see a setter or a read-only property that a
    // prototype gains later. It must also see a receiver that becomes non-extensible.
    script(
        "0,1|set:5|1|TypeError|x,y|false|cnt:1",
        classes
            + """
            function setW(o, v) { o.w = v; return o.w; }
            let w = [];
            for (let i = 0; i < 300; i++) w = [setW(new P(), 0), setW(new P(), 1)];
            out.length = 0;
            out.push(w.join());
            Object.defineProperty(P.prototype, 'w', { set(v) { this._w = 'set:' + v; }, get() { return this._w; }, configurable: true });
            out.push(setW(new P(), 5));
            function setU(o, v) { o.u = v; return o.u; }
            function strictU(o, v) { 'use strict'; o.u = v; return o.u; }
            for (let i = 0; i < 300; i++) { setU(new P(), 0); strictU(new P(), 0); }
            Object.defineProperty(P.prototype, 'u', { value: 1, writable: false });
            out.push(setU(new P(), 2));
            try { strictU(new P(), 2); out.push('none'); } catch (e) { out.push(e.name); }
            function addS(o) { o.s = 'y'; return Object.keys(o).join(); }
            for (let i = 0; i < 300; i++) addS({ x: 1 });
            out.push(addS({ x: 1 }).replace('s', 'y'));
            const shut = Object.preventExtensions({ x: 1 });
            addS(shut);
            out.push('s' in shut);
            let cnt = 0;
            function addT(o) { o.t = 1; return o.t; }
            for (let i = 0; i < 300; i++) addT({ x: 1 });
            Object.defineProperty(Object.prototype, 't', { set(v) { cnt++; }, get() { return 'cnt:' + cnt; }, configurable: true });
            out.push(addT({ x: 1 }));
            delete Object.prototype.t;
            out.join('|');
            """);
  }

  // The framed entry asks a site first only for an instruction that has one. A generator that
  // keeps no register in a JVM local still compiles.
  @Test
  void framedSites() {
    script(
        "true|99false,2",
        """
        function* g() { function h() { yield = 1; } }
        function* values(o) { var t = this; yield o.x + String(t === undefined); yield Math.max(1, 2); }
        var r = [];
        for (var i = 0; i < 100; i++) r = [...values({ x: i })];
        g().next().done + '|' + r.join();
        """);
  }

  // A site with a few shapes keeps them all, so later reads and writes do not miss.
  @Test
  void polymorphicSites() {
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(
              Engine.compile(
                  """
                  const shapes = [{ x: 1 }, { y: 0, x: 2 }, { z: 0, x: 3 }, { w: 0, x: 4 }];
                  function rx(o) { return o.x; }
                  function wx(o, v) { o.x = v; }
                  function run() { let s = 0; for (const o of shapes) { wx(o, o.x); s += rx(o); } return s; }
                  for (let i = 0; i < 300; i++) run();
                  """));
          long misses = realm.diagnostics().get("propertyCacheMisses");
          Object result =
              realm.run(Engine.compile("let s = 0; for (let i = 0; i < 50; i++) s += run(); s"));
          assertThat(result).isEqualTo(500d);
          assertThat(realm.diagnostics().get("propertyCacheMisses")).isEqualTo(misses);
          return result;
        });
  }

  // New objects of all constructors start with the same shape. A read in a constructor that all
  // classes share, as in Prototype's Class.create, finds its key on a different prototype for each
  // class. The site keeps an entry for each prototype, so later reads do not miss.
  @Test
  void sitesWithManyPrototypes() {
    each(
        mode -> {
          var realm = realm(mode);
          realm.run(
              Engine.compile(
                  """
                  var Class = {
                    create: function () { return function () { this.initialize.apply(this, arguments); }; }
                  };
                  var classes = [];
                  for (var k = 0; k < 12; k++) {
                    var C = Class.create(), proto = {};
                    proto['own' + k] = k;
                    proto.initialize = function (v) { this.v = v; };
                    C.prototype = proto;
                    classes.push(C);
                  }
                  function run() {
                    var s = 0;
                    for (var k = 0; k < classes.length; k++) s += new classes[k](k).v;
                    return s;
                  }
                  for (var i = 0; i < 300; i++) run();
                  """));
          long misses = realm.diagnostics().get("propertyCacheMisses");
          Object result =
              realm.run(Engine.compile("var s = 0; for (var i = 0; i < 50; i++) s += run(); s"));
          assertThat(result).isEqualTo(3300d);
          assertThat(realm.diagnostics().get("propertyCacheMisses")).isEqualTo(misses);
          return result;
        });
  }

  // Reads and writes through prototypes and many shapes stop at the same step, with the same
  // stack, in every mode. This is true in code with and without a frame.
  @Test
  void propertySiteStops() {
    String work =
        """
        function P(i) { this.a = i; }
        P.prototype.m = function () { return this.a; };
        function Q(i) { P.call(this, i); this['b' + (i % 3)] = 1; }
        Q.prototype = Object.create(P.prototype);
        let captured = 0;
        function framedUse(o) { captured++; o.c = o.m() + 1; return o.c; }
        function use(o) { o.c = o.m() + 1; return o.c; }
        function work() {
          let r = 0;
          for (let i = 0; ; i++) {
            const o = i % 2 ? new Q(i) : new P(i);
            r = r + use(o) + framedUse(o);
            mark(i, r);
          }
        }
        for (let i = 0; i < 300; i++) { use(new Q(i)); use(new P(i)); framedUse(new Q(i)); }
        """;
    for (int budget = 100_000; budget < 100_060; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm =
                Realm.builder()
                    .stepCounting(level)
                    .budget(limit, 5)
                    .execution(mode)
                    .captureStack()
                    .build();
            realm.function("mark", (context, args) -> marks.add(args.get(0) + ":" + args.get(1)));
            realm.run(Engine.compile(work, "stops.js"));
            assertThatThrownBy(() -> realm.run(Engine.compile("work()")))
                .isInstanceOfSatisfying(
                    JsException.class,
                    e -> {
                      assertThat(e.kind().jsName()).isEqualTo("Cancelled");
                      marks.add(e.frames());
                    });
            return marks;
          });
    }
  }
}
