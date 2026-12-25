package ie.gaus.rocksteady;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.DoubleSupplier;

/**
 * Rocksteady-only micro rows for the call shapes and built-in shortcuts the engine comparison does
 * not isolate: small helpers, tail-position wrappers, fresh closures, callees that need a frame,
 * array callbacks, comparators, numeric host functions and the host's call and bind entries.
 *
 * <p>Run with {@code ./gradlew microBench [-Pforks=3] [-Prows=helpers2,bind1]}. Each fork is a
 * fresh JVM that warms every row for 1.5 seconds and reports the median of 30 timed runs; the table
 * shows the median over forks and the range. To compare two builds, run it in a worktree of each
 * and interleave the forks by hand if the machine is noisy. These rows are not in workloads.js
 * because they either need the host API or only make sense against Rocksteady's own tiers, and
 * every compareEngines row costs a run on all four engines.
 */
public final class MicroBench {
  static final List<String> SCRIPT_ROWS =
      List.of(
          "strlit",
          "strvar",
          "strother",
          "strappend",
          "strshort",
          "strread",
          "reduce",
          "map",
          "foreach",
          "sortobj",
          "sortdesc",
          "sortcmp",
          "helpers2",
          "helpers3",
          "add3only",
          "wrapper",
          "inner",
          "trycallee",
          "nineparams",
          "numhost",
          "numhostdirect",
          "math",
          "argsmapped",
          "argsread",
          "argsforward");

  // The step counting level of the measured realms: -Psteps=exact measures the exact level.
  static StepCounting stepCounting() {
    return StepCounting.valueOf(
        System.getProperty("steps", "coarse").toUpperCase(java.util.Locale.ROOT));
  }

  static Map<String, DoubleSupplier> rows(String source) {
    var realm = Realm.builder().stepCounting(stepCounting()).build();
    realm.numericFunction("price", x -> x * 2 + 1);
    realm.run(Engine.compile(source, "micro.js"));
    var rows = new LinkedHashMap<String, DoubleSupplier>();
    for (var name : SCRIPT_ROWS) {
      Object fn = realm.runCommand("bench_" + name, "lookup");
      rows.put(name, () -> (Double) realm.call(fn));
    }
    Object sq = realm.runCommand("sq", "lookup");
    Object mix = realm.runCommand("mix", "lookup");
    Object clamp = realm.runCommand("clamp", "lookup");
    rows.put(
        "hostcall1",
        () -> {
          double t = 0;
          for (int i = 0; i < 100000; i++) t += (Double) realm.call(sq, (double) (i % 10));
          return t;
        });
    rows.put(
        "hostcall2",
        () -> {
          double t = 0;
          for (int i = 0; i < 100000; i++) t += (Double) realm.call(mix, (double) (i % 10), 3d);
          return t;
        });
    rows.put(
        "hostcallN",
        () -> {
          double t = 0;
          for (int i = 0; i < 100000; i++)
            t += (Double) realm.call(clamp, new Object[] {(double) (i % 10)});
          return t;
        });
    var unary = realm.bindUnary(sq);
    var binary = realm.bindBinary(mix);
    rows.put(
        "bind1",
        () -> {
          double t = 0;
          for (int i = 0; i < 100000; i++) t += unary.applyAsDouble(i % 10);
          return t;
        });
    rows.put(
        "bind2",
        () -> {
          double t = 0;
          for (int i = 0; i < 100000; i++) t += binary.applyAsDouble(i % 10, 3);
          return t;
        });
    return rows;
  }

  // One fresh JVM: the result and warmed median of each selected row.
  static void child(String source, Set<String> only) {
    for (var row : rows(source).entrySet()) {
      if (only != null && !only.contains(row.getKey())) continue;
      double result = row.getValue().getAsDouble();
      long warmUntil = System.nanoTime() + 1_500_000_000L;
      for (int i = 0; i < 5 || System.nanoTime() < warmUntil; i++) row.getValue().getAsDouble();
      double[] samples = new double[30];
      for (int i = 0; i < samples.length; i++) {
        long t = System.nanoTime();
        row.getValue().getAsDouble();
        samples[i] = (System.nanoTime() - t) / 1e6;
      }
      Arrays.sort(samples);
      System.out.println("median " + row.getKey() + " " + samples[15] + " " + result);
    }
  }

  public static void main(String[] args) throws Exception {
    String source = Files.readString(Path.of("src/test/compare/micro.js"));
    String selected = System.getProperty("rows", "");
    Set<String> only = selected.isBlank() ? null : Set.of(selected.split(","));
    if (args.length > 0) {
      child(source, only);
      return;
    }
    int forks = Integer.getInteger("forks", 3);
    var times = new LinkedHashMap<String, List<Double>>();
    var results = new HashMap<String, String>();
    for (int fork = 0; fork < forks; fork++) {
      var command = new ArrayList<String>();
      command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
      command.add("-Xmx1g");
      command.add("-Dsteps=" + stepCounting());
      if (!selected.isBlank()) command.add("-Drows=" + selected);
      command.addAll(List.of("-cp", System.getProperty("java.class.path")));
      command.addAll(List.of(MicroBench.class.getName(), "child"));
      var process =
          new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
      var lines = new String(process.getInputStream().readAllBytes()).lines().toList();
      if (process.waitFor() != 0) throw new IllegalStateException("fork " + fork + " failed");
      for (var line : lines) {
        var part = line.split(" ");
        if (!part[0].equals("median")) continue;
        times.computeIfAbsent(part[1], k -> new ArrayList<>()).add(Double.parseDouble(part[2]));
        String previous = results.putIfAbsent(part[1], part[3]);
        if (previous != null && !previous.equals(part[3]))
          throw new IllegalStateException(part[1] + " gave " + part[3] + " and " + previous);
      }
    }
    System.out.println("| Row | Median | Range |\n|---|---:|---:|");
    times.forEach(
        (row, samples) -> {
          var sorted = samples.stream().sorted().toList();
          System.out.printf(
              "| %s | %.3f ms | %.3f–%.3f |%n",
              row, sorted.get(sorted.size() / 2), sorted.getFirst(), sorted.getLast());
        });
  }
}
