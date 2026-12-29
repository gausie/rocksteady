package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;

import ie.gaus.rocksteady.internal.diagnostics.Probes;
import ie.gaus.rocksteady.internal.objects.JsObject;

/**
 * Operations called by optimized code. Each one has exactly the semantics of the matching baseline
 * operation, minus instruction decoding and register traffic.
 */
public final class TierSupport {
  private TierSupport() {}

  public static final Object EMPTY = Values.EMPTY;
  public static final Object UNDEFINED_VALUE = UNDEFINED;

  // A number returned as a double, never the NaN that stands for a value passed aside.
  public static double number(double value) {
    return value == value ? value : Double.NaN;
  }

  public static String typeOf(Object value) {
    return Values.typeOf(value);
  }

  // Not Values.boxedNumber. A merge of its cached box and a new box can crash the C2 escape
  // analysis of JDK 23 to 26 (JDK-8383767) when a native call reads the value. Use
  // Values.boxedNumber again when the minimum JDK is 27 or later.
  public static Double box(double value) {
    return Double.valueOf(value);
  }

  // A parameter of a call that passed its arguments in an array. A missing one is undefined.
  public static Object argument(Object[] args, int index) {
    return index < args.length ? args[index] : UNDEFINED;
  }

  // A boxed number for a call that wants a double, or PASSED for anything else.
  public static boolean strictEquals(Object x, Object y) {
    return Values.strictEqual(x, y);
  }

  // 1 if x == y, 0 if not, or 2 if the comparison must convert an object to a primitive, which can
  // run guest code. Other pairs that need a conversion also give 2, since they are rare.
  public static int looseEquality(Object x, Object y) {
    if (x == null || x == UNDEFINED) return nullish(y) ? 1 : 0;
    if (y == null || y == UNDEFINED) return Values.htmlDda(x) ? 1 : 0;
    if (x instanceof Double a) {
      if (y instanceof Double b) return a.doubleValue() == b.doubleValue() ? 1 : 0;
    } else if (x instanceof JsObject) return y instanceof JsObject ? (x == y ? 1 : 0) : 2;
    if (y instanceof JsObject) return 2;
    if (Values.isString(x) && Values.isString(y) || x instanceof Boolean && y instanceof Boolean)
      return Values.strictEqual(x, y) ? 1 : 0;
    return 2;
  }

  public static boolean looseEquals(Object x, Object y) {
    return Operators.looseEqual(x, y);
  }

  // Whether the value is loosely equal to null.
  public static boolean nullish(Object value) {
    return value == null || value == UNDEFINED || Values.htmlDda(value);
  }

  public static boolean truth(Object value) {
    return Values.truth(value);
  }

  public static boolean truth(double value) {
    return value != 0 && value == value;
  }

  public static double and(double x, double y) {
    return RuntimeRealm.int32(x) & RuntimeRealm.int32(y);
  }

  public static double or(double x, double y) {
    return RuntimeRealm.int32(x) | RuntimeRealm.int32(y);
  }

  public static double xor(double x, double y) {
    return RuntimeRealm.int32(x) ^ RuntimeRealm.int32(y);
  }

  public static double shl(double x, double y) {
    return RuntimeRealm.int32(x) << RuntimeRealm.int32(y);
  }

  public static double sar(double x, double y) {
    return RuntimeRealm.int32(x) >> RuntimeRealm.int32(y);
  }

  public static double shr(double x, double y) {
    return Integer.toUnsignedLong(RuntimeRealm.int32(x) >>> RuntimeRealm.int32(y));
  }

  /// `x % y` for numbers. The JVM remainder is a slow general operation. Most operands in scripts
  /// are integers that are not negative, so this method tries two fast cases first.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the remainder, the same as `x % y` in Java
  public static double remainder(double x, double y) {
    // A dividend from 0 up to the divisor is the result. This also keeps a negative zero.
    if (x >= 0 && x < y) return x;
    long a = (long) x, b = (long) y;
    // Both operands are exact integers above zero. The limit of 2^62 rejects a value that the
    // conversion clamps to the largest long. The exact remainder is then the integer remainder.
    if (a == x && b == y && a > 0 && b > 0 && ((a | b) >>> 62) == 0)
      return ((a | b) >>> 31) == 0 ? (int) a % (int) b : a % b;
    return x % y;
  }

  public static double pow(double x, double y) {
    return Math.pow(x, y);
  }

  public static void uninitialized(String name) {
    throw new GuestException(
        "ReferenceError", "Uninitialized " + name, GuestException.Origin.UNINITIALIZED);
  }

  public static void constant(String name) {
    throw new GuestException("TypeError", "Assignment to constant " + name);
  }

  public static Object environment(Frame f) {
    return f.env;
  }

  public static void leave(Frame f) {
    f.env = f.env.parent;
  }

  public static void exitLoop(Frame f, Object env) {
    f.env = (Environment) env;
  }

  // Without an active handler a return transfers straight to the caller.
  public static void complete(Frame f, Object value) {
    f.result = value;
    f.pc = f.code.instructions().size();
  }

  // Whether the trampoline would let the callee of a call in tail position take this frame's
  // place. A try that is active can need the frame, and so can a constructor.
  public static boolean tailReplaces(Frame f) {
    return !f.constructing && f.active == null;
  }

  // A callee in tail position ran without a frame in place of this one and paid for its return.
  // At the exact level the trampoline takes a step when this frame completes, which baseline
  // does not, so the frame refunds it.
  public static void tailReturned(RuntimeRealm realm, Frame f, Object value) {
    if (realm.exact) Steps.refund(realm, 1);
    complete(f, value);
  }

  public static void finish(Frame f) {
    f.pc = f.code.instructions().size();
  }

  // The activation continues in baseline code. Every live register is already in the frame.
  public static void exit(RuntimeRealm realm, Frame f, int pc) {
    realm.exits++;
    if (realm.probe != null) Probes.exit(realm, f, pc);
    f.opt = null;
    f.pc = pc;
  }

  public static void deoptimize(RuntimeRealm realm, Frame f, int pc, int site) {
    // A resume that finds a register of the wrong type is not a failed guard.
    if (site != Integer.MIN_VALUE) realm.deoptimizations++;
    if (realm.probe != null) Probes.deoptimized(realm, f, pc, site);
    realm.methods(f.code).deoptimized(site);
    f.opt = null;
    f.pc = pc;
  }
}
