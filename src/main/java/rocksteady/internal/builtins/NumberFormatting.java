package rocksteady.internal.builtins;

import static rocksteady.Engine.UNDEFINED;
import static rocksteady.Engine.display;
import static rocksteady.internal.runtime.Values.integer;

import java.math.*;
import rocksteady.internal.runtime.GuestException;

final class NumberFormatting {
  static String precision(double n, Object precision) {
    if (precision == UNDEFINED) return display(n);
    int p = integer(precision);
    if (!Double.isFinite(n)) return display(n);
    if (p < 1 || p > 100) throw new GuestException("RangeError", "Invalid precision");
    BigDecimal rounded =
        new BigDecimal(Math.abs(n)).round(new MathContext(p, RoundingMode.HALF_UP));
    int exponent = rounded.signum() == 0 ? 0 : rounded.precision() - rounded.scale() - 1;
    if (exponent < -6 || exponent >= p)
      return NumberFormatting.formatDecimal(n, (double) (p - 1), true);
    return (n < 0 ? "-" : "") + rounded.setScale(p - 1 - exponent).toPlainString();
  }

  static String formatDecimal(double n, Object fraction, boolean exponential) {
    int digits = fraction == UNDEFINED ? 0 : integer(fraction);
    if (exponential && !Double.isFinite(n)) return display(n);
    if (digits < 0 || digits > 100)
      throw new GuestException("RangeError", "Invalid fraction digits");
    if (!exponential && (!Double.isFinite(n) || Math.abs(n) >= 1e21)) return display(n);
    String sign = n < 0 ? "-" : "";
    BigDecimal exact = new BigDecimal(Math.abs(n));
    if (!exponential) return sign + exact.setScale(digits, RoundingMode.HALF_UP).toPlainString();
    BigDecimal rounded =
        fraction == UNDEFINED
            ? new BigDecimal(display(Math.abs(n))).stripTrailingZeros()
            : exact.round(new MathContext(digits + 1, RoundingMode.HALF_UP));
    int exponent = rounded.signum() == 0 ? 0 : rounded.precision() - rounded.scale() - 1;
    BigDecimal coefficient = rounded.movePointLeft(exponent);
    if (fraction != UNDEFINED) coefficient = coefficient.setScale(digits);
    return sign + coefficient.toPlainString() + "e" + (exponent < 0 ? "" : "+") + exponent;
  }
}
