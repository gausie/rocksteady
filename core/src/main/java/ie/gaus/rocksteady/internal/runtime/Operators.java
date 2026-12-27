package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.boxedNumber;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.primitive;

import ie.gaus.rocksteady.internal.builtins.BigInt;
import ie.gaus.rocksteady.internal.ir.Operator;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.Symbol;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import java.math.BigInteger;
import java.util.Objects;
import java.util.function.DoubleBinaryOperator;

/// The binary operators on any values. Optimized code calls the method of its operator, so it does
/// not select the operator again on each run. Each method first does the case of two numbers, which
/// needs no conversion.
public final class Operators {
  private Operators() {}

  /// The given operator, for code that keeps the operator.
  ///
  /// @param op the operator
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object binary(Operator op, Object x, Object y) {
    return switch (op) {
      case ADD -> add(x, y);
      case SUBTRACT -> subtract(x, y);
      case MULTIPLY -> multiply(x, y);
      case DIVIDE -> divide(x, y);
      case REMAINDER -> remainder(x, y);
      case POWER -> power(x, y);
      case AND -> and(x, y);
      case OR -> or(x, y);
      case XOR -> xor(x, y);
      case SHIFT_LEFT -> shiftLeft(x, y);
      case SHIFT_RIGHT -> shiftRight(x, y);
      case SHIFT_RIGHT_UNSIGNED -> shiftRightUnsigned(x, y);
      case LESS -> less(x, y);
      case LESS_EQUAL -> lessEqual(x, y);
      case GREATER -> greater(x, y);
      case GREATER_EQUAL -> greaterEqual(x, y);
      case LOOSE_EQUALS -> looseEquals(x, y);
      case LOOSE_NOT_EQUALS -> looseNotEquals(x, y);
      case STRICT_EQUALS -> strictEquals(x, y);
      case STRICT_NOT_EQUALS -> strictNotEquals(x, y);
      case IN -> in(x, y);
      case INSTANCEOF -> instanceOf(x, y);
      default -> throw new AssertionError(op);
    };
  }

  /// `x + y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object add(Object x, Object y) {
    if (x instanceof Double a && y instanceof Double b) return boxedNumber(a + b);
    // Addition first obtains both primitives.
    if (x instanceof JsObject o) x = primitive(o, "default");
    if (y instanceof JsObject o) y = primitive(o, "default");
    if (x instanceof String || y instanceof String || x instanceof Rope || y instanceof Rope)
      return Rope.concat(stringOperand(x), stringOperand(y));
    if (x instanceof BigInteger || y instanceof BigInteger)
      return BigInt.binary(Operator.ADD, x, y);
    return boxedNumber(number(x) + number(y));
  }

  // A rope stays a rope, so that a loop that appends to it does not copy it.
  private static Object stringOperand(Object value) {
    return value instanceof String || value instanceof Rope ? value : Values.string(value);
  }

  /// `x - y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object subtract(Object x, Object y) {
    if (x instanceof Double a && y instanceof Double b) return boxedNumber(a - b);
    return numeric(Operator.SUBTRACT, x, y, (a, b) -> a - b);
  }

  /// `x * y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object multiply(Object x, Object y) {
    if (x instanceof Double a && y instanceof Double b) return boxedNumber(a * b);
    return numeric(Operator.MULTIPLY, x, y, (a, b) -> a * b);
  }

  /// `x / y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object divide(Object x, Object y) {
    if (x instanceof Double a && y instanceof Double b) return boxedNumber(a / b);
    return numeric(Operator.DIVIDE, x, y, (a, b) -> a / b);
  }

  /// `x % y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object remainder(Object x, Object y) {
    if (x instanceof Double a && y instanceof Double b)
      return boxedNumber(TierSupport.remainder(a, b));
    return numeric(Operator.REMAINDER, x, y, TierSupport::remainder);
  }

  /// `x ** y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object power(Object x, Object y) {
    if (x instanceof Double a && y instanceof Double b) return boxedNumber(Math.pow(a, b));
    return numeric(Operator.POWER, x, y, Math::pow);
  }

  /// `x & y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object and(Object x, Object y) {
    if (x instanceof Double a && y instanceof Double b)
      return boxedNumber(RuntimeRealm.int32(a) & RuntimeRealm.int32(b));
    return numeric(Operator.AND, x, y, (a, b) -> RuntimeRealm.int32(a) & RuntimeRealm.int32(b));
  }

  /// `x | y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object or(Object x, Object y) {
    if (x instanceof Double a && y instanceof Double b)
      return boxedNumber(RuntimeRealm.int32(a) | RuntimeRealm.int32(b));
    return numeric(Operator.OR, x, y, (a, b) -> RuntimeRealm.int32(a) | RuntimeRealm.int32(b));
  }

  /// `x ^ y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object xor(Object x, Object y) {
    if (x instanceof Double a && y instanceof Double b)
      return boxedNumber(RuntimeRealm.int32(a) ^ RuntimeRealm.int32(b));
    return numeric(Operator.XOR, x, y, (a, b) -> RuntimeRealm.int32(a) ^ RuntimeRealm.int32(b));
  }

  /// `x << y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object shiftLeft(Object x, Object y) {
    if (x instanceof Double a && y instanceof Double b)
      return boxedNumber(RuntimeRealm.int32(a) << RuntimeRealm.int32(b));
    return numeric(
        Operator.SHIFT_LEFT, x, y, (a, b) -> RuntimeRealm.int32(a) << RuntimeRealm.int32(b));
  }

  /// `x >> y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object shiftRight(Object x, Object y) {
    if (x instanceof Double a && y instanceof Double b)
      return boxedNumber(RuntimeRealm.int32(a) >> RuntimeRealm.int32(b));
    return numeric(
        Operator.SHIFT_RIGHT, x, y, (a, b) -> RuntimeRealm.int32(a) >> RuntimeRealm.int32(b));
  }

  /// `x >>> y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object shiftRightUnsigned(Object x, Object y) {
    if (x instanceof Double a && y instanceof Double b) return boxedNumber(unsigned(a, b));
    return numeric(Operator.SHIFT_RIGHT_UNSIGNED, x, y, Operators::unsigned);
  }

  private static double unsigned(double a, double b) {
    return Integer.toUnsignedLong(RuntimeRealm.int32(a) >>> RuntimeRealm.int32(b));
  }

  // Arithmetic converts the left operand to a numeric value before it converts the right one.
  private static Object numeric(Operator op, Object x, Object y, DoubleBinaryOperator numbers) {
    if (x instanceof JsObject o) x = primitive(o, "number");
    if (x instanceof Symbol)
      throw new GuestException("TypeError", "Cannot implicitly convert symbol to number");
    if (y instanceof JsObject o) y = primitive(o, "number");
    if (x instanceof BigInteger || y instanceof BigInteger) return BigInt.binary(op, x, y);
    double a = number(x);
    return boxedNumber(numbers.applyAsDouble(a, number(y)));
  }

  /// `x < y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object less(Object x, Object y) {
    if (x instanceof Double a && y instanceof Double b) return a < b;
    return relational(Operator.LESS, x, y);
  }

  /// `x <= y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object lessEqual(Object x, Object y) {
    if (x instanceof Double a && y instanceof Double b) return a <= b;
    return relational(Operator.LESS_EQUAL, x, y);
  }

  /// `x > y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object greater(Object x, Object y) {
    if (x instanceof Double a && y instanceof Double b) return a > b;
    return relational(Operator.GREATER, x, y);
  }

  /// `x >= y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object greaterEqual(Object x, Object y) {
    if (x instanceof Double a && y instanceof Double b) return a >= b;
    return relational(Operator.GREATER_EQUAL, x, y);
  }

  // Relational operators first obtain both primitives. Two strings compare by code units.
  private static Object relational(Operator op, Object x, Object y) {
    if (x instanceof JsObject o) x = primitive(o, "number");
    if (y instanceof JsObject o) y = primitive(o, "number");
    if (x instanceof BigInteger || y instanceof BigInteger) return BigInt.binary(op, x, y);
    double a, b;
    if (Values.isString(x) && Values.isString(y)) {
      a = x.toString().compareTo(y.toString());
      b = 0;
    } else {
      a = number(x);
      b = number(y);
    }
    return switch (op) {
      case LESS -> a < b;
      case LESS_EQUAL -> a <= b;
      case GREATER -> a > b;
      default -> a >= b;
    };
  }

  /// `x == y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object looseEquals(Object x, Object y) {
    if (x instanceof Double a && y instanceof Double b) return a.doubleValue() == b.doubleValue();
    return looseEqual(x, y);
  }

  /// `x != y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object looseNotEquals(Object x, Object y) {
    if (x instanceof Double a && y instanceof Double b) return a.doubleValue() != b.doubleValue();
    return !looseEqual(x, y);
  }

  static boolean looseEqual(Object x, Object y) {
    if (x == null || x == UNDEFINED) return y == null || y == UNDEFINED || Values.htmlDda(y);
    if (y == null || y == UNDEFINED) return Values.htmlDda(x);
    if (x instanceof JsObject a) {
      if (y instanceof JsObject) return x == y;
      return looseEqual(primitive(a, "default"), y);
    }
    if (y instanceof JsObject b) return looseEqual(x, primitive(b, "default"));
    if (x instanceof Symbol || y instanceof Symbol) return x == y;
    if (x instanceof BigInteger a) return Objects.equals(BigInt.compare(a, y), 0);
    if (y instanceof BigInteger b) return Objects.equals(BigInt.compare(b, x), 0);
    if (x instanceof Boolean
        || y instanceof Boolean
        || Values.isString(x) && y instanceof Double
        || Values.isString(y) && x instanceof Double) return number(x) == number(y);
    return Values.strictEqual(x, y);
  }

  /// `x === y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object strictEquals(Object x, Object y) {
    return Values.strictEqual(x, y);
  }

  /// `x !== y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object strictNotEquals(Object x, Object y) {
    return !Values.strictEqual(x, y);
  }

  /// `x in y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object in(Object x, Object y) {
    Object key = Values.propertyKey(x);
    if (y instanceof GuestException)
      return key.equals("name") || key.equals("message") || key.equals("constructor");
    if (!(y instanceof JsObject target)) throw new GuestException("TypeError", "Expected object");
    return target.has(key);
  }

  /// `x instanceof y`.
  ///
  /// @param x the left operand
  /// @param y the right operand
  /// @return the result
  public static Object instanceOf(Object x, Object y) {
    if (y instanceof Closure c && Values.defaultHasInstance(c)) return Values.closureInstance(c, x);
    if (y instanceof JsObject rhs) {
      Object method = rhs.owner.read(rhs, rhs.owner.hasInstanceKey);
      if (method != null && method != UNDEFINED && method != rhs.owner.defaultHasInstance)
        return Values.truth(rhs.owner.invokeCallback(method, rhs, x));
    }
    return Values.ordinaryHasInstance(y, x);
  }
}
