import com.sun.management.ThreadMXBean;
import ie.gaus.rocksteady.CompiledScript;
import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.ExecutionMode;
import ie.gaus.rocksteady.Realm;
import java.lang.management.ManagementFactory;
import java.util.function.DoubleBinaryOperator;

/** Time a changed argument or callback result without replacing the function or its binding. */
public final class TypeChanges {
  private static final ThreadMXBean memory =
      ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
  private static final Double seven = 7d, two = 2d, nine = 9d;
  private final Realm realm;
  private final Object fn;
  private final DoubleBinaryOperator total;
  private final boolean baseline;
  private Object quote;
  private int effects;

  private TypeChanges(ExecutionMode mode, boolean host, CompiledScript program) {
    realm = new Realm(1_000_000, mode);
    baseline = mode == ExecutionMode.BASELINE;
    if (host) {
      realm.export(
          "price",
          args -> {
            effects++;
            return quote;
          });
    }
    fn = realm.run(program);
    total = host ? realm.bindBinary(fn) : null;
  }

  // A mask of -1 is the numeric control. The final input of every other
  // batch mismatches, making the first recovery call immediately follow one.
  private void sample(String phase, int n, int mask) {
    int changed = 0;
    int oldEffects = effects;
    long oldCalls = realm.compiledCalls();
    long allocated = memory.getCurrentThreadAllocatedBytes();
    long start = System.nanoTime();
    for (int i = 1; i <= n; i++) {
      boolean mismatch = (i & mask) == 0;
      if (mismatch) changed++;
      if (total == null) {
        Object value = realm.call(fn, mismatch ? "7" : seven, two);
        if (!(mismatch ? "72" : nine).equals(value)) throw new AssertionError(value);
      } else {
        quote = mismatch ? "5" : seven;
        double value = total.applyAsDouble(7, 2);
        if (value != (mismatch ? 10 : 14)) throw new AssertionError(value);
      }
    }
    long elapsed = System.nanoTime() - start;
    long bytes = memory.getCurrentThreadAllocatedBytes() - allocated;
    long specialized = realm.compiledCalls() - oldCalls;
    int hostCalls = effects - oldEffects;
    if (hostCalls != (total == null ? 0 : n)) throw new AssertionError("Host calls: " + hostCalls);
    if (phase == null) return;
    int expected = baseline ? 0 : total == null ? n - changed : n;
    if (specialized != expected)
      throw new AssertionError(phase + ": " + specialized + "/" + expected);
    System.out.printf(
        "%s,%d,%d,%d,%d,%d,%d%n", phase, n, changed, specialized, hostCalls, elapsed, bytes);
  }

  private enum Pattern {
    NUMERIC(-1),
    ONCE(0),
    RARE(1023),
    ALTERNATING(1);
    final int mask;

    Pattern(int mask) {
      this.mask = mask;
    }
  }

  public static void main(String[] args) {
    if (args.length != 5)
      throw new IllegalArgumentException("mode JS|TS argument|result calls rotation");
    if (!memory.isThreadAllocatedMemoryEnabled()) memory.setThreadAllocatedMemoryEnabled(true);
    var mode = ExecutionMode.valueOf(args[0]);
    boolean host = args[2].equals("result");
    int n = Integer.parseInt(args[3]);
    if (n < 1024 || n % 1024 != 0) throw new IllegalArgumentException("Use a multiple of 1024");
    int rotation = Integer.parseInt(args[4]);
    String body = host ? "price(x) * y" : "x + y";
    var program =
        args[1].equals("TS")
            ? Engine.compileTypeScript(
                "(function(x: number, y: number): number {return " + body + ";});")
            : Engine.compile("(function(x, y) {return " + body + ";});");
    // Warm the JVM and both kinds of inputs on a separate function. The measured
    // functions first see the unexpected type in the change phase.
    var warm = new TypeChanges(mode, host, program);
    warm.sample(null, n, -1);
    warm.sample(null, n, 1);
    System.out.println("pattern,phase,calls,mismatches,compiled,host_calls,ns,bytes");
    var patterns = Pattern.values();
    for (int i = 0; i < patterns.length; i++) {
      var pattern = patterns[(rotation + i) % patterns.length];
      var bench = new TypeChanges(mode, host, program);
      bench.sample(null, Math.max(65536, n), -1);
      bench.sample(pattern + ",before", n, -1);
      bench.sample(pattern + ",change", pattern == Pattern.ONCE ? 1 : n, pattern.mask);
      bench.sample(pattern + ",next", 1, -1);
      bench.sample(pattern + ",after", n, -1);
    }
  }
}
