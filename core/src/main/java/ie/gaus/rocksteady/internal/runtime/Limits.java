package ie.gaus.rocksteady.internal.runtime;

/**
 * Limits that keep guest code from exhausting the JVM or the host, each failing cleanly before the
 * resource it protects runs out. Limits local to one parser or built-in decision stay with it.
 */
public final class Limits {
  private Limits() {}

  // Guest frames one trampoline will run, and separately the closures guest code may have running
  // through built-ins, accessors and other calls the engine makes for it, each of which nests on
  // the JVM stack. Past either the next call throws a RangeError. Every path that calls without a
  // frame checks it too.
  static final int GUEST_DEPTH = 4096;

  // Optimized activations calling each other on the JVM stack. Each takes far more native stack
  // than a guest frame on the trampoline, so deeper calls go through the trampoline instead. An
  // activation of a body with a split framed entry counts twice, as it takes two JVM frames.
  static final int JVM_NESTING = 96;

  // Host calls into the realm nested inside guest calls. Each one is a fresh trampoline on the
  // same JVM stack. Past this the realm is cancelled.
  static final int HOST_NESTING = 48;

  // Nested super() calls into closures, each of which recurses on the JVM stack. Past this the
  // next one throws a RangeError.
  static final int SUPER_DEPTH = 128;

  // Frames in a captured guest stack or an error's stack text. Deeper frames are dropped.
  static final int STACK_FRAMES = 32;

  // Steps between polls of a host interrupt predicate. At the coarse level, also the steps
  // between tests for a thread interrupt or a retired realm, so a coarse step is a subtraction
  // and a test. Short enough that an interrupt lands promptly, long enough that refilling the
  // slice costs nothing measurable. The documentation promises a stop within this number of
  // coarse steps.
  static final int STEP_SLICE = 8192;

  // Compiled regular expressions that a realm keeps for reuse. A literal in a loop or a function
  // makes a new RegExp object at each evaluation, and a cache of this size holds the patterns of
  // large programs. The least recently used pattern goes first.
  public static final int REGEXP_PROGRAMS = 256;

  // Steps a realm can take when the host does not set a budget. No script gets near this
  // number, so the realm has no budget, but the coarse level still looks for a stop at each loop
  // iteration and call. A budget is a decision of the host, because a good value depends on the
  // step counting level and on the scripts.
  public static final long DEFAULT_BUDGET = Long.MAX_VALUE;

  // Longest string built-ins will produce, in UTF-16 units. They throw a RangeError instead of
  // running the JVM out of memory.
  public static final int MAX_STRING = 16_777_216;

  // Largest ArrayBuffer, SharedArrayBuffer or typed array, in bytes. Emscripten programs such as
  // Octane's zlib allocate their 128 MiB heap as one buffer. Larger requests throw a RangeError.
  // Twice this value must still fit in an int.
  public static final int MAX_BUFFER = 256 * 1024 * 1024;

  // Shortest result of `+` that is a rope, in UTF-16 units. A shorter result is a String, because
  // a copy of a short string costs less than a rope and its later flat copy. A loop that appends
  // to a longer string then copies each character a small number of times, not at each step.
  public static final int ROPE_LENGTH = 64;

  // Nesting JSON.parse and JSON.stringify accept, which recurse on the JVM stack.
  public static final int JSON_DEPTH = 256;

  // Arguments that apply and Reflect.apply take from an array-like. A longer list gives a
  // RangeError, so that a large length cannot make an array that fills the memory.
  public static final int MAX_APPLY_ARGUMENTS = 65536;
}
