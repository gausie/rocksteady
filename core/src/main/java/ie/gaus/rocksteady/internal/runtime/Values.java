package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.Engine.display;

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

  /// True for a string value: a [String] or a [Rope].
  public static boolean isString(Object value) {
    return value instanceof String || value instanceof Rope;
  }

  /// The value with a [Rope] as its flat [String]. Code that tests for [String] or gives the value
  /// to the host uses it.
  public static Object flat(Object value) {
    return value instanceof Rope rope ? rope.toString() : value;
  }

  // Built-ins and host functions test their arguments for String. A rope and its flat string are
  // the same value, so a change in the array is not visible to the script.
  static Object[] flatArguments(Object[] args) {
    for (int i = 0; i < args.length; i++)
      if (args[i] instanceof Rope rope) args[i] = rope.toString();
    return args;
  }

  public static int integer(Object value) {
    return integer(number(value));
  }

  public static int integer(double n) {
    return Double.isNaN(n) ? 0 : (int) n;
  }

  public static long relative(Object value, long size) {
    long index = (long) number(value);
    return index < 0 ? Math.max(0, size + index) : Math.min(size, index);
  }

  public static int relative(Object value, int size) {
    return relative(number(value), size);
  }

  public static int relative(double value, int size) {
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
      } else result.append(character(n));
    }
    return result.toString();
  }

  // ToUint16 of a char code, as String.fromCharCode takes it.
  public static char character(double n) {
    return (char) (int) (n % 65536);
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
      // Callers test the primitive for String.
      return flat(result);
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
          || result instanceof GuestException)) return flat(result);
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
    if (value instanceof String || value instanceof Rope) return "string";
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

  // Objects, booleans and numbers come first, because most conditions test them. An object
  // then takes two type tests, not seven.
  public static boolean truth(Object v) {
    if (v instanceof JsObject) return !htmlDda(v);
    if (v instanceof Boolean b) return b;
    if (v instanceof Double n) return n != 0 && !n.isNaN();
    if (v instanceof String s) return !s.isEmpty();
    return v != null && v != UNDEFINED && (!(v instanceof BigInteger n) || n.signum() != 0);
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
    if (v instanceof Rope rope) v = rope.toString();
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
    if (x instanceof String s) return y instanceof Rope ? s.equals(y.toString()) : s.equals(y);
    if (x instanceof Rope) return x.equals(y);
    return x instanceof Boolean || x instanceof BigInteger ? x.equals(y) : x == y;
  }

  /// SameValue: as `===`, but NaN is the same as NaN and 0 is not the same as -0.
  ///
  /// @param x a value
  /// @param y a value
  /// @return true if the two are the same value
  public static boolean sameValue(Object x, Object y) {
    return Objects.equals(flat(x), flat(y));
  }

  // True if instanceof finds the default Symbol.hasInstance for the closure with no effect that
  // the script can see. Function.prototype[Symbol.hasInstance] is not writable and not
  // configurable. Thus a closure gets the default if no closure on the way to Function.prototype
  // has its own key, as for a derived class.
  static boolean defaultHasInstance(Closure c) {
    for (JsObject f = c; f instanceof Closure; ) {
      if (f.properties.containsKey(RuntimeRealm.hasInstanceKey)) return false;
      f = f.prototype;
      if (f == c.owner.functionPrototype) return true;
    }
    return false;
  }

  // The result of instanceof for a closure with the default Symbol.hasInstance. It walks the
  // prototypes without reads, and a proxy or a prototype object that is not there yet takes the
  // general path.
  static Object closureInstance(Closure c, Object x) {
    if (!(x instanceof JsObject o)) return false;
    if (c.properties.get("prototype") instanceof JsObject proto)
      for (JsObject p = o; !(p instanceof JsProxy); ) {
        p = p.prototype;
        if (p == proto) return true;
        if (p == null) return false;
      }
    return ordinaryHasInstance(c, x);
  }

  public static boolean ordinaryHasInstance(Object y, Object x) {
    if (y instanceof Bound b) return truth(Operators.instanceOf(x, b.target));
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
}
