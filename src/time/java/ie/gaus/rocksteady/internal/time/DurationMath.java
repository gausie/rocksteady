package ie.gaus.rocksteady.internal.time;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.DateTimeException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Numeric duration operations used by both Temporal arithmetic and Intl formatting. */
public final class DurationMath {
  private DurationMath() {}

  private static final long[] SCALE = {
    0,
    0,
    604800000000000L,
    86400000000000L,
    3600000000000L,
    60000000000L,
    1000000000L,
    1000000L,
    1000L,
    1
  };

  public static long nanosPerUnit(int unit) {
    return SCALE[unit];
  }

  public static BigInteger exactInteger(double n) {
    if (n >= -0x1p63 && n < 0x1p63) return BigInteger.valueOf((long) n);
    return new BigDecimal(n).toBigIntegerExact();
  }

  private static final Pattern DURATION =
      Pattern.compile(
          "([+-]?)P(?:([0-9]+)Y)?(?:([0-9]+)M)?(?:([0-9]+)W)?(?:([0-9]+)D)?(?:T(?:([0-9]+(?:[.,][0-9]{1,9})?)H)?(?:([0-9]+(?:[.,][0-9]{1,9})?)M)?(?:([0-9]+(?:[.,][0-9]{1,9})?)S)?)?",
          Pattern.CASE_INSENSITIVE);

  public static double[] parseDuration(String text) {
    double[] v = new double[10];
    boolean any = false;
    try {
      Matcher m = DURATION.matcher(text);
      if (text.length() > 256 || !m.matches() || text.endsWith("T") || text.endsWith("t"))
        throw new DateTimeException("Invalid duration");
      int sign = m.group(1).equals("-") ? -1 : 1;
      boolean fractional = false;
      for (int i = 0; i < 7; i++) {
        String raw = m.group(i + 2);
        if (raw == null) continue;
        if (fractional) throw new DateTimeException("Invalid duration");
        any = true;
        BigDecimal n = new BigDecimal(raw.replace(',', '.')).multiply(BigDecimal.valueOf(sign));
        v[i] = n.toBigInteger().longValueExact();
        if (n.scale() > 0) {
          fractional = true;
          long rest =
              n.remainder(BigDecimal.ONE).multiply(BigDecimal.valueOf(SCALE[i])).longValueExact();
          for (int j = i + 1; j < 10; j++) {
            v[j] = rest / SCALE[j];
            rest %= SCALE[j];
          }
        }
      }
      if (!any) throw new DateTimeException("Invalid duration");
    } catch (ArithmeticException e) {
      throw new DateTimeException("Invalid duration", e);
    }
    return v;
  }
}
