package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.fails;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ie.gaus.rocksteady.ModuleResolver.Kind;
import ie.gaus.rocksteady.ModuleResolver.Request;
import ie.gaus.rocksteady.ModuleResolver.Resolution;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

final class CommonJSChecks {
  @Test
  void disabledByDefault() {
    assertThatThrownBy(() -> new Realm().requireMain("main").exports())
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void requireAndExports() throws Exception {
    var files = new HashMap<String, String>();
    files.put(
        "a",
        """
        var hidden=1;
        module.exports={phase:'start'};
        const b=require('b');
        module.exports.finished=()=>b.first+'-'+b.current();
        module.exports.phase='end';
        exports.detached=true;
        """);
    files.put(
        "b",
        """
        const partial=require('a');
        exports.first=partial.phase;
        exports.current=()=>partial.phase;
        """);
    files.put(
        "mod",
        """
        exports.__esModule=true;
        exports.default=(a,b)=>a+b;
        exports.base=2;
        exports.plus=function(n){return this.base+n};
        exports.fail=()=>{throw new RangeError('bounds');};
        exports.self=()=>this===exports;
        exports.detached=()=>require('a').detached;
        exports.loaded=()=>require('a');
        exports.check=()=>typeof hidden;
        """);
    files.put("fn", "module.exports=function(x){return x*3;};");
    files.put("json", "module.exports=require('data.json').value;");
    files.put("data.json", "{\"value\":5}");
    var requests = new ArrayList<Request>();
    boolean[] block = {false};
    var resolver =
        ModuleResolver.builder()
            .alias("alias", "a")
            .custom(r -> Resolution.from(r.specifier(), files::get))
            .allow(
                (req, id) -> {
                  requests.add(req);
                  return !block[0] || !id.equals("a");
                })
            .build();
    var realm = Realm.builder().modules(resolver).commonJS().build();
    var aModule = realm.requireMain("alias");
    var a = aModule.exports();
    assertThat(realm.callExport(aModule, "finished")).isEqualTo("start-end");
    assertThat(realm.requireMain("a").exports()).isEqualTo(a);
    var description = realm.requireMain("alias");
    assertThat(description.id()).isEqualTo("a");
    assertThat(description.exports()).isEqualTo(a);
    assertThat(description.declaredNames()).isEqualTo(Set.of("hidden", "b"));
    assertThat(realm.requireMain("data.json").declaredNames()).isEqualTo(Set.of());
    assertThat(requests.getFirst())
        .isEqualTo(new Request(null, "alias", Kind.REQUIRE_MAIN, Map.of()));
    assertThat(requests.contains(new Request("a", "b", Kind.REQUIRE, Map.of()))).isTrue();
    assertThat(requests.contains(new Request("b", "a", Kind.REQUIRE, Map.of()))).isTrue();
    var exported = realm.requireMain("mod");
    assertThat(realm.callExport(exported, "default", 19, 23)).isEqualTo(42d);
    assertThat(realm.callExport(exported, "plus", 40)).isEqualTo(42d);
    assertThat(realm.callExport(exported, "self")).isEqualTo(true);
    assertThat(realm.callExport(exported, "check")).isEqualTo("undefined");
    assertThat(realm.callExport(exported, "detached")).isEqualTo(Engine.UNDEFINED);
    assertThat(realm.callExport(exported, "loaded")).isEqualTo(a);
    fails("RangeError", () -> realm.callExport(exported, "fail"));
    fails("TypeError", () -> realm.callExport(exported, "missing"));
    fails("TypeError", () -> realm.callExport(exported, "toString"));
    fails("TypeError", () -> realm.callExport(exported, "base"));
    assertThat(realm.callExport(realm.requireMain("fn"), "default", 5)).isEqualTo(15d);
    assertThat(realm.requireMain("json").exports()).isEqualTo(5d);
    assertThat(
            realm.run(
                Engine.compile(
                    """
      typeof require==='undefined' && typeof module==='undefined' &&
      typeof exports==='undefined' && typeof hidden==='undefined' &&
      typeof __filename==='undefined' && typeof __dirname==='undefined';
      """)))
        .isEqualTo(true);
    block[0] = true;
    fails("ResolutionError", () -> realm.requireMain("alias"));
    fails("ResolutionError", () -> realm.callExport(exported, "loaded"));
    block[0] = false;
    realm.clearModules();
    assertThat(a == realm.requireMain("a").exports()).isFalse();
    assertThat(realm.callExport(exported, "loaded")).isEqualTo(a);
    var other = Realm.builder().modules(resolver).commonJS().build();
    assertThat(a == other.requireMain("a").exports()).isFalse();
    files.put("sloppy", "with ({}) undeclared = 1; module.exports = globalThis.undeclared;");
    assertThat(realm.requireMain("sloppy").exports()).isEqualTo(1d);
    var strict = Realm.builder().modules(resolver).commonJS().forceStrict().build();
    files.put("strict", "with ({}) {}");
    fails("SyntaxError", () -> strict.requireMain("strict"));
    files.put("strict", "'use strict'; with ({}) {}");
    fails("SyntaxError", () -> realm.requireMain("strict"));
    files.put("strict", "undeclared = 1;");
    fails("ReferenceError", () -> strict.requireMain("strict"));
    files.put("strict", "} print('must not escape'); {");
    fails("SyntaxError", () -> realm.requireMain("strict"));
    files.put("strict", "exports.x=1; throw new Error('fail');");
    fails("Error", () -> realm.requireMain("strict"));
    files.put("strict", "module.exports=9;");
    assertThat(realm.requireMain("strict").exports()).isEqualTo(9d);
    realm.numericFunction("price", x -> x + 1);
    String wrapped = "module.exports = (x,n)=>price(x)*n;";
    files.put("global", wrapped);
    files.put("local", "const price = x=>x+5;" + wrapped);
    files.put("nested", "const price=x=>x+10; (function(){" + wrapped + "})();");
    assertThat(realm.bindBinary(realm.requireMain("global").exports()).applyAsDouble(2, 2))
        .isEqualTo(6d);
    assertThat(realm.bindBinary(realm.requireMain("local").exports()).applyAsDouble(2, 2))
        .isEqualTo(14d);
    assertThat(realm.bindBinary(realm.requireMain("nested").exports()).applyAsDouble(2, 2))
        .isEqualTo(24d);
    files.put("bad", "require(7);");
    fails("TypeError", () -> realm.requireMain("bad"));
    files.put("loop", "for(;;){}");
    var limited =
        Realm.builder()
            .modules(resolver)
            .commonJS()
            .stepCounting(StepCounting.EXACT)
            .budget(500)
            .build();
    fails("Cancelled", () -> limited.requireMain("loop"));
    var untouched =
        new HashMap<String, Object>() {
          public Object get(Object name) {
            throw new AssertionError("Lookup before realm checks");
          }
        };
    fails("Cancelled", () -> limited.callExport(untouched, "fn"));
    java.util.concurrent.CompletableFuture.runAsync(
            () -> {
              assertThatThrownBy(() -> realm.callExport(untouched, "fn"))
                  .isInstanceOfSatisfying(
                      IllegalStateException.class,
                      expected ->
                          assertThat(expected.getMessage()).isEqualTo("Wrong owner thread"));
            })
        .join();
  }

  @Test
  void entryPoints() {
    var files =
        Map.of(
            "named",
                """
            exports.value = 40;
            let reads = 0;
            Object.defineProperty(exports,"main",{get(){
              ++reads;
              return function(n) { return this.value + reads + n; };
            }});
            """,
            "default",
                """
            exports.__esModule = true;
            exports.main = () => 0;
            exports.value = 40;
            exports.default = function(n) { return this.value + n; };
            """,
            "direct",
                """
            "use strict";
            module.exports = function(n) { return this === undefined ? n : -1; };
            """,
            "missing", "exports.default = () => 1;",
            "declared", "exports.main = undefined;",
            "plain", "module.exports = null;",
            "throw", "exports.main = () => { throw new RangeError('bad input'); };",
            "getter", "Object.defineProperty(exports, 'main', { get() { throw 'broken'; } });",
            "proxy",
                """
            module.exports = new Proxy({n: 40, main(x){return this.n + x;}}, {});
            """);
    var realm = Realm.builder().modules(files::get).commonJS().build();
    var named = realm.entryPoint(realm.requireMain("named"), "main");
    assertThat(named.isCallable()).isTrue();
    assertThat(named.call(1)).isEqualTo(42d);
    assertThat(named.call(2)).isEqualTo(43d);
    var marked = realm.requireMain("default");
    assertThat(realm.entryPoint(marked, "main").call(2)).isEqualTo(42d);
    assertThat(realm.callExport(marked, "main")).isEqualTo(0d);
    assertThat(realm.entryPoint(realm.requireMain("direct"), "main").call(42)).isEqualTo(42d);
    assertThat(realm.entryPoint(realm.requireMain("proxy"), "main").call(2)).isEqualTo(42d);
    var present = realm.entryPoint(realm.requireMain("declared"), "main");
    assertThat(present.isPresent()).isTrue();
    assertThat(present.isCallable()).isFalse();
    fails("TypeError", () -> present.call());
    for (var file : List.of("missing", "plain")) {
      var absent = realm.entryPoint(realm.requireMain(file), "main");
      assertThat(absent.isPresent()).isFalse();
      assertThat(absent.isCallable()).isFalse();
      fails("TypeError", () -> absent.call());
    }
    var throwing = realm.entryPoint(realm.requireMain("throw"), "main");
    fails("RangeError", () -> throwing.call());
    assertThatThrownBy(() -> realm.entryPoint(realm.requireMain("getter"), "main"))
        .isInstanceOfSatisfying(
            JsException.class, expected -> assertThat(expected.thrownValue()).isEqualTo("broken"));
    var other = new Realm();
    assertThatThrownBy(() -> named.call(other.nativeContext().object(Map.of())))
        .isInstanceOf(IllegalArgumentException.class);
    java.util.concurrent.CompletableFuture.runAsync(
            () -> {
              assertThatThrownBy(() -> named.call(1))
                  .isInstanceOfSatisfying(
                      IllegalStateException.class,
                      expected ->
                          assertThat(expected.getMessage()).isEqualTo("Wrong owner thread"));
            })
        .join();
    assertThatThrownBy(() -> other.entryPoint(marked, "main"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void cachedResolution() {
    var nativeLibrary = NativeModule.builder().constant("n", 42).build();
    var resolver =
        ModuleResolver.builder()
            .custom(
                request ->
                    request.specifier().equals("native")
                        ? Resolution.nativeModule("same", nativeLibrary)
                        : Resolution.source(
                            "same",
                            """
                let count = 0;
                Object.defineProperty(module, "exports", {get() {return ++count;}});
                """))
            .build();
    var realm = Realm.builder().modules(resolver).commonJS().build();
    assertThat(realm.requireMain("script").exports()).isEqualTo(1d);
    assertThat(realm.requireMain("script").exports()).isEqualTo(2d);
    var entry = realm.requireMain("native");
    assertThat(realm.nativeContext().get(entry.exports(), "n")).isEqualTo(42d);
    assertThat(entry.declaredNames()).isEqualTo(Set.of());
    assertThat(realm.requireMain("script").exports()).isEqualTo(3d);

    // The host may revoke permission between two calls with the very same specifier.
    boolean[] allowed = {true};
    var policy =
        ModuleResolver.builder()
            .custom(request -> Resolution.source(request.specifier(), "module.exports = 42"))
            .allow((request, id) -> allowed[0])
            .build();
    var restricted = Realm.builder().modules(policy).commonJS().build();
    assertThat(restricted.requireMain("entry").exports()).isEqualTo(42d);
    allowed[0] = false;
    fails("ResolutionError", () -> restricted.requireMain("entry"));
    fails("ResolutionError", () -> restricted.requireMain("entry"));
    allowed[0] = true;
    assertThat(restricted.requireMain("entry").exports()).isEqualTo(42d);
  }

  @Test
  void declarations() {
    var files =
        Map.of(
            "entry.cts",
                """
        type Marker = number;
        function main() { const privateName = 0; }
        { const block = 0; var outer = 1; }
        const a: Marker = 3;
        let b;
        class C {}
        const {first, second: alias} = {first: 1, second: 2};
        module.exports = Object.create({ inherited: 2 }, {
          blank: { value: undefined },
          bad: {get() {throw new Error("getter");}}
        });
        """,
            "esm.mjs", "export const x=42;",
            "short", "const local = 1; module.exports = null;");
    var cache = new ModuleCache(8, 4096);
    for (int i = 0; i < 2; i++) {
      var realm = Realm.builder().modules(files::get).moduleCache(cache).commonJS().build();
      var entry = realm.requireMain("entry.cts");
      assertThat(entry.declaredNames())
          .isEqualTo(Set.of("main", "outer", "a", "b", "C", "first", "alias"));
      var context = realm.nativeContext();
      assertThat(context.has(entry.exports(), "blank")).isTrue();
      assertThat(context.has(entry.exports(), "bad")).isTrue();
      assertThat(context.has(entry.exports(), "inherited")).isTrue();
      assertThat(context.has(entry.exports(), "main")).isFalse();
      assertThat(context.get(entry.exports(), "blank")).isEqualTo(Engine.UNDEFINED);
      assertThat(context.get(entry.exports(), "main")).isEqualTo(Engine.UNDEFINED);
      fails("Error", () -> context.get(entry.exports(), "bad"));
      assertThat(realm.requireMain("esm.mjs").declaredNames()).isEqualTo(Set.of());
      assertThat(realm.requireMain("short").declaredNames()).isEqualTo(Set.of("local"));
      assertThat(realm.requireMain("short").exports()).isNull();
    }
  }

  @Test
  void entryIdentity() {
    var files =
        Map.of(
            "entry",
                """
        const dep = require("dep");
        module.exports = {
          id: () => require.main.id,
          same: () => require.main === module && dep.entry === module,
          late: () => dep.late() === module.exports
        };
        """,
            "dep",
                """
        exports.entry = require.main;
        exports.late = () => require("late");
        """,
            "late", "module.exports = require.main.exports;",
            "other", "module.exports = require.main.id;");
    var cache = new ModuleCache(8, 1024);
    var realm = Realm.builder().modules(files::get).moduleCache(cache).commonJS().build();
    var firstModule = realm.requireMain("entry");
    var first = firstModule.exports();
    assertThat(realm.callExport(firstModule, "same")).isEqualTo(true);
    assertThat(realm.requireMain("other").exports()).isEqualTo("other");
    assertThat(realm.callExport(firstModule, "id")).isEqualTo("entry");
    assertThat(realm.callExport(firstModule, "late")).isEqualTo(true);
    realm.clearModules();
    var nextModule = realm.requireMain("entry");
    var next = nextModule.exports();
    assertThat(first == next).isFalse();
    assertThat(realm.callExport(nextModule, "same")).isEqualTo(true);
    assertThat(realm.callExport(nextModule, "late")).isEqualTo(true);
    assertThat(realm.callExport(firstModule, "late")).isEqualTo(true);
  }

  @Test
  void interop() {
    var files = new HashMap<String, String>();
    files.put(
        "module.mjs", "import * as api from 'host';export {api};export const get=()=>api.id();");
    files.put(
        "caller",
        """
        const m=require("module.mjs");
        const host=require("host");
        exports.same=()=>m.api===host && m.get===require("module.mjs").get;
        exports.delay=()=>import("module.mjs").then(x=>report(m===x));
        """);
    files.put("slow.mts", "report('side effect'); export const x:number=await 1;");
    files.put("through.mjs", "export * from 'slow.mts';");
    files.put("load", "module.exports=()=>require('through.mjs');");
    var api = NativeModule.builder().function("id", 0, (ctx, args) -> 42).build();
    var r =
        Realm.builder()
            .modules(
                ModuleResolver.builder().nativeModule("host", api).resolver(files::get).build())
            .commonJS()
            .build();
    var events = new ArrayList<Object>();
    r.function("report", (context, args) -> events.add(args.get(0)));
    var esm = r.runModule("module.mjs");
    assertThat(r.callExport(esm, "get")).isEqualTo(42d);
    assertThat(r.requireMain("host").exports()).isEqualTo(esm.get("api"));
    var cjs = r.requireMain("caller");
    assertThat(r.callExport(cjs, "same")).isEqualTo(true);
    r.callExport(cjs, "delay");
    fails("TypeError", () -> r.requireMain("through.mjs"));
    fails("TypeError", () -> r.call(r.requireMain("load").exports()));
    assertThat(events).isEqualTo(List.of());
    r.drainJobs();
    assertThat(events).isEqualTo(List.of(true));
    assertThat(r.runModule("through.mjs").get("x")).isEqualTo(1d);
    assertThat(events).isEqualTo(List.of(true, "side effect"));
  }

  @Test
  void paths() throws Exception {
    var dir = Files.createTempDirectory("require").toRealPath();
    try {
      var nested = Files.createDirectory(dir.resolve("nested"));
      Files.writeString(
          dir.resolve("entry.cjs"),
          "#!/usr/bin/env node\nmodule.exports=require('./nested/math.cts');");
      Files.writeString(
          nested.resolve("math.cts"),
          """
          const add=(x:number,y:number):number=>x+y;
          module.exports={add, path(){return __filename+' @ '+__dirname}, escape(){return require('../../not-here');}};
          """);
      var r =
          Realm.builder()
              .commonJS()
              .modules(ModuleResolver.builder().directory(dir).build())
              .build();
      var math = r.requireMain("entry.cjs");
      assertThat(r.callExport(math, "add", 20, 22)).isEqualTo(42d);
      assertThat(r.callExport(math, "path")).isEqualTo(nested.resolve("math.cts") + " @ " + nested);
      fails("ResolutionError", () -> r.callExport(math, "escape"));
    } finally {
      try (var entries = Files.walk(dir)) {
        for (var p : entries.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
      }
    }
  }
}
