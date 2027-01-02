package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.fails;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.*;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Element access, integer conversion and operators. The fast paths must give the results, steps and
 * stops of the general path in every mode.
 */
final class ElementChecks {
  private static Realm realm(ExecutionMode mode) {
    return Realm.builder().stepCounting(level).budget(50_000_000).execution(mode).build();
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

  // Runs the script in each mode and checks that each mode gives the expected value.
  private static void script(String expected, String source) {
    each(
        mode -> {
          Object result = realm(mode).run(Engine.compile(source));
          assertThat(result).isEqualTo(expected);
          return result;
        });
  }

  // The functions run often enough to get optimized code first, then see the edge cases. The
  // operands come from an array, so the code cannot fold them.
  private static final String INT32_VALUES =
      """
      var values = [0, -0, 1.5, -1.5, NaN, Infinity, -Infinity, 2147483647, 2147483648,
        -2147483648, -2147483649, 4294967295, 4294967296, 4294967297, -4294967297, 4294967296.5,
        1e20, -1e20, 9007199254740992, 9007199254740994, 1.7976931348623157e308, 5e-324, 31, 32,
        33, -1];
      """;

  @Test
  void int32Conversions() {
    script(
        "0,0,1,-1,0,0,0,2147483647,-2147483648,-2147483648,2147483647,-1,0,1,-1,0,"
            + "1661992960,-1661992960,0,2,0,0,31,32,33,-1|Infinity|"
            + "0,0,1,4294967295,0,0,0,2147483647,2147483648,2147483648,2147483647,4294967295,0,1,"
            + "4294967295,0,1661992960,2632974336,0,2,0,0,31,32,33,4294967295|"
            + "-1,-1,-2,0,-1,-1,-1,-2147483648,2147483647,2147483647,-2147483648,0,-1,-2,0,-1,"
            + "-1661992961,1661992959,-1,-3,-1,-1,-32,-33,-34,0|"
            + "1,1,2,-2147483648,1,1,1,-2147483648,1,1,-2147483648,-2147483648,1,2,"
            + "-2147483648,1,1,1,1,4,1,1,-2147483648,1,2,-2147483648|"
            + "0,0,1,1,0,0,0,1,0,0,1,1,0,1,1,0,0,0,0,0,0,0,1,0,1,1|"
            + "1,1,0,-2,1,1,1,2147483646,-2147483647,-2147483647,2147483646,-2,1,0,-2,1,"
            + "1661992961,-1661992959,1,3,1,1,30,33,32,-2|"
            + "0,0,0,-1,0,0,0,0,-1,-1,0,-1,0,0,-1,0,0,-1,0,0,0,0,0,0,0,-1|"
            + "0,0,1,4294967295,0,0,0,2147483647,2147483648,2147483648,2147483647,4294967295,0,1,"
            + "4294967295,0,1661992960,2632974336,0,2,0,0,31,32,33,4294967295|"
            + "0,0,1,255,0,0,0,255,0,0,255,255,0,1,255,0,0,0,0,2,0,0,31,32,33,255|"
            + "0,0,2,0,0,255,0,255,255,0,0,255,255,255,0,255,255,0,255,255,255,0,31,32,33,0|"
            + "0,0,1,-1,0,0,0,-1,0,0,-1,-1,0,1,-1,0,0,0,0,2,0,0,31,32,33,-1|"
            + "0,0,1,-1,0,0,0,2147483647,-2147483648,-2147483648,2147483647,-1,0,1,-1,0,"
            + "1661992960,-1661992960,0,2,0,0,31,32,33,-1",
        INT32_VALUES
            + """
            function or(x) { return x | 0; }
            function unsigned(x) { return x >>> 0; }
            function not(x) { return ~x; }
            function shift(x) { return 1 << x; }
            function and(x) { return x & 1; }
            function xor(x) { return x ^ 1; }
            function sar(x) { return x >> 31; }
            function generic(x) { return x >>> '0'; }
            function store(t, x) { t[0] = x; return t[0]; }
            var out = [], i, k;
            for (i = 0; i < 3000; i++) {
              or(i * 0.5); unsigned(i); not(i); shift(i); and(i); xor(i); sar(i); generic(i);
            }
            var fns = [or, unsigned, not, shift, and, xor, sar, generic];
            out.push(values.map(or).join(), 1 / or(-0));
            for (k = 1; k < fns.length; k++) out.push(values.map(fns[k]).join());
            var u8 = new Uint8Array(1), c8 = new Uint8ClampedArray(1), i8 = new Int8Array(1);
            var i32 = new Int32Array(1);
            for (i = 0; i < 3000; i++) { store(u8, i); store(c8, i); store(i8, i); store(i32, i); }
            for (var t of [u8, c8, i8, i32]) out.push(values.map(x => store(t, x)).join());
            out.join('|');
            """);
  }

  // Reads and writes at keys that are not indices of present elements must take the general
  // path: holes, keys out of range, negative, fractional and string keys, getters and setters on
  // Array.prototype, read-only elements and frozen arrays.
  @Test
  void elementEdges() {
    script(
        "3|1||||neg||frac||7|seven|1|3|"
            + "proto:5|got9|3,1,2,,,proto:11,,,,,9|set:11,undefined|"
            + "1,2,3|1,2,3|1,8,3,4|u,v,,,,,,,,,,x|length 3|"
            + "1,0,0,0,7,0,0,0,undefined,|"
            + "1,2,3,4,5,6|1,2,3,4,5,6!|-0:1",
        """
        function read(a, i) { return a[i]; }
        function write(a, i, v) { a[i] = v; return a; }
        function strictWrite(a, i, v) { 'use strict'; a[i] = v; return a; }
        var a = [3, 1, 2], i, out = [];
        for (i = 0; i < 3000; i++) { read(a, i % 3); write([0, 0, 0], i % 3, i); }
        a[-1] = 'neg'; a[1.5] = 'frac'; a['7'] = 'seven';
        out.push(read(a, 0), read(a, 1), read(a, 3), read(a, 4294967295), read(a, NaN),
          read(a, -1), read(a, -2), read(a, 1.5), read(a, 2.5), read(a, '7') === 'seven' ? 7 : 0,
          read(a, 7), read(a, '1'), read(a, -0));
        var holes = [3, 1, 2];
        holes[10] = 9;
        Object.defineProperty(Array.prototype, 5, { get() { return 'proto:' + this.length; },
          set(v) { this.seen = 'set:' + v; }, configurable: true });
        out.push(read([1, 2, 3, , , ], 5), 'got' + read(holes, 10), holes.join());
        var s = write([1, 2, 3, 4, 5], 5, 11);
        out.push(s.seen + ',' + Object.getOwnPropertyDescriptor(s, 5));
        delete Array.prototype[5];
        var frozen = Object.freeze([1, 2, 3]);
        write(frozen, 1, 9);
        out.push(frozen.join());
        try { strictWrite(frozen, 0, 9); out.push('no throw'); }
        catch (e) { out.push(frozen.join()); }
        var ro = [1, 2, 3, 4];
        Object.defineProperty(ro, 0, { writable: false });
        write(ro, 0, 9); write(ro, 1, 8);
        out.push(ro.join());
        var far = write(write(['u', 'v'], 11, 'x'), 3.5, 'y');
        out.push(far.join() + (far[3.5] === 'y' ? '' : '!'));
        var fixed = [1, 2, 3];
        Object.defineProperty(fixed, 'length', { writable: false });
        write(fixed, 3, 4);
        out.push('length ' + fixed.length);
        var args = (function () { return arguments; })(1, 2, 3, 4);
        var typed = new Uint8Array(8);
        write(typed, 0, 1); write(typed, 4, 7); write(typed, 8, 5); write(typed, -1, 5);
        write(typed, 1.5, 5);
        out.push(Array.prototype.join.call(typed) + ',' + read(typed, 8) + ','
          + (read(typed, 1.5) === undefined ? '' : '!'));
        var grow = [1, 2, 3];
        for (i = 3; i < 6; i++) write(grow, i, i + 1);
        out.push(grow.join());
        Object.defineProperty(Array.prototype, 6, { set(v) { this.trap = v; }, configurable: true });
        write(grow, 6, 7);
        out.push(grow.join() + (grow.trap === 7 ? '!' : ''));
        delete Array.prototype[6];
        out.push('-0:' + read(write([0, 0], -0, 1), 0));
        out.join('|');
        """);
  }

  // An update or a compound assignment of an element converts the key one time for each
  // expression, before the read.
  // A number key, another key and a nullish base give the results of the general path.
  @Test
  void elementUpdates() {
    script(
        "4,3,7,-1|4,3,7,-1|NaN,NaN|4,3,-1|2,k,k,k,k:4|TypeError,TypeError|NaN,1|x,x,1",
        """
        function inc(a, k) { ++a[k]; a[k]++; a[k] += 2; return a[k]--; }
        function dec(a, k) { return --a[k]; }
        var typed = new Uint8Array(4), plain = [0, 0, 0, 0], i, out = [];
        for (i = 0; i < 3000; i++) { inc(typed, i & 3); dec(typed, i & 3); inc(plain, i & 3);
          dec(plain, i & 3); }
        typed.fill(0); plain.fill(0);
        out.push([inc(typed, 0), typed[0], inc(typed, -0), dec(typed, 3)].join());
        out.push([inc(plain, 0), plain[0], inc(plain, -0), dec(plain, 3)].join());
        var named = { a: 'a', b: 'b' };
        inc(named, 'a'); inc(named, 'b');
        out.push([named.a, named.b].join());
        var log = [];
        var key = { toString() { log.push('k'); return '1'; } };
        out.push([inc(typed, '1'), typed[1], dec(new Uint8Array(1), 0)].join());
        out.push(inc(plain, key) - 2 + ',' + log.join() + ':' + log.length);
        try { inc(null, 0); } catch (e) { out.push(e.name); }
        try { inc(undefined, key); } catch (e) { out[out.length - 1] += ',' + e.name; }
        out.push([inc([, 1], 0), inc(Object.defineProperty([0, 0], 1,
          { get() { return 1; }, set(v) { this.seen = v; } }), 1)].join());
        var far = [1, 2, 3];
        out.push([inc(far, 3) === undefined ? 4 : 'x', inc(far, 1.5) === undefined ? 3 : 'x',
          far[0]].join());
        out.join('|');
        """);
  }

  // Typed arrays convert each value as the general path does, and refuse what it refuses.
  @Test
  void typedArrayConversions() {
    script(
        "0,255,128,1,0,0,0|255,0,129,2,0,0,0|0,-1,-128,1,0,0,0|"
            + "0.10000000149011612,-0,3.4028234663852886e+38,Infinity,NaN|"
            + "2|3|TypeError,TypeError|1,0|5,0|11,valueOf",
        """
        function write(t, i, v) { t[i] = v; return t[i]; }
        function read(t, i) { return t[i]; }
        var u8 = new Uint8Array(4), c8 = new Uint8ClampedArray(4), i8 = new Int8Array(4);
        var f32 = new Float32Array(2), i, out = [];
        for (i = 0; i < 3000; i++) {
          write(u8, i & 3, i); write(c8, i & 3, i); write(i8, i & 3, i); write(f32, i & 1, i);
        }
        var values = [256, -1, 128.7, 1.5, NaN, -0, 'x'];
        for (var t of [u8, c8, i8]) out.push(values.map(v => write(t, 0, v)).join());
        out.push([0.1, -0, 3.4028235e38, 1e39, NaN].map(v => {
          var r = write(f32, 0, v); return Object.is(r, -0) ? '-0' : String(r); }).join());
        out.push(write(u8, 1, '2'), write(u8, 2, { valueOf() { return 3; } }));
        var big = new BigInt64Array(2);
        for (i = 0; i < 300; i++) write(big, i & 1, BigInt(i));
        try { write(big, 0, 1); } catch (e) { out.push(e.name); }
        try { write(big, 5, 1); } catch (e) { out[out.length - 1] += ',' + e.name; }
        var buffer = new ArrayBuffer(4), view = new Uint8Array(buffer);
        write(view, 0, 1);
        out.push(read(view, 0) + ',' + (buffer.transfer(), view.length));
        write(view, 0, 5);
        out.push(write(new Uint8Array(1), 0, 5) + ',' + view.length);
        var log = [];
        var lazy = { valueOf() { log.push('valueOf'); return 11; } };
        write(u8, 9, lazy);
        out.push(write(u8, 3, lazy) + ',' + log[0]);
        out.join('|');
        """);
  }

  // The length getter of typed arrays: own properties, other prototypes and a replaced getter
  // all win over it.
  @Test
  void typedArrayLength() {
    script(
        "16,8,4|own|5|proto|3|0|replaced",
        """
        function len(t) { return t.length; }
        var u8 = new Uint8Array(16), i, out = [];
        for (i = 0; i < 3000; i++) len(u8);
        out.push([len(u8), len(new Float64Array(8)), len(new Int32Array(new ArrayBuffer(16)))]);
        var own = new Uint8Array(2);
        Object.defineProperty(own, 'length', { value: 'own' });
        out.push(len(own));
        class Sub extends Uint8Array {}
        out.push(len(new Sub(5)));
        var moved = new Uint8Array(2);
        Object.setPrototypeOf(moved, { length: 'proto' });
        out.push(len(moved));
        Object.defineProperty(Uint8Array.prototype, 'length', { get() { return 3; },
          configurable: true });
        out.push(len(new Uint8Array(1)));
        delete Uint8Array.prototype.length;
        var buffer = new ArrayBuffer(4), view = new Uint8Array(buffer);
        buffer.transfer();
        out.push(len(view));
        var proto = Object.getPrototypeOf(Uint8Array.prototype);
        Object.defineProperty(proto, 'length', { get() { return 'replaced'; } });
        out.push(len(u8));
        out.join('|');
        """);
  }

  // An element that an assignment adds at the end of an array goes to a setter of a prototype,
  // also after many adds that no prototype saw.
  @Test
  void appendsSeePrototypeIndices() {
    script(
        "0,1,2|obj:3|0,1,2|own:3|0,1,2,3",
        """
        function fill(a, n) { for (var k = 0; k < n; k++) a[k] = k; return a; }
        var i, out = [];
        for (i = 0; i < 300; i++) fill([], 20);
        out.push(fill([], 3).join());
        Object.defineProperty(Object.prototype, 3, { set(v) { this.seen = 'obj:' + v; },
          configurable: true });
        out.push(fill([], 4).seen);
        delete Object.prototype[3];
        var custom = Object.create(Array.prototype);
        var child = []; Object.setPrototypeOf(child, custom);
        out.push(fill(child, 3).join());
        Object.defineProperty(custom, 3, { set(v) { this.seen = 'own:' + v; } });
        out.push(fill(child, 4).seen);
        out.push(fill([], 4).join());
        out.join('|');
        """);
  }

  // A site that reads length of typed arrays fast sees each change: an own property of another
  // name, a different getter of the same name, and a typed array of another kind.
  @Test
  void typedArrayLengthChanges() {
    script(
        "4,2,8|4|16|2,3",
        """
        function len(t) { return t.length; }
        var u8 = new Uint8Array(4), f64 = new Float64Array(2), i, out = [];
        for (i = 0; i < 3000; i++) len(u8);
        var named = new Uint8Array(8);
        named.extra = 1;
        out.push([len(u8), len(f64), len(named)].join());
        var proto = Object.getPrototypeOf(Uint8Array.prototype);
        var own = Object.getOwnPropertyDescriptor(proto, 'length');
        Object.defineProperty(proto, 'length', Object.getOwnPropertyDescriptor(proto, 'byteLength'));
        out.push(len(u8));
        out.push(len(new Uint32Array(4)));
        Object.defineProperty(proto, 'length', own);
        out.push([len(f64), len(new Int8Array(3))].join());
        out.join('|');
        """);
  }

  // Operators on values that are not two numbers convert their operands in the order of the
  // specification, in every mode.
  @Test
  void operatorConversions() {
    script(
        "a-b:-1|a*b:2|a/b:0.5|a%b:1|a**b:1|a&b:0|a|b:3|a^b:3|a<<b:4|a>>b:0|a>>>b:0|"
            + "a<b:true|a<=b:true|a>b:false|a>=b:false|:false|:true|b+a:21|"
            + "true,true,false,true,true,false|true,false,true|"
            + "NaN,1,0,5,3,8,ab,1a,true|TypeError|TypeError|3,-1,1n,4n",
        """
        function o(name, v) { return { valueOf() { log.push(name); return v; } }; }
        var log = [], out = [];
        var ops = {
          '-': (x, y) => x - y, '*': (x, y) => x * y, '/': (x, y) => x / y,
          '%': (x, y) => x % y, '**': (x, y) => x ** y, '&': (x, y) => x & y,
          '|': (x, y) => x | y, '^': (x, y) => x ^ y, '<<': (x, y) => x << y,
          '>>': (x, y) => x >> y, '>>>': (x, y) => x >>> y, '<': (x, y) => x < y,
          '<=': (x, y) => x <= y, '>': (x, y) => x > y, '>=': (x, y) => x >= y,
          '==': (x, y) => x == y, '!=': (x, y) => x != y
        };
        for (var i = 0; i < 2000; i++) for (var k in ops) ops[k](i, i + 1);
        for (var k in ops) {
          log = [];
          var r = ops[k](o('a', 1), o('b', 2));
          out.push(log.join(k) + ':' + r);
        }
        log = [];
        var sum = ((x, y) => x + y)(o('b', 1), o('a', 20));
        out.push(log.join('+') + ':' + sum);
        function eq(x, y) { return x == y; }
        function neq(x, y) { return x != y; }
        for (i = 0; i < 2000; i++) { eq(i, i); neq(i, null); }
        out.push([eq(null, undefined), eq(undefined, null), eq(null, 0), eq(0, ''),
          eq('1', 1), eq({}, {})].join());
        var same = {};
        out.push([eq(same, same), neq(same, same), neq(null, false)].join());
        function sub(x, y) { return x - y; }
        function mul(x, y) { return x * y; }
        function add(x, y) { return x + y; }
        for (i = 0; i < 2000; i++) { sub(i, 1); mul(i, 2); add(i, 3); }
        out.push([sub('a', 1), sub('2', 1), sub(null, 0), mul('5', true), add(1, 2),
          mul(4, '2'), add('a', 'b'), add(1, 'a'), sub(1, 0) === 1].join());
        try { sub(Symbol(), 1); } catch (e) { out.push(e.name); }
        try { mul(1n, 2); } catch (e) { out.push(e.name); }
        out.push([add(1, 2), sub(1, 2), mul(1n, 1n) + 'n', sub(5n, 1n) + 'n'].join());
        out.join('|');
        """);
  }

  // A for-in loop visits the keys in the order of the general path: indices in order first,
  // then names in the order of creation, then the keys of the prototypes. It skips a key that is
  // gone, and a key that an earlier object shadows.
  @Test
  void forInOrder() {
    script(
        "1,2,b,a,x,p|0,1,2,extra|q,r|a,c|own,inherited|a|b,x,p|z,y|0,1,length?",
        """
        function keys(o) { var out = []; for (var k in o) out.push(k); return out.join(); }
        function Point() { this.b = 1; this[2] = 2; this.a = 3; this[1] = 4; this.x = 5; }
        Point.prototype.p = 6;
        var out = [], i;
        for (i = 0; i < 3000; i++) keys(new Point());
        out.push(keys(new Point()));
        var list = [1, 2, 3];
        list.extra = 1;
        out.push(keys(list));
        var hidden = Object.create({ q: 1, r: 2, s: 3 });
        Object.defineProperty(hidden, 's', { value: 1, enumerable: false });
        out.push(keys(hidden));
        var gone = { a: 1, b: 2, c: 3 }, seen = [];
        for (var k in gone) { seen.push(k); if (k === 'a') { delete gone.b; gone.d = 4; } }
        out.push(seen.join());
        var base = { inherited: 1 }, child = Object.create(base);
        child.own = 1;
        out.push(keys(child));
        Object.prototype.leak = 1;
        out.push(keys({ a: 1 }).replace(',leak', ''));
        delete Object.prototype.leak;
        var p = new Point();
        delete p[1]; delete p[2]; delete p.a;
        out.push(keys(p));
        out.push(keys({ z: 1, y: 2 }));
        out.push(keys('ab') + ',' + (keys(new String('ab')) === '0,1' ? 'length?' : '!'));
        out.join('|');
        """);
  }

  // A computed key that names an own property of an ordinary object reads it, and anything
  // else takes the general path: getters, inherited and missing keys.
  @Test
  void computedNames() {
    script(
        "1,2,,got,inherited,3",
        """
        function read(o, k) { return o[k]; }
        function Box() { this.a = 1; this.b = 2; }
        Box.prototype.up = 'inherited';
        var box = new Box(), keys = ['a', 'b'], i;
        for (i = 0; i < 3000; i++) read(box, keys[i & 1]);
        Object.defineProperty(box, 'g', { get() { return 'got'; } });
        var plain = new Object();
        plain.c = 3;
        [read(box, 'a'), read(box, 'b'), read(box, 'missing'), read(box, 'g'), read(box, 'up'),
          read(plain, 'c')].join();
        """);
  }

  // A step budget becomes empty at the same step in each mode while element reads and writes run.
  @Test
  void elementBudgetParity() {
    String source =
        """
        var a = [1, 2, 3, 4, 5, 6, 7, 8], t = new Uint8Array(8), h = [1, , 3];
        function work() {
          for (let i = 0; ; i++) {
            var k = i & 7;
            a[k] = a[(k + 1) & 7] + t[k];
            t[k] = a[k] & 255;
            t[8] = 1;
            var x = h[1] === undefined ? a[-1] : t.length;
            a[a.length] = k;
            a.length = 8;
            mark(i, a[k], t[k]);
          }
        }
        """;
    for (int budget = 3000; budget < 3060; budget++) {
      int limit = budget;
      each(
          mode -> {
            var marks = new ArrayList<Object>();
            var realm = Realm.builder().stepCounting(level).budget(limit).execution(mode).build();
            realm.function("mark", (context, args) -> marks.add(args.get(1) + ":" + args.get(2)));
            realm.run(Engine.compile(source));
            fails("Cancelled", () -> realm.run(Engine.compile("work()")));
            return marks;
          });
    }
  }

  // Typed array writes and length reads do not make a frame in optimized code.
  @Test
  void typedArraysStayFrameless() {
    each(
        mode -> {
          var realm = realm(mode);
          Object result =
              realm.run(
                  Engine.compile(
                      """
                      function fill(t, n) { for (var i = 0; i < t.length; i++) t[i] = i * n; }
                      function sum(t) {
                        var s = 0;
                        for (var i = 0; i < t.length; i++) s += t[i];
                        return s;
                      }
                      var t = new Uint8Array(16), total = 0;
                      for (var k = 0; k < 3000; k++) { fill(t, k); total += sum(t); }
                      total;
                      """));
          assertThat(result).isEqualTo(5692640.0);
          if (mode != ExecutionMode.BASELINE)
            assertThat(realm.diagnostics().get("framedCalls")).isLessThan(500);
          return result;
        });
  }

  // splice, shift and unshift move the elements of a plain array without holes at once. The
  // results are those of the general path, also for holes, accessors, read-only or sealed
  // arrays, species, subclasses and conversions that change the array.
  @Test
  void denseSplice() {
    script(
        "1 | [2,3,4,5]:4 | 6 | [0,0.5,2,3,4,5]:6 | [0.5,2]:2 | [0,3,4,5]:4 | []:0 | ["
            + "0,\"x\",\"y\",\"z\",3,4,5]:7 | [4,5]:2 | [0,\"x\",\"y\",\"z\",3]:5 | [0]:1 | [\"only\",\"x\""
            + ",\"y\",\"z\",3]:5 |  | [1,null]:2 | 3 | [null,1,null]:3 | 1 | [null,3]:2 | true "
            + "| false | get | set 3 | get | 1 | [9,9]:2 | TypeError | [2,3,null]:3 | TypeE"
            + "rror | [0,2,3]:3 | TypeError | [2,3,3]:3 | TypeError | [1,2,3]:3 | [2]:1 | ["
            + "1,3]:2 | 3 | [0,1,3]:3 | true | [2,3]:2 | [1,4]:2 | {\"length\":2} | [null,nul"
            + "l]:2 | [2]:1 | [1,3]:2 | [50,51,52,\"b\",\"c\",53,54,55,56,57,58,59,\"a\",90,91,92"
            + ",93,94,95,96,97,98,99,0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,2"
            + "1,22,23,24,25,26,27,28,29,30,31,32,33,34,35,36,37,38,39,40,41,42,43,44,45,46"
            + ",47,48,49]:73 |  | []:0 | []:0 | 0 | []:0 | 1 | [2,3]:2 | TypeError | [2,3]:"
            + "2 | 1 | [2,3]:2 | e",
        """
        var out = [];
        function show(a) { return JSON.stringify(a) + ':' + a.length; }
        var a = [1, 2, 3, 4, 5];
        out.push(a.shift(), show(a), a.unshift(0, 0.5), show(a));
        out.push(show(a.splice(1, 2)), show(a), show(a.splice(1, 0, 'x', 'y', 'z')), show(a));
        out.push(show(a.splice(-2)), show(a), show(a.splice(0, 1, 'only')), show(a));
        var n = [null, 1, null];
        out.push(n.shift(), show(n), n.unshift(null), show(n));
        var holes = [1, , 3];
        out.push(holes.shift(), show(holes), 1 in holes, 0 in holes);
        var acc = [1, 2, 3];
        Object.defineProperty(acc, 1, { get() { out.push('get'); return 9; }, set(v) { out.push('set ' + v); }, enumerable: true, configurable: true });
        out.push(acc.shift(), show(acc));
        var fixedLength = [1, 2, 3];
        Object.defineProperty(fixedLength, 'length', { writable: false });
        try { fixedLength.shift(); } catch (e) { out.push(e.name, show(fixedLength)); }
        try { fixedLength.unshift(0); } catch (e) { out.push(e.name, show(fixedLength)); }
        var sealed = Object.seal([1, 2, 3]);
        try { sealed.shift(); } catch (e) { out.push(e.name, show(sealed)); }
        var frozen = Object.freeze([1, 2, 3]);
        try { frozen.splice(0, 1); } catch (e) { out.push(e.name, show(frozen)); }
        var proto = [1, 2, 3];
        Array.prototype[5] = 'p';
        out.push(show(proto.splice(1, 1)), show(proto), proto.unshift(0), show(proto));
        delete Array.prototype[5];
        class Sub extends Array {}
        var sub = Sub.from([1, 2, 3, 4]);
        var removed = sub.splice(1, 2);
        out.push(removed instanceof Sub, show(removed), show(sub));
        var species = [1, 2, 3, 4];
        species.constructor = { [Symbol.species]: function (n) { species.length = 0; return {}; } };
        try { out.push(JSON.stringify(species.splice(1, 2)), show(species)); } catch (e) { out.push(e.name); }
        var grow = [1, 2, 3];
        out.push(show(grow.splice({ valueOf() { grow.push(4, 5); return 1; } }, 1)), show(grow));
        var big = [];
        for (var i = 0; i < 100; i++) big.push(i);
        for (var i = 0; i < 50; i++) big.push(big.shift());
        big.splice(10, 30, 'a');
        big.splice(3, 0, 'b', 'c');
        out.push(show(big));
        var empty = [];
        out.push(empty.shift(), show(empty), show(empty.splice(0, 0)), empty.unshift(), show(empty));
        var nonExt = Object.preventExtensions([1, 2, 3]);
        try { out.push(nonExt.shift(), show(nonExt)); } catch (e) { out.push(e.name, show(nonExt)); }
        try { nonExt.unshift(9); } catch (e) { out.push(e.name, show(nonExt)); }
        var named = [1, 2, 3]; named.extra = 'e';
        out.push(named.shift(), show(named), named.extra);
        out.join(' | ');
        """);
  }

  // A step budget can become empty in splice, shift or unshift of a plain array without holes.
  // Then the array is as it was before the call or as the call makes it, never part way. A
  // finally block examines the array with the steps kept for cleanup.
  @Test
  void denseSpliceExhaustion() {
    for (String step :
        List.of(
            "a.push(a.shift())",
            "a.unshift(a.pop())",
            "a.splice(5, 0, ...a.splice(-3))",
            "a.push(...a.splice(2, 3, a.pop()))")) {
      for (long budget = 60_000; budget < 66_000; budget += 1_234) {
        long limit = budget;
        each(
            mode -> {
              var seen = new ArrayList<Object>();
              var realm =
                  Realm.builder()
                      .stepCounting(level)
                      .budget(limit + 1_000_000, 1_000_000)
                      .execution(mode)
                      .build();
              realm.function("report", (context, args) -> seen.add(args.get(0)));
              String source =
                  """
                  try {
                    for (;;) STEP;
                  } finally {
                    // Between calls, the elements are distinct and some can be out of the array.
                    var found = [], whole = a.length >= n - 3;
                    for (var i = 0; i < a.length && whole; i++)
                      if (found[a[i]] || !(a[i] >= 0 && a[i] < n)) whole = false;
                      else found[a[i]] = true;
                    report(whole ? a.length + ':' + a.slice(0, 12).join() : 'part way');
                  }
                  """;
              realm.run(
                  Engine.compile("var n = 3000, a = []; for (var i = 0; i < n; i++) a[i] = i;"));
              fails("Cancelled", () -> realm.run(Engine.compile(source.replace("STEP", step))));
              assertThat(seen).hasSize(1);
              assertThat(seen.getFirst().toString()).doesNotStartWith("part way");
              return seen;
            });
      }
    }
  }
}
