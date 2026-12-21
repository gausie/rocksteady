package embedding;

import com.sun.management.ThreadMXBean;
import ie.gaus.rocksteady.ModuleResolver;
import ie.gaus.rocksteady.Realm;
import java.lang.management.ManagementFactory;

/** The parent clocks launch to the first checked result. Children time each stage and hot calls. */
public final class BindingBenchmark {
  private static final String MODULE =
      """
      import { Line, lookup } from "catalog";
      export function total(n) { return lookup("tea", n); }
      export function construct(n) {
        const line = new Line("tea", n);
        return lookup(line.sku, line.add(1).quantity);
      }
      """;

  public static void main(String[] args) throws Exception {
    if (args.length != 0) {
      measure(args[0]);
      return;
    }
    var modes = new String[] {"Explicit", "Metadata", "Generated"};
    for (int round = 0; round < modes.length; round++)
      for (int i = 0; i < modes.length; i++) fork(modes[(round + i) % modes.length], round);
  }

  private static void fork(String mode, int round) throws Exception {
    String launcher = ProcessHandle.current().info().command().orElseThrow();
    var builder =
        new ProcessBuilder(
                launcher,
                "-Xms64m",
                "-Xmx64m",
                "-cp",
                System.getProperty("java.class.path"),
                BindingBenchmark.class.getName(),
                mode)
            .redirectError(ProcessBuilder.Redirect.INHERIT);
    long start = System.nanoTime();
    var process = builder.start();
    try (var reader = process.inputReader()) {
      String first = reader.readLine();
      long elapsed = System.nanoTime() - start;
      if (first == null) throw new AssertionError("No result from " + mode);
      report(mode, round, "bindingStartup", elapsed, Long.parseLong(first));
      reader.lines().forEach(System.out::println);
      if (process.waitFor() != 0) throw new AssertionError("Failed binding benchmark for " + mode);
    } finally {
      if (process.isAlive()) process.destroyForcibly();
    }
  }

  private static void measure(String mode) {
    var bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    long before = bean.getCurrentThreadAllocatedBytes();
    if (before < 0) throw new AssertionError("Thread allocation counters unavailable");
    long start = System.nanoTime();
    var catalog = CatalogAdapters.create(mode, new Catalog());
    long registered = System.nanoTime();
    long registrationBytes = bean.getCurrentThreadAllocatedBytes();
    var realm = new Realm();
    var modules =
        ModuleResolver.builder().nativeModule("catalog", catalog).resolver(id -> MODULE).build();
    var exports = realm.runModule("order.mjs", modules);
    Object total = exports.get("total");
    long loaded = System.nanoTime();
    long loadBytes = bean.getCurrentThreadAllocatedBytes();
    Object answer = realm.call(total, 6.0);
    long called = System.nanoTime();
    long firstBytes = bean.getCurrentThreadAllocatedBytes();
    if (!Double.valueOf(42).equals(answer)) throw new AssertionError("First call " + answer);
    // Signal the launcher before formatting any measurements.
    System.out.println(firstBytes);
    System.out.flush();
    report(mode, 0, "bindingRegister", registered - start, registrationBytes - before);
    report(mode, 0, "bindingLoad", loaded - registered, loadBytes - registrationBytes);
    report(mode, 0, "bindingFirst", called - loaded, firstBytes - loadBytes);
    warm(mode, bean, realm, total, "bindingCall", 77);
    warm(mode, bean, realm, exports.get("construct"), "bindingConstruct", 91);
  }

  private static void warm(
      String mode, ThreadMXBean bean, Realm realm, Object fn, String workload, double pair) {
    int count = 50000;
    Double five = 5d, six = 6d;
    for (int round = -10; round < 5; round++) {
      long before = bean.getCurrentThreadAllocatedBytes();
      long start = System.nanoTime();
      double sum = 0;
      for (int i = 0; i < count; i++) sum += (double) realm.call(fn, (i & 1) == 0 ? five : six);
      long elapsed = System.nanoTime() - start;
      long bytes = bean.getCurrentThreadAllocatedBytes() - before;
      if (sum != pair * (count / 2)) throw new AssertionError(workload + " " + sum);
      if (round >= 0) report(mode, round, workload, elapsed / count, bytes / count);
    }
  }

  private static void report(String mode, int round, String workload, long ns, long bytes) {
    String prefix = mode + " round " + round;
    System.out.println(prefix + " ns/" + workload + " " + ns);
    System.out.println(prefix + " bytes/" + workload + " " + bytes);
  }
}
