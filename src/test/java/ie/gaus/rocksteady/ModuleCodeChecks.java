package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.eq;
import static ie.gaus.rocksteady.Checks.fails;

import ie.gaus.rocksteady.internal.modules.ModuleCodeCache;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;

final class ModuleCodeChecks {
  private static final String COUNTER =
      """
        let n = 0;
        export function next() { return ++n; }
        export function site() { return (s => s)`sample`; }
        export const url = import.meta.url;
        export const values = [{v:1}];
        """;

  static void run() throws Exception {
    pricing();
    sharedCache();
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
    eq(2L, realm.diagnostics().get("moduleCodeHits"));
    eq(4, reads[0]);
    eq(1d, realm.call(a.get("next")));
    eq(2d, realm.call(a.get("next")));
    eq(1d, realm.call(b.get("next")));
    eq(false, a.get("values") == b.get("values"));
    Object site = realm.call(a.get("site"));
    eq(site, realm.call(a.get("site")));
    eq(false, site == realm.call(b.get("site")));
    sources.put("main", COUNTER);
    var c = realm.runModule("main", resolver);
    eq(3L, realm.diagnostics().get("moduleCodeHits"));
    eq("main", c.get("url"));
    eq("dep", a.get("url"));
    eq(false, site == realm.call(c.get("site")));
    sources.put("main", "export const n=12;");
    eq(12d, realm.runModule("main", resolver).get("n"));
    sources.remove("main");
    fails("ResolutionError", () -> realm.runModule("main", resolver));
    String typed = "export const x: number=10;";
    eq(10d, realm.runModule("x.ts", id -> typed).get("x"));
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
    eq(1d, first.get("x"));
    eq(2d, second.get("x"));
    eq("one", first.get("id"));
    eq("two", second.get("id"));
    realm.call(first.get("out"));
    realm.drainJobs();
    eq(java.util.List.of(1d), values);
    var shared = Engine.compileModule(COUNTER);
    try (var workers = Executors.newFixedThreadPool(4)) {
      var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
      for (int i = 0; i < 32; i++)
        tasks.add(
            workers.submit(
                () -> {
                  var other = new Realm();
                  var m = other.runModule("shared", shared, id -> null);
                  for (int n = 1; n <= 100; n++) eq((double) n, other.call(m.get("next")));
                }));
      for (var task : tasks) task.get();
    }
    var cache = new ModuleCodeCache();
    String code = "export const x=0;";
    var firstCode = cache.compile(code, false);
    for (int i = 1; i <= 128; i++) cache.compile("export const x=" + i + ";", false);
    eq(false, cache.compile(code, false) == firstCode);
    String large = "/*" + " ".repeat(1 << 20) + "*/";
    eq(false, cache.compile(large, false) == cache.compile(large, false));
  }

  private static void sharedCache() throws Exception {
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
    eq(1L, first.diagnostics().get("moduleCodeHits"));
    eq(1d, first.callExport(a, "next"));
    eq(1d, first.callExport(b, "next"));
    eq("a", first.callExport(a, "file"));
    eq("b", first.callExport(b, "file"));
    var site = first.callExport(a, "site");
    eq(site, first.callExport(a, "site"));
    eq(false, site == first.callExport(b, "site"));
    first.clearModules();
    eq(false, site == first.callExport(first.requireMain("a"), "site"));
    eq(2d, first.callExport(a, "next"));
    eq(1d, first.call(first.runModule("e").get("next")));
    var second = builder.build();
    eq(1d, second.callExport(second.requireMain("a"), "next"));
    eq(1d, second.call(second.runModule("e").get("next")));
    eq(2L, second.diagnostics().get("moduleCodeHits"));
    eq(2, cache.size());

    var denied =
        ModuleResolver.builder()
            .custom(request -> ModuleResolver.Resolution.from(request.specifier(), files::get))
            .allow((request, id) -> false)
            .build();
    var restricted = Realm.builder().modules(denied).moduleCache(cache).commonJS().build();
    fails("ResolutionError", () -> restricted.requireMain("a"));
    fails("ResolutionError", () -> restricted.runModule("e"));
    eq(0L, restricted.diagnostics().get("moduleCodeHits"));
    files.put("a", "module.exports = 42");
    eq(42d, builder.build().requireMain("a").exports());
    files.put("a", "let =");
    fails("SyntaxError", () -> builder.build().requireMain("a").exports());
    eq(3, cache.size());

    // Identical text has different validity under each parse goal.
    String typed = "const v: number = 3; module.exports = v";
    var modes = Realm.builder().modules(id -> typed).moduleCache(cache).commonJS().build();
    eq(3d, modes.requireMain("typed.cts").exports());
    fails("SyntaxError", () -> modes.requireMain("plain.js"));
    var separate = Realm.builder().modules(id -> "return;").moduleCache(cache).commonJS().build();
    separate.requireMain("cjs").exports();
    fails("SyntaxError", () -> separate.runModule("esm"));

    var small = new ModuleCache(2, 20);
    var smallBuilder = Realm.builder().modules(id -> id).commonJS().moduleCache(small);
    smallBuilder.build().requireMain("/*123456*/").exports();
    smallBuilder.build().requireMain("/*234567*/").exports();
    eq(2, small.size());
    smallBuilder.build().requireMain("/*3456789*/").exports();
    eq(1, small.size());
    smallBuilder.build().requireMain("/*this source is too large*/").exports();
    eq(1, small.size());
    small.clear();
    eq(0, small.size());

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
                  eq(name, realm.callExport(instance, "file"));
                  eq(1d, realm.callExport(instance, "next"));
                }));
      }
      for (var task : tasks) task.get();
    }
    eq(1, cache.size());
  }

  private static void pricing() {
    String order = "export function order(i, n) { return price(i) * n; }";
    var entry = Engine.compileModule(order);
    var typed = new Realm();
    typed.numericFunction("price", x -> x + 10);
    var fn = typed.runModule("order", entry, id -> null).get("order");
    eq(36d, typed.bindBinary(fn).applyAsDouble(2, 3));
    eq(1L, typed.diagnostics().get("compiledCalls"));
    var other = new Realm();
    other.function("price", (context, args) -> (double) args.get(0) + 20);
    var otherFn = other.runModule("same", entry, id -> null).get("order");
    for (int i = 0; i < 100; i++) eq(66d, other.call(otherFn, 2, 3));
    eq(true, other.diagnostics().get("compiledCalls") > 0);
    eq(36d, typed.call(fn, 2, 3));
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
      eq(96d, typed.call(imported, 2, 3));
      eq(126d, typed.call(local, 2, 3));
    }
    var missing = new Realm();
    Object absent = missing.runModule("same", entry, id -> null).get("order");
    fails("ReferenceError", () -> missing.bindBinary(absent).applyAsDouble(2, 3));
    var numbers = Realm.builder().budget(10000).execution(ExecutionMode.EAGER).build();
    numbers.function("price", (context, args) -> args.get(0));
    Object identity = numbers.runModule("numbers", entry, id -> null).get("order");
    for (double n : new double[] {-0d, 0d, 255d, 256d, 1.5, Double.NaN, Double.POSITIVE_INFINITY})
      eq(n, numbers.call(identity, n, 1));
  }
}
