package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.eq;
import static ie.gaus.rocksteady.Checks.fails;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;

final class SourceMapChecks {
  private static JsFrame generated(int column) {
    return new JsFrame("out/min.js", "run", 1, column);
  }

  private static String map(String mappings) {
    return """
        {"version":3,"sources":["a.ts","b.ts"],"sourceRoot":"../src","names":["original"],
         "sourcesContent":["line\\n1",null],"mappings":"%s"}
        """
        .formatted(mappings);
  }

  private static String inline(String text) {
    return "data:application/json;charset=utf-8;base64,"
        + Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
  }

  private static void mappings() {
    String data = map("EACEA,I,ICDG;ADAA");
    var originals = new SourceMaps(id -> null);
    var frames =
        List.of(
            generated(1),
            generated(3),
            generated(6),
            generated(7),
            generated(10),
            generated(11),
            new JsFrame("out/min.js", "inner", 2, 6),
            new JsFrame("out/min.js", "", 3, 2),
            new JsFrame("out/min.js", "", 0, 0),
            new JsFrame("other.js", "", 1, 4));
    eq(frames, originals.original(frames));
    var a = new JsFrame(Path.of("src", "a.ts").toString(), "run", 2, 3);
    var b = new JsFrame(Path.of("src", "b.ts").toString(), "run", 1, 6);
    var c = new JsFrame(Path.of("src", "a.ts").toString(), "inner", 1, 6);
    var expected =
        List.of(
            frames.get(0),
            a,
            a,
            frames.get(3),
            frames.get(4),
            b,
            c,
            frames.get(7),
            frames.get(8),
            frames.get(9));
    originals.register(
        "out/min.js",
        "code\r\n   //# sourceMappingURL=" + inline(data) + " \n// trailing comment\n");
    eq(expected, originals.original(frames));
    eq(11, frames.get(5).column());
    originals.register("out/min.js", "code");
    eq(frames, originals.original(frames));
  }

  private static void authorization() {
    var reads = new AtomicInteger();
    var allowed = new AtomicBoolean(false);
    var requests = new ArrayList<ModuleResolver.Request>();
    var resolver =
        ModuleResolver.builder()
            .custom(
                request -> {
                  requests.add(request);
                  return ModuleResolver.Resolution.from(
                      "out/min.js.map",
                      ignored -> {
                        reads.incrementAndGet();
                        return map("AAAA");
                      });
                })
            .allow((request, id) -> allowed.get())
            .build();
    var maps = new SourceMaps(resolver);
    var frames = List.of(generated(1), generated(2));
    var readable = new AtomicBoolean();
    var modules =
        ModuleResolver.builder()
            .custom(
                req ->
                    ModuleResolver.Resolution.source(
                        "out/min.js", "ok\n//# sourceMappingURL=min.js.map"))
            .sourceMaps(maps)
            .allow((req, id) -> readable.get())
            .build();
    eq(null, modules.source("out/min.js"));
    eq(frames, maps.original(frames));
    readable.set(true);
    eq("ok\n//# sourceMappingURL=min.js.map", modules.source("out/min.js"));
    eq(0, requests.size());
    eq(frames, maps.original(frames));
    eq(0, reads.get());
    eq(
        List.of(
            new ModuleResolver.Request(
                "out/min.js", "min.js.map", ModuleResolver.Kind.SOURCE_MAP, Map.of())),
        requests);
    allowed.set(true);
    var a = new JsFrame(Path.of("src", "a.ts").toString(), "run", 1, 1);
    eq(List.of(a, a), maps.original(frames));
    eq(1, reads.get());
    allowed.set(false);
    eq(frames, maps.original(frames));
    eq(1, reads.get());
    maps.register("out/min.js", "//# sourceMappingURL=" + inline(map("AAAA")));
    eq(frames, maps.original(frames));
    eq(3, requests.size());
  }

  private static void fallback() {
    var frames = List.of(generated(20));
    var maps =
        new SourceMaps(
            id -> {
              throw new SecurityException();
            });
    for (String bad :
        List.of(
            "A",
            "AAAA,C",
            "AAAA,A,",
            "AAAA,,A",
            "AAAA,;",
            "AAAA,w",
            "AAAA,///////A",
            "D",
            "ADAA",
            "AEAA",
            "AAAD",
            "AA",
            "AAA",
            "AAAAAA",
            "AAAAC",
            "?AAA")) {
      maps.register("out/min.js", "//# sourceMappingURL=" + inline(map(bad)));
      eq(frames, maps.original(frames));
    }
    for (var text :
        List.of(
            "{}",
            "null",
            "[]",
            "{",
            "1",
            map("AAAA") + " !",
            map("AAAA").replace(":3", ":2"),
            map("AAAA").replace("\"a.ts\"", "null"),
            map("AAAA").replace("\"a.ts\"", "\"bad\\npath\""),
            map("AAAA").replace("\"b.ts\"", "false"),
            "[".repeat(300) + "]".repeat(300))) {
      maps.register("out/min.js", "//@ sourceMappingURL=" + inline(text));
      eq(frames, maps.original(frames));
    }
    var good = inline(map("AAAA"));
    for (String source :
        List.of(
            "//# sourceMappingURL=missing.map",
            "//# sourceMappingURL=data:application/json;base64,!",
            "//# sourceMappingURL=data:application/json;base64,/w==",
            "const str = '//# sourceMappingURL=" + good + "';",
            "/*\n//# sourceMappingURL=" + good + "\n*/",
            "//# sourceMappingURL=" + good + "\nmore();",
            "//# sourceMappingURL=" + good + "\n//# sourceMappingURL=",
            "const t = " + (char) 96 + "\n//# sourceMappingURL=" + good + "\n" + (char) 96)) {
      maps.register("out/min.js", source);
      eq(frames, maps.original(frames));
    }
  }

  private static void sharedCode() {
    var cache = new ModuleCache(2, 4096);
    String js = "throw 17;\n//# sourceMappingURL=min.js.map";
    for (String name : List.of("one.ts", "two.ts")) {
      var reads = new AtomicInteger();
      var maps =
          new SourceMaps(
              id -> {
                eq("min.js.map", id);
                reads.incrementAndGet();
                return map("AAAA").replace("a.ts", name);
              });
      var scripts =
          ModuleResolver.builder()
              .custom(req -> ModuleResolver.Resolution.source(req.specifier(), js))
              .sourceMaps(maps)
              .build();
      var realm =
          Realm.builder().modules(scripts).moduleCache(cache).captureStack().commonJS().build();
      try {
        realm.requireMain("out/min.js").exports();
        throw new AssertionError();
      } catch (JsException error) {
        eq(0, reads.get());
        eq("out/min.js", error.frames().getFirst().source());
        eq(
            name,
            Path.of(maps.original(error.frames()).getFirst().source()).getFileName().toString());
        eq(1, reads.get());
        eq("out/min.js", error.frames().getFirst().source());
      }
      eq(name.equals("one.ts") ? 0L : 1L, realm.diagnostics().get("moduleCodeHits"));
    }
  }

  private static void files() throws IOException {
    Path root = Files.createTempDirectory("rocksteady-map-").toRealPath();
    try {
      Path out = Files.createDirectory(root.resolve("out"));
      var file = out.resolve("run.js");
      var external = out.resolve("run.js.map");
      String code = "exports.main = function run(){throw 'err'};\n//# sourceMappingURL=run.js.map";
      Files.writeString(file, code);
      var files = ModuleResolver.builder().directory(root).build();
      var maps = new SourceMaps(files);
      var modules = ModuleResolver.builder().directory(root).sourceMaps(maps).build();
      var realm = Realm.builder().modules(modules).commonJS().captureStack().build();
      var entry = realm.entryPoint(realm.requireMain("out/run.js"), "main");
      try {
        entry.call();
        throw new AssertionError();
      } catch (JsException e) {
        var frames = e.frames();
        eq("err", e.thrownValue());
        eq(List.of(new JsFrame(file.toString(), "run", 1, code.indexOf("throw") + 1)), frames);
        eq(frames, maps.original(frames));
        Files.writeString(external, map("AACC"));
        eq(
            List.of(new JsFrame(root.resolve("src/a.ts").toString(), "run", 2, 2)),
            maps.original(frames));
        Files.writeString(external, "not JSON");
        eq(frames, maps.original(frames));
        maps.register(file.toString(), "//# sourceMappingURL=../../outside.map");
        eq(frames, maps.original(frames));
      }
      var blocked =
          ModuleResolver.builder()
              .directory(root)
              .sourceMaps(maps)
              .allow((req, id) -> false)
              .build();
      fails(
          "ResolutionError",
          () ->
              Realm.builder()
                  .commonJS()
                  .modules(blocked)
                  .build()
                  .requireMain("out/run.js")
                  .exports());
    } finally {
      try (var paths = Files.walk(root)) {
        for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
      }
    }
  }

  static void run() throws IOException {
    mappings();
    authorization();
    fallback();
    files();
    sharedCode();
  }
}
