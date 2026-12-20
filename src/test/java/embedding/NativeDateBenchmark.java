package embedding;

import com.sun.management.ThreadMXBean;
import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.Realm;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import java.lang.management.ManagementFactory;

/** Compare the same JS call sites in separate JVMs using only public embedding interfaces. */
public final class NativeDateBenchmark {
  private static final ThreadMXBean BEAN = (ThreadMXBean) ManagementFactory.getThreadMXBean();
  private static volatile Object sink;
  private final Realm realm = new Realm();
  private final String engine;

  private NativeDateBenchmark(String engine) {
    this.engine = engine;
    String constructor =
        switch (engine) {
          case "CoreDate" -> "Date";
          case "NativeType", "NativePayload" -> {
            var type = engine.equals("NativeType") ? MyNativeDate.TYPE : LinkedDate.TYPE;
            var module = NativeModule.builder().type(type).build();
            realm.nativeGlobal("api", module);
            yield "api.MyNativeDate";
          }
          default -> throw new IllegalArgumentException(engine);
        };
    realm.run(Engine.compile("const C = " + constructor + "; const live = new C(123);"));
  }

  private void measure(String operation, String body, int batch, double expected) {
    Object probe = realm.run(Engine.compile("(function(x){" + body + "});"));
    Object validate =
        realm.run(Engine.compile("(function(d){return d instanceof C && d.getTime() === 123;});"));
    Double input = 123.75;
    int count = 65536 / batch;
    for (int round = -10; round < 5; round++) {
      long before = BEAN.getCurrentThreadAllocatedBytes();
      long start = System.nanoTime();
      for (int i = 0; i < count; i++) sink = realm.call(probe, input);
      long elapsed = System.nanoTime() - start;
      long allocated = BEAN.getCurrentThreadAllocatedBytes() - before;
      if (operation.equals("dateConstruct")
          ? !Boolean.TRUE.equals(realm.call(validate, sink))
          : !Double.valueOf(expected).equals(sink)) throw new AssertionError(operation);
      if (round < 0) continue;
      String prefix = engine + " round " + round;
      System.out.println(prefix + " ns/" + operation + " " + elapsed / (count * batch));
      System.out.println(prefix + " bytes/" + operation + " " + allocated / (count * batch));
    }
  }

  public static void main(String[] args) {
    var bench = new NativeDateBenchmark(args[0]);
    bench.measure(
        "dateGet", "let s=0; for (var i=0;i<64;i++) s+=live.getTime(); return s;", 64, 64 * 123);
    bench.measure(
        "dateSet",
        "let s=0; for (var i=0;i<64;i++) s+=live.setTime(x+i); return s;",
        64,
        64 * 123 + 2016);
    bench.measure("dateConstruct", "return new C(x);", 1, 0);
    bench.measure("dateRoundTrip", "return new C(x).getTime();", 1, 123);
  }
}
