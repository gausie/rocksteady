package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.fails;
import static org.assertj.core.api.Assertions.assertThat;

import ie.gaus.rocksteady.ModuleResolver.Kind;
import ie.gaus.rocksteady.ModuleResolver.Request;
import ie.gaus.rocksteady.ModuleResolver.Resolution;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import java.util.*;
import org.junit.jupiter.api.Test;

final class ModuleAccessChecks {
  @Test
  void requestAttributes() {
    var realm = new Realm();
    var seen = new ArrayList<Request>();
    var events = new ArrayList<Object>();
    realm.function("observe", (context, a) -> events.add(a.get(0)));
    var sources =
        Map.of(
            "root",
            """
        import { x } from 'dep' with { tag: 'ok' };
        import data from 'text' with {type:'text', lang:'fr'};
        import source obj from 'source';
        import defer * as later from 'lazy';
        export {x as other} from 'dep';
        export * as ns from 'dep';
        export const value=x + later.y + data;
        export const start=()=>{
          import('dep', {with:{tag:'later'}}).then(m=>observe(m.x));
          import.defer("lazy").then(m=>observe(m.y));
          import.source("source").then(m=>observe(m===obj));
          new ShadowRealm().importValue("shadow","w").then(observe);
        };
        """,
            "dep",
            "export const x=4;",
            "lazy",
            "export const y=3;",
            "text",
            "!",
            "shadow",
            "export const w=44;");
    var reads = new ArrayList<String>();
    ModuleResolver provider =
        new ModuleResolver() {
          public String source(String id) {
            reads.add(id);
            return sources.get(id);
          }

          public boolean hasSourceObject(String id) {
            return id.equals("source");
          }
        };
    var resolver =
        ModuleResolver.builder()
            .custom(req -> null)
            .custom(
                req ->
                    Resolution.from(
                        req.specifier().equals("main") ? "root" : req.specifier(), provider))
            .allow(
                (req, id) -> {
                  seen.add(req);
                  if (req.kind() == Kind.ENTRY) return id.equals("root");
                  return req.importer().equals("root");
                })
            .build();
    var exports = realm.runModule("main", resolver);
    assertThat(exports.get("value")).isEqualTo("7!");
    assertThat(exports.get("other")).isEqualTo(4d);
    realm.call(exports.get("start"));
    realm.drainJobs();
    assertThat(events.size()).isEqualTo(4);
    assertThat(events.containsAll(List.of(4d, 3d, true, 44d))).isTrue();
    assertThat(Collections.frequency(reads, "dep")).isEqualTo(1);
    assertThat(seen.stream().filter(r -> r.kind() == Kind.RE_EXPORT).count()).isEqualTo(2L);
    assertThat(
            seen.stream()
                .filter(r -> r.specifier().equals("text"))
                .findFirst()
                .orElseThrow()
                .attributes())
        .isEqualTo(Map.of("lang", "fr", "type", "text"));
    assertThat(
            seen.stream()
                .filter(r -> r.kind() == Kind.DYNAMIC_IMPORT)
                .findFirst()
                .orElseThrow()
                .attributes())
        .isEqualTo(Map.of("tag", "later"));
    for (Kind kind :
        List.of(
            Kind.ENTRY,
            Kind.STATIC_IMPORT,
            Kind.RE_EXPORT,
            Kind.SOURCE_IMPORT,
            Kind.DEFERRED_IMPORT,
            Kind.DYNAMIC_IMPORT,
            Kind.DYNAMIC_SOURCE_IMPORT,
            Kind.DYNAMIC_DEFERRED_IMPORT,
            Kind.SHADOW_IMPORT))
      if (seen.stream().noneMatch(r -> r.kind() == kind))
        throw new AssertionError("Missing access check for " + kind);
  }

  // The public API takes a script's resolver from the realm. These checks need a different
  // resolver per entry on one realm.
  private static Object run(Realm realm, String source, String id, ModuleResolver resolver) {
    var script = Engine.compile(source);
    return realm.runtime.scripts.run(script.code, script.dynamicImport, id, resolver);
  }

  @Test
  void restoreOrigin() {
    var realm = new Realm();
    var events = new ArrayList<Object>();
    realm.function("observe", (context, args) -> events.add(args.get(0)));
    realm.function(
        "nested",
        (context, args) -> {
          assertThat(realm.runModule("inner", id -> "export const x=1;").get("x")).isEqualTo(1d);
          fails("Error", () -> realm.runModule("broken", id -> "throw new Error('stop');"));
          fails("Throw", () -> run(realm, "throw 1;", "script", id -> null));
          return Engine.UNDEFINED;
        });
    var resolver =
        ModuleResolver.builder()
            .custom(
                request -> {
                  assertThat(request.importer()).isEqualTo("outer");
                  assertThat(request.kind()).isEqualTo(Kind.SHADOW_IMPORT);
                  return Resolution.source("dep", "export const x=42;");
                })
            .build();
    // Unlike an import expression, this constructor reads the active Java entry's
    // resolver when no module origin is present in a lexical environment.
    run(
        realm,
        "nested();new ShadowRealm().importValue('dep','x').then(observe);",
        "outer",
        resolver);
    realm.run(
        Engine.compile("new ShadowRealm().importValue('dep','x').catch(e=>observe(e.name));"));
    realm.drainJobs();
    assertThat(events).isEqualTo(List.of(42d, "TypeError"));
  }

  @Test
  void deny() {
    var realm = new Realm();
    var events = new ArrayList<Object>();
    realm.function("observe", (context, a) -> events.add(a.get(0)));
    int[] reads = {0};
    ModuleResolver provider =
        id -> {
          reads[0]++;
          return "export const x=1;";
        };
    var denyAll =
        ModuleResolver.builder()
            .custom(r -> Resolution.from("entry", provider))
            .allow((r, id) -> false)
            .build();
    fails("ResolutionError", () -> realm.runModule("start", denyAll));
    fails(
        "ResolutionError",
        () -> realm.runModule("start", Engine.compileModule("observe(1);"), denyAll));
    fails("ResolutionError", () -> run(realm, "observe(1);", "start", denyAll));
    assertThat(reads[0]).isEqualTo(0);
    assertThat(events).isEqualTo(List.of());
    for (String js :
        List.of(
            "import 'blocked';",
            "export * from 'blocked';",
            "export {x} from 'blocked';",
            "import defer * as ns from 'blocked';",
            "import source s from 'blocked';",
            "import data from 'blocked' with { type:'json' };")) {
      var resolver =
          ModuleResolver.builder()
              .custom(
                  r ->
                      r.kind() == Kind.ENTRY
                          ? Resolution.source("root", js)
                          : Resolution.from("private", provider))
              .allow((r, id) -> !id.equals("private"))
              .build();
      fails("ResolutionError", () -> realm.runModule("main", resolver));
    }
    assertThat(reads[0]).isEqualTo(0);
    // The first request may read the module. All later attempts must still consult policy.
    var resolver =
        ModuleResolver.builder()
            .custom(req -> Resolution.from("same", provider))
            .allow((r, id) -> r.kind() == Kind.ENTRY || r.kind() == Kind.STATIC_IMPORT)
            .build();
    var entry =
        Engine.compileModule(
            """
        import 'ok';
        import("ok").catch(e=>observe(e.name));
        import.defer("ok").catch(e=>observe(e.name));
        import.source("ok").catch(e=>observe(e.name));
        new ShadowRealm().importValue("ok","x").catch(e=>observe(e.name));
        """);
    realm.runModule("main", entry, resolver);
    realm.drainJobs();
    assertThat(reads[0]).isEqualTo(1);
    assertThat(events).isEqualTo(Collections.nCopies(4, "TypeError"));
    var def = NativeModule.builder().constant("x", 8).build();
    var noNative =
        ModuleResolver.builder()
            .custom(r -> Resolution.nativeModule("native", def))
            .allow((r, id) -> !id.equals("native"))
            .build();
    fails("ResolutionError", () -> realm.runModule("native", noNative));
    var missing =
        ModuleResolver.builder()
            .custom(r -> Resolution.from("missing", id -> null))
            .custom(
                r -> {
                  throw new AssertionError("Missing source fell through");
                })
            .build();
    fails("ResolutionError", () -> realm.runModule("test", missing));
    var failed =
        ModuleResolver.builder()
            .custom(
                r -> {
                  throw new IllegalStateException("private");
                })
            .custom(
                r -> {
                  throw new AssertionError("Resolver error fell through");
                })
            .build();
    fails("ResolutionError", () -> realm.runModule("test", failed));
  }
}
