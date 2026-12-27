package ie.gaus.rocksteady.internal.builtins;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.internal.ir.Operator;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.Rope;
import java.math.BigDecimal;
import java.math.BigInteger;

public final class BigInt {
  private BigInt() {}

  // Bound individual results before payload-dependent shifts and exponentiation.
  private static final int MAX_BITS = 1 << 20;

  private static GuestException range() {
    return new GuestException("RangeError", "BigInt outside supported range");
  }

  public static BigInteger parse(String input) {
    String s = input.strip();
    if (s.isEmpty()) return BigInteger.ZERO;
    int base = 10;
    if (s.length() >= 2 && s.charAt(0) == '0') {
      base =
          switch (s.charAt(1)) {
            case 'x', 'X' -> 16;
            case 'o', 'O' -> 8;
            case 'b', 'B' -> 2;
            default -> 10;
          };
      if (base != 10) s = s.substring(2);
    }
    if (s.length() > MAX_BITS) throw range();
    for (int i = 0; i < s.length(); i++) {
      char ch = s.charAt(i);
      if (i == 0 && base == 10 && (ch == '+' || ch == '-')) continue;
      if (ch > 127 || Character.digit(ch, base) < 0)
        throw new GuestException("SyntaxError", "Invalid BigInt digit");
    }
    try {
      return checked(new BigInteger(s, base));
    } catch (NumberFormatException e) {
      throw new GuestException("SyntaxError", "Invalid BigInt");
    }
  }

  public static BigInteger from(Object value, boolean allowNumber) {
    if (value instanceof BigInteger n) return n;
    if (value instanceof Boolean b) return b ? BigInteger.ONE : BigInteger.ZERO;
    if (value instanceof Rope rope) value = rope.toString();
    if (value instanceof String s) return parse(s);
    if (allowNumber && value instanceof Double n) {
      if (!Double.isFinite(n) || n != Math.rint(n)) throw range();
      return new BigDecimal(n).toBigIntegerExact();
    }
    throw new GuestException("TypeError", "Cannot convert to BigInt");
  }

  static BigInteger truncate(double bits, BigInteger n, boolean signed) {
    if (Double.isNaN(bits) || Math.abs(bits) < 1) bits = 0;
    if (bits < 0 || bits > 9007199254740991d) throw range();
    int width = (int) bits;
    if (width == 0) return BigInteger.ZERO;
    if (signed ? n.bitLength() < width : n.signum() >= 0 && n.bitLength() <= width) return n;
    if (width > MAX_BITS) throw range();
    BigInteger modulus = BigInteger.ONE.shiftLeft(width);
    BigInteger value = n.mod(modulus);
    return signed && value.testBit(width - 1) ? value.subtract(modulus) : value;
  }

  // Compare a binary64 operand exactly, including integers above 2^53.
  public static Integer compare(BigInteger n, Object value) {
    if (value == null) return n.signum();
    if (value == Engine.UNDEFINED) return null;
    if (value instanceof Double d) {
      if (d.isNaN()) return null;
      if (d.isInfinite()) return d > 0 ? -1 : 1;
      return new BigDecimal(n).compareTo(new BigDecimal(d));
    }
    try {
      return n.compareTo(from(value, false));
    } catch (GuestException e) {
      if (e.kind() == JsException.Kind.SYNTAX_ERROR) return null;
      throw e;
    }
  }

  private static BigInteger checked(BigInteger n) {
    if (n.bitLength() > MAX_BITS) throw range();
    return n;
  }

  public static Object binary(Operator op, Object x, Object y) {
    if (op == Operator.LESS
        || op == Operator.GREATER
        || op == Operator.LESS_EQUAL
        || op == Operator.GREATER_EQUAL) {
      boolean reverse = !(x instanceof BigInteger);
      Integer cmp = reverse ? compare((BigInteger) y, x) : compare((BigInteger) x, y);
      if (cmp == null) return false;
      int order = reverse ? -cmp : cmp;
      return switch (op) {
        case LESS -> order < 0;
        case GREATER -> order > 0;
        case LESS_EQUAL -> order <= 0;
        default -> order >= 0;
      };
    }
    if (!(x instanceof BigInteger a) || !(y instanceof BigInteger b))
      throw new GuestException("TypeError", "Mixed numeric types");
    return checked(
        switch (op) {
          case ADD -> a.add(b);
          case SUBTRACT -> a.subtract(b);
          case POWER -> {
            if (b.signum() < 0) throw range();
            if (b.signum() == 0) yield BigInteger.ONE;
            if (a.signum() == 0 || a.equals(BigInteger.ONE)) yield a;
            if (a.equals(BigInteger.ONE.negate())) yield b.testBit(0) ? a : BigInteger.ONE;
            if (b.compareTo(BigInteger.valueOf(MAX_BITS / (a.abs().bitLength() - 1))) > 0)
              throw range();
            yield a.pow(b.intValueExact());
          }
          case MULTIPLY -> {
            if ((long) a.bitLength() + b.bitLength() > MAX_BITS + 1) throw range();
            yield a.multiply(b);
          }
          case DIVIDE, REMAINDER -> {
            if (b.signum() == 0) throw range();
            yield op == Operator.DIVIDE ? a.divide(b) : a.remainder(b);
          }
          case AND -> a.and(b);
          case OR -> a.or(b);
          case XOR -> a.xor(b);
          case SHIFT_LEFT, SHIFT_RIGHT -> {
            BigInteger shift = op == Operator.SHIFT_LEFT ? b : b.negate();
            if (a.signum() == 0) yield a;
            if (shift.compareTo(BigInteger.valueOf(-MAX_BITS)) <= 0)
              yield BigInteger.valueOf(a.signum() < 0 ? -1 : 0);
            if (shift.compareTo(BigInteger.valueOf(MAX_BITS - a.bitLength())) > 0) throw range();
            yield a.shiftLeft(shift.intValue());
          }
          default -> throw new GuestException("TypeError", "Unsupported BigInt operator");
        });
  }
}
