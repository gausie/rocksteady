package ie.gaus.rocksteady.internal.bytecode;

import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.compiler.Instructions.Op;
import java.util.BitSet;
import java.util.List;

/** JVM methods shared by all activations of one code body, including runs in other realms. */
public final class CompiledBody {
  private volatile BaselineCompiler baseline;

  // Feedback follows the body even when a loop creates a fresh closure on each visit.
  // Save only the unbound form of x => x.method("constant"). The same shape with a variable key
  // was a net loss once ordinary callbacks became cheap, so it takes the ordinary call.
  public record StringTest(String property, String argument) {}

  private volatile int stringSamples;
  private volatile StringTest stringTest;

  public StringTest stringTest() {
    return stringTest;
  }

  public void observeStringTest(Code code) {
    if (stringSamples >= 64) return;
    synchronized (this) {
      if (++stringSamples != 64) return;
    }
    var ops = code.instructions();
    if (ops.size() != 6
        || code.params().size() != 1
        || code.usesArguments()
        || code.async()
        || code.generator()
        || code.legacyForTests()) return;
    var entry = ops.get(0);
    var receiver = ops.get(1);
    var property = ops.get(2);
    var arg = ops.get(3);
    var call = ops.get(4);
    var result = ops.get(5);
    if (entry.op() == Op.LOCALS
        && receiver.op() == Op.MOVE
        && receiver.left() == entry.left()
        && property.op() == Op.PROPERTY
        && property.data() instanceof String method
        && property.left() == receiver.dest()
        && property.right() == 0
        && arg.op() == Op.VALUE
        && arg.data() instanceof String key
        && call.op() == Op.CALL
        && call.left() == property.dest()
        && call.right() == receiver.dest()
        && call.data().equals(List.of(arg.dest()))
        && result.op() == Op.RETURN
        && result.left() == call.dest()) stringTest = new StringTest(method, key);
  }

  // Generic code runs from the first call. After HOT calls, or at once in eager mode, the body
  // is compiled again with guards on the types seen so far. Each failed guard removes its
  // speculation; after SPECULATIONS attempts the body keeps its generic code.
  private static final int HOT = 64, SPECULATIONS = 4;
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
    if (!settled && (eager || ++heat >= HOT)) {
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
    if (attempts >= SPECULATIONS) {
      settled = true;
      return;
    }
    var wanted = OptimizingCompiler.numericUses(code);
    var sites = OptimizingCompiler.speculable(code, wanted);
    sites.andNot(shifted());
    long params = 0;
    var first = code.instructions().getFirst();
    if (first.op() == Op.LOCALS)
      for (int k = 0; k < Math.min(64, code.params().size()); k++) {
        int r = first.left() + k;
        if (wanted.get(r) && !failed.get(k) && regs[r] instanceof Double) params |= 1L << k;
      }
    if (params == 0 && sites.isEmpty()) {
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

  private OptimizedCode build(Code code, long params, BitSet sites) {
    if (code.legacyForTests() || (long) code.registers() * code.instructions().size() > 400_000) {
      unoptimizable = true;
      return null;
    }
    try {
      return OptimizedCode.compile(code, params, sites);
    } catch (OptimizingCompiler.TooLarge e) {
      if (params == 0 && sites.isEmpty()) unoptimizable = true;
      return null;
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
      if (methods.baseline == null) methods.baseline = new BaselineCompiler(code);
      return methods.baseline;
    }
  }
}
