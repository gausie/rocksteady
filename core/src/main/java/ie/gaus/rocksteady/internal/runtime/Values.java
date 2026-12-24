package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.Engine.display;

import ie.gaus.rocksteady.internal.builtins.BigInt;
import ie.gaus.rocksteady.internal.builtins.JsProxy;
import ie.gaus.rocksteady.internal.builtins.JsString;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.Symbol;
import ie.gaus.rocksteady.internal.runtime.Errors.ErrorConstructor;
import ie.gaus.rocksteady.internal.runtime.Functions.Bound;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.Functions.NativeBody;
import java.math.BigInteger;
import java.util.*;

public final class Values {
  public static final Object EMPTY = new Object();
  public static final Object[] NO_ARGUMENTS = {};

  public static Object arg(Object[] args, int index) {
    return index < args.length ? args[index] : UNDEFINED;
  }

  public static int integer(Object value) {
    double n = number(value);
    return Double.isNaN(n) ? 0 : (int) n;
  }

  public static long relative(Object value, long size) {
    long index = (long) number(value);
    return index < 0 ? Math.max(0, size + index) : Math.min(size, index);
  }

  public static int relative(Object value, int size) {
    int index = integer(value);
    return index < 0 ? Math.max(0, size + index) : Math.min(size, index);
  }

  public static String characters(Object[] args, boolean points) {
    var result = new StringBuilder(args.length);
    for (Object input : args) {
      double n = number(input);
      if (points) {
        if (n != (int) n || !Character.isValidCodePoint((int) n))
          throw new GuestException("RangeError", "Invalid code point");
        result.appendCodePoint((int) n);
      } else result.append((char) (int) (n % 65536));
    }
    return result.toString();
  }

  static String functionName(Object key) {
    if (key instanceof Symbol sym)
      return sym.description == null ? "" : "[" + sym.description + "]";
    return String.valueOf(key);
  }

  public static Object propertyKey(Object value) {
    if (value instanceof JsObject o) value = primitive(o, "string");
    return value instanceof Symbol ? value : display(value);
  }

  public static Object primitive(JsObject obj, boolean stringFirst) {
    return primitive(obj, stringFirst ? "string" : "number");
  }

  public static Object primitive(JsObject obj, String hint) {
    Object fn = obj.owner.read(obj, obj.owner.primitiveKey);
    if (fn != null && fn != UNDEFINED) {
      Object result = obj.owner.invokeCallback(fn, obj, hint);
      if (result instanceof JsObject
          || result instanceof HostFunction
          || result instanceof GuestException)
        throw new GuestException("TypeError", "Expected primitive");
      return result;
    }
    return ordinaryPrimitive(obj, hint.equals("string"));
  }

  public static Object ordinaryPrimitive(JsObject obj, boolean stringFirst) {
    for (int i = 0; i < 2; i++) {
      String key = (i == 0) == stringFirst ? "toString" : "valueOf";
      Object fn = obj.owner.read(obj, key);
      if (!typeOf(fn).equals("function")) continue;
      Object result = obj.owner.invokeCallback(fn, obj);
      if (!(result instanceof JsObject
          || result instanceof HostFunction
          || result instanceof GuestException)) return result;
    }
    throw new GuestException("TypeError", "Cannot convert object to primitive");
  }

  public static String string(Object value) {
    if (value instanceof JsObject obj) value = primitive(obj, true);
    if (value instanceof Symbol)
      throw new GuestException("TypeError", "Cannot convert a Symbol to string");
    return display(value);
  }

  // The Test262 host alone exposes this legacy web exotic.
  static final NativeBody HTML_DDA =
      (self, args) -> args.length == 0 || "".equals(args[0]) ? null : UNDEFINED;

  public static boolean htmlDda(Object v) {
    return v instanceof Builtin b && b.body == HTML_DDA;
  }

  public static String typeOf(Object value) {
    if (htmlDda(value)) return "undefined";
    if (value == UNDEFINED) return "undefined";
    if (value instanceof Double) return "number";
    if (value instanceof BigInteger) return "bigint";
    if (value instanceof String) return "string";
    if (value instanceof Boolean) return "boolean";
    if (value instanceof Symbol) return "symbol";
    if (value instanceof JsProxy p && p.callable
        || value instanceof HostFunction
        || value instanceof Closure
        || value instanceof Builtin) return "function";
    return "object";
  }

  // Share small integer values across argument conversion, typed arrays and loop arithmetic.
  static final class SmallIntegers {
    static final Double[] values = new Double[256];
    static final String[] strings = new String[values.length];

    static {
      for (int i = 0; i < values.length; i++) {
        values[i] = (double) i;
        strings[i] = Integer.toString(i);
      }
    }
  }

  // Array property keys are strings, including when a proxy observes the access.
  public static String integerString(long value) {
    return value >= 0 && value < SmallIntegers.strings.length
        ? SmallIntegers.strings[(int) value]
        : Long.toString(value);
  }

  public static Double boxedNumber(double value) {
    int index = (int) value;
    if (index >= 0
        && index < SmallIntegers.values.length
        && value == index
        && Double.doubleToRawLongBits(value) >= 0) return SmallIntegers.values[index];
    return Double.valueOf(value);
  }

  public static boolean truth(Object v) {
    return v != null
        && v != UNDEFINED
        && !htmlDda(v)
        && (!(v instanceof BigInteger n) || n.signum() != 0)
        && !Boolean.FALSE.equals(v)
        && !"".equals(v)
        && (!(v instanceof Double n) || n != 0 && !n.isNaN());
  }

  public static Object numericPrimitive(Object value) {
    return value instanceof JsObject obj ? primitive(obj, false) : value;
  }

  static Object negate(Object value) {
    if (value instanceof BigInteger n) return n.negate();
    return -number(value);
  }

  static Object bitNot(Object value) {
    if (value instanceof BigInteger n) return n.not();
    return (double) ~RuntimeRealm.int32(number(value));
  }

  public static double explicitNumber(Object value) {
    Object v = numericPrimitive(value);
    return v instanceof BigInteger n ? n.doubleValue() : number(v);
  }

  public static double number(Object v) {
    if (v instanceof JsObject obj) v = primitive(obj, false);
    if (v instanceof Symbol || v instanceof BigInteger)
      throw new GuestException("TypeError", "Cannot implicitly convert to number");
    if (v == null) return 0;
    if (v instanceof Double n) return n;
    if (v instanceof Boolean b) return b ? 1 : 0;
    if (v instanceof String s) {
      s = JsString.trim(s, true, true);
      if (s.isEmpty()) return 0;
      if (s.length() > 2 && s.charAt(0) == '0') {
        int base =
            switch (s.charAt(1)) {
              case 'x', 'X' -> 16;
              case 'o', 'O' -> 8;
              case 'b', 'B' -> 2;
              default -> 0;
            };
        if (base != 0) {
          if (s.charAt(2) == '+' || s.charAt(2) == '-') return Double.NaN;
          try {
            return new java.math.BigInteger(s.substring(2), base).doubleValue();
          } catch (NumberFormatException e) {
            return Double.NaN;
          }
        }
      }
      if (!s.endsWith("Infinity") && s.chars().anyMatch(c -> "0123456789+-.eE".indexOf(c) < 0))
        return Double.NaN;
      try {
        return Double.parseDouble(s);
      } catch (NumberFormatException ignored) {
      }
    }
    return Double.NaN;
  }

  public static boolean strictEqual(Object x, Object y) {
    if (x instanceof Double a) return y instanceof Double b && a.doubleValue() == b.doubleValue();
    return x instanceof String || x instanceof Boolean || x instanceof BigInteger
        ? x.equals(y)
        : x == y;
  }

  private static boolean looseEqual(Object x, Object y) {
    if (x == null || x == UNDEFINED) return y == null || y == UNDEFINED || htmlDda(y);
    if (y == null || y == UNDEFINED) return htmlDda(x);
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
        || x instanceof String && y instanceof Double
        || y instanceof String && x instanceof Double) return number(x) == number(y);
    return strictEqual(x, y);
  }

  private static double arithmetic(double n, double y, String op) {
    return switch (op) {
      case "*" -> n * y;
      case "-" -> n - y;
      case "/" -> n / y;
      case "%" -> n % y;
      default -> throw new AssertionError(op);
    };
  }

  public static boolean ordinaryHasInstance(Object y, Object x) {
    if (y instanceof Bound b) return truth(binary("instanceof", x, b.target));
    if (y instanceof ErrorConstructor ctor) {
      if (x instanceof JsObject obj) {
        for (JsObject p = obj.prototype; p != null; p = p.prototype)
          if (p == ctor.proto) return true;
        return false;
      }
      return x instanceof GuestException e
          && (ctor.kind.equals("Error") || ctor.kind.equals(e.kind().jsName()));
    }
    if (!(y instanceof JsObject fn)
        || !(fn instanceof Closure
            || fn instanceof Builtin
            || fn instanceof JsProxy p && p.callable))
      throw new GuestException("TypeError", "Expected constructor");
    if (!(x instanceof JsObject o)) return false;
    if (!(fn.owner.read(fn, "prototype") instanceof JsObject proto))
      throw new GuestException("TypeError", "Invalid prototype");
    for (JsObject p = JsProxy.proto(o); p != null; p = JsProxy.proto(p)) {
      if (p instanceof JsProxy) fn.owner.tick();
      if (p == proto) return true;
    }
    return false;
  }

  static Object binary(String op, Object x, Object y) {
    // Two numbers do not need the operand tests below. For baseline code that runs much
    // arithmetic, such as compiled C, those tests cost more than the operation.
    if (x instanceof Double p && y instanceof Double q) {
      double a = p, b = q;
      switch (op) {
        case "&":
          return boxedNumber(RuntimeRealm.int32(a) & RuntimeRealm.int32(b));
        case "|":
          return boxedNumber(RuntimeRealm.int32(a) | RuntimeRealm.int32(b));
        case "^":
          return boxedNumber(RuntimeRealm.int32(a) ^ RuntimeRealm.int32(b));
        case "<<":
          return boxedNumber(RuntimeRealm.int32(a) << RuntimeRealm.int32(b));
        case ">>":
          return boxedNumber(RuntimeRealm.int32(a) >> RuntimeRealm.int32(b));
        case ">>>":
          return boxedNumber(
              Integer.toUnsignedLong(RuntimeRealm.int32(a) >>> RuntimeRealm.int32(b)));
        case "+":
          return boxedNumber(a + b);
        case "-", "*", "/", "%":
          return boxedNumber(arithmetic(a, b, op));
        case "<":
          return a < b;
        case "<=":
          return a <= b;
        case ">":
          return a > b;
        case ">=":
          return a >= b;
        default:
      }
    }
    if (op.equals("in")) {
      Object key = propertyKey(x);
      if (y instanceof GuestException)
        return key.equals("name") || key.equals("message") || key.equals("constructor");
      if (!(y instanceof JsObject target)) throw new GuestException("TypeError", "Expected object");
      return target.has(key);
    }
    if (op.equals("instanceof")) {
      if (y instanceof JsObject rhs) {
        Object method = rhs.owner.read(rhs, rhs.owner.hasInstanceKey);
        if (method != null && method != UNDEFINED && method != rhs.owner.defaultHasInstance)
          return truth(rhs.owner.invokeCallback(method, rhs, x));
      }
      return ordinaryHasInstance(y, x);
    }
    if (op.equals("==") || op.equals("!=")) return looseEqual(x, y) == op.equals("==");
    if (op.equals("===") || op.equals("!==")) return strictEqual(x, y) == op.equals("===");
    if (x instanceof JsObject o) x = primitive(o, op.equals("+") ? "default" : "number");
    // Arithmetic converts the left operand to numeric before coercing the right.
    // Addition and relational operators first obtain both primitives.
    if (x instanceof Symbol && !Set.of("+", "<", ">", "<=", ">=").contains(op))
      throw new GuestException("TypeError", "Cannot implicitly convert symbol to number");
    if (y instanceof JsObject o) y = primitive(o, op.equals("+") ? "default" : "number");
    if (op.equals("+") && (x instanceof String || y instanceof String))
      return string(x) + string(y);
    if (x instanceof BigInteger || y instanceof BigInteger) return BigInt.binary(op, x, y);
    double a = number(x), b = number(y);
    if (x instanceof String s
        && y instanceof String t
        && Set.of("<", ">", "<=", ">=").contains(op)) {
      a = s.compareTo(t);
      b = 0;
    }
    return switch (op) {
      case "&" -> (double) (RuntimeRealm.int32(a) & RuntimeRealm.int32(b));
      case "|" -> (double) (RuntimeRealm.int32(a) | RuntimeRealm.int32(b));
      case "^" -> (double) (RuntimeRealm.int32(a) ^ RuntimeRealm.int32(b));
      case "<<" -> (double) (RuntimeRealm.int32(a) << RuntimeRealm.int32(b));
      case ">>" -> (double) (RuntimeRealm.int32(a) >> RuntimeRealm.int32(b));
      case ">>>" ->
          (double) Integer.toUnsignedLong(RuntimeRealm.int32(a) >>> RuntimeRealm.int32(b));
      case "+" -> boxedNumber(a + b);
      case "-", "*", "/", "%" -> boxedNumber(arithmetic(a, b, op));
      case "**" -> Math.pow(a, b);

      case "<" -> a < b;
      case "<=" -> a <= b;
      case ">" -> a > b;
      case ">=" -> a >= b;
      default -> throw new AssertionError(op);
    };
  }
}
