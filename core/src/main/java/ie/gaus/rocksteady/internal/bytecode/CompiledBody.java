package ie.gaus.rocksteady.internal.bytecode;

import ie.gaus.rocksteady.internal.ir.BodyMethods;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.runtime.HandoverStats;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MutableCallSite;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.BitSet;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.ObjIntConsumer;

/** JVM methods shared by all activations of one code body, including runs in other realms. */
public final class CompiledBody extends BodyMethods {
  /// The methods of a body. The compiler gives each body a CompiledBody, so the cast cannot fail.
  ///
  /// @param code the body
  /// @return its methods
  public static CompiledBody of(Code code) {
    return (CompiledBody) code.methods();
  }

  private volatile BaselineCompiler baseline;

  // Optimized code charges steps for one step counting level, so each level has its own body.
  // This body is for the coarse level and keeps the exact one. Baseline code, the parameter
  // layout and the string test of a callback belong to this body for both levels. This body makes
  // the exact body at once, so that a call guard reads a final field and not a volatile one.
  private final boolean exact;
  private final CompiledBody exactBody;

  public CompiledBody() {
    exact = false;
    exactBody = new CompiledBody(true);
  }

  private CompiledBody(boolean exact) {
    this.exact = exact;
    exactBody = this;
  }

  /// The body that has the optimized code of a step counting level.
  ///
  /// @param exact true for the exact level
  /// @return this body for the coarse level, or the body of the exact level
  public CompiledBody level(boolean exact) {
    return exact ? exactBody : this;
  }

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

  // Baseline runs the first calls, as most bodies run only a few times. Generic code runs from
  // the call that TierPolicy finds warm. Once TierPolicy finds the body hot, or at once in
  // eager mode, the body is compiled again with guards on the types seen so far. Each failed guard
  // removes its speculation; once TierPolicy stops further attempts the body keeps its generic
  // code.
  private volatile OptimizedCode generic, speculative;
  private volatile boolean unoptimizable, settled;
  private int heat, attempts;
  // Null until a guard fails or a speculation starts. Most bodies never speculate, and a program
  // can keep many of them.
  private BitSet failed;
  // The guards that the speculative code can have, in the same form as failed.
  private BitSet guarded;
  // What the earlier builds of this body found about the layout of its entries. Builds for the
  // two levels can change it at the same time, and then one change can disappear. That only costs
  // a build or a measurement more.
  private volatile EntryLayout.LayoutMemo layout = EntryLayout.LayoutMemo.NONE;

  EntryLayout.LayoutMemo layout() {
    return layout;
  }

  void layout(EntryLayout.LayoutMemo memo) {
    layout = memo;
  }

  // The coarse level charges a step for a jump to one of these instructions from the same pc or
  // after it. Thus each mode charges the same jumps.
  private volatile BitSet loopHeads;

  /// The targets of jumps back where the coarse level charges a loop iteration (see LoopHeads).
  ///
  /// @param code the body
  /// @return the targets. Do not change them.
  public BitSet loopHeads(Code code) {
    BitSet ready = loopHeads;
    if (ready != null) return ready;
    return loopHeads = LoopHeads.of(code);
  }

  // Optimized code can call a body directly if it starts with its parameters in registers.
  // The first register of the parameters (or -1) and the number of parameters, packed so that
  // other threads see both or neither.
  private volatile long direct = Long.MIN_VALUE;

  private long direct(Code code) {
    long packed = direct;
    if (packed != Long.MIN_VALUE) return packed;
    int base =
        !code.mapsParameters() && !code.async() && !code.generator() ? code.parameterBase() : -1;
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

  // The same as level(exact).frameless() and level(exact).host(), for call guards and host calls.
  // They read the fields directly, because each call that the JIT must inline into a guard makes
  // it less likely that the JIT inlines other calls. Call guards also keep the same size at each
  // level.
  public OptimizedCode exactFrameless() {
    return exactBody.frameless;
  }

  public OptimizedCode host(boolean exact) {
    return exact ? exactBody.host : host;
  }

  private void publish() {
    var code = speculative;
    if (code == null && settled) code = generic;
    var before = frameless;
    frameless = code != null && code.frameless() ? code : null;
    host = frameless != null && frameless.hostable ? frameless : null;
    if (frameless != before && linked != null) {
      linked.setTarget(UNLINKED);
      MutableCallSite.syncAll(new MutableCallSite[] {linked});
      linked = null;
    }
  }

  // Tells the call sites that linked the frameless code if the body still runs it: its target is
  // LINKED until the body changes its code. This is what a switch point does, but a site can test
  // it in its own code, where the JIT folds the test because the call site is a constant. The
  // body makes it only when a site asks. Thus a body that no site links costs nothing when it
  // changes its code.
  private MutableCallSite linked;

  /** The target of {@link #linked} while the body runs the linked code. */
  static final MethodHandle LINKED = MethodHandles.constant(boolean.class, true);

  private static final MethodHandle UNLINKED = MethodHandles.constant(boolean.class, false);

  /// The call site that tells if this body still runs the frameless code that a site links.
  ///
  /// @param code the frameless code that the site links
  /// @return a call site whose target stays {@link #LINKED} while this body runs that code, or null
  ///   if it does not run it now
  synchronized MutableCallSite linked(OptimizedCode code) {
    if (frameless != code) return null;
    if (linked == null) linked = new MutableCallSite(LINKED);
    return linked;
  }

  // The digest of what the optimizer's cache key says about this body, made once.
  private volatile String digest;

  String digest(Code code, Function<Code, String> content) {
    String ready = digest;
    if (ready != null) return ready;
    try {
      byte[] hash =
          MessageDigest.getInstance("SHA-256")
              .digest(content.apply(code).getBytes(StandardCharsets.UTF_8));
      return digest = HexFormat.of().formatHex(hash);
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  /// Tells if the optimizer refused this body. The refusal is permanent.
  ///
  /// @return true if no call to this body can run without a frame
  public boolean refused() {
    return unoptimizable;
  }

  /// For HandoverStats: what the code of this body gives to a call that has no frame.
  ///
  /// @param code the body
  /// @return the state of the optimized code of the body
  public String state(Code code) {
    if (unoptimizable) return "unoptimizable";
    if (frameless != null) return "frameless";
    var built = speculative != null ? speculative : generic;
    if (built == null) return "uncompiled";
    if (!built.frameless()) return "no frameless entry";
    return speculative == null ? "warming" : "unpublished";
  }

  /// What the tiers decided about a body, for a diagnostic report.
  ///
  /// @param refused true if the optimizer refused the body
  /// @param analysisCost the registers of the body times its instructions
  /// @param maxAnalysisCost the largest cost that the optimizer analyzes
  /// @param attempts the number of specialized builds until now
  /// @param attemptLimit the most specialized builds that the body can have
  /// @param settled true if the body makes no more specialized builds
  /// @param specialized true if the body has specialized code now
  /// @param generic true if the body has generic code
  /// @param failedParameters the parameters whose guards failed
  /// @param failedSites the instructions whose guards failed, by pc
  public record Decisions(
      boolean refused,
      long analysisCost,
      long maxAnalysisCost,
      int attempts,
      int attemptLimit,
      boolean settled,
      boolean specialized,
      boolean generic,
      BitSet failedParameters,
      BitSet failedSites) {}

  /// Reads the decisions of the tiers. This method does not compile or change anything.
  ///
  /// @param code the body, with lowered instructions
  /// @return a copy of the decisions
  public synchronized Decisions decisions(Code code) {
    return new Decisions(
        unoptimizable,
        (long) code.registers() * code.instructions().size(),
        TierPolicy.MAX_ANALYSIS_COST,
        attempts,
        TierPolicy.speculationLimit(layout.split()),
        settled,
        speculative != null,
        generic != null,
        failed == null ? new BitSet() : failed.get(0, 64),
        shifted());
  }

  /// Gives each hidden class of the code that a body has now, with the pc of its first instruction.
  /// This is each chunk of baseline code, and the optimized code of a step counting level, which
  /// starts at pc 0. The diagnostic mode finds the function of a site from its class. This method
  /// does not compile or change anything.
  ///
  /// @param code the body
  /// @param exact true for the exact level
  /// @param each takes a class and the pc of its first instruction
  public static void owners(Code code, boolean exact, ObjIntConsumer<Class<?>> each) {
    var body = of(code);
    var made = body.baseline;
    if (made != null) made.owners(each);
    var level = body.level(exact);
    for (OptimizedCode optimized : new OptimizedCode[] {level.generic, level.speculative})
      if (optimized != null) each.accept(optimized.owner(), 0);
  }

  /// Tells what the optimizer decided about the entries of the code that calls without a frame run
  /// now: the specialized code, else the generic code. This runs the analysis again and emits no
  /// class, so no cache changes.
  ///
  /// @param code the body, with lowered instructions
  /// @return the explanation, or null if the body has no optimized code
  public Explanation explain(Code code) {
    OptimizedCode built;
    long params = 0;
    var sites = new BitSet();
    synchronized (this) {
      if (unoptimizable) return null;
      built = speculative != null ? speculative : generic;
      if (built == null) return null;
      if (built == speculative && guarded != null) {
        long[] words = guarded.get(0, 64).toLongArray();
        params = words.length == 0 ? 0 : words[0];
        guarded.stream().filter(k -> k >= 64).forEach(k -> sites.set(k - 64));
      }
    }
    return OptimizingCompiler.explain(code, params, sites, exact, built);
  }

  /// Gives the hidden class of the specialized code, which a failed guard removes.
  ///
  /// @return the class, or null if the body has no specialized code
  public Class<?> speculativeOwner() {
    var code = speculative;
    return code == null ? null : code.owner();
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
    return optimized(code, regs, eager, false);
  }

  /// The same for a loop in baseline, which makes the body warm at once.
  ///
  /// @param code the body
  /// @param regs the registers of the frame, for speculation
  /// @param eager true in eager mode
  /// @return the optimized code, or null
  public OptimizedCode looped(Code code, Object[] regs, boolean eager) {
    return optimized(code, regs, eager, true);
  }

  private OptimizedCode optimized(Code code, Object[] regs, boolean eager, boolean loop) {
    if (unoptimizable) return null;
    var ready = speculative;
    if (ready != null) return ready;
    if (!settled) {
      int calls = eager ? heat : ++heat;
      if (eager || TierPolicy.hot(code, calls)) {
        synchronized (this) {
          if (speculative == null && !settled) speculate(code, regs);
          if (speculative != null) return speculative;
        }
      } else if (generic == null && !TierPolicy.warm(code, calls, loop)) return null;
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
    if (!TierPolicy.mayRespeculate(attempts, layout.split())) {
      settled = true;
      return;
    }
    var wanted = OptimizingCompiler.numericUses(code);
    var sites = OptimizingCompiler.speculable(code, wanted);
    sites.andNot(shifted());
    long params = 0;
    int base = code.parameterBase();
    // The arguments object can store any value in a mapped parameter.
    if (base >= 0 && !code.mapsParameters())
      for (int k = 0; k < Math.min(64, code.params().size()); k++) {
        int r = base + k;
        if (wanted.get(r) && !(failed != null && failed.get(k)) && regs[r] instanceof Double)
          params |= 1L << k;
      }
    if (!TierPolicy.worthSpeculating(params, sites)) {
      settled = true;
      return;
    }
    attempts++;
    speculative = build(code, params, sites);
    if (speculative == null) settled = true;
    var guards = BitSet.valueOf(new long[] {params});
    sites.stream().forEach(pc -> guards.set(pc + 64));
    guarded = guards;
  }

  private BitSet shifted() {
    var sites = new BitSet();
    if (failed != null) failed.stream().filter(k -> k >= 64).forEach(k -> sites.set(k - 64));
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
      if (HandoverStats.ON) HandoverStats.count("body skipped: " + describe(code));
      return null;
    }
    long start = System.nanoTime();
    try {
      var built = OptimizedCode.compile(code, params, sites, exact);
      built.exact = exact;
      optimizerBuilds.incrementAndGet();
      return built;
    } catch (EntryLayout.TooLarge e) {
      if (params == 0 && sites.isEmpty()) {
        unoptimizable = true;
        tooLargeBodies.incrementAndGet();
        if (HandoverStats.ON) HandoverStats.count("body too large: " + describe(code));
      } else tooLargeSpeculations.incrementAndGet();
      return null;
    } finally {
      optimizerNanos.addAndGet(System.nanoTime() - start);
    }
  }

  static String describe(Code code) {
    String text = code.span() == null ? "?" : code.span().text().replaceAll("\\s+", " ");
    return text.substring(0, Math.min(60, text.length()))
        + " "
        + code.registers()
        + " registers, "
        + code.instructions().size()
        + " instructions";
  }

  /// A guard failed. The current code continues to run if it does not have the guard. Then an
  /// activation of earlier code failed it, and a new build would not change the code.
  ///
  /// @param site -1 to -64 for a parameter, the pc for an instruction, or Integer.MIN_VALUE for a
  ///   register at a resume that is not the type that the code expects
  public synchronized void deoptimized(int site) {
    if (site == Integer.MIN_VALUE) return;
    int k = site < 0 ? -1 - site : site + 64;
    if (failed == null) failed = new BitSet();
    failed.set(k);
    if (guarded == null || !guarded.get(k)) return;
    // No body takes this code again, because its key has the guard that failed.
    OptimizingCompiler.release(speculative);
    speculative = null;
    publish();
  }

  public static BaselineCompiler baseline(Code code) {
    var methods = of(code);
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
