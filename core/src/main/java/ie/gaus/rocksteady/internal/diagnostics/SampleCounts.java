package ie.gaus.rocksteady.internal.diagnostics;

import ie.gaus.rocksteady.internal.bytecode.CompiledBody;
import ie.gaus.rocksteady.internal.bytecode.FramelessLines;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/// The counts of the samples of the thread of a realm. The thread of the sampler writes them, and
/// the thread of the realm reads them for a report. This class does not use the JFR API, so that a
/// realm can make a report without the module jdk.jfr.
final class SampleCounts {
  // The names of the classes of baseline and optimized code start with these.
  private static final String PACKAGE = CompiledBody.class.getPackageName();
  private static final String BASELINE = PACKAGE + ".Body", OPTIMIZED = PACKAGE + ".Optimized";

  // A position in a class of optimized code.
  record Line(String owner, int pc) {}

  final LongAdder samples = new LongAdder(), guestSamples = new LongAdder();
  // By the name of the class of the code at the top of the guest stack.
  final Map<String, LongAdder> self = new ConcurrentHashMap<>();
  // By the name of each class of code at a level of the guest stack, once for each sample.
  final Map<String, LongAdder> total = new ConcurrentHashMap<>();
  final Map<Line, LongAdder> lines = new ConcurrentHashMap<>();

  /// Counts one sample. The frames go from the top of the stack.
  ///
  /// @param classes the name of the class of each frame, as JFR gives it
  /// @param methods the name of the method of each frame
  /// @param lines the line of each frame, or a negative number
  void add(String[] classes, String[] methods, int[] lines) {
    samples.increment();
    boolean top = true;
    var seen = new HashSet<String>();
    for (int k = 0; k < classes.length; k++) {
      String owner = generated(classes[k]);
      if (owner == null) continue;
      if (top) {
        guestSamples.increment();
        count(self, owner);
        int pc = pc(owner, methods[k], lines[k]);
        if (pc >= 0)
          this.lines.computeIfAbsent(new Line(owner, pc), x -> new LongAdder()).increment();
        top = false;
      }
      if (seen.add(owner)) count(total, owner);
    }
  }

  private static <K> void count(Map<K, LongAdder> counts, K key) {
    counts.computeIfAbsent(key, x -> new LongAdder()).increment();
  }

  // The name that Class.getName gives for a class of baseline or optimized code, or null for other
  // classes. JFR writes a dot in place of the slash before the suffix of a hidden class.
  static String generated(String name) {
    for (String prefix : new String[] {OPTIMIZED, BASELINE})
      if (name.length() > prefix.length()
          && name.startsWith(prefix)
          && ".+/".indexOf(name.charAt(prefix.length())) >= 0)
        return prefix + "/" + name.substring(prefix.length() + 1);
    return null;
  }

  // The instruction that a frame of a frameless entry runs, or -1. See FramelessLines.
  private static int pc(String owner, String method, int line) {
    if (!FramelessLines.entry(owner, method)) return -1;
    if (line >= 1 && line < FramelessLines.TAIL) return line - 1;
    if (line >= FramelessLines.TAIL && line < FramelessLines.STUB)
      return line - FramelessLines.TAIL;
    return -1;
  }

  /// Tells if a class name is that of baseline code.
  static boolean baseline(String owner) {
    return owner.startsWith(BASELINE + "/");
  }
}
