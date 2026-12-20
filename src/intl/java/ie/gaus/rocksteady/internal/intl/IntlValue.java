package ie.gaus.rocksteady.internal.intl;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.intl.Intl.DURATION_UNITS;
import static ie.gaus.rocksteady.internal.intl.Intl.bad;
import static ie.gaus.rocksteady.internal.intl.Intl.type;
import static ie.gaus.rocksteady.internal.objects.JsObject.EMPTY_PROPERTIES;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.numericPrimitive;
import static ie.gaus.rocksteady.internal.runtime.Values.string;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;

import ie.gaus.rocksteady.internal.intl.Intl.Available;
import ie.gaus.rocksteady.internal.intl.Intl.Digits;
import ie.gaus.rocksteady.internal.intl.Intl.EmojiOrder;
import ie.gaus.rocksteady.internal.intl.Intl.EuropeanOrder;
import ie.gaus.rocksteady.internal.intl.Intl.Segments;
import ie.gaus.rocksteady.internal.intl.IntlLocale.CalendarNames;
import ie.gaus.rocksteady.internal.locale.LocaleData;
import ie.gaus.rocksteady.internal.locale.PluralRules;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.OptionalLibraries;
import ie.gaus.rocksteady.internal.time.CalendarSystem;
import ie.gaus.rocksteady.internal.time.TemporalFields;
import java.math.*;
import java.text.*;
import java.util.*;

final class IntlValue extends JsObject implements OptionalLibraries.Localized {
  final Intl intl;

  @Override
  public String kind() {
    return kind;
  }

  final String kind;
  Locale locale;
  JsObject opts;
  Builtin bound;
  LinkedHashMap<String, Object> settings = new LinkedHashMap<>();

  String setting(String n, String def, String choices) {
    String s = intl.opt(opts, n, def, choices);
    if (s != null) settings.put(n, s);
    return s;
  }

  String getOption(String n) {
    return (String) settings.get(n);
  }

  int digits(String n, int lo, int hi, int def) {
    Object x = intl.r.read(opts, n);
    double d = x == UNDEFINED ? def : number(x);
    if (!(d >= lo && d <= hi)) throw bad();
    settings.put(n, Math.floor(d));
    return (int) d;
  }

  String key(String n) {
    return switch (n) {
      case "calendar" -> "ca";
      case "firstDayOfWeek" -> "fw";
      case "collation" -> "co";
      case "hourCycle" -> "hc";
      case "caseFirst" -> "kf";
      case "numeric" -> "kn";
      default -> "nu";
    };
  }

  Object info(String name) {
    JsObject out = intl.obj();
    String region = LocaleData.region(locale);
    Locale regional =
        LocaleData.replace(
            locale.stripExtensions(), locale.getLanguage(), locale.getScript(), region);
    switch (name) {
      case "getTimeZones" -> {
        if (locale.getCountry().isEmpty()) return UNDEFINED;
        return intl.r.elements(LocaleData.zones(locale.getCountry()));
      }
      case "getTextInfo" -> {
        String direction = LocaleData.direction(locale);
        if (direction != null) out.properties.put("direction", direction);
        return out;
      }
      case "getWeekInfo" -> {
        int day = java.time.temporal.WeekFields.of(regional).getFirstDayOfWeek().getValue();
        Object override = field("firstDayOfWeek");
        int index = List.of("mon", "tue", "wed", "thu", "fri", "sat", "sun").indexOf(override);
        out.properties.put("firstDay", (double) (index < 0 ? day : index + 1));
        out.properties.put(
            "weekend",
            intl.r.elements(
                switch (region) {
                  case "IL",
                      "SA",
                      "EG",
                      "BH",
                      "QA",
                      "KW",
                      "DZ",
                      "IQ",
                      "JO",
                      "LY",
                      "OM",
                      "SD",
                      "SY",
                      "YE" ->
                      new Object[] {5d, 6d};
                  case "AF" -> new Object[] {4d, 5d};
                  case "IR" -> new Object[] {5d};
                  case "IN" -> new Object[] {7d};
                  default -> new Object[] {6d, 7d};
                }));
        return out;
      }
      case "getCalendars" -> {
        Object ca = field("calendar");
        if (ca != UNDEFINED) return intl.r.elements(new Object[] {ca});
        return intl.r.elements(
            switch (region) {
              case "TH" -> new Object[] {"buddhist", "gregory"};
              case "IR", "AF" -> new Object[] {"persian", "gregory", "islamic"};
              case "SA" -> new Object[] {"islamic-umalqura", "gregory", "islamic"};
              case "JP" -> new Object[] {"gregory", "japanese"};
              case "TW" -> new Object[] {"gregory", "roc", "chinese"};
              case "CN" -> new Object[] {"gregory", "chinese"};
              case "IL" -> new Object[] {"gregory", "hebrew", "islamic", "islamic-civil"};
              default -> new Object[] {"gregory"};
            });
      }
      case "getCollations" -> {
        Object co = field("collation");
        return intl.r.elements(
            co == UNDEFINED
                ? locale.getLanguage().equals("de")
                    ? new Object[] {"emoji", "eor", "phonebk"}
                    : new Object[] {"emoji", "eor"}
                : new Object[] {co});
      }
      case "getNumberingSystems" -> {
        Object nu = field("numberingSystem");
        if (nu == UNDEFINED && locale.getLanguage().equals("ar") && locale.getCountry().isEmpty())
          return intl.r.elements(new Object[] {"latn", "arab"});
        if (nu == UNDEFINED && locale.getLanguage().equals("hi"))
          return intl.r.elements(new Object[] {"latn", "deva"});
        return intl.r.elements(
            new Object[] {
              nu != UNDEFINED
                  ? nu
                  : locale.getLanguage().equals("ar")
                      ? "arab"
                      : switch (DecimalFormatSymbols.getInstance(locale).getZeroDigit()) {
                        case '٠' -> "arab";
                        case '۰' -> "arabext";
                        case '০' -> "beng";
                        default -> "latn";
                      }
            });
      }
      default -> {
        Object hc = field("hourCycle");
        boolean twelve =
            DateFormat.getTimeInstance(DateFormat.SHORT, regional) instanceof SimpleDateFormat f
                && f.toPattern().contains("a");
        if (region.equals("001")) twelve = locale.getLanguage().matches("en|ar");
        if (region.equals("GB") || region.equals("FR") || region.equals("DE")) twelve = false;
        if (region.equals("US")
            || region.equals("AU")
            || region.equals("CA") && !locale.getLanguage().equals("fr")) twelve = true;
        return intl.r.elements(new Object[] {hc != UNDEFINED ? hc : twelve ? "h12" : "h23"});
      }
    }
  }

  Object field(String n) {
    String v =
        switch (n) {
          case "baseName" -> locale.stripExtensions().toLanguageTag();
          case "language" -> locale.getLanguage().isEmpty() ? "und" : locale.getLanguage();
          case "region" -> locale.getCountry();
          case "variants" -> locale.getVariant().replace('_', '-');
          case "script" -> locale.getScript();
          default -> locale.getUnicodeLocaleType(key(n));
        };
    if (n.equals("numeric")) return "".equals(v) || "true".equals(v);
    return v == null || v.isEmpty() && Set.of("script", "region", "variants").contains(n)
        ? UNDEFINED
        : v;
  }

  IntlValue(Intl intl, JsObject p, String k, Object input, Object options) {
    super(intl.r, p, EMPTY_PROPERTIES);
    this.intl = intl;
    kind = k;
    if (k.equals("Locale")) {
      if (!(input instanceof String || input instanceof JsObject)) throw type();
      locale = intl.asLocale(input);
      JsObject opts = intl.options(options, true);
      try {
        Locale.Builder b = new Locale.Builder().setLocale(locale);
        for (String n :
            "language script region variants calendar collation firstDayOfWeek hourCycle caseFirst numeric numberingSystem"
                .split(" ")) {
          Object v = intl.r.read(opts, n);
          if (v == UNDEFINED) continue;
          String x = n.equals("numeric") ? (truth(v) ? "" : "false") : string(v);
          switch (n) {
            case "language" -> {
              if (!x.matches("[a-zA-Z]{2,3}|[a-zA-Z]{5,8}")) throw bad();
              b.setLanguage(x);
            }
            case "variants" -> {
              String[] items = x.toLowerCase(Locale.ROOT).split("-", -1);
              Set<String> seen = new HashSet<>();
              for (var part : items)
                if (!part.matches("[a-z0-9]{5,8}|[0-9][a-z0-9]{3}") || !seen.add(part)) throw bad();
              b.setVariant(String.join("_", items));
            }
            case "script" -> {
              if (x.isEmpty()) throw bad();
              b.setScript(x);
            }
            case "region" -> {
              if (x.isEmpty()) throw bad();
              b.setRegion(x);
            }
            default -> {
              if (n.equals("hourCycle") && !x.matches("h11|h12|h23|h24")
                  || n.equals("caseFirst") && !x.matches("upper|lower|false")) throw bad();
              if (n.equals("firstDayOfWeek") && x.matches("[0-7]"))
                x =
                    List.of("sun", "mon", "tue", "wed", "thu", "fri", "sat", "sun")
                        .get(Integer.parseInt(x));
              if (!n.equals("numeric") && !x.matches("(?i)[a-z0-9]{3,8}(-[a-z0-9]{3,8})*"))
                throw bad();
              b.setUnicodeLocaleKeyword(key(n), x.toLowerCase(Locale.ROOT));
            }
          }
        }
        locale = IntlLocale.canonical(b.build());
      } catch (IllformedLocaleException e) {
        throw bad();
      }
      return;
    }
    var list = intl.tags(input);
    opts =
        intl.options(
            options,
            List.of(
                    "DateTimeFormat",
                    "Collator",
                    "PluralRules",
                    "NumberFormat",
                    "RelativeTimeFormat")
                .contains(k));
    intl.matcher(opts, "localeMatcher", "lookup");
    locale =
        list.stream()
            .map(IntlLocale::parse)
            .filter(l -> Available.LANG.contains(l.getLanguage()))
            .findFirst()
            .orElse(Locale.getDefault(Locale.Category.FORMAT));
    settings.put("locale", locale.toLanguageTag());
    switch (k) {
      case "Collator" -> IntlCollator.collationOptions(this);
      case "ListFormat" -> {
        setting("type", "conjunction", "conjunction disjunction unit");
        style("long");
      }
      case "RelativeTimeFormat" -> {
        numbering();
        style("long");
        setting("numeric", "always", "always auto");
        settings.putLast("numberingSystem", getOption("numberingSystem"));
      }
      case "Segmenter" -> setting("granularity", "grapheme", "grapheme word sentence");
      case "DisplayNames" -> {
        style("long");
        if (setting("type", null, "language region script currency calendar dateTimeField") == null)
          throw type();
        setting("fallback", "code", "code none");
        setting("languageDisplay", "dialect", "dialect standard");
      }
      case "DurationFormat" -> {
        numbering();
        String st = setting("style", "short", "long short narrow digital");
        boolean chain = false;
        for (int i = 0; i < DURATION_UNITS.length; i++) {
          String field = DURATION_UNITS[i];
          boolean clock = i >= 4 && i <= 6, sub = i >= 7;
          String allowed =
              "long short narrow" + (clock ? " numeric 2-digit" : sub ? " numeric" : "");
          String mode = intl.opt(opts, field, null, allowed);
          String display = mode == null ? "auto" : "always";
          if (mode == null) {
            if (st.equals("digital")) {
              mode = i < 4 ? "short" : "numeric";
              if (clock) display = "always";
            } else mode = chain ? "numeric" : st;
          }
          boolean numeric = mode.equals("numeric") || mode.equals("2-digit");
          if (chain && !numeric) throw bad();
          if (chain && clock) mode = "2-digit";
          if (sub && numeric) display = "auto";
          settings.put(field, mode);
          String show = setting(field + "Display", display, "always auto");
          if (sub && numeric && show.equals("always")) throw bad();
          chain = numeric;
        }
        Object precision = intl.r.read(opts, "fractionalDigits");
        if (precision != UNDEFINED)
          settings.put(
              "fractionalDigits", (double) IntlNumberFormat.boundDigit(this, precision, 0, 9, 0));
      }
      case "DateTimeFormat" -> IntlDateTimeFormat.dateOptions(this);
      default -> IntlNumberFormat.numericOptions(this);
    }
    // Keep the resolved settings without retaining the caller's options graph.
    opts = null;
  }

  void style(String def) {
    setting("style", def, "long short narrow");
  }

  void flag(String name, boolean def) {
    Object v = intl.r.read(opts, name);
    settings.put(name, v == UNDEFINED ? def : truth(v));
  }

  void numbering() {
    if (kind.equals("NumberFormat")
        || kind.equals("RelativeTimeFormat")
        || kind.equals("DurationFormat")) {
      String ext = locale.getUnicodeLocaleType("nu");
      String requested = intl.opt(opts, "numberingSystem", null, null);
      if (requested != null && !requested.matches("[A-Za-z0-9]{3,8}(-[A-Za-z0-9]{3,8})*"))
        throw bad();
      locale = locale.stripExtensions();
      String nu =
          requested != null && Digits.ZERO.containsKey(requested)
              ? requested
              : ext != null && Digits.ZERO.containsKey(ext) ? ext : "latn";
      if (ext != null && nu.equals(ext))
        locale = new Locale.Builder().setLocale(locale).setUnicodeLocaleKeyword("nu", nu).build();
      settings.put("locale", locale.toLanguageTag());
      settings.put("numberingSystem", nu);
      return;
    }
    String nu = setting("numberingSystem", "latn", null);
    if (!nu.matches("[A-Za-z0-9]{3,8}(-[A-Za-z0-9]{3,8})*")) throw bad();
  }

  PluralRules pluralRules;

  boolean defaultDate, explicitZone, twelveHour;
  String hourCycle;

  JsObject part(String type, String value) {
    JsObject p = intl.obj();
    p.properties.put("type", type);
    p.properties.put("value", value);
    return p;
  }

  String formatted(Format format, Object v, List<JsObject> parts) {
    if (parts == null) return format.format(v);
    var it = format.formatToCharacterIterator(v);
    StringBuilder all = new StringBuilder();
    while (it.getIndex() < it.getEndIndex()) {
      intl.r.tick();
      int end = it.getRunLimit(), start = all.length();
      String type = "literal";
      for (var attr : it.getAllAttributeKeys())
        if (it.getAttribute(attr) != null) {
          if (attr == NumberFormat.Field.GROUPING_SEPARATOR) {
            type = "group";
            break;
          }
          if (attr == NumberFormat.Field.INTEGER)
            type =
                v instanceof Double d && !Double.isFinite(d)
                    ? d.isNaN() ? "nan" : "infinity"
                    : "integer";
          else if (attr == NumberFormat.Field.SIGN) type = "minusSign";
          else if (attr == NumberFormat.Field.DECIMAL_SEPARATOR) type = "decimal";
          else if (attr == NumberFormat.Field.FRACTION) type = "fraction";
          else if (attr == NumberFormat.Field.PERCENT) type = "percentSign";
          else if (attr == NumberFormat.Field.CURRENCY) type = "currency";
          else if (attr instanceof DateFormat.Field field)
            type =
                switch (field.getCalendarField()) {
                  case Calendar.ERA -> "era";
                  case Calendar.YEAR -> "year";
                  case Calendar.MONTH -> "month";
                  case Calendar.DATE -> "day";
                  case Calendar.DAY_OF_WEEK -> "weekday";
                  case Calendar.MINUTE -> "minute";
                  case Calendar.SECOND -> "second";
                  case Calendar.MILLISECOND -> "fractionalSecond";
                  case Calendar.AM_PM -> "dayPeriod";
                  default -> field == DateFormat.Field.TIME_ZONE ? "timeZoneName" : "hour";
                };
        }
      while (it.getIndex() < end) {
        all.append(it.current());
        it.next();
      }
      parts.add(part(type, all.substring(start)));
    }
    return all.toString();
  }

  String plural(Object primitive, boolean range) {
    IntlNumberFormat.Rounded result = IntlNumberFormat.rounded(this, primitive);
    if (!(result.number() instanceof BigDecimal decimal)) {
      if (range && Double.isNaN(result.number().doubleValue())) throw bad();
      return "other";
    }
    BigDecimal expanded = decimal.scaleByPowerOfTen(result.exponent());
    return pluralRules.select(
        expanded.setScale(Math.max(expanded.scale(), result.minPlaces())), result.exponent());
  }

  Object run(String n, Object[] args) {
    Object x = arg(args, 0), y = arg(args, 1);
    if (n.equals("compare")) {
      String a = IntlCollator.collationText(this, string(x)),
          b = IntlCollator.collationText(this, string(y));
      Collator c =
          getOption("collation").equals("eor")
              ? (Collator) EuropeanOrder.PROTOTYPE.clone()
              : getOption("collation").equals("emoji")
                  ? (Collator) EmojiOrder.PROTOTYPE.clone()
                  : Collator.getInstance(locale);
      c.setDecomposition(Collator.CANONICAL_DECOMPOSITION);
      c.setStrength(
          switch (getOption("sensitivity")) {
            case "base" -> 0;
            case "accent" -> 1;
            default -> 2;
          });
      if (c.getStrength() == Collator.TERTIARY
          && !getOption("caseFirst").equals("false")
          && a.equalsIgnoreCase(b)) {
        for (int i = 0; i < Math.min(a.length(), b.length()); i++)
          if (a.charAt(i) != b.charAt(i))
            return Character.isUpperCase(a.charAt(i)) == getOption("caseFirst").equals("upper")
                ? -1d
                : 1d;
      }
      return (double) Integer.signum(IntlCollator.collate(this, c, a, b));
    }
    if (n.equals("of")) {
      String code = string(x);
      String name;
      try {
        name =
            switch (getOption("type")) {
              case "language" -> {
                if (code.matches("(?i).*-[a-z0-9](-.*)?")) throw bad();
                yield IntlLocale.parse(code).getDisplayName(locale);
              }
              case "region" -> {
                if (code.isEmpty()) throw bad();
                yield new Locale.Builder().setRegion(code).build().getDisplayCountry(locale);
              }
              case "script" -> {
                if (code.isEmpty()) throw bad();
                yield new Locale.Builder().setScript(code).build().getDisplayScript(locale);
              }
              case "currency" -> {
                if (!code.matches("[A-Za-z]{3}")) throw bad();
                Currency currency = Currency.getInstance(code.toUpperCase(Locale.ROOT));
                yield currency.getDisplayName(locale);
              }
              case "calendar" -> {
                if (!code.matches("[a-zA-Z0-9]{3,8}(-[a-zA-Z0-9]{3,8})*")) throw bad();
                try {
                  String id = CalendarSystem.parse(code).id;
                  yield CalendarNames.entries.getOrDefault(locale.getLanguage() + ":" + id, code);
                } catch (java.time.DateTimeException unknown) {
                  yield code;
                }
              }
              default -> {
                if (!code.matches(
                    "era|year|quarter|month|weekOfYear|weekday|day|dayPeriod|hour|minute|second|timeZoneName"))
                  throw bad();
                yield code;
              }
            };
      } catch (IllformedLocaleException e) {
        throw bad();
      } catch (IllegalArgumentException e) {
        return getOption("fallback").equals("none") ? UNDEFINED : code;
      }
      if (getOption("type").equals("currency")) return name;
      return name.equals(code) && getOption("fallback").equals("none") ? UNDEFINED : name;
    }
    if (n.equals("segment")) return intl.new Segments(string(x), getOption("granularity"), locale);
    List<JsObject> parts = n.endsWith("Parts") ? new ArrayList<>() : null;
    String result;
    if (n.contains("Range")) {
      if (x == UNDEFINED || y == UNDEFINED) throw type();
      if (kind.equals("DateTimeFormat")) {
        if (!(x instanceof TemporalFields)) x = number(x);
        if (!(y instanceof TemporalFields)) y = number(y);
        if (x instanceof TemporalFields || y instanceof TemporalFields) {
          if (!(x instanceof TemporalFields a
              && y instanceof TemporalFields b
              && a.kind().equals(b.kind())))
            throw new GuestException("TypeError", "Invalid Temporal value or receiver");
          if (a.calendar() != b.calendar())
            throw new GuestException("RangeError", "Temporal value out of range");
        }
      }
      if (kind.equals("NumberFormat")) {
        x = numericPrimitive(x);
        y = numericPrimitive(y);
        if (!(x instanceof BigInteger) && Double.isNaN(number(x))
            || !(y instanceof BigInteger) && Double.isNaN(number(y))) throw bad();
        return IntlNumberFormat.numberRange(this, x, y, parts != null);
      }
      if (kind.equals("DateTimeFormat"))
        return IntlDateTimeFormat.dateRange(this, x, y, parts != null);
      Object from = numericPrimitive(x), to = numericPrimitive(y);
      return PluralRules.range(locale, plural(from, true), plural(to, true));
    } else result = formatValue(x, y, parts);
    return parts == null ? result : intl.r.elements(parts.toArray());
  }

  String formatValue(Object x, Object y, List<JsObject> parts) {
    if (kind.equals("RelativeTimeFormat"))
      return IntlRelativeTimeFormat.relative(this, x, y, parts);
    if (kind.equals("ListFormat")) return IntlListFormat.list(this, x, parts);
    if (kind.equals("DurationFormat")) return IntlDurationFormat.duration(this, x, parts);
    if (kind.equals("NumberFormat")) return IntlNumberFormat.numeric(this, x, parts);
    if (kind.equals("DateTimeFormat")) return IntlDateTimeFormat.date(this, x, parts);
    String result = plural(numericPrimitive(x), false);
    if (parts != null && !result.isEmpty()) parts.add(part("literal", result));
    return result;
  }
}
