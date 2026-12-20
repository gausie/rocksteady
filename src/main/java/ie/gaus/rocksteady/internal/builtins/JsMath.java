package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.half;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.int32;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.number;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.runtime.Functions.NativeBody;
import ie.gaus.rocksteady.internal.runtime.Functions.NumericUnary;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm.Cursor;
import java.util.function.DoubleUnaryOperator;

/** Immutable registration, fresh namespace and function objects per realm. */
public final class JsMath {

  private interface Member {
    void install(JsObject namespace);
  }

  private static Member constant(String name, Double value) {
    return o -> Intrinsics.define(o, name, value, PropertyAttributes.FIXED);
  }

  private static Member method(String name, int length, NativeBody body) {
    return o -> o.owner.method(o, name, length, body);
  }

  private static Member unary(String name, DoubleUnaryOperator operation) {
    return method(name, 1, new NumericUnary(operation));
  }

  // Share immutable operations across realms. Each install creates fresh JS functions.
  private static final Member[] MEMBERS = {
    constant("E", Math.E),
    constant("PI", Math.PI),
    constant("LN2", Math.log(2)),
    constant("LN10", Math.log(10)),
    constant("LOG2E", 1 / Math.log(2)),
    constant("LOG10E", Math.log10(Math.E)),
    constant("SQRT1_2", Math.sqrt(.5)),
    constant("SQRT2", Math.sqrt(2)),
    method("random", 0, (self, args) -> Math.random()),
    unary("abs", Math::abs),
    unary("acos", Math::acos),
    unary("asin", Math::asin),
    unary("atan", Math::atan),
    unary("cbrt", Math::cbrt),
    unary("ceil", Math::ceil),
    unary("clz32", x -> (double) Integer.numberOfLeadingZeros(int32(x))),
    unary("cos", Math::cos),
    unary("cosh", Math::cosh),
    unary("exp", x -> x == 1 ? Math.E : x == -1 ? 1 / Math.E : Math.exp(x)),
    unary("expm1", Math::expm1),
    unary("floor", Math::floor),
    unary("fround", x -> (double) (float) x),
    unary("f16round", x -> half(x)),
    unary("log", Math::log),
    unary("log10", Math::log10),
    unary("log1p", Math::log1p),
    unary("log2", x -> Math.log(x) / Math.log(2)),
    unary(
        "round",
        x -> {
          if (!Double.isFinite(x) || x == 0) return x;
          if (x >= -.5 && x < 0) return -0d;
          double floor = Math.floor(x);
          return x - floor < .5 ? floor : floor + 1;
        }),
    unary("sign", Math::signum),
    unary("sin", Math::sin),
    unary("sinh", Math::sinh),
    unary(
        "acosh",
        x ->
            x < 1
                ? Double.NaN
                : x > 1e150
                    ? Math.log(x) + Math.log(2)
                    : Math.log1p(x - 1 + Math.sqrt((x - 1) * (x + 1)))),
    unary(
        "asinh",
        x -> {
          double t = Math.abs(x);
          return Math.copySign(
              t > 1e150
                  ? Math.log(t) + Math.log(2)
                  : Math.log1p(t + t * t / (1 + Math.hypot(t, 1))),
              x);
        }),
    unary("atanh", x -> Math.copySign(0.5 * Math.log1p(2 * Math.abs(x) / (1 - Math.abs(x))), x)),
    unary("sqrt", Math::sqrt),
    unary("tan", Math::tan),
    unary("tanh", Math::tanh),
    unary("trunc", x -> x < 0 ? Math.ceil(x) : Math.floor(x)),
    method("pow", 2, (s, a) -> Math.pow(number(arg(a, 0)), number(arg(a, 1)))),
    method("atan2", 2, (s, a) -> Math.atan2(number(arg(a, 0)), number(arg(a, 1)))),
    method("imul", 2, (s, a) -> (double) (int32(number(arg(a, 0))) * int32(number(arg(a, 1))))),
    o -> {
      RuntimeRealm realm = o.owner;
      realm.method(o, "sumPrecise", 1, (s, args) -> sumPrecise(realm, args));
    },
    aggregate("max"),
    aggregate("min"),
    aggregate("hypot")
  };

  public static void install(RuntimeRealm realm) {
    JsObject math = Intrinsics.namespace(realm, "Math");
    for (Member member : MEMBERS) member.install(math);
  }

  private static double sumPrecise(RuntimeRealm r, Object[] args) {
    RuntimeRealm.Cursor it = r.new Cursor(arg(args, 0), false);
    // Exact binary64 values accumulated without intermediate rounding or overflow.
    java.math.BigDecimal total = null;
    double partial = 0;
    double special = 0;
    boolean negativeZero = true;
    while (true) {
      Object value = it.step(false);
      if (it.done) break;
      if (!(value instanceof Double d)) {
        GuestException error = new GuestException("TypeError", "Expected a Number");
        it.closeAbrupt(error);
        throw error;
      }
      if (Double.doubleToLongBits(d) != Long.MIN_VALUE) negativeZero = false;
      if (!Double.isFinite(d)) special += d;
      else if (special == 0 && d != 0) {
        if (total == null) {
          // TwoSum gives the roundoff left by a finite addition.
          double sum = partial + d, delta = sum - partial;
          if (Double.isFinite(sum) && (partial - (sum - delta)) + (d - delta) == 0) {
            partial = sum;
            continue;
          }
          total = new java.math.BigDecimal(partial);
        }
        total = total.add(new java.math.BigDecimal(d));
      }
    }
    return special != 0
        ? special
        : negativeZero ? -0d : total == null ? partial : total.doubleValue();
  }

  private static Member aggregate(String name) {
    return method(
        name,
        2,
        (s, args) -> {
          double result =
              name.equals("hypot")
                  ? 0d
                  : name.equals("max") ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
          for (Object v : args) {
            double n = number(v);
            result =
                switch (name) {
                  case "max" -> Math.max(result, n);
                  case "min" -> Math.min(result, n);
                  default -> Math.hypot(result, n);
                };
          }
          return result;
        });
  }
}
