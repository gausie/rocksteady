package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.runtime.HandoverStats;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.ToDoubleFunction;
import javax.script.Invocable;
import javax.script.ScriptEngine;
import org.mozilla.javascript.BaseFunction;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.JSScript;
import org.mozilla.javascript.Scriptable;
import org.openjdk.nashorn.api.scripting.NashornScriptEngineFactory;

/**
 * Runs big programs on Rocksteady, Rhino (compiled, as in {@link EngineComparison}) and Nashorn and
 * prints Markdown tables: the cold time to the first result, the warm time per iteration, and
 * Rocksteady's counters for each program.
 *
 * <p>The programs are the Octane 2.0 suites and three libraries doing real work: Acorn and Esprima
 * parsing their own source, and marked rendering the CommonMark spec. Their sources are not in the
 * repository. src/test/compare/scripts/sources.txt pins each file to a URL and SHA-256, with its
 * licence, and they are downloaded once into build/compare-scripts. The glue that drives each
 * program lives next to that list.
 *
 * <p>Each engine runs each program in a fresh JVM, once per fork. Cold time runs from the first
 * parse to the end of the first iteration, so it includes parsing and compiling but not JVM start.
 * Warm time is the median of timed iterations after a few seconds of warm-up; the table shows the
 * median over forks with the range over forks in brackets. Every engine must produce the same
 * result per program. Octane suites check their own output and throw if it is wrong; the libraries
 * return a fingerprint of their output. An engine that cannot run a program shows n/a, and the
 * reason is listed below the tables. If Rhino could not compile a source to classes and ran it
 * interpreted instead, that is listed too, since it changes how to read Rhino's numbers.
 *
 * <p>Run with {@code ./gradlew compareScripts -Pforks=3}. {@code -Pprograms=Richards,Acorn} and
 * {@code -Pengines=Rocksteady} limit the run, and {@code -Ptimeout=300} is the limit in seconds for
 * one engine on one program.
 */
public final class ScriptComparison {
  static final List<String> ENGINES = List.of("Rocksteady", "Rhino", "Nashorn");

  // Engines that run only when -Pengines names them. NeonJS needs a newer ASM than Nashorn, so
  // its forks put its own JARs first on the class path (see the neonjs configuration).
  static final List<String> OPTIONAL = List.of("NeonJS");
  static final Path GLUE = Path.of("src/test/compare/scripts");
  static final Path CACHE = Path.of("build/compare-scripts");

  /** Source files in load order, the glue that drives them, and an optional input file. */
  record Program(String name, List<String> sources, String glue, String input) {}

  static Program octane(String name, String... files) {
    var sources = new ArrayList<>(List.of("octane/base.js"));
    for (var file : files) sources.add("octane/" + file);
    return new Program(name, sources, "octane.js", null);
  }

  static final List<Program> PROGRAMS =
      List.of(
          octane("Richards", "richards.js"),
          octane("DeltaBlue", "deltablue.js"),
          octane("RayTrace", "raytrace.js"),
          octane("NavierStokes", "navier-stokes.js"),
          octane("Crypto", "crypto.js"),
          octane("Splay", "splay.js"),
          octane("EarleyBoyer", "earley-boyer.js"),
          octane("RegExp", "regexp.js"),
          octane("Box2D", "box2d.js"),
          octane("CodeLoad", "code-load.js"),
          octane("Gameboy", "gbemu-part1.js", "gbemu-part2.js"),
          octane("PdfJS", "pdfjs.js"),
          octane("Mandreel", "mandreel.js"),
          octane("zlib", "zlib.js", "zlib-data.js"),
          octane("Typescript", "typescript.js", "typescript-input.js", "typescript-compiler.js"),
          new Program("Acorn", List.of("acorn-5.7.4.js"), "acorn.js", "acorn-5.7.4.js"),
          new Program("Esprima", List.of("esprima-4.0.1.js"), "esprima.js", "esprima-4.0.1.js"),
          new Program(
              "marked", List.of("marked-0.8.2.js"), "marked.js", "commonmark-spec-0.30.txt"));

  // Rocksteady counters worth a column, read once after the first iteration and once at the end.
  static final List<String> COUNTERS =
      List.of(
          "optimizerBuilds",
          "tooLargeBodies",
          "skippedBodies",
          "tooLargeSpeculations",
          "optimizerNanos",
          "baselineNanos",
          "baselineCalls",
          "framedCalls",
          "framelessCalls",
          "deoptimizations",
          "optimizedExits",
          "propertyCacheHits",
          "propertyCacheMisses");

  // ---------------------------------------------------------------- sources

  static Map<String, String[]> pins() throws IOException {
    var pins = new LinkedHashMap<String, String[]>();
    for (var line : Files.readAllLines(GLUE.resolve("sources.txt"))) {
      if (line.isBlank() || line.startsWith("#")) continue;
      var part = line.trim().split("\\s+");
      pins.put(part[0], new String[] {part[1], part[2]});
    }
    return pins;
  }

  static String sha256(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  // Downloads what is missing or stale. A download that does not match its pin is an error.
  static void fetch(Set<String> files) throws Exception {
    var pins = pins();
    HttpClient client = null;
    for (var name : files) {
      var pin = pins.get(name);
      if (pin == null) throw new IllegalStateException(name + " is not pinned in sources.txt");
      var path = CACHE.resolve(name);
      if (Files.exists(path) && sha256(Files.readAllBytes(path)).equals(pin[0])) continue;
      if (client == null)
        client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
      System.err.println("Downloading " + pin[1]);
      var response =
          client.send(
              HttpRequest.newBuilder(URI.create(pin[1])).build(),
              HttpResponse.BodyHandlers.ofByteArray());
      if (response.statusCode() != 200)
        throw new IOException(pin[1] + " answered " + response.statusCode());
      var actual = sha256(response.body());
      if (!actual.equals(pin[0]))
        throw new IOException(pin[1] + " has SHA-256 " + actual + ", pinned " + pin[0]);
      Files.createDirectories(path.getParent());
      Files.write(path, response.body());
    }
  }

  static String read(String file) throws IOException {
    return Files.readString(CACHE.resolve(file));
  }

  // ---------------------------------------------------------------- engines

  /** One engine with a program loaded. */
  interface Loaded {
    String call(String function, Object... args) throws Exception;

    default Map<String, Long> diagnostics() {
      return Map.of();
    }
  }

  /** Loads each source in turn; Rocksteady also reports its parse and compile time. */
  static Loaded load(String engine, List<Map.Entry<String, String>> sources, String input)
      throws Exception {
    return switch (engine) {
      case "Rocksteady" -> {
        var realm = Realm.builder().stepCounting(MicroBench.stepCounting()).build();
        realm.function("readInput", (context, args) -> input);
        long compiling = 0;
        for (var source : sources) {
          long start = System.nanoTime();
          var script = Engine.compile(source.getValue(), source.getKey());
          compiling += System.nanoTime() - start;
          realm.run(script);
        }
        System.out.println("bench: diag parseNanos " + compiling);
        var functions = new HashMap<String, Object>();
        yield new Loaded() {
          @Override
          public String call(String name, Object... args) {
            var fn = functions.computeIfAbsent(name, k -> realm.runCommand(k, "lookup"));
            return String.valueOf(realm.call(fn, args));
          }

          @Override
          public Map<String, Long> diagnostics() {
            return realm.diagnostics();
          }
        };
      }
      case "Rhino" -> {
        var cx = Context.enter();
        cx.setLanguageVersion(Context.VERSION_ES6);
        cx.setInterpretedMode(false);
        var scope = cx.initStandardObjects();
        scope.put(
            "readInput",
            scope,
            new BaseFunction() {
              @Override
              public Object call(Context c, Scriptable s, Scriptable self, Object[] args) {
                return input;
              }
            });
        for (var source : sources) {
          var script = cx.compileString(source.getValue(), source.getKey(), 1, null);
          // Rhino falls back to its interpreter when a script will not compile to classes.
          if (script instanceof JSScript compiled
              && compiled
                  .getDescriptor()
                  .getCode()
                  .getClass()
                  .getName()
                  .equals("org.mozilla.javascript.InterpreterData"))
            System.out.println("bench: interpreted " + source.getKey());
          script.exec(cx, scope, scope);
        }
        yield (name, args) ->
            Context.toString(
                ((org.mozilla.javascript.Function) scope.get(name, scope))
                    .call(cx, scope, scope, args));
      }
      case "Nashorn" -> {
        ScriptEngine nashorn = new NashornScriptEngineFactory().getScriptEngine();
        nashorn.put("readInput", (Supplier<String>) () -> input);
        for (var source : sources) {
          nashorn.put(ScriptEngine.FILENAME, source.getKey());
          nashorn.eval(source.getValue());
        }
        var invocable = (Invocable) nashorn;
        yield (name, args) -> String.valueOf(invocable.invokeFunction(name, args));
      }
      case "NeonJS" -> NeonLoad.load(sources, input);
      default -> throw new IllegalArgumentException(engine);
    };
  }

  // Apart from load, so that forks of the other engines never resolve NeonJS classes.
  static final class NeonLoad {
    static Loaded load(List<Map.Entry<String, String>> sources, String input) {
      // The defaults: adaptive tiers and no sandbox limits.
      var engine = dev.mooner.neonjs.NeonEngine.builder().intl(false).build();
      var context = engine.newContext();
      context.setFunction("readInput", args -> input);
      for (var source : sources) context.eval(source.getValue(), source.getKey());
      var functions = new HashMap<String, dev.mooner.neonjs.NeonValue>();
      return (name, args) ->
          String.valueOf(functions.computeIfAbsent(name, context::get).call(args));
    }
  }

  // ---------------------------------------------------------------- child

  /**
   * Reports the memory that a loaded, warm program uses: the bytes it allocates in one iteration,
   * the heap that stays live after a full collection, and the metaspace and code cache, where
   * engines that compile to classes keep their generated code.
   */
  static void memory(long allocatedPerIteration) {
    System.gc();
    System.gc();
    var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    long metaspace = 0, code = 0;
    for (var pool : ManagementFactory.getMemoryPoolMXBeans()) {
      if (pool.getName().equals("Metaspace")) metaspace = pool.getUsage().getUsed();
      if (pool.getName().startsWith("CodeHeap")) code += pool.getUsage().getUsed();
    }
    System.out.println("bench: diag mem.allocated " + allocatedPerIteration);
    System.out.println("bench: diag mem.heap " + heap);
    System.out.println("bench: diag mem.metaspace " + metaspace);
    System.out.println("bench: diag mem.code " + code);
  }

  /** Child process: load one program on one engine, then report its times and result. */
  static void child(String engine, Program program) throws Exception {
    var sources = new ArrayList<Map.Entry<String, String>>();
    sources.add(Map.entry("prelude.js", Files.readString(GLUE.resolve("prelude.js"))));
    for (var file : program.sources()) sources.add(Map.entry(file, read(file)));
    sources.add(Map.entry(program.glue(), Files.readString(GLUE.resolve(program.glue()))));
    String input = program.input() == null ? null : read(program.input());
    Map<String, Long> afterCold = null;
    try {
      long start = System.nanoTime();
      var loaded = load(engine, sources, input);
      double loadMs = (System.nanoTime() - start) / 1e6;
      loaded.call("bench_setup", program.name());
      String result = loaded.call("bench_run");
      double coldMs = (System.nanoTime() - start) / 1e6;
      if (engine.equals("Rocksteady")) afterCold = loaded.diagnostics();
      HandoverStats.reset();

      // Warm up for 3 s, then time iterations for 2 s; at least 5 of each, at most 30 samples.
      long warmUntil = System.nanoTime() + 3_000_000_000L;
      int iterations = 0;
      for (; iterations < 5 || System.nanoTime() < warmUntil; iterations++)
        loaded.call("bench_run");
      var samples = new ArrayList<Double>();
      long sampleUntil = System.nanoTime() + 2_000_000_000L;
      String last = result;
      var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
      long allocated = threads.getCurrentThreadAllocatedBytes();
      while (samples.size() < 5 || samples.size() < 30 && System.nanoTime() < sampleUntil) {
        long t = System.nanoTime();
        last = loaded.call("bench_run");
        samples.add((System.nanoTime() - t) / 1e6);
      }
      allocated = threads.getCurrentThreadAllocatedBytes() - allocated;
      iterations += samples.size();
      if (!last.equals(result))
        throw new IllegalStateException("result changed from " + result + " to " + last);
      memory(allocated / samples.size());
      loaded.call("bench_teardown");
      Collections.sort(samples);
      System.out.println("bench: load " + loadMs);
      System.out.println("bench: cold " + coldMs);
      System.out.println("bench: median " + samples.get(samples.size() / 2));
      System.out.println("bench: result " + result);
      if (afterCold != null) {
        var end = loaded.diagnostics();
        System.out.println("bench: diag warmIterations " + iterations);
        for (var key : COUNTERS) {
          System.out.println("bench: diag cold." + key + " " + afterCold.get(key));
          System.out.println("bench: diag end." + key + " " + end.get(key));
        }
        // With -Drocksteady.handoverStats, why calls took frames, per warm iteration.
        int counted = iterations;
        HandoverStats.snapshot().entrySet().stream()
            .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
            .forEach(
                e ->
                    System.out.printf(
                        "handover: %12.1f %s%n", e.getValue() / (double) counted, e.getKey()));
      }
    } catch (Exception | Error e) {
      var message = String.valueOf(e.getMessage()).lines().findFirst().orElse("");
      if (message.length() > 160) message = message.substring(0, 160) + "...";
      System.out.println("bench: unsupported " + e.getClass().getSimpleName() + ": " + message);
    }
  }

  // ---------------------------------------------------------------- parent

  record Fork(
      double load,
      double cold,
      double median,
      String result,
      String unsupported,
      List<String> interpreted,
      Map<String, Double> diag) {}

  static Fork fork(String engine, Program program, long timeout) throws Exception {
    var command = new ArrayList<String>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    command.add("-Xmx2g");
    // Options for each fork, for example a flight recording or compiler logs. The fork reports
    // its results on standard output, so the options must write their output to files.
    for (String option : System.getProperty("jvmArgs", "").trim().split("\\s+"))
      if (!option.isEmpty()) command.add(option);
    command.addAll(
        List.of(
            "-Dsteps=" + MicroBench.stepCounting(),
            "-cp",
            engine.equals("NeonJS")
                ? System.getProperty("neonjsClasspath")
                    + java.io.File.pathSeparator
                    + System.getProperty("java.class.path")
                : System.getProperty("java.class.path"),
            ScriptComparison.class.getName(),
            engine,
            program.name()));
    var process =
        new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
    var output = new StringBuilder();
    var reader =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    output.append(new String(process.getInputStream().readAllBytes()));
                  } catch (IOException ignored) {
                  }
                });
    if (!process.waitFor(timeout, TimeUnit.SECONDS)) {
      process.destroyForcibly().waitFor();
      return new Fork(0, 0, 0, null, "timed out after " + timeout + " s", List.of(), Map.of());
    }
    reader.join();
    if (process.exitValue() != 0)
      return new Fork(0, 0, 0, null, "JVM exited with " + process.exitValue(), List.of(), Map.of());
    double load = 0, cold = 0, median = 0;
    String result = null, unsupported = null;
    var interpreted = new ArrayList<String>();
    var diag = new HashMap<String, Double>();
    for (var line : output.toString().lines().toList()) {
      if (!line.startsWith("bench: ")) continue;
      var part = line.substring("bench: ".length()).split(" ", 2);
      switch (part[0]) {
        case "load" -> load = Double.parseDouble(part[1]);
        case "cold" -> cold = Double.parseDouble(part[1]);
        case "median" -> median = Double.parseDouble(part[1]);
        case "result" -> result = part[1];
        case "unsupported" -> unsupported = part[1];
        case "interpreted" -> interpreted.add(part[1]);
        case "diag" -> {
          var kv = part[1].split(" ");
          diag.put(kv[0], kv[1].equals("null") ? 0 : Double.parseDouble(kv[1]));
        }
        default -> {}
      }
    }
    return new Fork(load, cold, median, result, unsupported, interpreted, diag);
  }

  public static void main(String[] args) throws Exception {
    if (args.length > 0) {
      var program = PROGRAMS.stream().filter(p -> p.name().equals(args[1])).findFirst().get();
      child(args[0], program);
      return;
    }
    int forks = Integer.getInteger("forks", 3);
    long timeout = Long.getLong("timeout", 300);
    var programs = select(PROGRAMS, Program::name, System.getProperty("programs", ""));
    String wanted = System.getProperty("engines", "");
    var engines =
        wanted.isBlank()
            ? ENGINES
            : select(
                java.util.stream.Stream.concat(ENGINES.stream(), OPTIONAL.stream()).toList(),
                e -> e,
                wanted);

    var files = new LinkedHashSet<String>();
    for (var p : programs) {
      files.addAll(p.sources());
      if (p.input() != null) files.add(p.input());
    }
    fetch(files);

    var runs = new HashMap<String, List<Fork>>();
    for (int f = 0; f < forks; f++)
      for (var program : programs)
        for (var engine : engines) {
          System.err.printf("fork %d/%d: %s on %s%n", f + 1, forks, program.name(), engine);
          runs.computeIfAbsent(program.name() + " " + engine, k -> new ArrayList<>())
              .add(fork(engine, program, timeout));
        }

    // The first engine to finish sets the result. A different result counts as a failed run, so
    // one wrong engine does not stop the table for the others.
    var notes = new ArrayList<String>();
    var expected = new HashMap<String, String>();
    for (var program : programs)
      for (var engine : engines) {
        var forkRuns = runs.get(program.name() + " " + engine);
        for (int k = 0; k < forkRuns.size(); k++) {
          var run = forkRuns.get(k);
          if (run.unsupported() != null) continue;
          var previous = expected.putIfAbsent(program.name(), run.result());
          if (previous != null && !previous.equals(run.result()))
            forkRuns.set(
                k,
                new Fork(
                    0,
                    0,
                    0,
                    null,
                    "gave " + run.result() + ", not " + previous,
                    run.interpreted(),
                    Map.of()));
        }
      }

    System.out.println("| Program | Lines | KiB |\n|---|---:|---:|");
    for (var program : programs) {
      long lines = 0, bytes = 0;
      for (var file : program.sources()) {
        var text = read(file);
        lines += text.lines().count();
        bytes += Files.size(CACHE.resolve(file));
      }
      System.out.printf("| %s | %d | %d |%n", program.name(), lines, Math.round(bytes / 1024.0));
    }

    for (var table : List.of("Cold, first result (ms)", "Warm, per iteration (ms)")) {
      System.out.println("\n" + table + "\n");
      System.out.println(
          "| Program | "
              + String.join(" | ", engines)
              + " |\n|---|"
              + "---:|".repeat(engines.size()));
      for (var program : programs) {
        var row = new StringBuilder("| " + program.name() + " |");
        for (var engine : engines) {
          var forkRuns = runs.get(program.name() + " " + engine);
          for (var r : forkRuns)
            for (var file : r.interpreted()) {
              var note = program.name() + " on Rhino: " + file + " ran interpreted";
              if (!notes.contains(note)) notes.add(note);
            }
          var failed =
              forkRuns.stream().map(Fork::unsupported).filter(Objects::nonNull).findFirst();
          if (failed.isPresent()) {
            row.append(" n/a |");
            var note = program.name() + " on " + engine + ": " + failed.get();
            if (!notes.contains(note)) notes.add(note);
            continue;
          }
          var values =
              forkRuns.stream().map(r -> table.startsWith("Cold") ? r.cold() : r.median()).toList();
          row.append(" ").append(spread(values)).append(" |");
        }
        System.out.println(row);
      }
    }

    System.out.println(
        "\nMemory, median over forks: KiB allocated in one warm iteration / MiB of heap that stays"
            + " live after a full collection / MiB of metaspace / MiB of code cache.\n");
    System.out.println(
        "| Program | "
            + String.join(" | ", engines)
            + " |\n|---|"
            + "---:|".repeat(engines.size()));
    for (var program : programs) {
      var row = new StringBuilder("| " + program.name() + " |");
      for (var engine : engines) {
        var forkRuns = runs.get(program.name() + " " + engine);
        if (forkRuns.stream().anyMatch(r -> r.unsupported() != null || r.diag().isEmpty())) {
          row.append(" n/a |");
          continue;
        }
        java.util.function.ToDoubleFunction<String> med =
            key -> median(forkRuns.stream().map(r -> r.diag().getOrDefault(key, 0.0)).toList());
        row.append(
            String.format(
                " %,.0f / %.0f / %.0f / %.0f |",
                med.applyAsDouble("mem.allocated") / 1024,
                med.applyAsDouble("mem.heap") / (1 << 20),
                med.applyAsDouble("mem.metaspace") / (1 << 20),
                med.applyAsDouble("mem.code") / (1 << 20)));
      }
      System.out.println(row);
    }

    if (engines.contains("Rocksteady")) {
      System.out.println(
          "\nRocksteady counters, median over forks. Compiler columns are process totals at the"
              + " end; per-iteration columns count after the first iteration.\n");
      System.out.println(
          "| Program | Parse ms | Load ms | Optimizer ms, cold / end | Baseline ms | Builds"
              + " | Too large | Skipped | Spec. too large | Baseline calls/iter"
              + " | Framed/iter | Frameless/iter | Deopts | Exits/iter | Cache hits/iter | Cache misses/iter |");
      System.out.println("|---|" + "---:|".repeat(15));
      for (var program : programs) {
        var forkRuns = runs.get(program.name() + " Rocksteady");
        if (forkRuns.stream().anyMatch(r -> r.unsupported() != null)) {
          System.out.println("| " + program.name() + " |" + " n/a |".repeat(15));
          continue;
        }
        Function<ToDoubleFunction<Fork>, Double> med =
            g -> median(forkRuns.stream().map(g::applyAsDouble).toList());
        Function<String, Double> end = k -> med.apply(r -> r.diag().get("end." + k));
        Function<String, Double> perIter =
            k ->
                med.apply(
                    r ->
                        (r.diag().get("end." + k) - r.diag().get("cold." + k))
                            / r.diag().get("warmIterations"));
        System.out.printf(
            "| %s | %.0f | %.0f | %.0f / %.0f | %.0f | %.0f | %.0f | %.0f | %.0f | %.0f | %.0f | %.0f"
                + " | %.0f | %.1f | %.0f | %.0f |%n",
            program.name(),
            med.apply(r -> r.diag().get("parseNanos") / 1e6),
            med.apply(Fork::load),
            med.apply(r -> r.diag().get("cold.optimizerNanos") / 1e6),
            end.apply("optimizerNanos") / 1e6,
            end.apply("baselineNanos") / 1e6,
            end.apply("optimizerBuilds"),
            end.apply("tooLargeBodies"),
            end.apply("skippedBodies"),
            end.apply("tooLargeSpeculations"),
            perIter.apply("baselineCalls"),
            perIter.apply("framedCalls"),
            perIter.apply("framelessCalls"),
            end.apply("deoptimizations"),
            perIter.apply("optimizedExits"),
            perIter.apply("propertyCacheHits"),
            perIter.apply("propertyCacheMisses"));
      }
    }

    if (!notes.isEmpty()) {
      System.out.println();
      for (var note : notes) System.out.println("- " + note);
    }
    String bmf = System.getProperty("bmf", "");
    if (!bmf.isBlank()) Files.writeString(Path.of(bmf), metrics(programs, engines, runs));
  }

  /// Gives the results in the Bencher Metric Format, so that CI can keep them over time. A program
  /// without a result on an engine has no entry. The benchmark name tells the engine only for
  /// engines other than Rocksteady, so that the names stay the same when CI adds an engine.
  static String metrics(
      List<Program> programs, List<String> engines, Map<String, List<Fork>> runs) {
    var entries = new ArrayList<String>();
    for (var program : programs)
      for (var engine : engines) {
        var forkRuns = runs.get(program.name() + " " + engine);
        if (forkRuns.stream().anyMatch(r -> r.unsupported() != null)) continue;
        var measures = new ArrayList<String>();
        measures.add(times("warm-ms", forkRuns.stream().map(Fork::median).toList()));
        measures.add(times("cold-ms", forkRuns.stream().map(Fork::cold).toList()));
        if (forkRuns.stream().noneMatch(r -> r.diag().isEmpty())) {
          ToDoubleFunction<String> med =
              key -> median(forkRuns.stream().map(r -> r.diag().getOrDefault(key, 0.0)).toList());
          measures.add(value("metaspace-mib", med.applyAsDouble("mem.metaspace") / (1 << 20)));
          measures.add(value("allocated-kib", med.applyAsDouble("mem.allocated") / 1024));
        }
        String name =
            engine.equals("Rocksteady") ? program.name() : program.name() + " on " + engine;
        entries.add("  \"" + name + "\": [{\"measures\": {" + String.join(", ", measures) + "}}]");
      }
    return "{\n" + String.join(",\n", entries) + "\n}\n";
  }

  static String times(String measure, List<Double> values) {
    var sorted = values.stream().sorted().toList();
    return String.format(
        Locale.ROOT,
        "\"%s\": {\"median\": %.4f, \"min\": %.4f, \"max\": %.4f}",
        measure,
        median(values),
        sorted.getFirst(),
        sorted.getLast());
  }

  static String value(String measure, double value) {
    return String.format(Locale.ROOT, "\"%s\": {\"value\": %.4f}", measure, value);
  }

  static <T> List<T> select(List<T> all, Function<T, String> name, String wanted) {
    if (wanted.isBlank()) return all;
    var names = List.of(wanted.split(","));
    var chosen = all.stream().filter(x -> names.contains(name.apply(x))).toList();
    if (chosen.size() != names.size())
      throw new IllegalArgumentException("Unknown name in " + wanted);
    return chosen;
  }

  static String spread(List<Double> values) {
    var sorted = values.stream().sorted().toList();
    return String.format(
        sorted.getLast() < 10 ? "%.2f (%.2f–%.2f)" : "%.0f (%.0f–%.0f)",
        median(values),
        sorted.getFirst(),
        sorted.getLast());
  }

  static double median(List<Double> values) {
    var sorted = values.stream().sorted().toList();
    return sorted.get(sorted.size() / 2);
  }
}
