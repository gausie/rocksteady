package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.fails;
import static org.assertj.core.api.Assertions.assertThat;

import ie.gaus.rocksteady.ModuleResolver.Resolution;
import java.util.*;
import org.junit.jupiter.api.Test;

final class ModuleInstanceChecks {
  @Test
  void moduleReuse() {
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
    var builder = Realm.builder().modules(resolver);
    var fresh = builder.build();
    assertThat(fresh.runModule("main").get("ref") == fresh.runModule("alias").get("ref")).isFalse();
    reads[0] = 0;
    var live = builder.reuseModules().build();
    var first = live.runModule("main");
    var again = live.runModule("alias");
    assertThat(reads[0]).isEqualTo(3);
    assertThat(again.get("ref")).isEqualTo(first.get("ref"));
    assertThat(live.call(first.get("next"))).isEqualTo(1d);
    assertThat(live.call(again.get("next"))).isEqualTo(2d);
    assertThat(live.runModule("a").get("n")).isEqualTo(2d);
    var other = builder.build();
    assertThat(other.call(other.runModule("main").get("next"))).isEqualTo(1d);
    assertThat(first.get("ref") == other.runModule("alias").get("ref")).isFalse();
    allowed[0] = false;
    fails("ResolutionError", () -> live.runModule("alias"));
    sources.put("wrapper", "export * from 'main';");
    fails("ResolutionError", () -> live.runModule("wrapper"));
    allowed[0] = true;
    assertThat(live.call(live.runModule("wrapper").get("next"))).isEqualTo(3d);
    assertThat(live.runModule("async").get("marker"))
        .isEqualTo(live.runModule("async").get("marker"));
    var data = live.runModule("data");
    assertThat(data.get("text")).isEqualTo("{\"v\":7}");
    assertThat(data.get("text").equals(data.get("json"))).isFalse();
    sources.put("json2", "export {default as j} from 'value' with {type:'json'};");
    assertThat(live.runModule("json2").get("j")).isEqualTo(data.get("json"));
    var log = new ArrayList<Object>();
    live.function("observe", (context, args) -> log.add(args.get(0)));
    live.run(Engine.compile("import('alias').then(m=>observe(m.ref));"));
    live.drainJobs();
    assertThat(log).isEqualTo(List.of(first.get("ref")));
    sources.put("b", "export function inc(n){return n+10;}");
    assertThat(live.call(live.runModule("main").get("next"))).isEqualTo(4d);
    live.clearModules();
    assertThat(live.call(live.runModule("main").get("next"))).isEqualTo(10d);
    assertThat(live.call(first.get("next"))).isEqualTo(5d);
    // An explicit compiled entry can use the same ID without replacing a cached source.
    var supplied = live.runModule("main", Engine.compileModule("export const x=9;"), resolver);
    assertThat(supplied.get("x")).isEqualTo(9d);
    assertThat(live.call(live.runModule("main").get("next"))).isEqualTo(20d);
  }

  @Test
  void lateNamespace() {
    var files =
        Map.of(
            "counter", "export let n=1; export function increment(){ n++; }",
            "named", "export {increment} from 'counter';",
            "view",
                "import * as ns from 'counter'; export {ns}; export function read(){return ns.n;}",
            "lazy",
                "import defer * as later from 'counter'; export function read(){return later.n;}",
            "again", "export * as ns from 'counter';");
    var realm = Realm.builder().modules(files::get).reuseModules().build();
    var increment = realm.runModule("named").get("increment");
    // Linking the earlier entry did not need either form of namespace.
    var view = realm.runModule("view");
    var read = realm.runModule("lazy").get("read");
    assertThat(realm.call(view.get("read"))).isEqualTo(1d);
    assertThat(realm.call(read)).isEqualTo(1d);
    realm.call(increment);
    assertThat(realm.call(view.get("read"))).isEqualTo(2d);
    assertThat(realm.call(read)).isEqualTo(2d);
    assertThat(realm.runModule("again").get("ns")).isEqualTo(view.get("ns"));
  }

  @Test
  void failures() {
    var files = new HashMap<String, String>();
    var live = Realm.builder().modules(files::get).reuseModules().build();
    var effects = new ArrayList<Object>();
    live.function("effect", (context, args) -> effects.add(args.get(0)));
    files.put("stable", "export const obj={};");
    var stable = live.runModule("stable").get("obj");
    files.put("null", "export default null;");
    var value = live.runModule("null");
    assertThat(value.containsKey("default") && value.get("default") == null).isTrue();
    files.put("parse", "export const =;");
    fails("SyntaxError", () -> live.runModule("parse"));
    files.put("parse", "export const v=5;");
    assertThat(live.runModule("parse").get("v")).isEqualTo(5d);
    files.put(
        "link",
        "import j from 'json' with {type:'json'};import {x} from 'absent'; export const out=j.v+x;");
    files.put("json", "{\"v\":2}");
    fails("ResolutionError", () -> live.runModule("link"));
    files.put("absent", "export const x=1;");
    files.put("json", "{\"v\":10}");
    assertThat(live.runModule("link").get("out")).isEqualTo(11d);
    assertThat(live.runModule("stable").get("obj")).isEqualTo(stable);
    files.put("throw", "effect(1);throw new Error('broken');");
    files.put("reject", "effect(2);await Promise.reject(new Error('rejected'));");
    for (String id : List.of("throw", "reject")) {
      fails("Error", () -> live.runModule(id));
      files.put(id, "export const ok=true;");
      fails("Error", () -> live.runModule(id));
    }
    assertThat(effects).isEqualTo(List.of(1d, 2d));
    live.clearModules();
    assertThat(live.runModule("throw").get("ok")).isEqualTo(true);
    assertThat(live.runModule("reject").get("ok")).isEqualTo(true);
    files.put("reenter", "nested(); export const ok=true;");
    live.function(
        "nested",
        (context, args) -> {
          fails("ResolutionError", () -> live.runModule("reenter"));
          return Engine.UNDEFINED;
        });
    assertThat(live.runModule("reenter").get("ok")).isEqualTo(true);
  }
}
