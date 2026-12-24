package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.eval;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Behavior shared by the standalone engine and the complete component installation. */
final class LibraryChecks {
  @Test
  void instanceProperties() {
    properties("Date", "0");
    properties("Map", "");
    properties("Set", "");
    properties("WeakMap", "");
    properties("WeakSet", "");
    properties("DisposableStack", "");
    properties("AsyncDisposableStack", "");
    properties("Temporal.PlainDate", "2024,2,29");
    properties("Temporal.Instant", "0n");
    properties("Intl.NumberFormat", "'en-US'");
    properties("Intl.Locale", "'tr'");
  }

  @Test
  void namespaces() {
    var first = new Realm();
    var second = new Realm();
    var sources =
        Map.of(
            "main", "import cfg from 'config' with { type: 'json' }; export default cfg.n;",
            "config", "{\"n\":42}");
    assertThat(first.runModule("main", sources::get).get("default")).isEqualTo(42d);
    for (String name : List.of("Math", "JSON", "Intl", "Temporal")) {
      var script = Engine.compile(name);
      Object ns = first.run(script);
      assertThat(first.run(script)).as(name).isSameAs(ns);
      assertThat(second.run(script)).as(name).isNotSameAs(ns);
    }
    assertThat(
            first.run(
                Engine.compile(
                    """
                function method(obj, key) {
                  const d = Object.getOwnPropertyDescriptor(obj, key);
                  return d.writable && d.configurable && !d.enumerable;
                }
                function fixed(obj, key) {
                  const d = Object.getOwnPropertyDescriptor(obj, key);
                  return !d.writable && !d.configurable && !d.enumerable;
                }
                function access(obj, key) {
                  const d = Object.getOwnPropertyDescriptor(obj, key);
                  return d.configurable && !d.enumerable && d.set === undefined
                    && d.get.name === "get " + key && d.get.length === 0;
                }
                const fmt = Intl.NumberFormat, date = Temporal.PlainDate;
                method(Math, "sqrt") && fixed(Math, "PI") && Math.sqrt.name === "sqrt"
                  && Math.sqrt.length === 1 && Math.sqrt(...[81]) === 9
                  && method(JSON, "stringify") && JSON.parse('{"n":42}').n === 42
                  && method(Intl, "NumberFormat") && method(Temporal, "PlainDate")
                  && fixed(fmt, "prototype") && fixed(date, "prototype")
                  && method(date.prototype, "constructor") && date.prototype.constructor === date
                  && access(date.prototype, "year") && access(fmt.prototype, "format")
                  && [Math, JSON, Intl, Temporal].every(o => !Object.keys(o).length);
                """)))
        .isEqualTo(true);
    assertThat(first.run(Engine.compile("Math.sqrt = () => 1; delete JSON.parse; true;")))
        .isEqualTo(true);
    assertThat(second.run(Engine.compile("Math.sqrt(81) === 9 && JSON.parse('42') === 42")))
        .isEqualTo(true);
  }

  @Test
  void intrinsics() {
    // Locale and Date methods use the realm's intrinsics even if a guest replaced the globals.
    assertThat(
            eval(
                """
            delete globalThis.Intl;
            globalThis.Temporal = 41;
            const initial = (1234).toLocaleString('en-US');
            const instant = new Date(42).toTemporalInstant();
            initial === "1,234" && instant.epochMilliseconds === 42
              && Temporal === 41 && typeof Intl === "undefined";
            """))
        .isEqualTo(true);
    assertThat(
            eval(
                """
            class Day extends Temporal.PlainDate {}
            class Money extends Intl.NumberFormat {}
            const day = new Day(2024, 2, 29);
            const money = new Money('en-US');
            day instanceof Day && day.year === 2024 && money instanceof Money
              && money.format === money.format && money.format(1234) === '1,234'
              && new Date(123).toTemporalInstant().epochMilliseconds === 123;
            """))
        .isEqualTo(true);
    assertThat(
            eval(
                """
            const df = new Intl.DurationFormat("en");
            const fmt = new Intl.DateTimeFormat("en", {year: "numeric"});
            const d = Temporal.PlainDate.from('2020-01-01');
            const y = Temporal.PlainDate.from('2021-01-01');
            function fails(kind, fn) {
              try { fn(); } catch(e) { return e instanceof kind; }
              return false;
            }
            Object.defineProperty(d, "year", {get(){ throw "observed year"; }});
            const span = Temporal.Duration.from("PT1.5H");
            const range = fmt.formatRange(d, y);
            df.format("PT1.5H") === df.format(span)
              && df.format(span) === df.format({hours:1, minutes:30})
              && fails(RangeError, () => df.format("PT1.5H1M"))
              && fails(RangeError, () => Temporal.Duration.from("PT1.5H1M"))
              && fmt.format(d) === "2020" && range.includes("2020") && range.includes("2021")
              && fails(TypeError, () => fmt.formatRange(d, 0))
              && fails(TypeError, () => fmt.formatRange(d, Temporal.PlainTime.from("01:00")))
              && fails(RangeError, () => fmt.formatRange(d, y.withCalendar("gregory")));
            """))
        .isEqualTo(true);
    var related = new Realm();
    related.function("createRealm", (context, args) -> related.runtime.createRelatedRealm());
    assertThat(
            related.run(
                Engine.compile(
                    """
                const other = createRealm().global;
                const target = other.Function(''); target.prototype = null;
                const fmt = Reflect.construct(Intl.NumberFormat, ['en-US'], target);
                const x = new other.Temporal.PlainDate(2001, 1, 1);
                Object.getPrototypeOf(fmt) === other.Intl.NumberFormat.prototype
                  && fmt.format(42) === '42'
                  && Intl.DateTimeFormat('en', {year:'numeric'}).format(x) === '2001';
                """)))
        .isEqualTo(true);
  }

  // Empty instances support the same JS property operations as ordinary objects.
  @Test
  void collectionIterators() {
    assertThat(
            eval(
                """
            const map = new Map([['a',1],['b',2],['c',3]]), it = map.keys();
            const next = it.next, seen = [];
            let reads = 0, closed = 0;
            Object.defineProperty(it, 'next', {get() { ++reads; return next; }});
            for (const key of it) {
              seen.push(key);
              if (key === 'a') {
                map.delete('a');
                map.delete('b');
                map.set('d',4);
                seen.push(next.call(it).value);
              } else {
                it.return = () => { ++closed; return {}; };
                break;
              }
            }
            seen + ':' + reads + ':' + closed + ':' + next.call(it).done;
            """))
        .isEqualTo("a,c,d:1:1:true");
    assertThat(
            eval(
                """
            const s = new Set([undefined, null, 2]);
            const [first,,last] = s;
            const p = Object.getPrototypeOf(s.values()), next = p.next, results = [];
            p.next = function() {
              const item = next.call(this);
              results.push(item);
              if (!item.done) item.value = results.length;
              return item;
            };
            const values = [...s];
            first === undefined && last === 2 && values.join() === '1,2,3'
                && results.length === 4 && results[0].value === 1 && results[3].done;
            """))
        .isEqualTo(true);
    assertThat(
            eval(
                """
            const it = new Map([[1, 2]]).entries();
            const first = it.next(), end = it.next(), again = it.next();
            const d = Object.getOwnPropertyDescriptor(first, "value");
            if (Object.keys(first).join() !== "value,done" || !d.writable || !d.enumerable
                || !d.configurable || d.value.join() !== "1,2" || first.done) throw "descriptor";
            Object.defineProperty(first, "value", {get() { return 7; }});
            delete first.done;
            first.tag = 1;
            first.value === 7 && !("done" in first) && first.tag === 1
                && end !== again && end.value === undefined && end.done && again.done;
            """))
        .isEqualTo(true);
    assertThat(
            eval(
                """
            const log = [];
            const source = { [Symbol.iterator]() { return this; },
              next() {
                log.push("next");
                return { get done() { log.push("done"); return false; },
                         get value() { log.push("value"); throw "failed"; } };
              },
              return() { log.push("close"); return {}; }
            };
            try { for (const x of source) log.push(x); } catch (e) { log.push(e); }
            log.join();
            """))
        .isEqualTo("next,done,value,failed");
  }

  private static void properties(String name, String args) {
    var realm = new Realm();
    var script =
        Engine.compile(
            """
            "use strict";
            const C = %s, args = [%s];
            const make = () => new C(...args);
            const a = make(), b = make(), key = Symbol();
            if (Reflect.ownKeys(a).length || !delete a.absent) throw "initial shape";
            const accessor = Object.defineProperty(make(), "answer", {get() { return 42; }});
            if (accessor.answer !== 42) throw "first accessor";
            const sealed = Object.seal(make());
            if (!Object.isSealed(sealed) || Reflect.set(sealed, key, 1)) throw "seal empty";
            const blocked = obj => {
              try { obj.tag = 1; } catch (e) { return e instanceof TypeError; }
              return false;
            };
            const locked = Object.defineProperty({}, "tag", {value: 0});
            if (!blocked(sealed) || !blocked(Object.setPrototypeOf(make(), locked)))
              throw "read-only";
            const set = Object.setPrototypeOf(make(), {set tag(v) { this[key] = v; }});
            set.tag = 9;
            if (set[key] !== 9 || Object.hasOwn(set, "tag")) throw "inherited setter";
            const trap = new Proxy({}, {set(t, k, v, receiver) {
              Object.defineProperty(receiver, key, {value: v});
              return true;
            }});
            const proxied = Object.setPrototypeOf(make(), trap);
            proxied.tag = 8;
            if (proxied[key] !== 8 || Object.hasOwn(proxied, "tag")) throw "proxy setter";
            const first = Object.defineProperty(make(), key, {value: 10});
            if (first[key] !== 10) throw "define property";
            a.tag = 1;
            a[key] = 2;
            a.extra = 3;
            delete a.tag;
            Object.defineProperty(a, "tag", {get() { return 4; }, enumerable: true});
            if (a.tag !== 4 || a[key] !== 2 || Object.keys(a).join() !== "extra,tag"
                || Reflect.ownKeys(a)[2] !== key || b.tag !== undefined) throw "own properties";
            Object.freeze(b);
            if (!Object.isFrozen(b) || Reflect.set(b, "tag", 1)) throw "freeze";
            Object.seal(a);
            if (!Object.isSealed(a) || Reflect.deleteProperty(a, key)) throw "seal";
            class Derived extends C {
              x = 11;
              #y = 22;
              read() {return this.x + this.#y;}
            }
            class Stamp {constructor(o) {return o;}}
            class Private extends Stamp {
              #get() {return 42;}
              static read(o) {return o.#get();}
            }
            new Derived(...args).read() === 33 && Private.read(new Private(make())) === 42;
            """
                .formatted(name, args));
    assertThat(realm.run(script)).as(name).isEqualTo(true);
  }
}
