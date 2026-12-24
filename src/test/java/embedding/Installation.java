package embedding;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.ExecutionMode;
import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.ModuleCache;
import ie.gaus.rocksteady.ModuleResolver;
import ie.gaus.rocksteady.Realm;
import ie.gaus.rocksteady.StepCounting;
import ie.gaus.rocksteady.nativeapi.NativeContext;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import ie.gaus.rocksteady.nativeapi.NativeObject;
import ie.gaus.rocksteady.nativeapi.NativeType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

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
            .method("total", (c, ctx, values) -> c.count + values.size())
            .staticFunction("count", (ctx, values) -> values.size())
            .build();
    var api = NativeModule.builder().type(type).build();
    var realm = new Realm().nativeGlobal("api", api);
    var context = realm.nativeContext();
    var payload = new Counter();
    var record = context.object(Map.of("item", context.wrap(type, payload)));
    var unpack = realm.run(Engine.compile("row => [row.item, row.item.next()]"));
    var unpacked = context.elements(realm.call(unpack, record));
    check(
        context.unwrap(type, unpacked.get(0)) == payload && unpacked.get(1).equals(1d),
        "native value round trip");
    check(
        context.unwrapOrNull(java.util.Set.of(type), unpacked.get(0)) == payload,
        "registered native types");
    check(
        realm.run(Engine.compile("new api.Counter().total(1,2) === api.Counter.count(3,4)")),
        "variable native arguments");
    var rejections = new ArrayList<>();
    var commands = Realm.builder().captureStack().onUnhandledRejection(rejections::add).build();
    var key = new NativeContext.Key<String>();
    commands.nativeContext().bind(key, "isolated");
    var library =
        NativeModule.builder()
            .function("state", (c, a) -> c.get(key))
            .function("visit", (c, a) -> c.call(a.get(0)))
            .function(
                "stop",
                (c, a) -> {
                  throw c.abort("done");
                })
            .build();
    commands.nativeGlobals(library);
    check(commands.runCommand("state() === 'isolated'", "command"), "native state");
    var builder =
        Realm.builder()
            .commonJS()
            .modules(
                id ->
                    """
        exports.__esModule = true;
        exports.n = 0;
        exports.default = function() {
          return visit(() => {
            if (state() === "stop") stop();
            if (state() === "fail") throw new TypeError("guest error");
            return state() + ++this.n;
          });
        };
        """)
            .moduleCache(new ModuleCache(2, 1024));
    var a = builder.build().nativeGlobals(library);
    var b = builder.build().nativeGlobals(library);
    a.nativeContext().bind(key, "a");
    b.nativeContext().bind(key, "b");
    var first = a.entryPoint(a.requireMain("entry"), "main");
    var second = b.entryPoint(b.requireMain("entry"), "main");
    check(first.isPresent() && first.isCallable(), "marked default entry");
    check(
        "a1".equals(first.call()) && "b1".equals(second.call()) && "a2".equals(first.call()),
        "per-realm entry receiver and state");
    var callback = commands.runCommand("new Proxy(x => x + 1, {})", "command");
    check(commands.nativeContext().call(callback, 41).equals(42d), "callable proxy");
    var data =
        commands.nativeContext().copyToGuest(Map.of("lines", List.of(Map.of("read", callback))));
    var read = commands.runCommand("x => x.lines[0].read(41)", "command");
    check(commands.call(read, data).equals(42d), "copy nested host data with a guest callback");
    var result =
        commands.runCommand("Promise.reject(new Error('unused')); Promise.resolve(42)", "command");
    check(commands.await(result).equals(42d), "command result");
    var stack = commands.nativeContext().stackTrace(rejections.getFirst());
    check(stack.getFirst().source().equals("command"), "guest trace");
    for (String action : List.of("stop", "fail")) {
      var instance = builder.build().nativeGlobals(library);
      instance.nativeContext().bind(key, action);
      try {
        instance.entryPoint(instance.requireMain("entry"), "main").call();
        throw new AssertionError("missed " + action);
      } catch (ie.gaus.rocksteady.JsException e) {
        if (action.equals("stop"))
          check(
              e.kind().jsName().equals("Aborted") && e.detail().equals("done"),
              "nested host abort");
        else
          check(
              e.hasThrownValue()
                  && Engine.display(e.thrownValue()).equals("TypeError: guest error"),
              "guest throw");
      }
    }
    check("b2".equals(second.call()), "unaffected realm after nested abort");
    var limited =
        builder.stepCounting(StepCounting.EXACT).budget(10000, 1000).build().nativeGlobals(library);
    var cleanup = new ArrayList<String>();
    limited.function("restore", (ctx, values) -> cleanup.add((String) values.get(0)));
    try {
      limited.runCommand(
          """
          try {
            visit(() => { try { while (true) {} } finally { restore("inner"); } });
          } catch (e) { restore("caught"); }
          finally { restore("outer"); }
          """,
          "budget.js");
      throw new AssertionError("missed budget exhaustion");
    } catch (ie.gaus.rocksteady.JsException e) {
      check(e.kind() == JsException.Kind.CANCELLED, "nested budget exhaustion");
    }
    check(cleanup.equals(List.of("inner", "outer")), "bounded cleanup");
    var fresh = builder.build().nativeGlobals(library);
    fresh.nativeContext().bind(key, "new");
    check(
        "new1".equals(fresh.entryPoint(fresh.requireMain("entry"), "main").call()),
        "fresh realm after nested abort");
    // Exercise hidden classes and invokedynamic from a named consumer as well as the classpath.
    var eager =
        Realm.builder()
            .stepCounting(StepCounting.EXACT)
            .budget(1_000_000)
            .execution(ExecutionMode.EAGER)
            .build();
    eager.numericFunction("doubleIt", x -> 2 * x);
    var fn = eager.run(Engine.compile("function price(x) {return doubleIt(x) + 2;} price;"));
    if (eager.bindUnary(fn).applyAsDouble(20) != 42 || eager.diagnostics().get("framedCalls") != 0)
      throw new AssertionError("typed bytecode linkage");
    check(
        eager.run(Engine.compile("const item = {value: 42}; item.value === 42;")),
        "property linkage");
    var modules =
        Map.of(
            "main",
                """
                import data from "cfg" with {type:"json"};
                import {Counter} from "host";
                export const ok = api.Counter === Counter && new Counter().next() === data.n;
                """,
            "cfg", "{\"n\":1}");
    var resolver =
        ModuleResolver.builder().nativeModule("host", api).resolver(modules::get).build();
    check(realm.runModule("main", resolver).get("ok"), "native and JSON imports");
    check(realm.run(Engine.compileTypeScript("const n: number = 4; n * 2 === 8;")), "TypeScript");
    var cache = new ModuleCache(8, 8192);
    for (int i = 0; i < 2; i++) {
      var instance =
          Realm.builder()
              .moduleCache(cache)
              .modules(id -> "module.exports = 42")
              .commonJS()
              .build();
      var entry = instance.requireMain("entry");
      check(
          entry.id().equals("entry")
              && entry.declaredNames().isEmpty()
              && entry.exports().equals(42d)
              && instance.diagnostics().get("moduleCodeHits") == i,
          "shared code");
      var object = instance.nativeContext().object(Map.of("blank", Engine.UNDEFINED));
      check(
          instance.nativeContext().has(object, "blank")
              && !instance.nativeContext().has(object, "missing"),
          "property presence");
    }
    check(cache.size() == 1, "cached CommonJS wrapper");
    cache.clear();
    check(cache.size() == 0, "empty compilation cache");
    String globals = globals(intl, temporal);
    check(realm.run(Engine.compile(globals)), "globals");
    check(
        realm.run(Engine.compile("new ShadowRealm().evaluate(`" + globals + "`)")), "shadow realm");
    check(
        new Realm()
            .run(
                Engine.compile(
                    """
                    const hasIntl = %b;
                    // Replacing the global does not change the installed locale algorithms.
                    if (hasIntl) delete globalThis.Intl;
                    else globalThis.Intl = {};
                    const locales = {}, options = {};
                    function inspect(...args) {
                      if (!hasIntl) return args.length === 0;
                      return args.length === 2 && args[0] === locales && args[1] === options;
                    }
                    Number.prototype.toLocaleString = inspect;
                    const object = {toLocaleString: inspect};
                    [object, null, object].toLocaleString(locales, options, 1) === 'true,,true'
                      && new Uint8Array(2).toLocaleString(locales, options, 1) === 'true,true'
                      && [{toLocaleString(...args) {return args.length;}}].toLocaleString()
                           === (hasIntl ? '2' : '0');
                    """
                        .formatted(intl))),
        "array and typed array locale arguments");
    var calls = new ArrayList<Object[]>();
    realm.function("inspectLocale", (ctx, values) -> calls.add(values.toArray()));
    check(
        realm.run(
            Engine.compile(
                """
                const item = {toLocaleString: inspectLocale};
                [item, item].toLocaleString('en', {}) === 'true,true';
                """)),
        "host locale calls");
    if (calls.size() != 2
        || calls.get(0) == calls.get(1)
        || calls.stream().anyMatch(values -> values.length != (intl ? 2 : 0)))
      throw new AssertionError("host locale arguments");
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
                      && 'o\\u0308'.localeCompare('ö') === 0
                      && 'A\\u030a'.localeCompare('B') === 'Å'.localeCompare('B')
                      && '①'.localeCompare('1') !== 0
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
