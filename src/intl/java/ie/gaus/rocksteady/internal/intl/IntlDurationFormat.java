package ie.gaus.rocksteady.internal.intl;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.intl.Intl.DURATION_UNITS;
import static ie.gaus.rocksteady.internal.intl.Intl.bad;
import static ie.gaus.rocksteady.internal.intl.Intl.type;
import static ie.gaus.rocksteady.internal.runtime.Values.number;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.time.DurationMath;
import ie.gaus.rocksteady.internal.time.TemporalFields;
import java.math.*;
import java.time.*;
import java.util.*;

final class IntlDurationFormat {
  static BigInteger[] durationFields(IntlValue formatter, Object input) {
    BigInteger[] fields = new BigInteger[10];
    double[] raw;
    try {
      raw =
          input instanceof TemporalFields t
              ? t.duration()
              : input instanceof String text ? DurationMath.parseDuration(text) : null;
    } catch (DateTimeException ex) {
      throw new GuestException("RangeError", "Temporal value out of range");
    }
    if (raw != null) {
      for (int i = 0; i < 10; i++) fields[i] = DurationMath.exactInteger(raw[i]);
    } else {
      JsObject record = formatter.intl.r.requireObject(input);
      boolean any = false;
      for (int i : new int[] {3, 4, 8, 7, 5, 1, 9, 6, 2, 0}) {
        Object v = formatter.intl.r.read(record, DURATION_UNITS[i]);
        if (v == UNDEFINED) {
          fields[i] = BigInteger.ZERO;
          continue;
        }
        any = true;
        double number = number(v);
        if (!Double.isFinite(number) || Math.rint(number) != number) throw bad();
        fields[i] = new BigDecimal(number).toBigIntegerExact();
      }
      if (!any) throw type();
    }
    int sign = 0;
    BigInteger total = BigInteger.ZERO;
    for (int i = 0; i < 10; i++) {
      BigInteger n = fields[i];
      if (n.signum() != 0) {
        if (sign != 0 && sign != n.signum() || i < 3 && n.abs().bitLength() > 32) throw bad();
        sign = n.signum();
      }
      if (i >= 3)
        total = total.multiply(BigInteger.valueOf(i == 4 ? 24 : i < 7 ? 60 : 1000)).add(n);
    }
    if (total.abs().compareTo(BigInteger.valueOf(1_000_000_000).shiftLeft(53)) >= 0) throw bad();
    return fields;
  }

  static String duration(IntlValue formatter, Object input, List<JsObject> parts) {
    BigInteger[] fields = IntlDurationFormat.durationFields(formatter, input);
    boolean negative = Arrays.stream(fields).anyMatch(v -> v.signum() < 0);
    List<List<JsObject>> groups = new ArrayList<>();
    boolean clock = false;
    for (int i = 0; i < 10; i++) {
      String field = DURATION_UNITS[i],
          unit = field.substring(0, field.length() - 1),
          style = formatter.getOption(field);
      boolean numeric = style.equals("numeric") || style.equals("2-digit");
      BigDecimal amount = new BigDecimal(fields[i]);
      boolean fraction =
          i >= 6 && i < 9 && "numeric".equals(formatter.getOption(DURATION_UNITS[i + 1]));
      if (fraction)
        for (int j = i + 1; j < 10; j++)
          amount = amount.add(new BigDecimal(fields[j], 3 * (j - i)));
      boolean bridge =
          clock
              && i == 5
              && ("always".equals(formatter.getOption("secondsDisplay"))
                  || Arrays.stream(fields, 6, 10).anyMatch(v -> v.signum() != 0));
      if (amount.signum() != 0
          || bridge
          || formatter.getOption(field + "Display").equals("always")) {
        JsObject options = new JsObject(formatter.intl.r, null);
        options.properties.put("numberingSystem", formatter.getOption("numberingSystem"));
        if (numeric) {
          options.properties.put("useGrouping", false);
          if (style.equals("2-digit")) options.properties.put("minimumIntegerDigits", 2d);
        } else {
          options.properties.put("style", "unit");
          options.properties.put("unit", unit);
          options.properties.put("unitDisplay", style);
        }
        if (fraction) {
          options.properties.put(
              "maximumFractionDigits", formatter.settings.getOrDefault("fractionalDigits", 9d));
          options.properties.put(
              "minimumFractionDigits", formatter.settings.getOrDefault("fractionalDigits", 0d));
          options.properties.put("roundingMode", "trunc");
        }
        String text = (negative && groups.isEmpty() ? "-" : "") + amount.abs().toPlainString();
        IntlValue nf =
            new IntlValue(
                formatter.intl,
                formatter.intl.r.objectPrototype,
                "NumberFormat",
                formatter.locale.toLanguageTag(),
                options);
        if (!clock) groups.add(new ArrayList<>());
        List<JsObject> group = groups.getLast();
        if (clock) group.add(formatter.part("literal", ":"));
        var digits = new ArrayList<JsObject>();
        IntlNumberFormat.numeric(nf, text, digits);
        for (JsObject digit : digits) digit.properties.put("unit", unit);
        group.addAll(digits);
        clock = numeric;
      }
      if (fraction) break;
    }
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < groups.size(); i++) {
      if (i > 0) {
        String sep =
            IntlListFormat.separator(
                formatter,
                i,
                groups.size(),
                "unit",
                formatter.getOption("style").equals("digital")
                    ? "short"
                    : formatter.getOption("style"));
        out.append(sep);
        if (parts != null) parts.add(formatter.part("literal", sep));
      }
      for (JsObject piece : groups.get(i)) out.append(piece.get("value"));
      if (parts != null) parts.addAll(groups.get(i));
    }
    return out.toString();
  }
}
