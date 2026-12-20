import ie.gaus.rocksteady.CompiledScript;
import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.Realm;
import java.lang.management.*;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.mozilla.javascript.Context;

/** One workload per process. The runner records fresh JVM times and class unloading separately. */
public final class CompilationBench {
  private static void verify(Object value, double expected) {
    if (!(value instanceof Number n) || n.doubleValue() != expected)
      throw new AssertionError("Expected " + expected + ", got " + value);
  }

  private static void cold(String mode, Path path, long expected, int repeats) throws Exception {
    long start = System.nanoTime();
    String source = Files.readString(path);
    long read = System.nanoTime();
    long ready, compiled, executed, end;
    Object first;
    if (mode.equals("rhino")) {
      try (Context cx = Context.enter()) {
        cx.setLanguageVersion(Context.VERSION_ES6);
        cx.setInterpretedMode(true);
        if (!cx.isInterpretedMode()) throw new AssertionError("Expected Rhino interpreter");
        var scope = cx.initStandardObjects();
        ready = System.nanoTime();
        var program = cx.compileString(source, path.toString(), 1, null);
        compiled = System.nanoTime();
        first = program.exec(cx, scope, scope);
        executed = System.nanoTime();
        for (int i = 0; i < repeats; i++) verify(program.exec(cx, scope, scope), expected);
        end = System.nanoTime();
      }
    } else {
      var realm = new Realm();
      ready = System.nanoTime();
      var program =
          path.toString().endsWith(".ts")
              ? Engine.compileTypeScript(source)
              : Engine.compile(source);
      compiled = System.nanoTime();
      first = realm.run(program);
      executed = System.nanoTime();
      for (int i = 0; i < repeats; i++) verify(realm.run(program), expected);
      end = System.nanoTime();
    }
    verify(first, expected);
    System.out.printf(
        "{\"read_ns\":%d,\"setup_ns\":%d,\"compile_ns\":%d,\"first_ns\":%d,\"total_ns\":%d,\"repeats\":%d,\"repeat_ns\":%d}%n",
        read - start,
        ready - read,
        compiled - ready,
        executed - compiled,
        executed - start,
        repeats,
        repeats == 0 ? 0 : (end - executed) / repeats);
  }

  private static void file(Path path, long expected) throws Exception {
    var realm = new Realm();
    long start = System.nanoTime();
    Object result = realm.run(path);
    long elapsed = System.nanoTime() - start;
    verify(result, expected);
    System.out.printf(
        "{\"run_ns\":%d,\"hits\":%d,\"misses\":%d}%n",
        elapsed, realm.diskCacheHits(), realm.diskCacheMisses());
  }

  // Exactly 17 binary operations. ADD and BINARY have different baseline cache keys.
  private static String source(int i, boolean varied) {
    var js = new StringBuilder().append(i);
    for (int bit = 0; bit < 17; bit++) js.append(varied && (i & (1 << bit)) != 0 ? "-0" : "+0");
    return js.append(';').toString();
  }

  private static final class Stress {
    final String mode;
    final Realm shared = new Realm();
    final CompiledScript factory = Engine.compile("(function(x){return x+1;});");
    final CompiledScript small = Engine.compile("40+2;");
    final List<WeakReference<Object>> samples = new ArrayList<>();
    final ClassLoadingMXBean classes = ManagementFactory.getClassLoadingMXBean();
    final MemoryPoolMXBean meta =
        ManagementFactory.getMemoryPoolMXBeans().stream()
            .filter(p -> p.getName().equals("Metaspace"))
            .findFirst()
            .orElseThrow();

    Stress(String mode) {
      this.mode = mode;
    }

    Object iteration(int i) {
      switch (mode) {
        case "same", "unique" -> {
          var script = Engine.compile(source(i, mode.equals("unique")));
          verify(shared.run(script), i);
          return script;
        }
        case "realms" -> {
          var realm = new Realm();
          verify(realm.run(small), 42);
          return realm;
        }
        case "closures", "specialized", "constants" -> {
          boolean vary = mode.equals("constants");
          Object fn =
              shared.run(vary ? Engine.compile("(function(x){return x+" + i + ";});") : factory);
          if (mode.equals("closures")) verify(shared.call(fn, (double) i), i + 1);
          else verify(shared.bindUnary(fn).applyAsDouble(i), vary ? i * 2 : i + 1);
          return fn;
        }
        default -> throw new IllegalArgumentException(mode);
      }
    }

    // Return before the collection request so the batch frame cannot keep its last sample alive.
    void batch(int from, int to) {
      int step = Math.max(1, (to - from) / 32);
      for (int i = from; i < to; i++) {
        Object obj = iteration(i);
        if ((i - from) % step == 0) samples.add(new WeakReference<>(obj));
      }
    }

    void snapshot(int count, long elapsed) {
      System.gc();
      var usage = meta.getUsage();
      long heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
      int live = 0;
      for (var ref : samples) if (!ref.refersTo(null)) live++;
      System.out.printf(
          "{\"operations\":%d,\"work_ns\":%d,\"heap_bytes\":%d,\"metaspace_bytes\":%d,\"metaspace_committed_bytes\":%d,\"loaded\":%d,\"unloaded\":%d,\"live_classes\":%d,\"sampled\":%d,\"retained\":%d,\"compiled_calls\":%d}%n",
          count,
          elapsed,
          heap,
          usage.getUsed(),
          usage.getCommitted(),
          classes.getTotalLoadedClassCount(),
          classes.getUnloadedClassCount(),
          classes.getLoadedClassCount(),
          samples.size(),
          live,
          shared.compiledCalls());
    }

    void run(int count) {
      snapshot(0, 0);
      long elapsed = 0;
      for (int k = 0; k < 10; k++) {
        long start = System.nanoTime();
        batch(k * count / 10, (k + 1) * count / 10);
        elapsed += System.nanoTime() - start;
        snapshot((k + 1) * count / 10, elapsed);
      }
      if ((mode.equals("specialized") || mode.equals("constants"))
          && shared.compiledCalls() != count)
        throw new AssertionError("Did not exercise numeric specialization");
      Reference.reachabilityFence(this);
    }
  }

  public static void main(String[] args) throws Exception {
    switch (args[0]) {
      case "rhino", "rocksteady" ->
          cold(args[0], Path.of(args[1]), Long.parseLong(args[2]), Integer.parseInt(args[3]));
      case "file" -> file(Path.of(args[1]), Long.parseLong(args[2]));
      default -> new Stress(args[0]).run(Integer.parseInt(args[1]));
    }
  }
}
