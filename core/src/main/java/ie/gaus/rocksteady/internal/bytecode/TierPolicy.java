package ie.gaus.rocksteady.internal.bytecode;

import ie.gaus.rocksteady.internal.ir.Instructions.Code;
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

  /// True when the compilers emit specialised instructions and inline caches. It is the opposite of
  /// GENERIC, so that the code paths that use caches can read the condition without a negation.
  public static final boolean SPECIALIZED = !GENERIC;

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

  // Specialized builds for a body with a split framed entry. Each build of such a body costs
  // several large methods for the JIT. Two builds kept the warm times and cut cold times by up
  // to 7% on Box2D, PdfJS and Acorn.
  static final int SPLIT_SPECULATIONS = 2;

  // Back edges in one run of generic code before it asks for specialized code. A loop that runs
  // this long is worth a compile even if its function did not get many calls.
  static final int LOOP_HANDOVER = 1000;

  // Back edges between baseline's checks for optimized code to enter at a loop header. Each check
  // counts as a call towards HOT. Top-level code checks less often. No record of a measurement
  // of either value exists.
  public static final int SCRIPT_LOOPS = 64, FUNCTION_LOOPS = 16;

  // Bodies above this many registers times instructions stay in baseline. The analysis and each
  // build of the class read the state of each register at each instruction, so the time of a
  // compile grows with this product. Such large bodies need a split framed entry. At this cost,
  // the bodies of the Octane programs took 10 ms to 180 ms to compile. The worst known shape keeps
  // many numbers live across many calls, and the layout builds its class again until it fits. It
  // takes about 1 s at this cost, and 0.3 s at 1 million, which was the limit before the analysis
  // kept its states per block. Box2D, marked, RegExp and Typescript have hot bodies between the
  // two limits.
  static final long MAX_ANALYSIS_COST = 4_000_000;

  // Bodies above this many registers times instructions wait for LARGE_BODY_WARM before they get
  // generic code, and for LARGE_BODY_CALLS before they get specialized code. This was
  // MAX_ANALYSIS_COST before the analysis kept its states per block.
  static final long LARGE_BODY_COST = 1_000_000;

  // Calls and loop checks before a large body gets generic code, instead of WARM or the first loop
  // check. Early in a process the build of such a body takes about 100 ms, and the generic code
  // gains less than that in bodies that spend their time in built-ins. marked gets to 231 calls
  // and loop checks of its token body in the first iteration, and RegExp to 20. Box2D gets to
  // about 520 for its solver body, which needs the generic code before its first iteration ends.
  static final int LARGE_BODY_WARM = 256;

  // Calls and loop checks before a large body gets specialized code, instead of HOT. A specialized
  // build of such a body costs tens of milliseconds and a class of many parts. At HOT, the builds
  // cost RegExp and marked more cold time than the code gained.
  static final int LARGE_BODY_CALLS = 512;

  // The optimizer keeps the abstract state of the registers only at the start of each block, and
  // makes the state of an instruction again from there. A block start at least each this many
  // instructions bounds that work for one instruction. Each extra start costs one stored state of
  // the registers that pass between blocks, which is small.
  static final int STATE_BLOCK = 16;

  // Integers in the states of instructions that the optimizer keeps at one time. A pass that asks
  // for a state that it does not keep makes it again from the start of its block. The layout can
  // build a large class many times, and each build reads all states, so all states of each body
  // under MAX_ANALYSIS_COST fit. That is 16 MB at most.
  static final long STATE_CACHE = MAX_ANALYSIS_COST;

  // Instructions after a property read that the compiler searches for the call that takes the
  // value as its callee. The arguments come between, and most calls have few of them.
  static final int METHOD_READ_SCAN = 32;

  // Instructions before a loose equality that the compiler searches for a literal null operand.
  // In `null == x` only the read of x comes between, and a property read can add one more.
  static final int NULL_LITERAL_SCAN = 4;

  // HotSpot will not JIT a method over 8000 bytes, and such code runs slower interpreted than
  // baseline chunks. Leave room under the limit.
  static final int MAX_METHOD_BYTES = 7900;

  // The size of each range of line numbers in a frameless entry (see FramelessLines). Each
  // instruction that the entry runs has at least one byte of code, so an entry under
  // MAX_METHOD_BYTES has fewer instructions than this. Three ranges and the entry line fit in the
  // 16 bits of a line number.
  static final int LINE_RANGE = 8192;

  // Bytes of code in each part of a framed entry that is too large for one method. The parts
  // come from an estimate of the code of each instruction. In tests, this estimate was up to 900
  // bytes too small, so leave room under MAX_METHOD_BYTES. If a part is too large, each next
  // attempt is a quarter smaller. Below the minimum, the code that each part needs before its
  // first instruction is a large fraction of the part, and the compiler stops.
  static final int PART_BYTES = 6800, MIN_PART_BYTES = 2000;

  // Bytes of code in each method of a frameless entry. The JIT time of a method grows faster than
  // its size. On Esprima, eight entries of 5 to 6 KB took 3.1 s of C2 time, and 48 entries under
  // 1 KB took 0.4 s. One such entry kept a compiler thread busy for most of a second. The compiler
  // splits a larger entry into methods of about this size, which call each other in tail position.
  static final int FRAMELESS_PART_BYTES = 3000;

  // Instructions per baseline method, which keeps each chunk well under the JIT limit.
  static final int BASELINE_CHUNK = 128;

  // Parameters a frameless entry takes as separate JVM arguments. Wider bodies take a frame.
  static final int MAX_FRAMELESS_ARITY = 16;

  // Arguments a host call passes to a frameless entry. More arguments use a frame. Each count gets
  // its own adapted handle on the code.
  public static final int MAX_HOST_ARITY = 8;

  // Arguments up to which a frameless call site calls a built-in itself. A caller without a frame
  // must otherwise build one for each such call. Acorn calls a built-in with 5 arguments about
  // 51,000 times in each iteration. The site collects the arguments in an array of this size.
  static final int SITE_HOST_ARITY = 5;
  // A frameless call site keeps this many callees, like a polymorphic inline cache. At one more
  // callee it does not link again, and it finds the entry of each other callee at each call.
  static final int SITE_TARGETS = 4;
  // Links that a frameless call site makes before it no longer links. Each link makes the JIT
  // discard the compiled code of the callers, so the number stays low. It permits SITE_TARGETS
  // callees and new code for some of them after a failed guard.
  static final int SITE_LINKS = 8;
  // Calls that can link a callee but find nothing to link, before the site no longer links. Most
  // callees that cannot link do not get to the miss, so these calls are unusual.
  static final int SITE_MISSES = 64;

  // Generated classes kept in memory, least recently used first out. The key of a baseline chunk
  // is only its operations, so many bodies share each chunk. A large program such as Typescript
  // or PdfJS builds thousands of optimized bodies, and each realm that loads it again can use
  // them.
  static final int BASELINE_CACHE = 2048, OPTIMIZED_CACHE = 8192;

  // The disk cache keeps one entry per slot and skips keys or classes larger than this.
  static final int DISK_SLOTS = 4096, DISK_ENTRY_BYTES = 65536;

  // Cold paths of a frameless entry that take the same locals share one method, up to about this
  // many bytes of code, because each method costs some hundred bytes of metaspace. The estimate
  // of a cold path is its fixed code and the stores to the frame of each register that it puts
  // there. The limit keeps the method under MAX_METHOD_BYTES while the estimate is more than 38%
  // of the true size. In tests it was 46% to 97%. If a method is too large after all, the
  // compiler builds the class again with a method for each cold path.
  static final int STUB_GROUP_BYTES = 3000, STUB_BYTES = 40, STUB_REGISTER_BYTES = 8;

  // Bytes of code from which a generated method gives its locals values at the start (see
  // LocalDefaults). A smaller method has few stack map frames. HotSpot inlines a hot callee of
  // up to 325 bytes of bytecode, and the stores must not make such an entry too large for it.
  // An A/B run with the stores in each method found Box2D 8% slower.
  static final int LOCAL_DEFAULTS = 1000;

  // Instructions from which the cold paths of a frameless entry share methods. A smaller entry
  // has few cold paths, and the index that each call of one passes makes the entry larger.
  static final int GROUPED_COLD_PATHS = 100;

  // The fewest instructions that a frameless entry runs itself when the whole body is too large
  // for one method. Each smaller attempt halves the count. Below this count, the stubs where the
  // entry hands over take most of its code, and the entry only hands over.
  static final int MIN_FRAMELESS_REGION = 16;

  // The fewest characters in a bracket group that a lookahead of the parser keeps for later
  // lookaheads. A new scan of a shorter group costs less than the map entry. Each lookahead at an
  // outer group scans the inner groups, but a short group can hold little nesting.
  public static final int KEPT_GROUP = 64;

  // The most names in a scope of the register lowering that a linear search finds. A larger scope
  // uses a hash map. Most functions have fewer parameters, vars and lexical bindings than this.
  public static final int SEARCHED_SCOPE = 8;

  // Thresholds above that shape the generated classes. Part of the optimized cache key.
  static final String CODE_KEY =
      LOOP_HANDOVER
          + ","
          + MAX_FRAMELESS_ARITY
          + ","
          + MAX_METHOD_BYTES
          + ","
          + PART_BYTES
          + ","
          + MIN_PART_BYTES
          + ","
          + MIN_FRAMELESS_REGION
          + ","
          + FRAMELESS_PART_BYTES
          + ","
          + STUB_GROUP_BYTES
          + ","
          + STUB_BYTES
          + ","
          + STUB_REGISTER_BYTES
          + ","
          + LOCAL_DEFAULTS
          + ","
          + GROUPED_COLD_PATHS;

  static int smallerPart(int bytes) {
    return Math.max(MIN_PART_BYTES, bytes * 3 / 4);
  }

  static boolean warm(Code code, int calls, boolean loop) {
    if (cost(code) > LARGE_BODY_COST) return calls >= LARGE_BODY_WARM;
    return loop || calls >= WARM;
  }

  static boolean mayRespeculate(int attempts, boolean split) {
    return attempts < speculationLimit(split);
  }

  static int speculationLimit(boolean split) {
    return split ? SPLIT_SPECULATIONS : SPECULATIONS;
  }

  // Specialization needs a parameter or an instruction worth guarding.
  static boolean worthSpeculating(long params, BitSet sites) {
    return params != 0 || !sites.isEmpty();
  }

  static long cost(Code code) {
    return (long) code.registers() * code.instructions().size();
  }

  static boolean optimizable(Code code) {
    return cost(code) <= MAX_ANALYSIS_COST;
  }

  static boolean hot(Code code, int calls) {
    return calls >= (cost(code) > LARGE_BODY_COST ? LARGE_BODY_CALLS : HOT);
  }

  /// The most shapes of call site whose dispatch class the runtime keeps as bytes, to make the
  /// class for the next site of that shape at less cost. A script has some tens of shapes. This
  /// limit stops the growth of the map without bound for a script with many arities.
  static final int DISPATCH_SHAPES = 256;
}
