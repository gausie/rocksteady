package ie.gaus.rocksteady.internal.bytecode;

import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.compiler.Instructions.Op;
import java.util.BitSet;
import java.util.concurrent.atomic.AtomicLong;

/** JVM methods shared by all activations of one code body, including runs in other realms. */
public final class CompiledBody {
  private volatile BaselineCompiler baseline;

  // The string test a callback of this body was judged to be, by CallbackShortcuts. Feedback
  // follows the body even when a loop creates a fresh closure on each visit.
  public record StringTest(String property, String argument) {}

  private volatile int stringSamples;
  private volatile StringTest stringTest;

  public StringTest stringTest() {
    return stringTest;
  }

  public void stringTest(StringTest test) {
    stringTest = test;
  }

  public int stringSamples() {
    return stringSamples;
  }

  /** Counts a sample, up to this many. True for the last one, which decides. */
  public boolean sampleString(int samples) {
    if (stringSamples >= samples) return false;
    synchronized (this) {
      return ++stringSamples == samples;
    }
  }

  // Generic code runs from the first call. Once TierPolicy finds the body hot, or at once in
  // eager mode, the body is compiled again with guards on the types seen so far. Each failed guard
  // removes its speculation; once TierPolicy stops further attempts the body keeps its generic
  // code.
  private volatile OptimizedCode generic, speculative;
  private volatile boolean unoptimizable, settled;
  private int heat, attempts;
  private final BitSet failed = new BitSet();

  // Optimized code can call a body directly if it starts with its parameters in registers.
  // The first register of the parameters (or -1) and the number of parameters, packed so that
  // other threads see both or neither.
  private volatile long direct = Long.MIN_VALUE;

  private long direct(Code code) {
    long packed = direct;
    if (packed != Long.MIN_VALUE) return packed;
    var first = code.instructions().getFirst();
    int base =
        first.op() == Op.LOCALS && !code.usesArguments() && !code.async() && !code.generator()
            ? first.left()
            : -1;
    return direct = ((long) base << 32) | code.params().size();
  }

  public int directBase(Code code) {
    return (int) (direct(code) >> 32);
  }

  public int arity(Code code) {
    return (int) direct(code);
  }

  // The code a frameless call runs: the specialized code, or the generic code once there is
  // nothing left to specialize. Null while calls still warm the body up, which needs frames.
  private volatile OptimizedCode frameless;

  public OptimizedCode frameless() {
    return frameless;
  }

  // The same for a call from the host, which only takes an entry that can return without a
  // frame. Kept apart so the host's test is the one load it was.
  private volatile OptimizedCode host;

  public OptimizedCode host() {
    return host;
  }

  private void publish() {
    var code = speculative;
    if (code == null && settled) code = generic;
    frameless = code != null && code.frameless() ? code : null;
    host = frameless != null && frameless.hostable ? frameless : null;
  }

  /** Whether a call in eager mode would compile something now. */
  public boolean cold() {
    return speculative == null && !settled && !unoptimizable;
  }

  /** Specialized code that is ready to run, without counting a call or compiling anything. */
  public OptimizedCode ready() {
    return speculative;
  }

  public OptimizedCode optimized(Code code, Object[] regs, boolean eager) {
    if (unoptimizable) return null;
    var ready = speculative;
    if (ready != null) return ready;
    if (!settled && (eager || TierPolicy.hot(++heat))) {
      synchronized (this) {
        if (speculative == null && !settled) speculate(code, regs);
        if (speculative != null) return speculative;
      }
    }
    ready = generic;
    if (ready != null) return ready;
    synchronized (this) {
      if (generic == null && !unoptimizable) {
        generic = build(code, 0, new BitSet());
        publish();
      }
      return generic;
    }
  }

  /** Specialized code now, for a long loop in generic code. Null if there is none to be had. */
  public OptimizedCode hot(Code code, Object[] regs) {
    if (unoptimizable || settled) return null;
    synchronized (this) {
      if (speculative == null && !settled) speculate(code, regs);
      return speculative;
    }
  }

  private void speculate(Code code, Object[] regs) {
    try {
      speculating(code, regs);
    } finally {
      publish();
    }
  }

  private void speculating(Code code, Object[] regs) {
    if (!TierPolicy.mayRespeculate(attempts)) {
      settled = true;
      return;
    }
    var wanted = OptimizingCompiler.numericUses(code);
    var sites = OptimizingCompiler.speculable(code, wanted);
    sites.andNot(shifted());
    long params = 0;
    var first = code.instructions().getFirst();
    // The arguments object can store any value in a mapped parameter.
    if (first.op() == Op.LOCALS && !code.mapsParameters())
      for (int k = 0; k < Math.min(64, code.params().size()); k++) {
        int r = first.left() + k;
        if (wanted.get(r) && !failed.get(k) && regs[r] instanceof Double) params |= 1L << k;
      }
    if (!TierPolicy.worthSpeculating(params, sites)) {
      settled = true;
      return;
    }
    attempts++;
    speculative = build(code, params, sites);
    if (speculative == null) settled = true;
  }

  private BitSet shifted() {
    var sites = new BitSet();
    failed.stream().filter(k -> k >= 64).forEach(k -> sites.set(k - 64));
    return sites;
  }

  // Process-wide counts for Realm.diagnostics(), since a body and its code serve every realm. They
  // only move when something is compiled.
  public static final AtomicLong skippedBodies = new AtomicLong(),
      tooLargeBodies = new AtomicLong(),
      tooLargeSpeculations = new AtomicLong(),
      optimizerBuilds = new AtomicLong(),
      optimizerNanos = new AtomicLong(),
      baselineNanos = new AtomicLong();

  private OptimizedCode build(Code code, long params, BitSet sites) {
    if (!TierPolicy.optimizable(code)) {
      unoptimizable = true;
      skippedBodies.incrementAndGet();
      return null;
    }
    long start = System.nanoTime();
    try {
      var built = OptimizedCode.compile(code, params, sites);
      optimizerBuilds.incrementAndGet();
      return built;
    } catch (OptimizingCompiler.TooLarge e) {
      if (params == 0 && sites.isEmpty()) {
        unoptimizable = true;
        tooLargeBodies.incrementAndGet();
      } else tooLargeSpeculations.incrementAndGet();
      return null;
    } finally {
      optimizerNanos.addAndGet(System.nanoTime() - start);
    }
  }

  /** A guard failed. Parameters are sites -1 to -64, instructions are their pc. */
  public synchronized void deoptimized(int site) {
    if (site == Integer.MIN_VALUE) return;
    failed.set(site < 0 ? -1 - site : site + 64);
    speculative = null;
    publish();
  }

  public static BaselineCompiler baseline(Code code) {
    var methods = code.methods();
    var ready = methods.baseline;
    if (ready != null) return ready;
    synchronized (methods) {
      if (methods.baseline == null) {
        long start = System.nanoTime();
        methods.baseline = new BaselineCompiler(code);
        baselineNanos.addAndGet(System.nanoTime() - start);
      }
      return methods.baseline;
    }
  }
}
