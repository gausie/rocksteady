package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.fails;
import static org.assertj.core.api.Assertions.assertThat;

import ie.gaus.rocksteady.internal.modules.ModuleCodeCache;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

final class ModuleCodeChecks {
  private static final String COUNTER =
      """
        let n = 0;
        export function next() { return ++n; }
        export function site() { return (s => s)`sample`; }
        export const url = import.meta.url;
        export const values = [{v:1}];
        """;

  @Test
  void moduleCodeReuse() throws Exception {
    var realm = new Realm();
    var sources = new HashMap<>(Map.of("main", "export * from 'dep';", "dep", COUNTER));
    int[] reads = {0};
    ModuleResolver resolver =
        id -> {
          reads[0]++;
          return sources.get(id);
        };
    var a = realm.runModule("main", resolver);
    var b = realm.runModule("main", resolver);
    assertThat(realm.diagnostics().get("moduleCodeHits")).isEqualTo(2L);
    assertThat(reads[0]).isEqualTo(4);
    assertThat(realm.call(a.get("next"))).isEqualTo(1d);
    assertThat(realm.call(a.get("next"))).isEqualTo(2d);
    assertThat(realm.call(b.get("next"))).isEqualTo(1d);
    assertThat(a.get("values") == b.get("values")).isFalse();
    Object site = realm.call(a.get("site"));
    assertThat(realm.call(a.get("site"))).isEqualTo(site);
    assertThat(site == realm.call(b.get("site"))).isFalse();
    sources.put("main", COUNTER);
    var c = realm.runModule("main", resolver);
    assertThat(realm.diagnostics().get("moduleCodeHits")).isEqualTo(3L);
    assertThat(c.get("url")).isEqualTo("main");
    assertThat(a.get("url")).isEqualTo("dep");
    assertThat(site == realm.call(c.get("site"))).isFalse();
    sources.put("main", "export const n=12;");
    assertThat(realm.runModule("main", resolver).get("n")).isEqualTo(12d);
    sources.remove("main");
    fails("ResolutionError", () -> realm.runModule("main", resolver));
    String typed = "export const x: number=10;";
    assertThat(realm.runModule("x.ts", id -> typed).get("x")).isEqualTo(10d);
    fails("SyntaxError", () -> realm.runModule("x.js", id -> typed));
    var compiled =
        Engine.compileTypeScriptModule(
            """
        import {v} from 'input';
        export const x: number = await v;
        export const id = import.meta.url;
        export const out = () => import("input").then(m => record(m.v));
        """);
    var values = new java.util.ArrayList<Object>();
    realm.function("record", (context, args) -> values.add(args.get(0)));
    var first = realm.runModule("one", compiled, id -> "export const v=1;");
    var second = realm.runModule("two", compiled, id -> "export const v=2;");
    assertThat(first.get("x")).isEqualTo(1d);
    assertThat(second.get("x")).isEqualTo(2d);
    assertThat(first.get("id")).isEqualTo("one");
    assertThat(second.get("id")).isEqualTo("two");
    realm.call(first.get("out"));
    realm.drainJobs();
    assertThat(values).isEqualTo(java.util.List.of(1d));
    var shared = Engine.compileModule(COUNTER);
    try (var workers = Executors.newFixedThreadPool(4)) {
      var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
      for (int i = 0; i < 32; i++)
        tasks.add(
            workers.submit(
                () -> {
                  var other = new Realm();
                  var m = other.runModule("shared", shared, id -> null);
                  for (int n = 1; n <= 100; n++)
                    assertThat(other.call(m.get("next"))).isEqualTo((double) n);
                }));
      for (var task : tasks) task.get();
    }
    var cache = new ModuleCodeCache();
    String code = "export const x=0;";
    var firstCode = cache.compile(code, false);
    for (int i = 1; i <= 128; i++) cache.compile("export const x=" + i + ";", false);
    assertThat(cache.compile(code, false) == firstCode).isFalse();
    String large = "/*" + " ".repeat(1 << 20) + "*/";
    assertThat(cache.compile(large, false) == cache.compile(large, false)).isFalse();
  }

  @Test
  void sharedCache() throws Exception {
    var cache = new ModuleCache(8, 1024);
    String body =
        """
        let n = 0;
        exports.next = () => ++n;
        exports.site = () => (s => s)`sample`;
        exports.file = () => __filename;
        """;
    var files = new HashMap<>(Map.of("a", body, "b", body, "e", COUNTER));
    var builder = Realm.builder().modules(files::get).commonJS().moduleCache(cache);
    var first = builder.build();
    var a = first.requireMain("a");
    var b = first.requireMain("b");
    assertThat(first.diagnostics().get("moduleCodeHits")).isEqualTo(1L);
    assertThat(first.callExport(a, "next")).isEqualTo(1d);
    assertThat(first.callExport(b, "next")).isEqualTo(1d);
    assertThat(first.callExport(a, "file")).isEqualTo("a");
    assertThat(first.callExport(b, "file")).isEqualTo("b");
    var site = first.callExport(a, "site");
    assertThat(first.callExport(a, "site")).isEqualTo(site);
    assertThat(site == first.callExport(b, "site")).isFalse();
    first.clearModules();
    assertThat(site == first.callExport(first.requireMain("a"), "site")).isFalse();
    assertThat(first.callExport(a, "next")).isEqualTo(2d);
    assertThat(first.call(first.runModule("e").get("next"))).isEqualTo(1d);
    var second = builder.build();
    assertThat(second.callExport(second.requireMain("a"), "next")).isEqualTo(1d);
    assertThat(second.call(second.runModule("e").get("next"))).isEqualTo(1d);
    assertThat(second.diagnostics().get("moduleCodeHits")).isEqualTo(2L);
    assertThat(cache.size()).isEqualTo(2);

    var denied =
        ModuleResolver.builder()
            .custom(request -> ModuleResolver.Resolution.from(request.specifier(), files::get))
            .allow((request, id) -> false)
            .build();
    var restricted = Realm.builder().modules(denied).moduleCache(cache).commonJS().build();
    fails("ResolutionError", () -> restricted.requireMain("a"));
    fails("ResolutionError", () -> restricted.runModule("e"));
    assertThat(restricted.diagnostics().get("moduleCodeHits")).isEqualTo(0L);
    files.put("a", "module.exports = 42");
    assertThat(builder.build().requireMain("a").exports()).isEqualTo(42d);
    files.put("a", "let =");
    fails("SyntaxError", () -> builder.build().requireMain("a").exports());
    assertThat(cache.size()).isEqualTo(3);

    // Identical text has different validity under each parse goal.
    String typed = "const v: number = 3; module.exports = v";
    var modes = Realm.builder().modules(id -> typed).moduleCache(cache).commonJS().build();
    assertThat(modes.requireMain("typed.cts").exports()).isEqualTo(3d);
    fails("SyntaxError", () -> modes.requireMain("plain.js"));
    var separate = Realm.builder().modules(id -> "return;").moduleCache(cache).commonJS().build();
    separate.requireMain("cjs").exports();
    fails("SyntaxError", () -> separate.runModule("esm"));

    var small = new ModuleCache(2, 20);
    var smallBuilder = Realm.builder().modules(id -> id).commonJS().moduleCache(small);
    smallBuilder.build().requireMain("/*123456*/").exports();
    smallBuilder.build().requireMain("/*234567*/").exports();
    assertThat(small.size()).isEqualTo(2);
    smallBuilder.build().requireMain("/*3456789*/").exports();
    assertThat(small.size()).isEqualTo(1);
    smallBuilder.build().requireMain("/*this source is too large*/").exports();
    assertThat(small.size()).isEqualTo(1);
    small.clear();
    assertThat(small.size()).isEqualTo(0);

    cache.clear();
    try (var workers = Executors.newFixedThreadPool(4)) {
      var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
      for (int i = 0; i < 40; i++) {
        int id = i;
        tasks.add(
            workers.submit(
                () -> {
                  var realm =
                      Realm.builder().modules(name -> body).commonJS().moduleCache(cache).build();
                  String name = "other" + id;
                  var instance = realm.requireMain(name);
                  assertThat(realm.callExport(instance, "file")).isEqualTo(name);
                  assertThat(realm.callExport(instance, "next")).isEqualTo(1d);
                }));
      }
      for (var task : tasks) task.get();
    }
    assertThat(cache.size()).isEqualTo(1);
  }

  @Test
  void pricing() {
    String order = "export function order(i, n) { return price(i) * n; }";
    var entry = Engine.compileModule(order);
    var typed = new Realm();
    typed.numericFunction("price", x -> x + 10);
    var fn = typed.runModule("order", entry, id -> null).get("order");
    assertThat(typed.bindBinary(fn).applyAsDouble(2, 3)).isEqualTo(36d);
    assertThat(Checks.framed(typed)).isEqualTo(0L);
    var other = new Realm();
    other.function("price", (context, args) -> (double) args.get(0) + 20);
    var otherFn = other.runModule("same", entry, id -> null).get("order");
    for (int i = 0; i < 100; i++) assertThat(other.call(otherFn, 2, 3)).isEqualTo(66d);
    assertThat(Checks.framed(other) < 100).isTrue();
    assertThat(typed.call(fn, 2, 3)).isEqualTo(36d);
    // Never bypass an import or hoisted module binding with the same name.
    var sources =
        Map.of(
            "main",
            "import {price} from 'local';" + order,
            "local",
            "export const price = i => i + 30;");
    Object imported = typed.runModule("main", sources::get).get("order");
    Object local = typed.runModule("own", id -> order + " const price = i => i + 40;").get("order");
    for (int i = 0; i < 100; i++) {
      assertThat(typed.call(imported, 2, 3)).isEqualTo(96d);
      assertThat(typed.call(local, 2, 3)).isEqualTo(126d);
    }
    var missing = new Realm();
    Object absent = missing.runModule("same", entry, id -> null).get("order");
    fails("ReferenceError", () -> missing.bindBinary(absent).applyAsDouble(2, 3));
    var numbers =
        Realm.builder()
            .stepCounting(StepCounting.EXACT)
            .budget(10000)
            .execution(ExecutionMode.EAGER)
            .build();
    numbers.function("price", (context, args) -> args.get(0));
    Object identity = numbers.runModule("numbers", entry, id -> null).get("order");
    for (double n : new double[] {-0d, 0d, 255d, 256d, 1.5, Double.NaN, Double.POSITIVE_INFINITY})
      assertThat(numbers.call(identity, n, 1)).isEqualTo(n);
  }
}
