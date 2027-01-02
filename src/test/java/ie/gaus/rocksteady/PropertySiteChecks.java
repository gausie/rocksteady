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

  // A construction remembers the prototype of its function and the size of the objects that it
  // made. A constructor site remembers the adds. Each change below must reach the next new object.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void constructionsSeeEachChange(ExecutionMode mode) {
    var realm = realm(mode);
    realm.run(
        Engine.compile(
            """
            function P(x, y) { this.x = x; this.y = y; }
            function Q(n) { for (var i = 0; i < n; i++) this['k' + i] = i; this.last = n; }
            function S(v) { 'use strict'; this.a = v; Object.preventExtensions(this); this.b = v; }
            function T() { this.a = 1; if (new.target !== T) this.other = true; }
            function R() { this.a = 1; return { b: 2 }; }
            class C { constructor(v) { this.v = v; } get w() { return this.v + 1; } }
            class D extends C { constructor(v) { super(v); this.d = v * 2; } }
            var make = function (f, a, b) { return new f(a, b); };
            var sum = function (o) { return o.x + o.y; };
            """));
    for (int k = 0; k < 60; k++)
      realm.run(
          Engine.compile(
              "sum(make(P, 1, 2)); make(Q, 3); make(T); make(R); make(C, 1); make(D, 1);"));
    assertThat(
            realm.run(
                Engine.compile(
                    """
                    const results = [sum(make(P, 1, 2))];
                    const old = P.prototype;
                    P.prototype = { z: 'new' };
                    const p = make(P, 3, 4);
                    results.push(sum(p), p.z, p instanceof P, Object.getPrototypeOf(p) === old);
                    P.prototype = 7;
                    results.push(Object.getPrototypeOf(make(P, 1, 1)) === Object.prototype);
                    Object.defineProperty(P, 'prototype', { value: old });
                    results.push(Object.getPrototypeOf(make(P, 1, 1)) === old);
                    let seen = 0;
                    Object.defineProperty(old, 'y', { set(v) { seen = v; }, configurable: true });
                    const s = make(P, 5, 6);
                    results.push(s.x, s.hasOwnProperty('y'), seen);
                    Object.defineProperty(old, 'y', { value: 'fixed' });
                    const f = make(P, 5, 6);
                    results.push(f.y, f.hasOwnProperty('y'));
                    const q = make(Q, 40);
                    results.push(q.k0, q.k39, q.last, Object.keys(q).length, make(Q, 2).last);
                    try { make(S, 1); results.push('no error'); } catch (e) { results.push(e.name); }
                    results.push(make(T).other, Reflect.construct(T, [], P).other);
                    results.push(Object.getPrototypeOf(Reflect.construct(T, [], P)) === old);
                    results.push(JSON.stringify(make(R)), make(C, 4).w, make(D, 4).w, make(D, 4).d);
                    results.push(make(D, 1) instanceof C, Object.keys(make(D, 3)).join(''));
                    results.join();
                    """)))
        .isEqualTo(
            "3,7,new,true,false,true,true,5,false,6,fixed,false,0,39,40,41,2,TypeError,"
                + ",true,true,{\"b\":2},5,5,8,true,vd");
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

  private static long searches(Realm realm) {
    return realm.diagnostics().get("propertySiteSearches");
  }

  private static long writeSearches(Realm realm) {
    return realm.diagnostics().get("propertyWriteSearches");
  }

  // The method of a site answers the reads of string and array receivers and the own methods of
  // an object without the general search, after the site has learned them.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void siteMethodsAnswerStringsAndArrays(ExecutionMode mode) {
    var realm = realm(mode);
    realm.run(
        Engine.compile(
            """
            var Chars = { code: function (s, i) { return s.charCodeAt(i); } };
            var sum = function (s) {
              var t = 0;
              for (var i = 0; i < s.length; i++) t += s.charCodeAt(i) + Chars.code(s, i);
              return t;
            };
            var stack = function (a) {
              a.push(1);
              a.push(2);
              var n = a.length;
              return n + a.pop() + a.pop();
            };
            var run = function () {
              var t = 0;
              for (var k = 0; k < 200; k++) t += sum('ab') + stack([]);
              return t;
            };
            """));
    var script = Engine.compile("run();");
    for (int k = 0; k < 40; k++) assertThat(realm.run(script)).isEqualTo(200 * (390d + 5));
    long before = searches(realm);
    assertThat(realm.run(script)).isEqualTo(200 * (390d + 5));
    if (mode != ExecutionMode.BASELINE) assertThat(searches(realm) - before).isZero();
  }

  // A long concatenation makes a rope. Each site method tests for its kind of receiver, and a rope
  // fails each test. A site that sees a rope must call the search at once. Then C2 copies no test
  // into a loop on the rope, which it can copy again for each result of the test.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void ropeSitesCallTheSearch(ExecutionMode mode) {
    var realm = realm(mode);
    realm.run(
        Engine.compile(
            """
            var code = function (s) { return s.charCodeAt(1); };
            var rope = 'a';
            for (var i = 0; i < 80; i++) rope += 'b';
            var warm = function () { for (var k = 0; k < 200; k++) code(rope); };
            var run = function () {
              var t = 0;
              for (var k = 0; k < 100; k++) t += code('abc');
              return t;
            };
            """));
    for (int k = 0; k < 40; k++) realm.run(Engine.compile("warm();"));
    var script = Engine.compile("run();");
    long before = searches(realm);
    assertThat(realm.run(script)).isEqualTo(100 * 98d);
    if (mode != ExecutionMode.BASELINE) assertThat(searches(realm) - before).isEqualTo(100);
  }

  // A site that has selected the method for strings, arrays or own methods must see each change
  // and each other kind of receiver.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void siteMethodsSeeChanges(ExecutionMode mode) {
    var realm = realm(mode);
    realm.run(
        Engine.compile(
            """
            var Chars = { code: function (s) { return s.charCodeAt(0); } };
            var call = function (s) { return s.charCodeAt(0) + ':' + Chars.code(s); };
            var push = function (a) { a.push(3); return a.length + ':' + a.pop(); };
            var length = function (o) { return o.length; };
            var warm = function () {
              for (var k = 0; k < 200; k++) { call('a'); push([]); length('ab'); length([1]); }
            };
            """));
    for (int k = 0; k < 40; k++) realm.run(Engine.compile("warm();"));
    assertThat(
            realm.run(
                Engine.compile(
                    """
                    const results = [call('a'), push([]), length('abc'), length([1, 2])];
                    // The script replaces Array.prototype.push, so it keeps the built-in.
                    const log = Array.prototype.push.bind(results);
                    log(call({ charCodeAt: () => 'o' }));
                    log(push({ push() {}, pop: () => 'p', length: 'n' }));
                    log(length({ length: 'own' }), length(new String('xy')));
                    String.prototype.charCodeAt = function () { return 42; };
                    log(call('a'));
                    String.prototype.extra = 1;
                    log(call('a'));
                    Chars.code = function () { return 'own'; };
                    log(call('a'));
                    Array.prototype.pop = function () { return 'replaced'; };
                    log(push([]));
                    Array.prototype.push = function () { this[0] = 9; };
                    log(push([]));
                    const a = [];
                    a.pop = () => 'mine';
                    log(push(a));
                    results.join();
                    """)))
        .isEqualTo("97:97,1:3,3,2,o:o,n:p,own,2,42:42,42:42,42:own,1:replaced,1:replaced,1:mine");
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

  // A read site tests only its first entry inline. That entry can be for a key on a prototype,
  // can change to an own key of the same shape, or can become a getter. Each read must still find
  // the value that the key has now.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void firstEntryOfReadSite(ExecutionMode mode) {
    var realm = realm(mode);
    realm.run(
        Engine.compile(
            """
            function P() {}
            P.prototype.x = 'proto';
            P.prototype.m = function () { return 'pm'; };
            function Q() { this.x = 'own'; }
            Q.prototype.m = function () { return 'qm'; };
            var read = function (o) { return o.x; };
            var call = function (o) { return o.m(); };
            var p = new P(), q = new Q();
            """));
    for (int k = 0; k < 40; k++) {
      realm.run(Engine.compile("read(p); call(p);"));
    }
    assertThat(
            realm.run(
                Engine.compile(
                    """
                    const results = [];
                    for (let k = 0; k < 40; k++) results.push(read(p) + read(q) + call(p) + call(q));
                    const first = results[0], same = results.every(r => r === first);
                    const before = [read(p), read(q), call(p), call(q)];
                    Object.defineProperty(q, 'x', { get() { return 'getter'; } });
                    Q.prototype.m = function () { return 'changed'; };
                    const g = new Q();
                    Object.defineProperty(g, 'x', { get() { return 'g'; } });
                    const plain = new Q();
                    const after = [read(p), read(q), read(plain), read(g), call(p), call(q)];
                    P.prototype.x = 'moved';
                    after.push(read(p), read(new P()));
                    [first, same, before.join(), after.join()].join('|');
                    """)))
        .isEqualTo("protoownpmqm|true|proto,own,pm,qm|proto,getter,own,g,pm,changed,moved,moved");
  }

  // New objects keep their properties without a map until something needs one. Each kind of
  // change must give the same result as before, also after the code is optimized.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void newObjectsChangeAsBefore(ExecutionMode mode) {
    var realm = realm(mode);
    realm.run(
        Engine.compile(
            """
            function P(x, y) { this.x = x; this.y = y; }
            P.prototype.sum = function () { return this.x + this.y; };
            function make(i) { return i % 2 ? new P('a', 1) : { x: 'a', y: 1 }; }
            function run() {
              var out = [];
              for (var i = 0; i < 300; i++) {
                var o = make(i);
                var log = [];
                o.z = 2;
                log.push(Object.keys(o).join());
                o[3] = 'i';
                o[Symbol.for('s')] = 's';
                o.w = 4;
                log.push(Reflect.ownKeys(o).map(String).join());
                delete o.y;
                log.push(Object.keys(o).join(), 'y' in o, o.hasOwnProperty('x'));
                o.y = 5;
                log.push(JSON.stringify(o));
                Object.defineProperty(o, 'g', { get: function () { return this.x + 2; } });
                log.push(o.g, Object.getOwnPropertyDescriptor(o, 'g').enumerable);
                var keys = [];
                for (var k in o) keys.push(k);
                log.push(keys.join());
                var many = make(i + 1);
                for (var n = 0; n < 600; n++) many['k' + n] = n;
                log.push(many.k599, Object.keys(many).length, many.x);
                var frozen = Object.freeze(make(i));
                frozen.x = 'no';
                frozen.q = 'no';
                log.push(frozen.x, 'q' in frozen, Object.isFrozen(frozen));
                var sealed = Object.seal(make(i));
                sealed.x = 9;
                delete sealed.x;
                log.push(sealed.x);
                out.push(log.join(';'));
              }
              return out;
            }
            """));
    Object result = realm.run(Engine.compile("run().join('|')"));
    String[] lines = ((String) result).split("\\|");
    assertThat(lines).hasSize(300);
    assertThat(lines[298]).isEqualTo(lines[0]);
    assertThat(lines[299]).isEqualTo(lines[1]);
    String json = "{\"3\":\"i\",\"x\":\"a\",\"z\":2,\"w\":4,\"y\":5}";
    assertThat(lines[0])
        .isEqualTo(
            "x,y,z;3,x,y,z,w,Symbol(s);3,x,z,w;false;true;"
                + json
                + ";a2;false;3,x,z,w,y;599;602;a;a;false;true;9");
    // A constructed object also enumerates the method of its prototype.
    assertThat(lines[1])
        .isEqualTo(
            "x,y,z;3,x,y,z,w,Symbol(s);3,x,z,w;false;true;"
                + json
                + ";a2;false;3,x,z,w,y,sum;599;602;a;a;false;true;9");
  }

  // A site that sees more shapes than it keeps stops to learn entries after some misses. Its reads
  // and writes must still give the correct values.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void sitesWithManyShapesStopToLearn(ExecutionMode mode) {
    var realm = realm(mode);
    realm.run(
        Engine.compile(
            """
            var make = [];
            for (let k = 0; k < 8; k++)
              make.push(new Function('t', 'this.p' + k + ' = 0; this.type = t;'));
            var read = function (o) { return o.type; };
            var write = function (o, v) { o.type = v; return o.type; };
            var run = function () {
              let s = '';
              for (let k = 0; k < 8; k++) {
                const o = new make[k]('t' + k);
                s += read(o) + write(o, k);
              }
              return s;
            };
            """));
    String expected = "t00t11t22t33t44t55t66t77";
    for (int k = 0; k < 40; k++)
      assertThat(realm.run(Engine.compile("run();"))).isEqualTo(expected);
    long misses = realm.diagnostics().get("propertyCacheMisses");
    assertThat(realm.run(Engine.compile("run();"))).isEqualTo(expected);
    assertThat(realm.diagnostics().get("propertyCacheMisses")).isEqualTo(misses);
    assertThat(
            realm.run(
                Engine.compile(
                    """
                    const P = function () {};
                    P.prototype.type = 'proto';
                    const getter = { get type() { return 'getter'; } };
                    const frozen = Object.freeze({ type: 'frozen' });
                    [read(new P()), read(getter), read({}), read(frozen), write(new P(), 'w'),
                      write(frozen, 'x'), write({ a: 1 }, 'add')].join();
                    """)))
        .isEqualTo("proto,getter,,frozen,w,frozen,add");
  }

  // A method read whose holder is two prototypes up, as in DeltaBlue, a method read that finds
  // the same key on many prototypes of one shape, as Class.create of Prototype makes in RayTrace,
  // and a read of a method of Math do not use the general search after the site has learned them.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void siteMethodsAnswerDeepAndSharedMethods(ExecutionMode mode) {
    var realm = realm(mode);
    realm.run(
        Engine.compile(
            """
            function Base() {}
            Base.prototype.input = function () { return 1; };
            function Middle() {}
            Middle.prototype = new Base();
            function Leaf() {}
            Leaf.prototype = new Middle();
            var deep = function (o) { return o.input(); };
            var create = function () { return function () { this.initialize(); }; };
            var classes = [];
            for (var c = 0; c < 8; c++) {
              var k = create();
              k.prototype.initialize = new Function('this.v = ' + c + ';');
              classes.push(k);
            }
            var root = function (x) { return Math.sqrt(x); };
            var run = function () {
              var t = 0, leaf = new Leaf();
              for (var k = 0; k < 200; k++) {
                t += deep(leaf) + new classes[k & 7]().v + root(4);
              }
              return t;
            };
            """));
    var script = Engine.compile("run();");
    double expected = 200 * 3 + 25 * 28;
    for (int k = 0; k < 40; k++) assertThat(realm.run(script)).isEqualTo(expected);
    long before = searches(realm);
    assertThat(realm.run(script)).isEqualTo(expected);
    if (mode != ExecutionMode.BASELINE) assertThat(searches(realm) - before).isZero();
  }

  // The sites above must see each change along the prototypes and on Math.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void deepAndSharedMethodsSeeChanges(ExecutionMode mode) {
    var realm = realm(mode);
    realm.run(
        Engine.compile(
            """
            function Base() {}
            Base.prototype.input = function () { return 'base'; };
            function Middle() {}
            Middle.prototype = new Base();
            function Leaf() {}
            Leaf.prototype = new Middle();
            var deep = function (o) { return o.input(); };
            var create = function () { return function () { this.initialize(); }; };
            var classes = [];
            for (var c = 0; c < 8; c++) {
              var k = create();
              k.prototype.initialize = new Function('this.v = ' + c + ';');
              classes.push(k);
            }
            var make = function (k) { return new classes[k]().v; };
            var root = function (x) { return Math.sqrt(x); };
            var warm = function () {
              for (var k = 0; k < 200; k++) { deep(new Leaf()); make(k & 7); root(4); }
            };
            """));
    for (int k = 0; k < 40; k++) realm.run(Engine.compile("warm();"));
    assertThat(
            realm.run(
                Engine.compile(
                    """
                    const results = [deep(new Leaf()), make(3), root(9)];
                    Middle.prototype.input = function () { return 'middle'; };
                    results.push(deep(new Leaf()));
                    Leaf.prototype.input = function () { return 'leaf'; };
                    results.push(deep(new Leaf()));
                    delete Leaf.prototype.input;
                    delete Middle.prototype.input;
                    Object.defineProperty(Base.prototype, 'input', { get: () => () => 'getter' });
                    results.push(deep(new Leaf()));
                    const own = new Leaf();
                    Object.defineProperty(own, 'input', { value: () => 'own' });
                    results.push(deep(own));
                    classes[3].prototype.initialize = function () { this.v = 'changed'; };
                    results.push(make(3), make(4));
                    Object.setPrototypeOf(classes[5].prototype, { initialize() { this.v = 'up'; } });
                    delete classes[5].prototype.initialize;
                    results.push(make(5));
                    Math.sqrt = function () { return 'replaced'; };
                    results.push(root(9));
                    delete Math.sqrt;
                    Object.prototype.sqrt = () => 'inherited';
                    results.push(root(9));
                    results.join();
                    """)))
        .isEqualTo("base,3,3,middle,leaf,getter,own,changed,4,up,replaced,inherited");
  }

  // Syntax trees have nodes of many shapes that all keep type in the first slot. A site that reads
  // type from these nodes must not call the search, and it must still give the correct value for
  // each other receiver. Realms share the sites of the same source, so the source of read is not
  // the same as in the other checks.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void sitesReadOneSlotOfManyShapes(ExecutionMode mode) {
    var realm = realm(mode);
    realm.run(
        Engine.compile(
            """
            var make = [];
            for (let k = 0; k < 8; k++)
              make.push(new Function('t', 'this.type = t; this.p' + k + ' = 0;'));
            var read = function (node) { return node.type; };
            var nodes = [];
            for (let k = 0; k < 8; k++) nodes.push(new make[k]('t' + k));
            var run = function () {
              let t = 0;
              for (let n = 0; n < 20; n++)
                for (let k = 0; k < 8; k++) if (read(nodes[k]) !== undefined) t++;
              return t;
            };
            """));
    var script = Engine.compile("run();");
    for (int k = 0; k < 40; k++) assertThat(realm.run(script)).isEqualTo(160d);
    long before = searches(realm);
    assertThat(realm.run(script)).isEqualTo(160d);
    if (mode != ExecutionMode.BASELINE) assertThat(searches(realm) - before).isZero();
    assertThat(
            realm.run(
                Engine.compile(
                    """
                    const P = function () {};
                    P.prototype.type = 'proto';
                    const f = function () {};
                    f.type = 'function';
                    const deleted = { type: 'x', q: 1 };
                    delete deleted.q;
                    deleted.type = 'dictionary';
                    const computed = {};
                    computed['ty' + 'pe'] = 'computed';
                    const changed = new make[3]('old');
                    changed.type = 'new';
                    [read(new P()), read({ get type() { return 'getter'; } }), read({}),
                      read({ kind: 1, type: 'second' }), read(Object.freeze({ type: 'frozen' })),
                      read(f), read(deleted), read(computed), read(changed), read([]),
                      read('s'), read(nodes[5])].join();
                    """)))
        .isEqualTo("proto,getter,,second,frozen,function,dictionary,computed,new,,,t5");
  }

  // DeltaBlue reads direction from constraints of one shape at a site that learned a rare shape
  // last. The inline test must come back to the shape that the site reads again.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void sitesTestTheOwnEntryThatHits(ExecutionMode mode) {
    var realm = realm(mode);
    realm.run(
        Engine.compile(
            """
            function Constraint() { this.v1 = 1; this.v2 = 2; this.direction = 3; }
            var common = new Constraint();
            var rare = { direction: 4 };
            var direction = function (constraint) { return constraint.direction; };
            var run = function (c, last) {
              var t = 0;
              for (var k = 0; k < 100; k++) t += direction(c);
              return last ? t + direction(last) : t;
            };
            """));
    var script = Engine.compile("run(common);");
    for (int k = 0; k < 40; k++) assertThat(realm.run(script)).isEqualTo(300d);
    assertThat(realm.run(Engine.compile("run(common, rare);"))).isEqualTo(304d);
    assertThat(realm.run(script)).isEqualTo(300d);
    long before = searches(realm);
    assertThat(realm.run(script)).isEqualTo(300d);
    if (mode != ExecutionMode.BASELINE) assertThat(searches(realm) - before).isZero();
    assertThat(realm.run(Engine.compile("direction(rare) + direction(common);"))).isEqualTo(7d);
  }

  // Acorn writes type and end to syntax nodes of many shapes that keep each key in the same slot.
  // A site that writes to these nodes must not call the search, and it must still do the correct
  // write for each other receiver. An object literal and a function keep some keys read-only.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void sitesWriteOneSlotOfManyShapes(ExecutionMode mode) {
    var realm = realm(mode);
    realm.run(
        Engine.compile(
            """
            var make = [];
            for (let k = 0; k < 8; k++)
              make.push(new Function('this.type = 0; this.start = 0; this.q' + k + ' = 0;'));
            var finish = function (node, type) { node.type = type; return node; };
            var nodes = [];
            for (let k = 0; k < 8; k++) nodes.push(new make[k]());
            var run = function () {
              let t = 0;
              for (let n = 0; n < 20; n++)
                for (let k = 0; k < 8; k++) t += finish(nodes[k], k).type;
              return t;
            };
            """));
    var script = Engine.compile("run();");
    for (int k = 0; k < 40; k++) assertThat(realm.run(script)).isEqualTo(560d);
    long before = writeSearches(realm);
    assertThat(realm.run(script)).isEqualTo(560d);
    if (mode != ExecutionMode.BASELINE) assertThat(writeSearches(realm) - before).isZero();
    assertThat(
            realm.run(
                Engine.compile(
                    """
                    const f = function () {};
                    f.type = 'function';
                    const frozen = Object.freeze({ type: 'frozen' });
                    const readOnly = Object.defineProperty({}, 'type', { value: 'fixed' });
                    const setter = { set type(v) { this.seen = v; } };
                    const deleted = { type: 'x', q: 1 };
                    delete deleted.q;
                    const computed = {};
                    computed['ty' + 'pe'] = 'old';
                    [finish(f, 'f').type, finish(frozen, 'f').type, finish(readOnly, 'f').type,
                      finish(setter, 's').seen, finish(deleted, 'd').type,
                      finish(computed, 'c').type, finish({}, 'e').type,
                      finish({ kind: 1, type: 0 }, 'k').type, finish(nodes[2], 'n').type].join();
                    """)))
        .isEqualTo("f,frozen,fixed,s,d,c,e,k,n");
  }
}
