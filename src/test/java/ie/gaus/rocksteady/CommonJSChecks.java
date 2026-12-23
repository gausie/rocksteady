package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.eq;
import static ie.gaus.rocksteady.Checks.fails;

import ie.gaus.rocksteady.ModuleResolver.Kind;
import ie.gaus.rocksteady.ModuleResolver.Request;
import ie.gaus.rocksteady.ModuleResolver.Resolution;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import java.nio.file.*;
import java.util.*;

final class CommonJSChecks {
  static void run() throws Exception {
    try {
      new Realm().requireMain("main").exports();
      throw new AssertionError("CommonJS enabled by default");
    } catch (IllegalStateException expected) {
    }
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
    eq("start-end", realm.callExport(aModule, "finished"));
    eq(a, realm.requireMain("a").exports());
    var description = realm.requireMain("alias");
    eq("a", description.id());
    eq(a, description.exports());
    eq(Set.of("hidden", "b"), description.declaredNames());
    eq(Set.of(), realm.requireMain("data.json").declaredNames());
    eq(new Request(null, "alias", Kind.REQUIRE_MAIN, Map.of()), requests.getFirst());
    eq(true, requests.contains(new Request("a", "b", Kind.REQUIRE, Map.of())));
    eq(true, requests.contains(new Request("b", "a", Kind.REQUIRE, Map.of())));
    var exported = realm.requireMain("mod");
    eq(42d, realm.callExport(exported, "default", 19, 23));
    eq(42d, realm.callExport(exported, "plus", 40));
    eq(true, realm.callExport(exported, "self"));
    eq("undefined", realm.callExport(exported, "check"));
    eq(Engine.UNDEFINED, realm.callExport(exported, "detached"));
    eq(a, realm.callExport(exported, "loaded"));
    fails("RangeError", () -> realm.callExport(exported, "fail"));
    fails("TypeError", () -> realm.callExport(exported, "missing"));
    fails("TypeError", () -> realm.callExport(exported, "toString"));
    fails("TypeError", () -> realm.callExport(exported, "base"));
    eq(15d, realm.callExport(realm.requireMain("fn"), "default", 5));
    eq(5d, realm.requireMain("json").exports());
    eq(
        true,
        realm.run(
            Engine.compile(
                """
      typeof require==='undefined' && typeof module==='undefined' &&
      typeof exports==='undefined' && typeof hidden==='undefined' &&
      typeof __filename==='undefined' && typeof __dirname==='undefined';
      """)));
    block[0] = true;
    fails("ResolutionError", () -> realm.requireMain("alias"));
    fails("ResolutionError", () -> realm.callExport(exported, "loaded"));
    block[0] = false;
    realm.clearModules();
    eq(false, a == realm.requireMain("a").exports());
    eq(a, realm.callExport(exported, "loaded"));
    var other = Realm.builder().modules(resolver).commonJS().build();
    eq(false, a == other.requireMain("a").exports());
    files.put("sloppy", "with ({}) undeclared = 1; module.exports = globalThis.undeclared;");
    eq(1d, realm.requireMain("sloppy").exports());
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
    eq(9d, realm.requireMain("strict").exports());
    realm.numericFunction("price", x -> x + 1);
    String wrapped = "module.exports = (x,n)=>price(x)*n;";
    files.put("global", wrapped);
    files.put("local", "const price = x=>x+5;" + wrapped);
    files.put("nested", "const price=x=>x+10; (function(){" + wrapped + "})();");
    eq(6d, realm.bindBinary(realm.requireMain("global").exports()).applyAsDouble(2, 2));
    eq(14d, realm.bindBinary(realm.requireMain("local").exports()).applyAsDouble(2, 2));
    eq(24d, realm.bindBinary(realm.requireMain("nested").exports()).applyAsDouble(2, 2));
    files.put("bad", "require(7);");
    fails("TypeError", () -> realm.requireMain("bad"));
    files.put("loop", "for(;;){}");
    var limited = Realm.builder().modules(resolver).commonJS().budget(500).build();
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
              try {
                realm.callExport(untouched, "fn");
                throw new AssertionError("Export call on the wrong thread");
              } catch (IllegalStateException expected) {
                eq("Wrong owner thread", expected.getMessage());
              }
            })
        .join();
    entryIdentity();
    entryPoints();
    cachedResolution();
    declarations();
    interop();
    paths();
  }

  private static void entryPoints() {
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
    eq(true, named.isCallable());
    eq(42d, named.call(1));
    eq(43d, named.call(2));
    var marked = realm.requireMain("default");
    eq(42d, realm.entryPoint(marked, "main").call(2));
    eq(0d, realm.callExport(marked, "main"));
    eq(42d, realm.entryPoint(realm.requireMain("direct"), "main").call(42));
    eq(42d, realm.entryPoint(realm.requireMain("proxy"), "main").call(2));
    var present = realm.entryPoint(realm.requireMain("declared"), "main");
    eq(true, present.isPresent());
    eq(false, present.isCallable());
    fails("TypeError", () -> present.call());
    for (var file : List.of("missing", "plain")) {
      var absent = realm.entryPoint(realm.requireMain(file), "main");
      eq(false, absent.isPresent());
      eq(false, absent.isCallable());
      fails("TypeError", () -> absent.call());
    }
    var throwing = realm.entryPoint(realm.requireMain("throw"), "main");
    fails("RangeError", () -> throwing.call());
    try {
      realm.entryPoint(realm.requireMain("getter"), "main");
      throw new AssertionError("swallowed a throwing export getter");
    } catch (JsException expected) {
      eq("broken", expected.thrownValue());
    }
    var other = new Realm();
    try {
      named.call(other.nativeContext().object(Map.of()));
      throw new AssertionError("accepted foreign arguments");
    } catch (IllegalArgumentException expected) {
    }
    java.util.concurrent.CompletableFuture.runAsync(
            () -> {
              try {
                named.call(1);
                throw new AssertionError("entry on a foreign thread");
              } catch (IllegalStateException expected) {
                eq("Wrong owner thread", expected.getMessage());
              }
            })
        .join();
    try {
      other.entryPoint(marked, "main");
      throw new AssertionError("accepted foreign module");
    } catch (IllegalArgumentException expected) {
    }
  }

  private static void cachedResolution() {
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
    eq(1d, realm.requireMain("script").exports());
    eq(2d, realm.requireMain("script").exports());
    var entry = realm.requireMain("native");
    eq(42d, realm.nativeContext().get(entry.exports(), "n"));
    eq(Set.of(), entry.declaredNames());
    eq(3d, realm.requireMain("script").exports());

    // The host may revoke permission between two calls with the very same specifier.
    boolean[] allowed = {true};
    var policy =
        ModuleResolver.builder()
            .custom(request -> Resolution.source(request.specifier(), "module.exports = 42"))
            .allow((request, id) -> allowed[0])
            .build();
    var restricted = Realm.builder().modules(policy).commonJS().build();
    eq(42d, restricted.requireMain("entry").exports());
    allowed[0] = false;
    fails("ResolutionError", () -> restricted.requireMain("entry"));
    fails("ResolutionError", () -> restricted.requireMain("entry"));
    allowed[0] = true;
    eq(42d, restricted.requireMain("entry").exports());
  }

  private static void declarations() {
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
      eq(Set.of("main", "outer", "a", "b", "C", "first", "alias"), entry.declaredNames());
      var context = realm.nativeContext();
      eq(true, context.has(entry.exports(), "blank"));
      eq(true, context.has(entry.exports(), "bad"));
      eq(true, context.has(entry.exports(), "inherited"));
      eq(false, context.has(entry.exports(), "main"));
      eq(Engine.UNDEFINED, context.get(entry.exports(), "blank"));
      eq(Engine.UNDEFINED, context.get(entry.exports(), "main"));
      fails("Error", () -> context.get(entry.exports(), "bad"));
      eq(Set.of(), realm.requireMain("esm.mjs").declaredNames());
      eq(Set.of("local"), realm.requireMain("short").declaredNames());
      eq(null, realm.requireMain("short").exports());
    }
  }

  private static void entryIdentity() {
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
    eq(true, realm.callExport(firstModule, "same"));
    eq("other", realm.requireMain("other").exports());
    eq("entry", realm.callExport(firstModule, "id"));
    eq(true, realm.callExport(firstModule, "late"));
    realm.clearModules();
    var nextModule = realm.requireMain("entry");
    var next = nextModule.exports();
    eq(false, first == next);
    eq(true, realm.callExport(nextModule, "same"));
    eq(true, realm.callExport(nextModule, "late"));
    eq(true, realm.callExport(firstModule, "late"));
  }

  private static void interop() {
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
    eq(42d, r.callExport(esm, "get"));
    eq(esm.get("api"), r.requireMain("host").exports());
    var cjs = r.requireMain("caller");
    eq(true, r.callExport(cjs, "same"));
    r.callExport(cjs, "delay");
    fails("TypeError", () -> r.requireMain("through.mjs"));
    fails("TypeError", () -> r.call(r.requireMain("load").exports()));
    eq(List.of(), events);
    r.drainJobs();
    eq(List.of(true), events);
    eq(1d, r.runModule("through.mjs").get("x"));
    eq(List.of(true, "side effect"), events);
  }

  private static void paths() throws Exception {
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
      eq(42d, r.callExport(math, "add", 20, 22));
      eq(nested.resolve("math.cts") + " @ " + nested, r.callExport(math, "path"));
      fails("ResolutionError", () -> r.callExport(math, "escape"));
    } finally {
      try (var entries = Files.walk(dir)) {
        for (var p : entries.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
      }
    }
  }
}
