package ie.gaus.rocksteady.internal.runtime;

import ie.gaus.rocksteady.internal.bytecode.CompiledBody;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/// Counts the reasons that calls get frames. It counts the frames that frameless calls make part
/// way and the callees that call sites decline. It also counts the framed calls by what the callee
/// cannot do. The counts are off unless the JVM has `-Drocksteady.handoverStats`, because each
/// event makes a string key. The counts are for the process, as the compiler counters in
/// CompiledBody are.
public final class HandoverStats {
  private HandoverStats() {}

  /// True if the JVM has `-Drocksteady.handoverStats`.
  public static final boolean ON = Boolean.getBoolean("rocksteady.handoverStats");

  private static final Map<String, LongAdder> counts = new ConcurrentHashMap<>();

  /// Adds one to the count of an event.
  ///
  /// @param key the name of the event
  public static void count(String key) {
    counts.computeIfAbsent(key, k -> new LongAdder()).increment();
  }

  static void uncount(String key) {
    counts.computeIfAbsent(key, k -> new LongAdder()).decrement();
  }

  /// Gives the counts now.
  ///
  /// @return the count of each event, by name
  public static Map<String, Long> snapshot() {
    var result = new TreeMap<String, Long>();
    counts.forEach((k, v) -> result.put(k, v.sum()));
    return result;
  }

  /// Clears the counts of events. The counts of the bodies that the optimizer refused stay.
  public static void reset() {
    counts.keySet().removeIf(key -> !key.startsWith("body "));
  }

  static String op(Activation f, int pc) {
    var ops = f.body().instructions();
    return pc >= 0 && pc < ops.size() ? ops.get(pc).op().name() : "END";
  }

  /// Gives the reason that a call to this value cannot run without a frame, as far as the callee
  /// decides it.
  ///
  /// @param fn the callee
  /// @param realm the realm of the call
  /// @return the reason, or the state of the optimized code of the callee
  public static String callee(Object fn, RuntimeRealm realm) {
    if (!(fn instanceof Closure c)) return fn == null ? "null" : fn.getClass().getSimpleName();
    if (c.owner != realm) return "foreign";
    if (c.classConstructor) return c.derived ? "derived class" : "class";
    var code = c.code;
    if (code.async() || code.generator()) return "async/generator";
    if (code.parameterBase() < 0) return "not lowered";
    if (code.mapsParameters()) return "mapped arguments";
    return CompiledBody.of(code).state(code);
  }
}
