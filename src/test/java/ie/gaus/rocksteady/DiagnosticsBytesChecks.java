package ie.gaus.rocksteady;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/// The diagnostic mode must not change the generated classes. Two JVMs run the same scripts, one
/// with the diagnostic mode and one without it, and each writes its classes to its own disk cache.
/// The two caches must have the same files with the same bytes. Each JVM is new, so that no class
/// comes from the memory of an earlier run.
final class DiagnosticsBytesChecks {
  private static final String CORPUS =
      """
      function Point(x, y) { this.x = x; this.y = y; }
      function Box(x, y) { this.w = 1; this.x = x; this.y = y; }
      function norm(p) { return p.x * p.x + p.y * p.y; }
      var total = 0;
      for (var i = 0; i < 3000; i++) total += norm(i % 3 ? new Point(i, 1) : new Box(1, i));
      function counter() { var n = 0; return function () { return ++n; }; }
      var next = counter();
      for (var i = 0; i < 2000; i++) next();
      var scope = { a: 1 };
      function within(k) { with (scope) { return a + k; } }
      for (var i = 0; i < 500; i++) within(i);
      function sum(n) { var t = 0; for (var i = 0; i < n; i++) t = (t + i * 7) % 1000003; return t; }
      for (var i = 0; i < 200; i++) sum(500);
      function guarded(x) { try { if (x % 7 == 0) throw new Error("x"); return x; } catch (e) { return -1; } }
      for (var i = 0; i < 2000; i++) guarded(i);
      function* range(n) { for (var i = 0; i < n; i++) yield i; }
      for (var i = 0; i < 100; i++) for (var v of range(20)) total += v;
      class Shape { constructor(s) { this.s = s; } area() { return this.s * this.s; } }
      class Square extends Shape { area() { return super.area() + 1; } }
      for (var i = 0; i < 2000; i++) total += new Square(i).area();
      function add(a, b) { return a + b; }
      for (var i = 0; i < 3000; i++) add(i, 1);
      for (var i = 0; i < 300; i++) add("s" + i, 1);
      function grow(a) { a.push(a.length); return a[a.length - 1]; }
      var list = [];
      for (var i = 0; i < 2000; i++) grow(list);
      """;

  private static final List<String> CONFIGS =
      List.of("EAGER-COARSE", "EAGER-EXACT", "TIERED-COARSE", "TIERED-EXACT");

  // A child JVM: runs the corpus in each configuration, with or without the diagnostic mode.
  public static void main(String[] args) throws Exception {
    boolean diagnosed = args[0].equals("on");
    Path corpus = Path.of(args[1]), base = Path.of(args[2]);
    long findings = 0;
    for (String config : CONFIGS) {
      String[] parts = config.split("-");
      System.setProperty("rocksteady.cacheDir", base.resolve(config).toString());
      var builder =
          Realm.builder()
              .execution(ExecutionMode.valueOf(parts[0]))
              .stepCounting(StepCounting.valueOf(parts[1]));
      if (diagnosed) builder.diagnostics(Diagnostics.defaults());
      var realm = builder.build();
      realm.runtime.scripts.run(corpus);
      if (diagnosed)
        for (var function : realm.stopDiagnostics().functions())
          findings += function.findings().size();
    }
    if (diagnosed) Files.writeString(base.resolve("findings"), Long.toString(findings));
  }

  private static void child(String side, Path corpus, Path base) throws Exception {
    var process =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                DiagnosticsBytesChecks.class.getName(),
                side,
                corpus.toString(),
                base.toString())
            .inheritIO()
            .start();
    assertThat(process.waitFor()).isEqualTo(0);
  }

  // The Octane programs that compareScripts downloads, if they are present.
  private static String octane() throws IOException {
    Path octane = Path.of("build/compare-scripts/octane");
    Path glue = Path.of("src/test/compare/scripts");
    if (!Files.isDirectory(octane)) return "";
    var text = new StringBuilder();
    for (Path file :
        List.of(
            glue.resolve("prelude.js"),
            octane.resolve("base.js"),
            octane.resolve("richards.js"),
            octane.resolve("deltablue.js"),
            glue.resolve("octane.js"))) text.append(Files.readString(file)).append('\n');
    for (String suite : List.of("Richards", "DeltaBlue"))
      text.append("bench_setup('")
          .append(suite)
          .append("'); bench_run(); bench_run(); bench_teardown();\n");
    return text.toString();
  }

  private static List<Path> files(Path dir) throws IOException {
    if (!Files.isDirectory(dir)) return List.of();
    try (Stream<Path> entries = Files.list(dir)) {
      return entries.map(dir::relativize).sorted().toList();
    }
  }

  @Test
  void diagnosticModeKeepsGeneratedClasses() throws Exception {
    Path dir = Files.createTempDirectory("rocksteady-diagnostics");
    try {
      Path corpus = dir.resolve("corpus.js");
      Files.writeString(corpus, CORPUS + octane());
      Path plain = dir.resolve("off"), diagnosed = dir.resolve("on");
      child("off", corpus, plain);
      child("on", corpus, diagnosed);
      var written = new ArrayList<Path>();
      for (String config : CONFIGS) {
        Path a = plain.resolve(config), b = diagnosed.resolve(config);
        assertThat(files(b)).as(config).isEqualTo(files(a));
        for (Path file : files(a)) {
          assertThat(Files.mismatch(a.resolve(file), b.resolve(file)))
              .as(config + " " + file)
              .isEqualTo(-1L);
          written.add(file);
        }
      }
      assertThat(written).isNotEmpty();
      assertThat(files(plain.resolve(CONFIGS.getFirst()))).isNotEmpty();
      assertThat(Long.parseLong(Files.readString(diagnosed.resolve("findings")))).isPositive();
    } finally {
      try (var paths = Files.walk(dir)) {
        for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
      }
    }
  }
}
