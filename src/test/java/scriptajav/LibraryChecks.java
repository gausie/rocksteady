package scriptajav;

import static scriptajav.Checks.*;

import java.util.List;
import java.util.Map;

/** Behavior shared by the standalone engine and the complete component installation. */
final class LibraryChecks {
  static void run() {
    var first = new Engine.Realm();
    var second = new Engine.Realm();
    var sources =
        Map.of(
            "main", "import cfg from 'config' with { type: 'json' }; export default cfg.n;",
            "config", "{\"n\":42}");
    eq(42d, first.runModule("main", sources::get).get("default"));
    for (String name : List.of("Math", "JSON", "Intl", "Temporal")) {
      var script = Engine.compile(name);
      Object ns = first.run(script);
      if (ns != first.run(script) || ns == second.run(script))
        throw new AssertionError(name + " namespace identity");
    }
    eq(
        true,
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
                """)));
    eq(true, first.run(Engine.compile("Math.sqrt = () => 1; delete JSON.parse; true;")));
    eq(true, second.run(Engine.compile("Math.sqrt(81) === 9 && JSON.parse('42') === 42")));
    eq(
        true,
        eval(
            """
            class Day extends Temporal.PlainDate {}
            class Money extends Intl.NumberFormat {}
            const day = new Day(2024, 2, 29);
            const money = new Money('en-US');
            day instanceof Day && day.year === 2024 && money instanceof Money
              && money.format === money.format && money.format(1234) === '1,234'
              && new Date(123).toTemporalInstant().epochMilliseconds === 123;
            """));
    eq(
        "harness-pass",
        Suite.run(
            """
            const other = $262.createRealm().global;
            const target = other.Function(''); target.prototype = null;
            const fmt = Reflect.construct(Intl.NumberFormat, ['en-US'], target);
            assert.sameValue(Object.getPrototypeOf(fmt), other.Intl.NumberFormat.prototype);
            assert.sameValue(fmt.format(42), '42');
            const x = new other.Temporal.PlainDate(2001, 1, 1);
            assert.sameValue(Intl.DateTimeFormat('en', {year:'numeric'}).format(x), '2001');
            """,
            Map.of(),
            List.of()));
  }
}
