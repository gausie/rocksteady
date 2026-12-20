package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.eq;
import static ie.gaus.rocksteady.Checks.fails;

import ie.gaus.rocksteady.ModuleResolver.Resolution;
import java.util.*;

final class ModuleInstanceChecks {
  static void run() {
    int[] reads = {0};
    boolean[] allowed = {true};
    Map<String, String> sources =
        new HashMap<>(
            Map.of(
                "main", "export {next} from 'a'; export const ref={};",
                "a",
                    "import {inc} from 'b';export let n=0; export function next(){return n=inc(n);}",
                "b", "import {next} from 'a'; export function inc(n){return n+1;}",
                "async", "export const marker=await Promise.resolve({});",
                "data",
                    "import json from 'value' with {type:'json'}; import text from 'value' with {type:'text'}; export {json,text};",
                "value", "{\"v\":7}"));
    ModuleResolver provider =
        id -> {
          reads[0]++;
          return sources.get(id);
        };
    var resolver =
        ModuleResolver.builder()
            .alias("alias", "main")
            .custom(req -> Resolution.from(req.specifier(), provider))
            .allow((req, id) -> allowed[0] || !id.equals("b"))
            .build();
    var builder = Engine.realm().modules(resolver);
    var fresh = builder.build();
    eq(false, fresh.run("main").get("ref") == fresh.run("alias").get("ref"));
    reads[0] = 0;
    var live = builder.reuseModules().build();
    var first = live.run("main");
    var again = live.run("alias");
    eq(3, reads[0]);
    eq(first.get("ref"), again.get("ref"));
    eq(1d, live.call(first.get("next")));
    eq(2d, live.call(again.get("next")));
    eq(2d, live.run("a").get("n"));
    var other = builder.build();
    eq(1d, other.call(other.run("main").get("next")));
    eq(false, first.get("ref") == other.run("alias").get("ref"));
    allowed[0] = false;
    fails("ResolutionError", () -> live.run("alias"));
    sources.put("wrapper", "export * from 'main';");
    fails("ResolutionError", () -> live.run("wrapper"));
    allowed[0] = true;
    eq(3d, live.call(live.run("wrapper").get("next")));
    eq(live.run("async").get("marker"), live.run("async").get("marker"));
    var data = live.run("data");
    eq("{\"v\":7}", data.get("text"));
    eq(false, data.get("text").equals(data.get("json")));
    sources.put("json2", "export {default as j} from 'value' with {type:'json'};");
    eq(data.get("json"), live.run("json2").get("j"));
    var log = new ArrayList<Object>();
    live.export("observe", args -> log.add(args[0]));
    live.run(Engine.compile("import('alias').then(m=>observe(m.ref));"));
    live.drainJobs();
    eq(List.of(first.get("ref")), log);
    sources.put("b", "export function inc(n){return n+10;}");
    eq(4d, live.call(live.run("main").get("next")));
    live.clearModules();
    eq(10d, live.call(live.run("main").get("next")));
    eq(5d, live.call(first.get("next")));
    // An explicit compiled entry can use the same ID without replacing a cached source.
    var supplied = live.runModule("main", Engine.compileModule("export const x=9;"), resolver);
    eq(9d, supplied.get("x"));
    eq(20d, live.call(live.run("main").get("next")));
    lateNamespace();
    failures();
  }

  private static void lateNamespace() {
    var files =
        Map.of(
            "counter", "export let n=1; export function increment(){ n++; }",
            "named", "export {increment} from 'counter';",
            "view",
                "import * as ns from 'counter'; export {ns}; export function read(){return ns.n;}",
            "lazy",
                "import defer * as later from 'counter'; export function read(){return later.n;}",
            "again", "export * as ns from 'counter';");
    var realm = Engine.realm().modules(files::get).reuseModules().build();
    var increment = realm.run("named").get("increment");
    // Linking the earlier entry did not need either form of namespace.
    var view = realm.run("view");
    var read = realm.run("lazy").get("read");
    eq(1d, realm.call(view.get("read")));
    eq(1d, realm.call(read));
    realm.call(increment);
    eq(2d, realm.call(view.get("read")));
    eq(2d, realm.call(read));
    eq(view.get("ns"), realm.run("again").get("ns"));
  }

  private static void failures() {
    var files = new HashMap<String, String>();
    var live = Engine.realm().modules(files::get).reuseModules().build();
    var effects = new ArrayList<Object>();
    live.export("effect", args -> effects.add(args[0]));
    files.put("stable", "export const obj={};");
    var stable = live.run("stable").get("obj");
    files.put("null", "export default null;");
    var value = live.run("null");
    eq(true, value.containsKey("default") && value.get("default") == null);
    files.put("parse", "export const =;");
    fails("SyntaxError", () -> live.run("parse"));
    files.put("parse", "export const v=5;");
    eq(5d, live.run("parse").get("v"));
    files.put(
        "link",
        "import j from 'json' with {type:'json'};import {x} from 'absent'; export const out=j.v+x;");
    files.put("json", "{\"v\":2}");
    fails("ResolutionError", () -> live.run("link"));
    files.put("absent", "export const x=1;");
    files.put("json", "{\"v\":10}");
    eq(11d, live.run("link").get("out"));
    eq(stable, live.run("stable").get("obj"));
    files.put("throw", "effect(1);throw new Error('broken');");
    files.put("reject", "effect(2);await Promise.reject(new Error('rejected'));");
    for (String id : List.of("throw", "reject")) {
      fails("Error", () -> live.run(id));
      files.put(id, "export const ok=true;");
      fails("Error", () -> live.run(id));
    }
    eq(List.of(1d, 2d), effects);
    live.clearModules();
    eq(true, live.run("throw").get("ok"));
    eq(true, live.run("reject").get("ok"));
    files.put("reenter", "nested(); export const ok=true;");
    live.export(
        "nested",
        args -> {
          fails("ResolutionError", () -> live.run("reenter"));
          return Engine.UNDEFINED;
        });
    eq(true, live.run("reenter").get("ok"));
  }
}
