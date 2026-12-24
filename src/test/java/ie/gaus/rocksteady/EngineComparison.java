package ie.gaus.rocksteady;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.DoubleUnaryOperator;
import java.util.function.Supplier;
import javax.script.Invocable;
import javax.script.ScriptEngine;
import org.mozilla.javascript.BaseFunction;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.Function;
import org.mozilla.javascript.Scriptable;
import org.openjdk.nashorn.api.scripting.NashornScriptEngineFactory;

/**
 * Runs the same ES5 workloads on Rocksteady, Rhino and Nashorn, each in fresh JVMs, and prints a
 * Markdown table of medians. Every engine must produce the same result for each workload.
 */
public final class EngineComparison {
  static final List<String> WORKLOADS =
      List.of(
          "fib",
          "tree",
          "loop",
          "helpers",
          "objects",
          "strings",
          "json",
          "sort",
          "host",
          "trycatch",
          "generators",
          "async");
  static final List<String> ENGINES = List.of("Rocksteady", "Rhino", "Nashorn");

  /** One engine with the workload script loaded. */
  interface Runner {
    double run(String workload) throws Exception;
  }

  static double price(double id) {
    return id * 2 + 1;
  }

  // Sections of the later-syntax file, by workload.
  static Map<String, String> sections(String text) {
    var sections = new LinkedHashMap<String, String>();
    String name = null;
    var body = new StringBuilder();
    for (var line : text.lines().toList()) {
      if (line.startsWith("// @workload ")) {
        if (name != null) sections.put(name, body.toString());
        name = line.substring("// @workload ".length()).trim();
        body.setLength(0);
      } else if (name != null) body.append(line).append('\n');
    }
    if (name != null) sections.put(name, body.toString());
    return sections;
  }

  /** Loads one more piece of source into a started engine. */
  interface Loader {
    void load(String source) throws Exception;
  }

  record Started(Runner runner, Loader loader) {}

  static Started start(String engine, String source) throws Exception {
    return switch (engine) {
      case "Rocksteady" -> {
        var realm = Realm.builder().stepCounting(MicroBench.stepCounting()).build();
        realm.function("price", (context, args) -> price((Double) args.get(0)));
        realm.run(Engine.compile(source));
        var functions = new HashMap<String, Object>();
        yield new Started(
            w -> {
              var fn = functions.computeIfAbsent(w, k -> realm.runCommand("bench_" + k, "lookup"));
              Object result = realm.call(fn);
              return (Double) (result instanceof Double ? result : realm.await(result));
            },
            more -> realm.run(Engine.compile(more)));
      }
      case "Rhino" -> {
        var cx = Context.enter();
        cx.setLanguageVersion(Context.VERSION_ES6);
        // Compiled mode; Rhino interprets on its own any script too large to compile.
        cx.setInterpretedMode(false);
        var scope = cx.initStandardObjects();
        scope.put(
            "price",
            scope,
            new BaseFunction() {
              @Override
              public Object call(Context c, Scriptable s, Scriptable self, Object[] args) {
                return price(Context.toNumber(args[0]));
              }
            });
        cx.evaluateString(scope, source, "workloads.js", 1, null);
        yield new Started(
            w ->
                Context.toNumber(
                    ((Function) scope.get("bench_" + w, scope))
                        .call(cx, scope, scope, new Object[0])),
            more -> cx.evaluateString(scope, more, "workloads-es2017.js", 1, null));
      }
      case "Nashorn" -> {
        ScriptEngine nashorn = new NashornScriptEngineFactory().getScriptEngine();
        nashorn.put("price", (DoubleUnaryOperator) EngineComparison::price);
        nashorn.eval(source);
        var invocable = (Invocable) nashorn;
        yield new Started(
            w -> ((Number) invocable.invokeFunction("bench_" + w)).doubleValue(), nashorn::eval);
      }
      default -> throw new IllegalArgumentException(engine);
    };
  }

  /** Child process: report cold start, results and warmed medians for one engine. */
  static void child(String engine, String source, Map<String, String> later) throws Exception {
    long start = System.nanoTime();
    var started = start(engine, source);
    var runner = started.runner();
    var results = new LinkedHashMap<String, Double>();
    var unsupported = new ArrayList<String>();
    for (var w : WORKLOADS) {
      if (later.containsKey(w)) {
        try {
          started.loader().load(later.get(w));
          results.put(w, runner.run(w));
        } catch (Exception | Error e) {
          // Engines without the syntax, or with it but no way to settle a promise, show n/a.
          unsupported.add(w);
        }
      } else results.put(w, runner.run(w));
    }
    double coldMs = (System.nanoTime() - start) / 1e6;
    var medians = new LinkedHashMap<String, Double>();
    for (var w : results.keySet()) {
      long warmUntil = System.nanoTime() + 2_000_000_000L;
      for (int i = 0; i < 5 || System.nanoTime() < warmUntil; i++) runner.run(w);
      double[] samples = new double[30];
      for (int i = 0; i < samples.length; i++) {
        long t = System.nanoTime();
        runner.run(w);
        samples[i] = (System.nanoTime() - t) / 1e6;
      }
      Arrays.sort(samples);
      medians.put(w, samples[samples.length / 2]);
    }
    System.out.println("cold " + coldMs);
    results.forEach((w, r) -> System.out.println("result " + w + " " + r));
    unsupported.forEach(w -> System.out.println("unsupported " + w));
    medians.forEach((w, m) -> System.out.println("median " + w + " " + m));
  }

  public static void main(String[] args) throws Exception {
    String source = Files.readString(Path.of("src/test/compare/workloads.js"));
    var later = sections(Files.readString(Path.of("src/test/compare/workloads-es2017.js")));
    if (args.length > 0) {
      child(args[0], source, later);
      return;
    }
    int forks = Integer.getInteger("forks", 3);
    var cold = new HashMap<String, List<Double>>();
    var times = new HashMap<String, List<Double>>();
    var expected = new HashMap<String, Double>();
    for (int fork = 0; fork < forks; fork++) {
      for (var engine : ENGINES) {
        var process =
            new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Xmx1g",
                    "-Dsteps=" + MicroBench.stepCounting(),
                    "-cp",
                    System.getProperty("java.class.path"),
                    EngineComparison.class.getName(),
                    engine)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        var lines = new String(process.getInputStream().readAllBytes()).lines().toList();
        if (process.waitFor() != 0) throw new IllegalStateException(engine + " failed");
        for (var line : lines) {
          var part = line.split(" ");
          switch (part[0]) {
            case "cold" ->
                cold.computeIfAbsent(engine, k -> new ArrayList<>())
                    .add(Double.parseDouble(part[1]));
            case "result" -> {
              double value = Double.parseDouble(part[2]);
              Double previous = expected.putIfAbsent(part[1], value);
              if (previous != null && previous != value)
                throw new IllegalStateException(engine + " " + part[1] + " gave " + value);
            }
            case "median" ->
                times
                    .computeIfAbsent(engine + " " + part[1], k -> new ArrayList<>())
                    .add(Double.parseDouble(part[2]));
            default -> {}
          }
        }
      }
    }
    Supplier<String> header =
        () ->
            "| Workload | "
                + String.join(" | ", ENGINES)
                + " |\n|---|"
                + "---:|".repeat(ENGINES.size());
    System.out.println(header.get());
    for (var w : WORKLOADS) {
      var row = new StringBuilder("| " + w + " |");
      for (var engine : ENGINES) {
        var samples = times.get(engine + " " + w);
        row.append(samples == null ? " n/a |" : String.format(" %.2f ms |", median(samples)));
      }
      System.out.println(row);
    }
    var row = new StringBuilder("| cold start |");
    for (var engine : ENGINES) row.append(String.format(" %.0f ms |", median(cold.get(engine))));
    System.out.println(row);
  }

  static double median(List<Double> values) {
    var sorted = values.stream().sorted().toList();
    return sorted.get(sorted.size() / 2);
  }
}
