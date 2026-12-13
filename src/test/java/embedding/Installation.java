package embedding;

import java.util.Map;
import scriptajav.Engine;
import scriptajav.NativeModule;
import scriptajav.NativeObject;
import scriptajav.NativeType;

/** Also compiled in separate consumer builds against only the resolved public artifacts. */
public final class Installation {
  private static final class Counter extends NativeObject {
    double count;
  }

  private static void check(Object result, String what) {
    if (!Boolean.TRUE.equals(result)) throw new AssertionError(what + " returned " + result);
  }

  public static String globals(boolean intl, boolean temporal) {
    return """
    (() => {
      const names = Object.getOwnPropertyNames(globalThis);
      return names.includes("Intl") === %1$b && (typeof Intl === "object") === %1$b
        && names.includes("Temporal") === %2$b && (typeof Temporal === "object") === %2$b
        && ("toTemporalInstant" in Date.prototype) === %2$b
        && Math.sqrt(JSON.parse("81")) === 9 && new Date(42).getTime() === 42;
    })()
    """
        .formatted(intl, temporal);
  }

  public static void main(String[] args) {
    boolean intl = Boolean.parseBoolean(args[0]), temporal = Boolean.parseBoolean(args[1]);
    var type =
        NativeType.<Counter>builder("Counter")
            .constructor(0, (ctx, values) -> new Counter())
            .method("next", 0, (c, ctx, values) -> ++c.count)
            .build();
    var api = NativeModule.builder().type(type).build();
    var realm = new Engine.Realm().nativeGlobal("api", api).nativeModule("host", api);
    var modules =
        Map.of(
            "main",
                """
                import data from "cfg" with {type:"json"};
                import {Counter} from "host";
                export const ok = api.Counter === Counter && new Counter().next() === data.n;
                """,
            "cfg", "{\"n\":1}");
    check(realm.runModule("main", modules::get).get("ok"), "native and JSON imports");
    check(realm.run(Engine.compileTypeScript("const n: number = 4; n * 2 === 8;")), "TypeScript");
    String globals = globals(intl, temporal);
    check(realm.run(Engine.compile(globals)), "globals");
    check(
        realm.run(Engine.compile("new ShadowRealm().evaluate(`" + globals + "`)")), "shadow realm");
    check(realm.run(Engine.compile("/\\p{Script=Greek}/u.test('α')")), "core Unicode data");
    check(
        realm.run(
            Engine.compile(
                intl
                    ? """
                    const duration = new Intl.DurationFormat('en');
                    const options = {timeZone:"UTC", year:"numeric"};
                    let bad = false;
                    try { duration.format('PT1.5H1S'); } catch (e) { bad = e instanceof RangeError; }
                    bad && duration.format('PT1S') === duration.format({seconds:1})
                      && (1234).toLocaleString('en-US') === '1,234'
                      && (1234n).toLocaleString('en-US') === '1,234'
                      && 'i'.toLocaleUpperCase('tr') === 'İ'
                      && new Date(0).toLocaleDateString('en-US', options) === '1970'
                      && new Intl.PluralRules('en').select(1) === 'one';
                    """
                    : """
                    const d = new Date(0), invalid = new Date(NaN);
                    typeof Intl === 'undefined' && (1234).toLocaleString('de') === '1234'
                      && (1234n).toLocaleString('de') === '1234'
                      && 'i'.toLocaleUpperCase('tr') === 'I' && 'I'.toLocaleLowerCase('tr') === 'i'
                      && 'Z'.localeCompare('a') < 0 && 'a'.localeCompare('a') === 0
                      && d.toLocaleString() === d.toString()
                      && d.toLocaleDateString() === d.toDateString()
                      && d.toLocaleTimeString() === d.toTimeString()
                      && invalid.toLocaleString() === 'Invalid Date';
                    """)),
        "locale operations");
    if (temporal) {
      check(
          realm.run(
              Engine.compile(
                  """
                  const day = Temporal.PlainDate.from("2024-02-29");
                  const instant = new Date(123).toTemporalInstant();
                  const span = Temporal.Duration.from("PT1.5H");
                  instant.epochMilliseconds === 123 && span.minutes === 30
                    && day.add({days:1}).toString() === "2024-03-01"
                    && instant.toZonedDateTimeISO("America/New_York").offset === "-05:00";
                  """)),
          "Temporal");
      check(
          realm.run(
              Engine.compile(
                  intl
                      ? """
                      const fmt = new Intl.DateTimeFormat('en', {year:'numeric'});
                      const other = Temporal.PlainDate.from('2025-01-01');
                      const range = fmt.formatRange(day, other);
                      fmt.format(day) === "2024" && range.includes("2024") && range.includes("2025")
                        && day.toLocaleString('en',{year:'numeric'}) === '2024'
                        && span.toLocaleString('en') === new Intl.DurationFormat('en').format(span);
                      """
                      : """
                      [day, instant, span].every(t => t.toLocaleString('fr') === t.toString());
                      """)),
          "Temporal locale operations");
    } else check(realm.run(Engine.compile("typeof Temporal === 'undefined'")), "missing Temporal");
  }
}
