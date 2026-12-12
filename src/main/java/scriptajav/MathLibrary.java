package scriptajav;

import static scriptajav.Engine.*;
import static scriptajav.Engine.Realm.*;

import java.util.List;
import scriptajav.Engine.Error;

/** Immutable registration, fresh namespace and function objects per realm. */
final class MathLibrary {
  static final NativeModule MODULE = create();

  private static void unary(
      NativeModule.Builder builder, String name, java.util.function.DoubleUnaryOperator operation) {
    builder.intrinsic(name, 1, new NumericUnary(operation));
  }

  private static NativeModule create() {
    var math = NativeModule.builder();
    math.constant("E", Math.E);
    math.constant("PI", Math.PI);
    math.constant("LN2", Math.log(2));
    math.constant("LN10", Math.log(10));
    math.constant("LOG2E", 1 / Math.log(2));
    math.constant("LOG10E", Math.log10(Math.E));
    math.constant("SQRT1_2", Math.sqrt(.5));
    math.constant("SQRT2", Math.sqrt(2));
    math.intrinsic("random", 0, (self, args) -> Math.random());
    unary(math, "abs", Math::abs);
    unary(math, "acos", Math::acos);
    unary(math, "asin", Math::asin);
    unary(math, "atan", Math::atan);
    unary(math, "cbrt", Math::cbrt);
    unary(math, "ceil", Math::ceil);
    unary(math, "clz32", x -> (double) Integer.numberOfLeadingZeros(int32(x)));
    unary(math, "cos", Math::cos);
    unary(math, "cosh", Math::cosh);
    unary(math, "exp", x -> x == 1 ? Math.E : x == -1 ? 1 / Math.E : Math.exp(x));
    unary(math, "expm1", Math::expm1);
    unary(math, "floor", Math::floor);
    unary(math, "fround", x -> (double) (float) x);
    unary(math, "f16round", x -> half(x));
    unary(math, "log", Math::log);
    unary(math, "log10", Math::log10);
    unary(math, "log1p", Math::log1p);
    unary(math, "log2", x -> Math.log(x) / Math.log(2));
    unary(
        math,
        "round",
        x -> {
          if (!Double.isFinite(x) || x == 0) return x;
          if (x >= -.5 && x < 0) return -0d;
          double floor = Math.floor(x);
          return x - floor < .5 ? floor : floor + 1;
        });
    unary(math, "sign", Math::signum);
    unary(math, "sin", Math::sin);
    unary(math, "sinh", Math::sinh);
    unary(
        math,
        "acosh",
        x ->
            x < 1
                ? Double.NaN
                : x > 1e150
                    ? Math.log(x) + Math.log(2)
                    : Math.log1p(x - 1 + Math.sqrt((x - 1) * (x + 1))));
    unary(
        math,
        "asinh",
        x -> {
          double t = Math.abs(x);
          return Math.copySign(
              t > 1e150
                  ? Math.log(t) + Math.log(2)
                  : Math.log1p(t + t * t / (1 + Math.hypot(t, 1))),
              x);
        });
    unary(
        math,
        "atanh",
        x -> Math.copySign(0.5 * Math.log1p(2 * Math.abs(x) / (1 - Math.abs(x))), x));
    unary(math, "sqrt", Math::sqrt);
    unary(math, "tan", Math::tan);
    unary(math, "tanh", Math::tanh);
    unary(math, "trunc", x -> x < 0 ? Math.ceil(x) : Math.floor(x));
    math.intrinsic("pow", 2, (s, a) -> Math.pow(number(arg(a, 0)), number(arg(a, 1))));
    math.intrinsic("atan2", 2, (s, a) -> Math.atan2(number(arg(a, 0)), number(arg(a, 1))));
    math.intrinsic(
        "imul", 2, (s, a) -> (double) (int32(number(arg(a, 0))) * int32(number(arg(a, 1)))));
    math.intrinsicFactory(
        "sumPrecise",
        1,
        r ->
            (s, args) -> {
              Realm.Cursor it = r.new Cursor(arg(args, 0), false);
              // Exact binary64 values accumulated without intermediate rounding or overflow.
              java.math.BigDecimal total = null;
              double partial = 0;
              double special = 0;
              boolean negativeZero = true;
              while (true) {
                Object value = it.step(false);
                if (it.done) break;
                if (!(value instanceof Double d)) {
                  Error error = new Error("TypeError", "Expected a Number");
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
            });
    for (String name : List.of("max", "min", "hypot")) {
      math.intrinsic(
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
    return math.build();
  }
}
