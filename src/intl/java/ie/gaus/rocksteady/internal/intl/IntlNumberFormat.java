package ie.gaus.rocksteady.internal.intl;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.Engine.display;
import static ie.gaus.rocksteady.internal.intl.Intl.UNITS;
import static ie.gaus.rocksteady.internal.intl.Intl.bad;
import static ie.gaus.rocksteady.internal.intl.Intl.type;
import static ie.gaus.rocksteady.internal.runtime.Values.integer;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.numericPrimitive;
import static ie.gaus.rocksteady.internal.runtime.Values.string;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;

import ie.gaus.rocksteady.internal.intl.Intl.Digits;
import ie.gaus.rocksteady.internal.locale.PluralRules;
import ie.gaus.rocksteady.internal.objects.JsObject;
import java.math.*;
import java.text.*;
import java.util.*;

final class IntlNumberFormat {
  static void numericOptions(IntlValue formatter) {
    boolean plural = formatter.kind.equals("PluralRules");
    int places = 3;
    if (plural) {
      String type = formatter.setting("type", "cardinal", "cardinal ordinal");
      formatter.setting("notation", "standard", "standard scientific engineering compact");
      formatter.setting("compactDisplay", "short", "short long");
      formatter.pluralRules = PluralRules.forLocale(formatter.locale, type);
    } else {
      formatter.numbering();
      String style = formatter.setting("style", "decimal", "decimal percent currency unit");
      String currency = formatter.intl.opt(formatter.opts, "currency", null, null);
      if (currency == null && style.equals("currency")) throw type();
      if (currency != null && !currency.matches("[a-zA-Z]{3}")) throw bad();
      if (style.equals("currency")) {
        currency = currency.toUpperCase(Locale.ROOT);
        formatter.settings.put("currency", currency);
        places = 2;
        try {
          places = Math.max(0, Currency.getInstance(currency).getDefaultFractionDigits());
        } catch (IllegalArgumentException ignored) {
        }
      }
      if (style.equals("percent")) places = 0;
      formatter.setting("currencyDisplay", "symbol", "code symbol narrowSymbol name");
      formatter.setting("currencySign", "standard", "standard accounting");
      String unit = formatter.intl.opt(formatter.opts, "unit", null, null);
      if (unit == null && style.equals("unit")) throw type();
      if (unit != null) {
        String[] parts = unit.split("-per-", -1);
        if (parts.length > 2) throw bad();
        for (String part : parts) if (!List.of(UNITS.split(" ")).contains(part)) throw bad();
        if (style.equals("unit")) formatter.settings.put("unit", unit);
      }
      formatter.setting("unitDisplay", "short", "short narrow long");
      String notation =
          formatter.setting("notation", "standard", "standard scientific engineering compact");
      if (!style.equals("currency")) {
        formatter.settings.remove("currencySign");
        formatter.settings.remove("currencyDisplay");
      } else if (!notation.equals("standard")) places = 3;
      if (!style.equals("unit")) formatter.settings.remove("unitDisplay");
    }
    formatter.digits("minimumIntegerDigits", 1, 21, 1);
    Object min = formatter.intl.r.read(formatter.opts, "minimumFractionDigits"),
        max = formatter.intl.r.read(formatter.opts, "maximumFractionDigits"),
        ms = formatter.intl.r.read(formatter.opts, "minimumSignificantDigits"),
        xs = formatter.intl.r.read(formatter.opts, "maximumSignificantDigits");
    int step = formatter.digits("roundingIncrement", 1, 5000, 1);
    if (!List.of(1, 2, 5, 10, 20, 25, 50, 100, 200, 250, 500, 1000, 2000, 2500, 5000)
        .contains(step)) throw bad();
    formatter.setting(
        "roundingMode",
        "halfExpand",
        "ceil floor expand trunc halfCeil halfFloor halfExpand halfTrunc halfEven");
    String priority =
        formatter.setting("roundingPriority", "auto", "auto morePrecision lessPrecision");
    formatter.setting("trailingZeroDisplay", "auto", "auto stripIfInteger");
    if (ms != UNDEFINED || xs != UNDEFINED || !priority.equals("auto")) {
      if (step != 1) throw type();
      int m = IntlNumberFormat.boundDigit(formatter, ms, 1, 21, 1);
      formatter.settings.put("minimumSignificantDigits", (double) m);
      formatter.settings.put(
          "maximumSignificantDigits",
          (double) IntlNumberFormat.boundDigit(formatter, xs, m, 21, 21));
    }
    if (!formatter.settings.containsKey("minimumSignificantDigits") || !priority.equals("auto")) {
      int lower =
          IntlNumberFormat.boundDigit(
              formatter,
              min,
              0,
              100,
              "currency".equals(formatter.settings.get("style"))
                      && "standard".equals(formatter.settings.get("notation"))
                  ? places
                  : 0);
      int upper =
          IntlNumberFormat.boundDigit(
              formatter, max, 0, 100, step != 1 ? lower : Math.max(places, lower));
      if (min == UNDEFINED) lower = Math.min(lower, upper);
      if (lower > upper || step != 1 && lower != upper) throw bad();
      formatter.settings.put("minimumFractionDigits", (double) lower);
      formatter.settings.put("maximumFractionDigits", (double) upper);
    }
    if (!plural) formatter.setting("compactDisplay", "short", "short long");
    boolean compact = "compact".equals(formatter.settings.get("notation"));
    if (!compact) formatter.settings.remove("compactDisplay");
    if (compact
        && priority.equals("auto")
        && ms == UNDEFINED
        && xs == UNDEFINED
        && min == UNDEFINED
        && max == UNDEFINED) {
      formatter.settings.put("minimumSignificantDigits", 1d);
      formatter.settings.put("maximumSignificantDigits", 2d);
      formatter.settings.put("minimumFractionDigits", 0d);
      formatter.settings.put("maximumFractionDigits", 0d);
      formatter.settings.put("roundingPriority", "morePrecision");
    }
    if (plural) return;
    String defaultGroup = compact ? "min2" : "auto";
    Object group = formatter.intl.r.read(formatter.opts, "useGrouping");
    String grouping =
        group == UNDEFINED
            ? defaultGroup
            : !truth(group) ? "false" : Boolean.TRUE.equals(group) ? "always" : string(group);
    if (!grouping.matches("true|false|auto|min2|always")) throw bad();
    formatter.settings.put(
        "useGrouping",
        group != UNDEFINED && !truth(group)
            ? false
            : grouping.matches("true|false") ? defaultGroup : grouping);
    formatter.setting("signDisplay", "auto", "auto never always exceptZero negative");
  }

  static int boundDigit(IntlValue formatter, Object value, int lo, int hi, int def) {
    if (value == UNDEFINED) return def;
    double d = number(value);
    if (!(d >= lo && d <= hi)) throw bad();
    return (int) d;
  }

  static int magnitude(BigDecimal value) {
    return value.signum() == 0 ? 0 : value.precision() - value.scale() - 1;
  }

  record Rounded(Number number, boolean negative, boolean zero, int exponent, int minPlaces) {}

  static Rounded rounded(IntlValue formatter, Object primitive) {

    double d = primitive instanceof BigInteger b ? b.doubleValue() : number(primitive);
    boolean negative = Double.compare(d, 0) < 0;
    String notation = formatter.getOption("notation"), style = formatter.getOption("style");
    boolean scientific = notation.equals("scientific") || notation.equals("engineering");
    boolean compact = notation.equals("compact");
    int exponent = 0;
    BigDecimal value = null;
    if (primitive instanceof BigInteger big) value = new BigDecimal(big);
    else if (Double.isFinite(d)) {
      if (primitive instanceof String text) {
        try {
          value = new BigDecimal(text.strip());
          if (d == 0 || Math.abs((long) value.scale()) > 10000) value = null;
        } catch (NumberFormatException ignored) {
        }
      }
      if (value == null) value = new BigDecimal(display(d));
    }
    Number num = d;
    boolean zero = d == 0;
    int minPlaces = 0;
    if (value != null) {
      boolean percent = "percent".equals(style);
      if (percent) value = value.movePointRight(2);
      int magnitude = IntlNumberFormat.magnitude(value);
      int width = notation.equals("scientific") ? 1 : 3;
      if (scientific) exponent = Math.floorDiv(magnitude, width) * width;
      if (compact) {
        width = Set.of("ja", "zh", "ko").contains(formatter.locale.getLanguage()) ? 4 : 3;
        exponent = Math.clamp(magnitude / width, 0, 4) * width;
        if (magnitude == 3 && formatter.locale.getLanguage().equals("ko")) exponent = 3;
        if (magnitude >= 3 && formatter.locale.getCountry().equals("IN"))
          exponent = Math.min(11, 3 + 2 * ((magnitude - 3) / 2));
        if (exponent == 3
            && formatter.locale.getLanguage().equals("de")
            && "short".equals(formatter.getOption("compactDisplay"))) exponent = 0;
      }
      BigDecimal rounded;
      for (int correction = 0; ; correction++) {
        BigDecimal scaled = value.scaleByPowerOfTen(-exponent);
        int mag = IntlNumberFormat.magnitude(scaled);
        int fraction = integer(formatter.settings.getOrDefault("maximumFractionDigits", 0d));
        int significant = integer(formatter.settings.getOrDefault("maximumSignificantDigits", 0d));
        int scale = significant - 1 - mag;
        boolean useSig =
            significant > 0
                && (!formatter.settings.containsKey("maximumFractionDigits")
                    || ("morePrecision".equals(formatter.getOption("roundingPriority"))
                        ? scale >= fraction
                        : scale < fraction));
        if (!useSig) scale = fraction;
        int increment = integer(formatter.settings.get("roundingIncrement"));
        BigDecimal step = BigDecimal.valueOf(increment, scale);
        RoundingMode mode =
            switch (formatter.getOption("roundingMode")) {
              case "ceil" -> RoundingMode.CEILING;
              case "floor" -> RoundingMode.FLOOR;
              case "expand" -> RoundingMode.UP;
              case "trunc" -> RoundingMode.DOWN;
              case "halfEven" -> RoundingMode.HALF_EVEN;
              case "halfTrunc" -> RoundingMode.HALF_DOWN;
              case "halfCeil" -> negative ? RoundingMode.HALF_DOWN : RoundingMode.HALF_UP;
              case "halfFloor" -> negative ? RoundingMode.HALF_UP : RoundingMode.HALF_DOWN;
              default -> RoundingMode.HALF_UP;
            };
        rounded = scaled.divide(step, 0, mode).multiply(step).stripTrailingZeros();
        if (scientific && correction == 0 && IntlNumberFormat.magnitude(rounded) >= width) {
          exponent += width;
          continue;
        }
        minPlaces =
            useSig
                ? Math.max(
                    0,
                    integer(formatter.settings.get("minimumSignificantDigits"))
                        - IntlNumberFormat.magnitude(rounded)
                        - 1)
                : integer(formatter.settings.get("minimumFractionDigits"));
        if (rounded.scale() <= 0
            && "stripIfInteger".equals(formatter.getOption("trailingZeroDisplay"))) minPlaces = 0;
        break;
      }
      zero = rounded.signum() == 0;

      if (percent) rounded = rounded.movePointLeft(2);
      num = rounded;
    }
    return new Rounded(num, negative, zero, exponent, minPlaces);
  }

  static String numeric(IntlValue formatter, Object x, List<JsObject> parts) {
    String style = formatter.getOption("style");
    NumberFormat f =
        switch (style) {
          case "currency" -> NumberFormat.getCurrencyInstance(formatter.locale);
          case "percent" -> NumberFormat.getPercentInstance(formatter.locale);
          default ->
              "compact".equals(formatter.getOption("notation"))
                  ? NumberFormat.getCompactNumberInstance(
                      formatter.locale,
                      "long".equals(formatter.getOption("compactDisplay"))
                          ? NumberFormat.Style.LONG
                          : NumberFormat.Style.SHORT)
                  : NumberFormat.getNumberInstance(formatter.locale);
        };
    if (style.equals("currency"))
      try {
        f.setCurrency(Currency.getInstance(formatter.getOption("currency")));
      } catch (IllegalArgumentException e) {
        f = NumberFormat.getNumberInstance(formatter.locale);
      }
    var resultNumber = IntlNumberFormat.rounded(formatter, numericPrimitive(x));
    Number num = resultNumber.number;
    boolean negative = resultNumber.negative, zero = resultNumber.zero;
    int exponent = resultNumber.exponent, minPlaces = resultNumber.minPlaces;
    String notation = formatter.getOption("notation"), sign = formatter.getOption("signDisplay");
    boolean compact = notation.equals("compact");
    boolean scientific = notation.equals("scientific") || notation.equals("engineering");
    boolean hide =
        sign.equals("never") || zero && (sign.equals("negative") || sign.equals("exceptZero"));
    if (hide) {
      if (num instanceof BigDecimal decimal) num = decimal.abs();
      else num = Math.abs(num.doubleValue());
    } else if (zero && negative) num = -0d;
    String suffix = "";
    if (compact) {
      if (exponent > 0) {
        String pattern =
            f.format(
                BigDecimal.valueOf(Math.abs(num.doubleValue()) == 1 ? 1 : 2)
                    .scaleByPowerOfTen(exponent));
        suffix = pattern.replaceFirst("^[\\p{Nd}.,]+", "");
      }
      if (formatter.locale.getCountry().equals("IN")
          && "short".equals(formatter.getOption("compactDisplay"))
          && exponent >= 5)
        suffix =
            switch (exponent) {
              case 5 -> "L";
              case 7 -> "Cr";
              case 9 -> "Arab";
              default -> "Kharab";
            };
      f = NumberFormat.getNumberInstance(formatter.locale);
    }
    Object grouping = formatter.settings.get("useGrouping");
    f.setGroupingUsed(
        !Boolean.FALSE.equals(grouping)
            && (!"min2".equals(grouping) || Math.abs(num.doubleValue()) >= 10000));
    f.setMinimumIntegerDigits(integer(formatter.settings.get("minimumIntegerDigits")));
    f.setMaximumFractionDigits(400);
    f.setMinimumFractionDigits(minPlaces);
    boolean parentheses =
        negative
            && !hide
            && "accounting".equals(formatter.getOption("currencySign"))
            && !Set.of("de", "es", "it").contains(formatter.locale.getLanguage());
    if (parentheses) {
      if (num instanceof BigDecimal decimal) num = decimal.abs();
      else num = Math.abs(num.doubleValue());
    }
    String nu = formatter.getOption("numberingSystem");
    boolean indian = formatter.locale.getCountry().equals("IN") && f.isGroupingUsed();
    if (indian) f.setGroupingUsed(false);
    var pieces = parts == null && indian ? new ArrayList<JsObject>() : parts;
    String result = formatter.formatted(f, num, pieces);
    if (indian) {
      for (int i = 0; i < pieces.size(); i++) {
        JsObject piece = pieces.get(i);
        if (!"integer".equals(piece.get("type"))) continue;
        String digits = (String) piece.get("value");
        if (digits.length() <= 3) continue;
        pieces.remove(i);
        for (int j = 0; j < digits.length(); ) {
          int left = digits.length() - j;
          int next = j + (left <= 3 ? left : left % 2 == 0 ? 1 : 2);
          if (j > 0) pieces.add(i++, formatter.part("group", ","));
          pieces.add(i++, formatter.part("integer", digits.substring(j, next)));
          j = next;
        }
        break;
      }
      StringBuilder grouped = new StringBuilder();
      for (var piece : pieces) grouped.append(piece.get("value"));
      result = grouped.toString();
    }
    if (!nu.equals("latn")) {
      result = Digits.localize(result, nu);
      if (parts != null)
        for (var part : parts)
          part.properties.put("value", Digits.localize((String) part.get("value"), nu));
    }
    if (parentheses) {
      result = "(" + result + ")";
      if (parts != null) {
        parts.addFirst(formatter.part("literal", "("));
        parts.add(formatter.part("literal", ")"));
      }
    }
    if (!suffix.isEmpty()) {
      result += suffix;
      if (parts != null) {
        int i = 0;
        while (i < suffix.length() && Character.isSpaceChar(suffix.charAt(i))) i++;
        if (i > 0) parts.add(formatter.part("literal", suffix.substring(0, i)));
        parts.add(formatter.part("compact", suffix.substring(i)));
      }
    }
    if (!negative
        && (sign.equals("always")
            || sign.equals("exceptZero") && !zero && !Double.isNaN(num.doubleValue()))) {
      result = "+" + result;
      if (parts != null) parts.addFirst(formatter.part("plusSign", "+"));
    }
    if (scientific && resultNumber.number instanceof BigDecimal) {
      result += "E" + exponent;
      if (parts != null) {
        parts.add(formatter.part("exponentSeparator", "E"));
        if (exponent < 0) parts.add(formatter.part("exponentMinusSign", "-"));
        parts.add(formatter.part("exponentInteger", Integer.toString(Math.abs(exponent))));
      }
    }
    if (style.equals("unit")) {
      String[] units = formatter.getOption("unit").split("-per-");
      String lang = formatter.locale.getLanguage(), display = formatter.getOption("unitDisplay");
      boolean longForm = display.equals("long");
      String prefix = "",
          label =
              IntlNumberFormat.unitName(
                  formatter,
                  units[0],
                  lang,
                  longForm,
                  Math.abs(num.doubleValue()) != 1 || minPlaces > 0);
      if (units.length == 2) {
        String denominator = IntlNumberFormat.unitName(formatter, units[1], lang, longForm, false);
        if (!longForm) label += "/" + denominator;
        else if (lang.equals("ja") || lang.equals("ko") || lang.equals("zh")) {
          prefix =
              switch (lang) {
                case "ja" -> denominator + "速";
                case "ko" -> denominator + "속";
                default -> "每" + denominator;
              };
        } else label += (lang.equals("de") ? " pro " : " per ") + denominator;
      }
      String gap =
          lang.equals("ko")
                  || lang.equals("zh")
                  || lang.equals("ja")
                  || (!longForm
                      && (label.equals("%") || display.equals("narrow") && !lang.equals("de")))
              ? ""
              : " ";
      String preGap = prefix.isEmpty() || !lang.equals("ko") ? "" : " ";
      if (parts != null) {
        if (!preGap.isEmpty()) parts.addFirst(formatter.part("literal", preGap));
        if (!prefix.isEmpty()) parts.addFirst(formatter.part("unit", prefix));
        if (!gap.isEmpty()) parts.add(formatter.part("literal", gap));
        parts.add(formatter.part("unit", label));
      }
      result = prefix + preGap + result + gap + label;
    }
    return result;
  }

  static String unitName(
      IntlValue formatter, String unit, String lang, boolean full, boolean plural) {
    if (!full)
      return switch (unit) {
        case "kilometer" -> lang.equals("zh") ? "公里" : "km";
        case "day" -> lang.equals("en") && plural ? "days" : "day";
        case "year" -> "yr";
        case "month" -> "mo";
        case "week" -> "wk";
        case "millisecond" -> "ms";
        case "microsecond" -> "μs";
        case "nanosecond" -> "ns";
        case "hour" -> lang.equals("zh") ? "小時" : "h";
        case "percent" -> "%";
        case "kilogram" -> "kg";
        case "meter" -> "m";
        case "centimeter" -> "cm";
        case "gram" -> "g";
        case "second" -> "s";
        case "minute" -> "min";
        case "liter" -> "L";
        case "celsius" -> "°C";
        case "fahrenheit" -> "°F";
        case "mile" -> "mi";
        case "foot" -> "ft";
        default -> unit;
      };
    return switch (lang + "-" + unit) {
      case "ja-kilometer" -> "キロメートル";
      case "ko-kilometer" -> "킬로미터";
      case "zh-kilometer" -> "公里";
      case "de-kilometer" -> "Kilometer";
      case "ja-hour" -> "時";
      case "ko-hour" -> "시";
      case "zh-hour" -> "小時";
      case "de-hour" -> plural ? "Stunden" : "Stunde";
      default -> unit + (plural && !unit.equals("percent") ? "s" : "");
    };
  }

  static boolean sameAffix(IntlValue formatter, JsObject a, JsObject b) {
    return a.get("type").equals(b.get("type"))
        && a.get("value").equals(b.get("value"))
        && Set.of("currency", "plusSign", "minusSign", "literal", "unit", "percentSign")
            .contains(a.get("type"));
  }

  static Object numberRange(IntlValue formatter, Object x, Object y, boolean asParts) {
    List<JsObject> left = new ArrayList<>(), right = new ArrayList<>(), result = new ArrayList<>();
    String start = IntlNumberFormat.numeric(formatter, x, left),
        end = IntlNumberFormat.numeric(formatter, y, right);
    if (start.equals(end)) {
      result.add(formatter.part("approximatelySign", "~"));
      result.addAll(left);
    } else {
      String separator = formatter.locale.toLanguageTag().startsWith("pt-PT") ? " - " : "–";
      List<JsObject> suffix = new ArrayList<>();
      if ("currency".equals(formatter.getOption("style"))) {
        if (IntlNumberFormat.sameAffix(formatter, left.getFirst(), right.getFirst())
            && "currency".equals(left.getFirst().get("type"))) separator = " – ";
        else
          while (!left.isEmpty()
              && !right.isEmpty()
              && IntlNumberFormat.sameAffix(formatter, left.getFirst(), right.getFirst())) {
            result.add(left.removeFirst());
            right.removeFirst();
          }
        while (!left.isEmpty()
            && !right.isEmpty()
            && IntlNumberFormat.sameAffix(formatter, left.getLast(), right.getLast())) {
          suffix.addFirst(left.removeLast());
          right.removeLast();
        }
      }
      for (JsObject p : left) p.properties.put("source", "startRange");
      for (JsObject p : right) p.properties.put("source", "endRange");
      result.addAll(left);
      result.add(formatter.part("literal", separator));
      result.addAll(right);
      result.addAll(suffix);
    }
    if (asParts) {
      for (JsObject p : result) p.properties.putIfAbsent("source", "shared");
      return formatter.intl.r.elements(result.toArray());
    }
    StringBuilder text = new StringBuilder();
    for (JsObject p : result) text.append(p.get("value"));
    return text.toString();
  }
}
