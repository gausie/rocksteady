package embedding;

import static rocksteady.nativeapi.NativeSignature.Primitive.*;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import rocksteady.*;
import rocksteady.nativeapi.*;

/** Same callbacks, guest source and arguments with and without signatures. */
public final class SignatureBenchmark {
  private static final ThreadMXBean BEAN = (ThreadMXBean) ManagementFactory.getThreadMXBean();
  private static final int COUNT = 65536;
  private static volatile Object sink;
  private final Realm realm;
  private final String engine;
  private final Object item;
  private int effects;
  private final boolean hints;
  private final ExecutionMode mode;

  private SignatureBenchmark(String engine, ExecutionMode mode) {
    this.engine = engine;
    this.mode = mode;
    hints =
        switch (engine) {
          case "Hinted" -> true;
          case "Plain" -> false;
          default -> throw new IllegalArgumentException(engine);
        };
    var type = NativeType.<Integer>builder("Entry").build();
    var b =
        NativeModule.builder()
            .function(
                "balance",
                0,
                (ctx, a) -> {
                  effects++;
                  return 1234d;
                })
            .function("available", 0, (ctx, a) -> (++effects & 1) == 0)
            .function(
                "eligible",
                1,
                (ctx, a) -> {
                  effects++;
                  return a.get(0, type) > 0;
                });
    if (hints)
      b.specialize("balance", new NativeSignature(NUMBER))
          .specialize("available", new NativeSignature(BOOLEAN))
          .specialize("eligible", new NativeSignature(BOOLEAN, type));
    realm = new Realm(1_000_000, mode).nativeGlobals(b.build());
    item = realm.nativeContext().wrap(type, 2);
  }

  private void measure(String tag, String expression, boolean object, double expected) {
    Object fn =
        realm.run(
            Engine.compile(
                "(function(" + (object ? "item,x" : "x") + "){return " + expression + ";});"));
    Double x = 1200d;
    for (int round = -10; round < 5; round++) {
      long matches = realm.specializedNativeCalls(), typed = realm.compiledCalls();
      int before = effects;
      long initial = BEAN.getCurrentThreadAllocatedBytes(), start = System.nanoTime();
      for (int i = 0; i < COUNT; i++) sink = object ? realm.call(fn, item, x) : realm.call(fn, x);
      long elapsed = System.nanoTime() - start;
      long bytes = BEAN.getCurrentThreadAllocatedBytes() - initial;
      if (!Double.valueOf(expected).equals(sink) || effects - before != COUNT)
        throw new AssertionError(tag + " " + sink);
      if (round < 0) continue;
      if (realm.specializedNativeCalls() - matches != (hints ? COUNT : 0)
          || realm.compiledCalls() - typed != (hints && mode != ExecutionMode.BASELINE ? COUNT : 0))
        throw new AssertionError("Unexpected specialization for " + tag);
      String prefix = engine + " round " + round;
      System.out.println(prefix + " ns/" + tag + " " + elapsed / COUNT);
      System.out.println(prefix + " bytes/" + tag + " " + bytes / COUNT);
    }
  }

  public static void main(String[] args) {
    var benchmark =
        new SignatureBenchmark(
            args[0], args.length == 1 ? ExecutionMode.TIERED : ExecutionMode.valueOf(args[1]));
    benchmark.measure("signatureNumber", "x+balance()*3+1", false, 4903);
    benchmark.measure("signatureBranch", "available()?x+1:x-1", false, 1201);
    benchmark.measure("signatureObject", "eligible(item)?x+2:x-1", true, 1202);
  }
}
