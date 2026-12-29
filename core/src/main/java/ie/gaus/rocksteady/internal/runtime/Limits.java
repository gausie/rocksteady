package ie.gaus.rocksteady.internal.runtime;

/**
 * Limits that keep guest code from exhausting the JVM or the host, each failing cleanly before the
 * resource it protects is exhausted. Limits local to one parser or built-in decision stay with it.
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
  // activation of a body with a split framed entry counts twice, as it takes two JVM frames. Each
  // part of a frameless entry that an activation goes on to counts once more.
  static final int JVM_NESTING = 96;

  // The smallest thread stack that the engine supports is 512 KB. About 390 KB of it is free for
  // guest code. An optimized activation takes about 0.9 KB of JVM stack. Each level of callbacks
  // takes about 5 KB more for the built-in, the boundary and the method handles. These measured
  // numbers set the three limits below.

  // Optimized activations that one level of callbacks can nest on the JVM stack. Deeper calls go
  // through the trampoline. This keeps a level at about 20 KB, and it is deep enough that the
  // helper functions of a callback still run without a frame.
  static final int CALLBACK_NESTING = 16;

  // Levels of callbacks that the realm runs without a probe of the JVM stack. The top trampoline
  // with JVM_NESTING activations and three levels take about 150 KB, which fits in the smallest
  // stack. Normal code seldom goes deeper, so it pays only for one comparison.
  static final int CHECKED_CALLBACKS = 4;

  // Free JVM stack that a deeper level of callbacks must find before it starts. Without it, the
  // next call throws a RangeError. The space holds a full level, a catch, a compilation and the
  // first link of call sites. Thus the JVM does not exhaust its stack in a class initializer or a
  // bootstrap method, where the error would break that class or call site for all realms.
  static final int STACK_HEADROOM = 128 * 1024;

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
  // and a test. A coarse realm with no budget and no predicate does not count, and tests at each
  // coarse step. Short enough that an interrupt lands promptly, long enough that refilling the
  // slice costs nothing measurable. The documentation promises a stop within this number of
  // coarse steps.
  static final int STEP_SLICE = 8192;

  // Levels of groups and classes in a regular expression. Compilation recurses once for each
  // level, and a deeper pattern throws a RangeError. The large stack of a separate thread holds
  // this many levels with much room.
  public static final int REGEXP_NESTING = 4096;

  // Levels of groups and classes that a regular expression can have and still compile on the
  // thread of the realm, if that thread has Limits.STACK_HEADROOM free. A level takes up to about
  // 4 KB of stack, so this many take half the headroom.
  public static final int REGEXP_SHALLOW = 16;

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

  // Elements that a built-in keeps in the dense part of an array when it moves them at once. A
  // JVM array cannot be much longer than this, and an ArrayMap keeps its dense part below it too.
  public static final int MAX_DENSE_ELEMENTS = Integer.MAX_VALUE - 8;

  // Time between two samples of the diagnostic mode by default, in milliseconds. JFR samples Java
  // threads each 10 or 20 milliseconds in its own configurations. At this period, a run of one
  // second gives 100 samples, and the sampler uses almost no time.
  public static final int DIAGNOSTIC_PERIOD_MILLIS = 10;

  // Functions in a diagnostic report by default. Most of the time of a program is in a small
  // number of functions, and a person reads this many in one view.
  public static final int DIAGNOSTIC_FUNCTIONS = 25;

  // Different findings that the diagnostic mode of a realm keeps. Each finding is a position, a
  // kind and a reason. A large program has some hundreds. Past this number, the realm continues to
  // count the findings that it has and ignores new findings. Thus a script cannot fill the memory.
  public static final int DIAGNOSTIC_FINDINGS = 4096;

  // Scripts and modules that the diagnostic mode of a realm keeps, with their IDs. A host that
  // runs a new command for each input can run a very large number of them. Past this number, a
  // report gives the ID of a stack trace without an origin to the code of new scripts.
  public static final int DIAGNOSTIC_SOURCES = 1024;

  // Shapes that the diagnostic mode keeps for one key at one property site. A site keeps
  // CachePolicy.SITE_ENTRIES shapes, so this number shows that a site has many more. A larger
  // number tells a person nothing more.
  public static final int DIAGNOSTIC_SHAPES = 64;

  // Positions with the most samples that a diagnostic report gives for each function. Most of the
  // time of a function is in one loop, which has few positions.
  public static final int DIAGNOSTIC_LINES = 5;
}
