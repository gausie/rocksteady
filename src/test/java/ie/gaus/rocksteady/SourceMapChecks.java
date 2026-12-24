package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.fails;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;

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

  @Test
  void mappings() {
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
    assertThat(originals.original(frames)).isEqualTo(frames);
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
    assertThat(originals.original(frames)).isEqualTo(expected);
    assertThat(frames.get(5).column()).isEqualTo(11);
    originals.register("out/min.js", "code");
    assertThat(originals.original(frames)).isEqualTo(frames);
  }

  @Test
  void authorization() {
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
    assertThat(modules.source("out/min.js")).isNull();
    assertThat(maps.original(frames)).isEqualTo(frames);
    readable.set(true);
    assertThat(modules.source("out/min.js")).isEqualTo("ok\n//# sourceMappingURL=min.js.map");
    assertThat(requests.size()).isEqualTo(0);
    assertThat(maps.original(frames)).isEqualTo(frames);
    assertThat(reads.get()).isEqualTo(0);
    assertThat(requests)
        .isEqualTo(
            List.of(
                new ModuleResolver.Request(
                    "out/min.js", "min.js.map", ModuleResolver.Kind.SOURCE_MAP, Map.of())));
    allowed.set(true);
    var a = new JsFrame(Path.of("src", "a.ts").toString(), "run", 1, 1);
    assertThat(maps.original(frames)).isEqualTo(List.of(a, a));
    assertThat(reads.get()).isEqualTo(1);
    allowed.set(false);
    assertThat(maps.original(frames)).isEqualTo(frames);
    assertThat(reads.get()).isEqualTo(1);
    maps.register("out/min.js", "//# sourceMappingURL=" + inline(map("AAAA")));
    assertThat(maps.original(frames)).isEqualTo(frames);
    assertThat(requests.size()).isEqualTo(3);
  }

  @Test
  void fallback() {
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
      assertThat(maps.original(frames)).isEqualTo(frames);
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
      assertThat(maps.original(frames)).isEqualTo(frames);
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
      assertThat(maps.original(frames)).isEqualTo(frames);
    }
  }

  @Test
  void sharedCode() {
    var cache = new ModuleCache(2, 4096);
    String js = "throw 17;\n//# sourceMappingURL=min.js.map";
    for (String name : List.of("one.ts", "two.ts")) {
      var reads = new AtomicInteger();
      var maps =
          new SourceMaps(
              id -> {
                assertThat(id).isEqualTo("min.js.map");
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
      assertThatThrownBy(() -> realm.requireMain("out/min.js").exports())
          .isInstanceOfSatisfying(
              JsException.class,
              error -> {
                assertThat(reads.get()).isEqualTo(0);
                assertThat(error.frames().getFirst().source()).isEqualTo("out/min.js");
                assertThat(
                        Path.of(maps.original(error.frames()).getFirst().source())
                            .getFileName()
                            .toString())
                    .isEqualTo(name);
                assertThat(reads.get()).isEqualTo(1);
                assertThat(error.frames().getFirst().source()).isEqualTo("out/min.js");
              });
      assertThat(realm.diagnostics().get("moduleCodeHits"))
          .isEqualTo(name.equals("one.ts") ? 0L : 1L);
    }
  }

  @Test
  void files() throws IOException {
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
      var e = catchThrowableOfType(JsException.class, entry::call);
      assertThat(e).isNotNull();
      var frames = e.frames();
      assertThat(e.thrownValue()).isEqualTo("err");
      assertThat(frames)
          .isEqualTo(List.of(new JsFrame(file.toString(), "run", 1, code.indexOf("throw") + 1)));
      assertThat(maps.original(frames)).isEqualTo(frames);
      Files.writeString(external, map("AACC"));
      assertThat(maps.original(frames))
          .isEqualTo(List.of(new JsFrame(root.resolve("src/a.ts").toString(), "run", 2, 2)));
      Files.writeString(external, "not JSON");
      assertThat(maps.original(frames)).isEqualTo(frames);
      maps.register(file.toString(), "//# sourceMappingURL=../../outside.map");
      assertThat(maps.original(frames)).isEqualTo(frames);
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
}
