package ie.gaus.rocksteady.internal.bytecode;

/// The line numbers in the frameless entries of the generated classes. A stack walk reads the line
/// of each JVM frame, so it gets the position of each call without a frame from the JVM stack. Then
/// the call does not store its position.
///
/// The code of instruction `pc` has the line `pc + 1`, which is the pc of the activation while the
/// instruction runs. Other ranges mark the frames that are not an activation of their own.
public final class FramelessLines {
  private FramelessLines() {}

  static final int RANGE = TierPolicy.LINE_RANGE;

  /// The first line of the range for a call in tail position. The callee takes the place of the
  /// caller on the guest stack, but the JVM frame of the caller stays.
  public static final int TAIL = RANGE;

  /// The first line of the range for a call of a cold path. A cold path builds the frame first, so
  /// the frame holds the position of the activation.
  public static final int STUB = 2 * RANGE;

  /// The line of the code before the first instruction. The step of the call, which the callee
  /// takes, can stop there. Then the call is not on the guest stack yet.
  public static final int ENTRY = 3 * RANGE + 1;

  /// The line of a call from one part of a frameless entry to a later part. The later part holds
  /// the position of the activation, so a stack walk does not count the earlier part.
  public static final int PART = ENTRY + 1;

  /// The prefix of the names of the generated optimized classes.
  public static final String CLASS_PREFIX = BytecodeLinkage.class.getPackageName() + ".Optimized/";

  /// Tells if a method is a frameless entry of a generated class.
  ///
  /// @param className the binary name of the class of the method
  /// @param method the name of the method
  /// @return true for `call` and `callTyped` of an optimized class, and for their parts
  public static boolean entry(String className, String method) {
    return (method.equals(FramelessEmitter.FRAMELESS_NAME)
            || method.equals(FramelessEmitter.TYPED_NAME)
            || method.startsWith(FramelessEmitter.FRAMELESS_NAME + FramelessEmitter.PART_MARK)
            || method.startsWith(FramelessEmitter.TYPED_NAME + FramelessEmitter.PART_MARK))
        && className.startsWith(CLASS_PREFIX);
  }

  // Whether a body has few enough instructions for the ranges.
  static boolean fits(int instructions) {
    return instructions + 1 < RANGE;
  }
}
