package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.fails;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

public class PropertySiteChecks {
  private static long hits(Realm realm) {
    return realm.diagnostics().get("propertyCacheHits");
  }

  // The number of cache hits in the last of some runs of a script.
  private static long hitsOfLastRun(Realm realm, String js, Object expected) {
    var script = Engine.compile(js);
    for (int k = 0; k < 8; k++) assertThat(realm.run(script)).isEqualTo(expected);
    long before = hits(realm);
    assertThat(realm.run(script)).isEqualTo(expected);
    return hits(realm) - before;
  }

  private static Realm realm(ExecutionMode mode) {
    return Realm.builder().execution(mode).build();
  }

  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void symbolKeyKeepsShape(ExecutionMode mode) {
    var realm = realm(mode);
    realm.run(
        Engine.compile(
            """
            function P() { this.x = 1; }
            P.prototype.m = function () { return 2; };
            P.prototype[Symbol.iterator] = function () { return [].values(); };
            var instance = new P();
            var call = function (o) { return o.m(); };
            """));
    assertThat(hitsOfLastRun(realm, "call(instance);", 2d)).isGreaterThan(0);
  }

  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void symbolKeysKeepTheirOrder(ExecutionMode mode) {
    var realm = realm(mode);
    assertThat(
            realm.run(
                Engine.compile(
                    """
                    const a = Symbol('a'), b = Symbol('b');
                    const o = { x: 1 };
                    o[a] = 2;
                    o.y = 3;
                    o[b] = 4;
                    o[1] = 5;
                    const first = Reflect.ownKeys(o).map(String).join();
                    delete o[a];
                    o[a] = 6;
                    const second = Reflect.ownKeys(o).map(String).join();
                    Object.defineProperty(o, b, { value: 7, enumerable: false });
                    const copy = Object.assign({}, o);
                    [first, second, o[a], o[b], Object.getOwnPropertySymbols(copy).length,
                      JSON.stringify(o), Object.keys(o).join(), a in o, o.hasOwnProperty(b)].join('|');
                    """)))
        .isEqualTo(
            "1,x,y,Symbol(a),Symbol(b)|1,x,y,Symbol(b),Symbol(a)|6|7|1|"
                + "{\"1\":5,\"x\":1,\"y\":3}|1,x,y|true|true");
  }

  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void instanceofPaths(ExecutionMode mode) {
    var realm = realm(mode);
    assertThat(
            realm.run(
                Engine.compile(
                    """
                    function A() {}
                    function B() {}
                    B.prototype = Object.create(A.prototype);
                    const b = new B();
                    class Even { static [Symbol.hasInstance](n) { return n % 2 === 0; } }
                    const Bound = A.bind(null);
                    const seen = [];
                    const proxy = new Proxy({}, {
                      getPrototypeOf(t) { seen.push('trap'); return B.prototype; }
                    });
                    const child = Object.create(proxy);
                    function Late() {}
                    const late = new Late();
                    Object.defineProperty(Late, Symbol.hasInstance, { value: () => true });
                    function Moved() {}
                    Object.setPrototypeOf(Moved, { [Symbol.hasInstance]: () => 'yes' });
                    const callable = new Proxy(function () {}, {
                      get(t, k) { return k === 'prototype' ? A.prototype : t[k]; }
                    });
                    [b instanceof A, b instanceof B, {} instanceof A, 1 instanceof A,
                      2 instanceof Even, 3 instanceof Even, b instanceof Bound,
                      child instanceof A, seen.length, 5 instanceof Late, late instanceof Late,
                      {} instanceof Moved, b instanceof callable].join();
                    """)))
        .isEqualTo("true,true,false,false,true,false,true,true,1,true,true,true,true");
    fails(
        "TypeError",
        () -> realm.run(Engine.compile("function F() {} F.prototype = 1; ({}) instanceof F;")));
    fails("TypeError", () -> realm.run(Engine.compile("({}) instanceof {};")));
  }

  // The sites test the first entry with the shape and slots that the object keeps in its
  // fields. Each change of the properties must change that copy also.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void sitesSeeEachChangeOfShapeAndSlots(ExecutionMode mode) {
    var realm = realm(mode);
    realm.run(
        Engine.compile(
            """
            function A() {}
            A.prototype.m = function () { return 'a'; };
            function B(x) { this.x = x; }
            B.prototype = Object.create(A.prototype);
            var read = function (o) { return o.x + ':' + o.m(); };
            var write = function (o, v) { o.x = v; return o.x; };
            var add = function (o, v) { o.y = v; return o.y; };
            var literal = function () { return { x: 1 }; };
            var b = new B(1);
            """));
    for (int k = 0; k < 40; k++) {
      realm.run(Engine.compile("read(new B(2)); write(new B(2), 3); add(new B(2), 4);"));
    }
    assertThat(hitsOfLastRun(realm, "read(b);", "1:a")).isGreaterThan(0);
    assertThat(
            realm.run(
                Engine.compile(
                    """
                    const results = [];
                    const l = literal();
                    results.push(write(l, 5), literal().x);
                    A.prototype.m = function () { return 'changed'; };
                    results.push(read(b));
                    B.prototype.m = function () { return 'nearer'; };
                    results.push(read(b));
                    const d = new B(6);
                    delete d.x;
                    d.x = 7;
                    results.push(read(d), write(d, 8));
                    let set = 0;
                    Object.defineProperty(A.prototype, 'y', { set(v) { set = v; }, configurable: true });
                    results.push(add(new B(9), 10), set);
                    Object.defineProperty(A.prototype, 'y', { value: 'fixed' });
                    results.push(add(new B(9), 11));
                    const frozen = Object.preventExtensions(new B(1));
                    results.push(write(frozen, 12), add(new B(1), 13));
                    results.join();
                    """)))
        .isEqualTo("5,1,1:changed,1:nearer,7:nearer,8,,10,fixed,12,fixed");
  }

  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void stringReceiverSites(ExecutionMode mode) {
    var realm = realm(mode);
    realm.run(Engine.compile("var code = function (s) { return s.charCodeAt(0); };"));
    assertThat(hitsOfLastRun(realm, "code('a');", 97d)).isGreaterThan(0);
    assertThat(
            realm.run(
                Engine.compile(
                    """
                    const results = [];
                    String.prototype.charCodeAt = function () { return 42; };
                    results.push(code('a'));
                    Object.defineProperty(String.prototype, 'charCodeAt',
                      { get() { return () => 7; } });
                    results.push(code('a'));
                    const missing = function (s) { return s.nothing; };
                    results.push(missing('a'), missing('a'));
                    Object.prototype.nothing = 'found';
                    results.push(missing('a'));
                    results.join();
                    """)))
        .isEqualTo("42,7,,,found");
  }

  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void arrayReceiverSites(ExecutionMode mode) {
    var realm = realm(mode);
    realm.run(
        Engine.compile("var code = function (a) { a.push(1); return a.pop(); }; var array = [];"));
    assertThat(hitsOfLastRun(realm, "code(array);", 1d)).isGreaterThan(0);
    assertThat(
            realm.run(
                Engine.compile(
                    """
                    const results = [];
                    const own = [];
                    own.pop = () => 'own';
                    results.push(code(own), code(array));
                    Array.prototype.pop = function () { return 'replaced'; };
                    results.push(code(array));
                    Object.setPrototypeOf(Array.prototype, { pop: 'inherited' });
                    delete Array.prototype.pop;
                    try { code(array); } catch (e) { results.push(e.name); }
                    const index = function (m) { return m.index; };
                    results.push(index(/b/.exec('ab')), index(/b/.exec('xab')), index([]));
                    const length = function (o) { return o.length; };
                    const child = Object.create([1, 2]);
                    results.push(length(child), length(child), length({}), length([]));
                    results.join();
                    """)))
        .isEqualTo("own,1,replaced,TypeError,1,2,,2,2,,0");
  }

  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void functionAndRegExpReceiverSites(ExecutionMode mode) {
    var realm = realm(mode);
    realm.run(
        Engine.compile(
            """
            var code = function (f) { return f.call(null, 2) + f.length; };
            var fn = function (x) { return x * 3; };
            var test = function (r) { return r.test('abc'); };
            var regex = /b/;
            """));
    assertThat(hitsOfLastRun(realm, "code(fn);", 7d)).isGreaterThan(0);
    assertThat(hitsOfLastRun(realm, "test(regex);", true)).isGreaterThan(0);
    assertThat(
            realm.run(
                Engine.compile(
                    """
                    const results = [code(Math.abs)];
                    Function.prototype.call = function () { return 10; };
                    results.push(code(fn));
                    const proto = function (f) { return typeof f.prototype; };
                    results.push(proto(function () {}), proto(() => 1), proto(Math.max));
                    const caller = function (f) { try { return f.caller; } catch (e) { return e.name; } };
                    results.push(caller(function () { 'use strict'; }));
                    RegExp.prototype.test = function () { return 'mine'; };
                    results.push(test(regex));
                    results.join();
                    """)))
        .isEqualTo("3,11,object,undefined,undefined,TypeError,mine");
  }

  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void forInOverShapes(ExecutionMode mode) {
    var realm = realm(mode);
    assertThat(
            realm.run(
                Engine.compile(
                    """
                    function keys(o) { const out = []; for (const k in o) out.push(k); return out.join(''); }
                    function Node() { this.a = 1; this.b = 2; this.c = 3; }
                    const n = new Node(), list = [7, 8, 9];
                    const results = [keys(n), keys(n), keys(list), keys(list)];
                    const gone = [];
                    for (const k in n) { gone.push(k); delete n.b; n.d = 4; }
                    const shrink = [];
                    for (const k in list) { shrink.push(k); list.length = 1; }
                    results.push(gone.join(''), shrink.join(''));
                    Node.prototype.p = 1;
                    results.push(keys(new Node()));
                    Object.defineProperty(Object.prototype, 'toString', { enumerable: true });
                    results.push(keys({ x: 1 }), keys([1]));
                    delete Object.prototype.toString;
                    Array.prototype[3] = 'x';
                    results.push(keys([1, 2]), keys({ y: 1 }));
                    Object.setPrototypeOf(Node.prototype, { q: 1 });
                    results.push(keys(new Node()), keys([, 1]));
                    const hidden = { s: 1 };
                    Object.defineProperty(hidden, 't', { value: 1, enumerable: false });
                    results.push(keys(hidden), keys(Object.create(hidden)));
                    results.join('|');
                    """)))
        .isEqualTo("abc|abc|012|012|ac|0|abcp|xtoString|0|013|y|abcpq|13|s|s");
  }
}
