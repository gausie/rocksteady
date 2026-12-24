package ie.gaus.rocksteady.internal.bytecode;

import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import java.util.BitSet;

/**
 * When and whether a body is compiled, and how big the caches of compiled code may grow. The state
 * these decisions read stays in {@link CompiledBody}; this class only holds the thresholds and the
 * tests on them.
 *
 * <p>The values in {@link #CODE_KEY} change the generated classes and are part of the optimized
 * cache key. A new value that changes them must join it, or the {@code optimized/} version in
 * {@link OptimizingCompiler} must be bumped, or the disk cache will serve classes built under the
 * old value.
 */
public final class TierPolicy {
  private TierPolicy() {}

  /**
   * Set by {@code -Drocksteady.generic}: the script compiler emits no specialised instructions and
   * neither code generator uses inline caches, so tests can check the general paths alone.
   */
  public static final boolean GENERIC = Boolean.getBoolean("rocksteady.generic");

  // Calls before a body is compiled again with guards on the types it has seen: enough samples
  // for stable types, few enough that short scripts benefit. Eager mode does it on the first call.
  static final int HOT = 64;

  // Calls that run in baseline before the body gets generic optimized code. Most bodies run only
  // once or twice, so the optimizer does not build code for them. A loop in baseline that gets to
  // a check (see SCRIPT_LOOPS and FUNCTION_LOOPS) makes its body warm at once.
  static final int WARM = 4;

  // Specialized builds per body. Each failed guard drops its speculation and costs a rebuild, so
  // this bounds the recompiles of code whose types never settle.
  static final int SPECULATIONS = 4;

  // Back edges in one run of generic code before it asks for specialized code: a loop that runs
  // this long is worth a compile even if its function was never called often.
  static final int LOOP_HANDOVER = 1000;

  // Back edges between baseline's checks for optimized code to enter at a loop header. Each check
  // counts as a call towards HOT. Top-level code checks less often; no measurement of either
  // value was recorded.
  public static final int SCRIPT_LOOPS = 64, FUNCTION_LOOPS = 16;

  // Bodies above this many registers times instructions stay in baseline: the analysis grows
  // with both and would cost more than the code saves.
  static final long MAX_ANALYSIS_COST = 400_000;

  // HotSpot will not JIT a method over 8000 bytes, and such code runs slower interpreted than
  // baseline chunks. Leave room under the limit.
  static final int MAX_METHOD_BYTES = 7900;

  // Instructions per baseline method, which keeps each chunk well under the JIT limit.
  static final int BASELINE_CHUNK = 128;

  // Parameters a frameless entry takes as separate JVM arguments. Wider bodies take a frame.
  static final int MAX_FRAMELESS_ARITY = 16;

  // Arguments a host call passes to a frameless entry; more go through a frame. Each count gets
  // its own adapted handle on the code.
  public static final int MAX_HOST_ARITY = 8;

  // Arguments up to which a frameless call site calls a built-in itself. A caller without a frame
  // must otherwise build one for each such call. Acorn calls a built-in with 5 arguments about
  // 51,000 times in each iteration. The site collects the arguments in an array of this size.
  static final int SITE_HOST_ARITY = 5;
  // A frameless call site keeps this many callees, like a polymorphic inline cache. At one more
  // callee it stops linking, and it finds the entry of each other callee at each call.
  static final int SITE_TARGETS = 4;
  // Links a frameless call site makes before it stops linking. Each link makes the JIT discard
  // the compiled code of the callers, so the number stays low. It permits SITE_TARGETS callees
  // and new code for some of them after a failed guard.
  static final int SITE_LINKS = 8;
  // Calls that can link a callee but find nothing to link, before the site stops linking. Most
  // callees that cannot link do not get to the miss, so these calls are unusual.
  static final int SITE_MISSES = 64;

  // Generated classes kept in memory, least recently used first out. Baseline chunks are keyed
  // only by their operations and are shared widely. A large program such as Typescript or PdfJS
  // builds thousands of optimized bodies, and each realm that loads it again can use them.
  static final int BASELINE_CACHE = 2048, OPTIMIZED_CACHE = 8192;

  // The disk cache keeps one entry per slot and skips keys or classes larger than this.
  static final int DISK_SLOTS = 4096, DISK_ENTRY_BYTES = 65536;

  // Thresholds above that shape the generated classes. Part of the optimized cache key.
  static final String CODE_KEY = LOOP_HANDOVER + "," + MAX_FRAMELESS_ARITY + "," + MAX_METHOD_BYTES;

  static boolean warm(int calls) {
    return calls >= WARM;
  }

  static boolean hot(int calls) {
    return calls >= HOT;
  }

  static boolean mayRespeculate(int attempts) {
    return attempts < SPECULATIONS;
  }

  // Specialization needs a parameter or an instruction worth guarding.
  static boolean worthSpeculating(long params, BitSet sites) {
    return params != 0 || !sites.isEmpty();
  }

  static boolean optimizable(Code code) {
    return (long) code.registers() * code.instructions().size() <= MAX_ANALYSIS_COST;
  }
}
