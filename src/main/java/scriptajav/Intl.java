package scriptajav;

import static scriptajav.Engine.*;

import java.math.*;
import java.text.*;
import java.time.*;
import java.util.*;
import scriptajav.Engine.Error;

/** Locale services backed by the JDK locale data. */
final class Intl {
  final Realm r;
  final Obj intl;
  private static final String UNITS =
      "acre bit byte celsius centimeter day degree fahrenheit fluid-ounce foot gallon gigabit"
          + " gigabyte gram hectare hour inch kilobit kilobyte kilogram kilometer liter megabit"
          + " megabyte meter microsecond mile mile-scandinavian milliliter millimeter millisecond"
          + " minute month nanosecond ounce percent petabyte pound second stone terabit terabyte"
          + " week yard year";
  private static final String FIELDS =
      "years months weeks days hours minutes seconds milliseconds microseconds nanoseconds";

  private static Error bad() {
    return new Error("RangeError", "Invalid internationalization option");
  }

  private static Error type() {
    return new Error("TypeError", "Invalid internationalization argument");
  }

  Obj obj() {
    return new Obj(r, r.objectPrototype);
  }

  void prop(Obj o, Object k, Object v, Attributes a) {
    o.properties.put(k, v);
    o.setAttributes(k, a);
  }

  void getter(Obj p, String n, NativeBody b) {
    prop(p, n, new Accessor(new Builtin(r, "get " + n, 0, b), null), Attributes.INFO);
  }

  Intl(Realm realm) {
    r = realm;
    intl = obj();
    r.install("Intl", intl);
    prop(intl, r.tagKey, "Intl", Attributes.INFO);
    r.method(intl, "getCanonicalLocales", 1, (s, a) -> r.elements(tags(arg(a, 0)).toArray()));
    r.method(
        intl,
        "supportedValuesOf",
        1,
        (s, a) -> {
          TreeSet<String> values = new TreeSet<>();
          switch (string(arg(a, 0))) {
            case "currency" ->
                Currency.getAvailableCurrencies().forEach(c -> values.add(c.getCurrencyCode()));
            case "unit" -> values.addAll(List.of(UNITS.split(" ")));
            case "timeZone" ->
                ZoneId.getAvailableZoneIds().stream()
                    .filter(z -> z.contains("/") && !z.startsWith("Etc/"))
                    .forEach(values::add);
            case "calendar" -> {
              for (CalendarMath calendar : CalendarMath.values()) values.add(calendar.id);
            }
            case "numberingSystem" -> {
              for (Locale l : Locale.getAvailableLocales()) {
                String nu = l.getUnicodeLocaleType("nu");
                if (nu != null) values.add(nu);
              }
              values.add("latn");
            }
            case "collation" -> {
              for (Locale l : Locale.getAvailableLocales()) {
                String co = l.getUnicodeLocaleType("co");
                if (co != null) values.add(co);
              }
            }
            default -> throw bad();
          }
          return r.elements(values.toArray());
        });
    for (String k :
        "Locale NumberFormat Collator DateTimeFormat PluralRules ListFormat RelativeTimeFormat Segmenter DisplayNames DurationFormat"
            .split(" ")) install(k);
  }

  static Locale parse(String tag) {
    if (!tag.matches("(?i)(?:[a-z]{2,3}|[a-z]{5,8})(?:-[a-z0-9]{1,8})*")) throw bad();
    Set<String> singles = new HashSet<>(), variants = new HashSet<>();
    boolean ext = false, language = true;
    for (String part : tag.toLowerCase(Locale.ROOT).split("-")) {
      if (language) {
        language = false;
        continue;
      }
      if (part.equals("x")) break;
      if (part.length() == 1) {
        if (!singles.add(part)) throw bad();
        ext = true;
      } else if (!ext
          && (part.length() >= 5 || part.length() == 4 && Character.isDigit(part.charAt(0)))
          && !variants.add(part)) throw bad();
    }
    try {
      Locale l = new Locale.Builder().setLanguageTag(tag).build();
      if (tag.matches("(?i)[a-z]{2,3}-[a-z]{3}(-.*)?")) throw bad();
      return l;
    } catch (IllformedLocaleException e) {
      throw bad();
    }
  }

  List<String> tags(Object v) {
    if (v == UNDEFINED) return List.of();
    if (v instanceof String || v instanceof Value t && t.kind.equals("Locale"))
      return List.of(parse(string(v)).toLanguageTag());
    Obj list = r.box(v);
    Set<String> out = new LinkedHashSet<>();
    long length = r.lengthOf(list);
    for (long i = 0; i < length; i++) {
      r.tick();
      String key = Long.toString(i);
      if (!list.has(key)) continue;
      Object tag = r.read(list, key);
      if (!(tag instanceof String || tag instanceof Obj)) throw type();
      out.add(parse(string(tag)).toLanguageTag());
    }
    return List.copyOf(out);
  }

  static class Available {
    static final Set<String> LANG = new HashSet<>();

    static {
      for (Locale l : Locale.getAvailableLocales()) LANG.add(l.getLanguage());
    }
  }

  Obj options(Object v, boolean coerce) {
    if (v == UNDEFINED) return new Obj(r, null);
    return coerce ? r.box(v) : r.requireObject(v);
  }

  String opt(Obj o, String key, String def, String choices) {
    Object v = r.read(o, key);
    if (v == UNDEFINED) return def;
    String s = string(v);
    if (choices != null && !List.of(choices.split(" ")).contains(s)) throw bad();
    return s;
  }

  private void matcher(Obj options, String property, String alternative) {
    String mode = opt(options, property, "best fit", null);
    if (!mode.equals("best fit") && !mode.equals(alternative)) throw bad();
  }

  Value check(Object v, String kind) {
    if (v instanceof Value t && t.kind.equals(kind)) return t;
    throw type();
  }

  Object localTemporal(Temporal.Value t, Object[] args) {
    Value formatter = new Value(r.objectPrototype, "DateTimeFormat", arg(args, 0), arg(args, 1));
    if (t.kind.equals("ZonedDateTime")) {
      if (formatter.explicitZone) throw type();
      formatter.settings.put("timeZone", t.zone.getId());
    }
    return formatter.temporalDate(t, null);
  }

  Object localDate(double t, String method, Object[] args) {
    Obj defaults = arg(args, 1) == UNDEFINED ? new Obj(r, null) : new Obj(r, r.box(args[1]));
    boolean date = !method.equals("toLocaleTimeString"),
        time = !method.equals("toLocaleDateString");
    boolean empty = true;
    for (String key :
        "weekday year month day dayPeriod hour minute second fractionalSecondDigits dateStyle timeStyle"
            .split(" ")) {
      if (r.read(defaults, key) == UNDEFINED) continue;
      if (!date && key.equals("dateStyle") || !time && key.equals("timeStyle")) throw type();
      empty = false;
    }
    if (empty) {
      if (date)
        for (String key : List.of("year", "month", "day")) defaults.properties.put(key, "numeric");
      if (time)
        for (String key : List.of("hour", "minute", "second"))
          defaults.properties.put(key, "numeric");
    }
    return new Value(r.objectPrototype, "DateTimeFormat", arg(args, 0), defaults).date(t, null);
  }

  Object format(Object v, Object[] args) {
    return new Value(r.objectPrototype, "NumberFormat", arg(args, 0), arg(args, 1))
        .numeric(v, null);
  }

  void install(String k) {
    Obj p = obj();
    boolean loc = k.equals("Locale");
    NativeBody make = (s, a) -> new Value(p, k, arg(a, 0), arg(a, 1));
    Builtin c =
        new Builtin(
            r,
            k,
            loc ? 1 : 0,
            switch (k) {
              case "NumberFormat", "Collator", "DateTimeFormat" -> make;
              default ->
                  (s, a) -> {
                    throw type();
                  };
            });
    c.construct = make;
    prop(intl, k, c, Attributes.METHOD);
    prop(c, "prototype", p, Attributes.FIXED);
    prop(p, "constructor", c, Attributes.METHOD);
    prop(p, r.tagKey, "Intl." + k, Attributes.INFO);
    if (loc) {
      for (String name :
          "getCalendars getCollations getHourCycles getNumberingSystems getTextInfo getWeekInfo"
              .split(" ")) r.method(p, name, 0, (s, a) -> check(s, k).info(name));
      r.method(p, "toString", 0, (s, a) -> check(s, k).locale.toLanguageTag());
      for (String n :
          "language script region baseName calendar collation hourCycle caseFirst numeric numberingSystem"
              .split(" ")) getter(p, n, (s, a) -> check(s, k).field(n));
      return;
    }
    r.method(
        c,
        "supportedLocalesOf",
        1,
        (s, a) -> {
          var list = tags(arg(a, 0));
          matcher(options(arg(a, 1), true), "localeMatcher", "lookup");
          return r.elements(
              list.stream().filter(t -> Available.LANG.contains(parse(t).getLanguage())).toArray());
        });
    r.method(
        p,
        "resolvedOptions",
        0,
        (s, a) -> {
          Obj out = obj();
          out.properties.putAll(check(s, k).settings);
          return out;
        });
    if (List.of("NumberFormat", "Collator", "DateTimeFormat").contains(k)) {
      String n = k.equals("Collator") ? "compare" : "format";
      getter(
          p,
          n,
          (s, a) -> {
            Value v = check(s, k);
            if (v.bound == null)
              v.bound =
                  new Builtin(
                      r, "", n.equals("compare") ? 2 : 1, (ignored, args) -> v.run(n, args));
            return v.bound;
          });
    }
    for (String n :
        (switch (k) {
              case "Collator" -> "";
              case "Segmenter" -> "segment";
              case "DisplayNames" -> "of";
              case "PluralRules" -> "select selectRange";
              case "NumberFormat", "DateTimeFormat" ->
                  "formatToParts formatRange formatRangeToParts";
              default -> "format formatToParts";
            })
            .split(" "))
      if (!n.isEmpty())
        r.method(
            p,
            n,
            n.contains("Range") || k.equals("RelativeTimeFormat")
                ? 2
                : n.equals("format") && k.equals("ListFormat") ? 0 : 1,
            (s, a) -> check(s, k).run(n, a));
  }

  final class Value extends Obj {
    final String kind;
    Locale locale;
    Obj opts;
    Builtin bound;
    Map<String, Object> settings = new LinkedHashMap<>();

    String setting(String n, String def, String choices) {
      String s = opt(opts, n, def, choices);
      if (s != null) settings.put(n, s);
      return s;
    }

    String getOption(String n) {
      return (String) settings.get(n);
    }

    int digits(String n, int lo, int hi, int def) {
      Object x = r.read(opts, n);
      double d = x == UNDEFINED ? def : number(x);
      if (!(d >= lo && d <= hi)) throw bad();
      settings.put(n, Math.floor(d));
      return (int) d;
    }

    String key(String n) {
      return switch (n) {
        case "calendar" -> "ca";
        case "collation" -> "co";
        case "hourCycle" -> "hc";
        case "caseFirst" -> "kf";
        case "numeric" -> "kn";
        default -> "nu";
      };
    }

    Object info(String name) {
      Obj out = obj();
      var week = java.time.temporal.WeekFields.of(locale);
      switch (name) {
        case "getTextInfo" -> {
          out.properties.put(
              "direction", locale.getLanguage().matches("ar|he|fa|ur|ps|yi|sd|ug") ? "rtl" : "ltr");
          return out;
        }
        case "getWeekInfo" -> {
          out.properties.put("firstDay", (double) week.getFirstDayOfWeek().getValue());
          out.properties.put("minimalDays", (double) week.getMinimalDaysInFirstWeek());
          out.properties.put(
              "weekend",
              r.elements(
                  locale.getCountry().matches("IL|SA|EG|BH|QA|KW")
                      ? new Object[] {5d, 6d}
                      : new Object[] {6d, 7d}));
          return out;
        }
        case "getCalendars" -> {
          String cal = Calendar.getInstance(locale).getCalendarType();
          return r.elements(new Object[] {cal.equals("gregory") ? "gregory" : cal});
        }
        case "getCollations" -> {
          Object co = field("collation");
          return r.elements(co == UNDEFINED ? new Object[] {} : new Object[] {co});
        }
        case "getNumberingSystems" -> {
          Object nu = field("numberingSystem");
          return r.elements(
              new Object[] {
                nu != UNDEFINED
                    ? nu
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
              DateFormat.getTimeInstance(DateFormat.SHORT, locale) instanceof SimpleDateFormat f
                  && f.toPattern().contains("a");
          return r.elements(new Object[] {hc != UNDEFINED ? hc : twelve ? "h12" : "h23"});
        }
      }
    }

    Object field(String n) {
      String v =
          switch (n) {
            case "baseName" -> locale.stripExtensions().toLanguageTag();
            case "language" -> locale.getLanguage().isEmpty() ? "und" : locale.getLanguage();
            case "region" -> locale.getCountry();
            case "script" -> locale.getScript();
            default -> locale.getUnicodeLocaleType(key(n));
          };
      if (n.equals("numeric")) return "".equals(v) || "true".equals(v);
      return v == null || v.isEmpty() ? UNDEFINED : v;
    }

    Value(Obj p, String k, Object input, Object options) {
      super(r, p);
      kind = k;
      if (k.equals("Locale")) {
        if (!(input instanceof String || input instanceof Obj)) throw type();
        locale = parse(string(input));
        Obj opts = options(options, true);
        try {
          Locale.Builder b = new Locale.Builder().setLocale(locale);
          for (String n :
              "language script region calendar collation hourCycle caseFirst numeric numberingSystem"
                  .split(" ")) {
            Object v = r.read(opts, n);
            if (v == UNDEFINED) continue;
            String x = n.equals("numeric") ? (truth(v) ? "" : "false") : string(v);
            switch (n) {
              case "language" -> {
                if (!x.matches("[a-zA-Z]{2,3}|[a-zA-Z]{5,8}")) throw bad();
                b.setLanguage(x);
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
                b.setUnicodeLocaleKeyword(key(n), x);
              }
            }
          }
          locale = b.build();
        } catch (IllformedLocaleException e) {
          throw bad();
        }
        return;
      }
      var list = tags(input);
      opts = options(options, List.of("DateTimeFormat", "Collator", "PluralRules").contains(k));
      matcher(opts, "localeMatcher", "lookup");
      locale =
          list.stream()
              .map(Intl::parse)
              .filter(l -> Available.LANG.contains(l.getLanguage()))
              .findFirst()
              .orElse(Locale.getDefault(Locale.Category.FORMAT));
      settings.put("locale", locale.toLanguageTag());
      switch (k) {
        case "Collator" -> {
          setting("usage", "sort", "sort search");
          setting("collation", "default", null);
          flag("numeric", false);
          setting("caseFirst", "false", "upper lower false");
          setting("sensitivity", "variant", "base accent case variant");
          flag("ignorePunctuation", false);
        }
        case "ListFormat" -> {
          setting("type", "conjunction", "conjunction disjunction unit");
          style("long");
        }
        case "RelativeTimeFormat" -> {
          numbering();
          style("long");
          setting("numeric", "always", "always auto");
        }
        case "Segmenter" -> setting("granularity", "grapheme", "grapheme word sentence");
        case "DisplayNames" -> {
          style("long");
          if (setting("type", null, "language region script currency calendar dateTimeField")
              == null) throw type();
          setting("fallback", "code", "code none");
          setting("languageDisplay", "dialect", "dialect standard");
        }
        case "DurationFormat" -> {
          numbering();
          String st = setting("style", "short", "long short narrow digital");
          for (String f : FIELDS.split(" ")) {
            boolean time = f.matches("hours|minutes|seconds");
            String mode =
                setting(
                    f,
                    st.equals("digital") ? (time ? "2-digit" : "short") : st,
                    "long short narrow"
                        + (time
                            ? " numeric 2-digit"
                            : f.matches("milliseconds|microseconds|nanoseconds")
                                ? " numeric"
                                : ""));
            setting(f + "Display", mode.equals("2-digit") ? "always" : "auto", "always auto");
          }
          digits("fractionalDigits", 0, 9, 0);
        }
        case "DateTimeFormat" -> dateOptions();
        default -> numericOptions();
      }
      // Keep the resolved settings without retaining the caller's options graph.
      opts = null;
    }

    void style(String def) {
      setting("style", def, "long short narrow");
    }

    void flag(String name, boolean def) {
      Object v = r.read(opts, name);
      settings.put(name, v == UNDEFINED ? def : truth(v));
    }

    void numbering() {
      String nu = setting("numberingSystem", "latn", null);
      if (!nu.matches("[A-Za-z0-9]{3,8}(-[A-Za-z0-9]{3,8})*")) throw bad();
    }

    void numericOptions() {
      boolean plural = kind.equals("PluralRules");
      int places = 3;
      if (plural) setting("type", "cardinal", "cardinal ordinal");
      else {
        numbering();
        String style = setting("style", "decimal", "decimal percent currency unit");
        String currency = opt(opts, "currency", null, null);
        if (currency == null && style.equals("currency")) throw type();
        if (currency != null && !currency.matches("[a-zA-Z]{3}")) throw bad();
        if (style.equals("currency")) {
          currency = currency.toUpperCase(Locale.ROOT);
          settings.put("currency", currency);
          places = 2;
          try {
            places = Math.max(0, Currency.getInstance(currency).getDefaultFractionDigits());
          } catch (IllegalArgumentException ignored) {
          }
        }
        if (style.equals("percent")) places = 0;
        setting("currencyDisplay", "symbol", "code symbol narrowSymbol name");
        setting("currencySign", "standard", "standard accounting");
        String unit = opt(opts, "unit", null, null);
        if (unit == null && style.equals("unit")) throw type();
        if (unit != null) {
          String[] parts = unit.split("-per-", -1);
          if (parts.length > 2) throw bad();
          for (String part : parts) if (!List.of(UNITS.split(" ")).contains(part)) throw bad();
          if (style.equals("unit")) settings.put("unit", unit);
        }
        setting("unitDisplay", "short", "short narrow long");
        setting("notation", "standard", "standard scientific engineering compact");
      }
      digits("minimumIntegerDigits", 1, 21, 1);
      Object min = r.read(opts, "minimumFractionDigits"),
          max = r.read(opts, "maximumFractionDigits"),
          ms = r.read(opts, "minimumSignificantDigits"),
          xs = r.read(opts, "maximumSignificantDigits");
      int step = digits("roundingIncrement", 1, 5000, 1);
      if (!List.of(1, 2, 5, 10, 20, 25, 50, 100, 200, 250, 500, 1000, 2000, 2500, 5000)
          .contains(step)) throw bad();
      setting(
          "roundingMode",
          "halfExpand",
          "ceil floor expand trunc halfCeil halfFloor halfExpand halfTrunc halfEven");
      String priority = setting("roundingPriority", "auto", "auto morePrecision lessPrecision");
      setting("trailingZeroDisplay", "auto", "auto stripIfInteger");
      if (ms != UNDEFINED || xs != UNDEFINED || !priority.equals("auto")) {
        if (step != 1) throw type();
        int m = boundDigit(ms, 1, 21, 1);
        settings.put("minimumSignificantDigits", (double) m);
        settings.put("maximumSignificantDigits", (double) boundDigit(xs, m, 21, 21));
      }
      if (!settings.containsKey("minimumSignificantDigits") || !priority.equals("auto")) {
        int lower = boundDigit(min, 0, 100, "currency".equals(settings.get("style")) ? places : 0);
        int upper = boundDigit(max, 0, 100, step != 1 ? lower : Math.max(places, lower));
        if (min == UNDEFINED) lower = Math.min(lower, upper);
        if (lower > upper || step != 1 && lower != upper) throw bad();
        settings.put("minimumFractionDigits", (double) lower);
        settings.put("maximumFractionDigits", (double) upper);
      }
      if (plural) {
        settings.put("pluralCategories", r.elements(new Object[] {"one", "other"}));
        return;
      }
      setting("compactDisplay", "short", "short long");
      Object group = r.read(opts, "useGrouping");
      String grouping =
          group == UNDEFINED
              ? "auto"
              : !truth(group) ? "false" : Boolean.TRUE.equals(group) ? "always" : string(group);
      if (!grouping.matches("true|false|auto|min2|always")) throw bad();
      settings.put(
          "useGrouping",
          group != UNDEFINED && !truth(group)
              ? false
              : grouping.matches("true|false") ? "auto" : grouping);
      setting("signDisplay", "auto", "auto never always exceptZero negative");
    }

    int boundDigit(Object value, int lo, int hi, int def) {
      if (value == UNDEFINED) return def;
      double d = number(value);
      if (!(d >= lo && d <= hi)) throw bad();
      return (int) d;
    }

    boolean defaultDate, explicitZone, twelveHour;

    void dateOptions() {
      String cal =
          setting(
              "calendar",
              Objects.requireNonNullElse(locale.getUnicodeLocaleType("ca"), "gregory"),
              null);
      if (!cal.matches("[a-zA-Z0-9]{3,8}(-[a-zA-Z0-9]{3,8})*")) throw bad();
      numbering();
      Object hour = r.read(opts, "hour12");
      setting("hourCycle", null, "h11 h12 h23 h24");
      String zone = setting("timeZone", null, null);
      explicitZone = zone != null;
      if (!explicitZone) {
        zone = ZoneId.systemDefault().getId();
        settings.put("timeZone", zone);
      }
      try {
        ZoneId.of(zone);
      } catch (DateTimeException e) {
        throw bad();
      }
      boolean components = false;
      for (String n :
          "weekday era year month day dayPeriod hour minute second fractionalSecondDigits timeZoneName"
              .split(" ")) {
        if (n.equals("fractionalSecondDigits")) {
          Object v = r.read(opts, n);
          if (v != UNDEFINED) {
            settings.put(n, (double) boundDigit(v, 1, 3, 0));
            components = true;
          }
          continue;
        }
        if (setting(
                n,
                null,
                switch (n) {
                  case "weekday", "era", "dayPeriod" -> "long short narrow";
                  case "month" -> "numeric 2-digit long short narrow";
                  case "timeZoneName" ->
                      "long short shortOffset longOffset shortGeneric longGeneric";
                  default -> "numeric 2-digit";
                })
            != null) components = true;
      }
      matcher(opts, "formatMatcher", "basic");
      String ds = setting("dateStyle", null, "full long medium short"),
          ts = setting("timeStyle", null, "full long medium short");
      defaultDate = ds == null && ts == null && !components;
      if (ds != null || ts != null) {
        if (components) throw type();
      } else if (!components)
        for (String n : List.of("year", "month", "day")) settings.put(n, "numeric");
      String cycle = getOption("hourCycle");
      twelveHour =
          hour != UNDEFINED
              ? truth(hour)
              : cycle != null
                  ? cycle.startsWith("h1")
                  : DateFormat.getTimeInstance(DateFormat.SHORT, locale)
                          instanceof SimpleDateFormat f
                      && f.toPattern().contains("a");
      if (settings.containsKey("hour") || ts != null) settings.put("hour12", twelveHour);
    }

    String temporalDate(Temporal.Value t, List<Obj> parts) {
      String kind = t.kind;
      boolean instant = t.epoch != null,
          time = kind.equals("PlainTime"),
          ym = kind.equals("PlainYearMonth"),
          md = kind.equals("PlainMonthDay");
      if (!instant
          && !time
          && (ym || md || t.cal != CalendarMath.ISO8601)
          && !t.cal.id.equals(getOption("calendar"))) throw bad();
      boolean clock = instant || time || kind.equals("PlainDateTime");

      Instant point =
          instant
              ? t.epoch
              : (time
                      ? LocalDate.of(1970, 1, 1).atTime(t.dt.toLocalTime())
                      : clock ? t.dt : t.dt.toLocalDate().atTime(12, 0))
                  .toInstant(ZoneOffset.UTC);
      Map<String, Object> fields = new LinkedHashMap<>(settings);
      if (!instant) {
        fields.remove("timeZoneName");
        fields.put("timeZone", "UTC");
      }
      boolean defaults =
          defaultDate
              || Collections.disjoint(
                  fields.keySet(),
                  List.of(
                      "year",
                      "month",
                      "day",
                      "weekday",
                      "hour",
                      "minute",
                      "second",
                      "fractionalSecondDigits",
                      "dayPeriod",
                      "timeStyle",
                      "dateStyle"));
      if (defaults && !time)
        for (String n : List.of("year", "month", "day")) fields.put(n, "numeric");
      if (!clock)
        for (String n :
            List.of(
                "hour",
                "minute",
                "second",
                "dayPeriod",
                "fractionalSecondDigits",
                "timeStyle",
                "hour12")) fields.remove(n);
      if (time)
        for (String n : List.of("year", "month", "day", "era", "weekday", "dateStyle"))
          fields.remove(n);
      if (ym || md) {
        fields.remove("weekday");
        fields.remove(ym ? "day" : "year");
        if (md) fields.remove("era");
        if (fields.remove("dateStyle") != null) {
          fields.put("month", "numeric");
          fields.put(ym ? "year" : "day", "numeric");
        }
      }
      if (defaults && clock) {
        for (String n : List.of("hour", "minute", "second")) fields.put(n, "numeric");
        fields.put("hour12", twelveHour);
        if (kind.equals("ZonedDateTime")) fields.put("timeZoneName", "short");
      }
      if (Collections.disjoint(
          fields.keySet(),
          List.of(
              "year",
              "month",
              "day",
              "weekday",
              "era",
              "hour",
              "minute",
              "second",
              "fractionalSecondDigits",
              "dayPeriod",
              "timeStyle",
              "dateStyle",
              "timeZoneName"))) throw type();
      return renderDate(point.toEpochMilli(), fields, parts);
    }

    String date(Object x, List<Obj> parts) {
      if (x instanceof Temporal.Value t) {
        if (t.kind.equals("Duration") || t.kind.equals("ZonedDateTime")) throw type();
        return temporalDate(t, parts);
      }
      double d = x == UNDEFINED ? System.currentTimeMillis() : number(x);
      if (!(Math.abs(d) <= 8.64e15)) throw bad();
      return renderDate((long) d, settings, parts);
    }

    String renderDate(long d, Map<String, Object> fields, List<Obj> parts) {
      int ds = dateStyle(fields, "dateStyle"), ts = dateStyle(fields, "timeStyle");
      DateFormat f;
      if (ds >= 0 || ts >= 0)
        f =
            ds < 0
                ? DateFormat.getTimeInstance(ts, locale)
                : ts < 0
                    ? DateFormat.getDateInstance(ds, locale)
                    : DateFormat.getDateTimeInstance(ds, ts, locale);
      else {
        String patternOrder =
            DateFormat.getDateInstance(DateFormat.SHORT, locale)
                    instanceof SimpleDateFormat shortDate
                ? shortDate.toPattern()
                : "y/M/d";
        String separator =
            patternOrder.contains(".") ? "." : patternOrder.contains("-") ? "-" : "/";
        StringJoiner date = new StringJoiner(separator), time = new StringJoiner(":");
        List<String> order = new ArrayList<>(List.of("year", "month", "day"));
        order.sort(
            Comparator.comparingInt(
                n -> patternOrder.indexOf(n.equals("month") ? 'M' : n.charAt(0))));
        for (String n : order) {
          String v = (String) fields.get(n);
          if (v != null)
            date.add(
                switch (n) {
                  case "month" ->
                      switch (v) {
                        case "long" -> "MMMM";
                        case "short" -> "MMM";
                        case "2-digit" -> "MM";
                        default -> "M";
                      };
                  case "year" -> v.equals("2-digit") ? "yy" : "y";
                  default -> v.equals("2-digit") ? "dd" : "d";
                });
        }
        boolean twelve = Boolean.TRUE.equals(fields.get("hour12"));
        if (fields.containsKey("hour")) time.add(twelve ? "h" : "HH");
        if (fields.containsKey("minute")) time.add("mm");
        if (fields.containsKey("second")) time.add("ss");
        String pattern =
            ((fields.containsKey("weekday") ? "EEEE " : "")
                    + date
                    + (fields.containsKey("era") ? " G" : "")
                    + (date.length() > 0 && time.length() > 0 && locale.getLanguage().equals("en")
                        ? ", "
                        : " ")
                    + time
                    + (twelve && time.length() > 0
                        ? (locale.getLanguage().equals("en") ? "\u202fa" : " a")
                        : "")
                    + (fields.containsKey("timeZoneName") ? " z" : ""))
                .trim();
        f = new SimpleDateFormat(pattern, locale);
      }
      if (f.getCalendar() instanceof GregorianCalendar g)
        g.setGregorianChange(new Date(Long.MIN_VALUE));
      f.setTimeZone(TimeZone.getTimeZone(ZoneId.of((String) fields.get("timeZone"))));
      return formatted(f, new Date(d), parts);
    }

    int dateStyle(Map<String, Object> fields, String n) {
      return List.of("full", "long", "medium", "short")
          .indexOf(Objects.toString(fields.get(n), ""));
    }

    String numeric(Object x, List<Obj> parts) {
      String style = getOption("style");
      NumberFormat f =
          switch (style) {
            case "currency" -> NumberFormat.getCurrencyInstance(locale);
            case "percent" -> NumberFormat.getPercentInstance(locale);
            default ->
                "compact".equals(getOption("notation"))
                    ? NumberFormat.getCompactNumberInstance(
                        locale,
                        "long".equals(getOption("compactDisplay"))
                            ? NumberFormat.Style.LONG
                            : NumberFormat.Style.SHORT)
                    : NumberFormat.getNumberInstance(locale);
          };
      if (style.equals("currency"))
        try {
          f.setCurrency(Currency.getInstance(getOption("currency")));
        } catch (IllegalArgumentException e) {
          f = NumberFormat.getNumberInstance(locale);
        }
      Number num = x instanceof BigInteger b ? b : (Number) number(x);
      double d = num.doubleValue();
      String sign = getOption("signDisplay");
      if (sign.equals("never") || d == 0 && sign.matches("negative|exceptZero"))
        num = num instanceof BigInteger b ? b.abs() : (Number) Math.abs(d);
      f.setGroupingUsed(!Boolean.FALSE.equals(settings.get("useGrouping")));
      f.setMinimumIntegerDigits(integer(settings.get("minimumIntegerDigits")));
      f.setRoundingMode(
          switch (getOption("roundingMode")) {
            case "ceil" -> RoundingMode.CEILING;
            case "floor" -> RoundingMode.FLOOR;
            case "expand" -> RoundingMode.UP;
            case "trunc" -> RoundingMode.DOWN;
            case "halfEven" -> RoundingMode.HALF_EVEN;
            case "halfTrunc" -> RoundingMode.HALF_DOWN;
            default -> RoundingMode.HALF_UP;
          });
      if (settings.containsKey("maximumFractionDigits")) {
        int places = integer(settings.get("maximumFractionDigits"));
        f.setMaximumFractionDigits(places);
        f.setMinimumFractionDigits(integer(settings.get("minimumFractionDigits")));
        if (Double.isFinite(d) && integer(settings.get("roundingIncrement")) > 1) {
          BigDecimal step = BigDecimal.valueOf(integer(settings.get("roundingIncrement")), places);
          num = BigDecimal.valueOf(d).divide(step, 0, f.getRoundingMode()).multiply(step);
        }
      } else if (Double.isFinite(d)) {
        int digits = integer(settings.get("maximumSignificantDigits"));
        num = BigDecimal.valueOf(d).round(new MathContext(digits, f.getRoundingMode()));
        f.setMaximumFractionDigits(340);
      }
      String result = formatted(f, num, parts);
      if ((sign.equals("always") && Double.compare(d, 0) >= 0
          || sign.equals("exceptZero") && d > 0)) {
        result = "+" + result;
        if (parts != null) parts.addFirst(part("plusSign", "+"));
      }
      if (style.equals("unit")) {
        String suffix =
            " "
                + getOption("unit")
                + ("long".equals(getOption("unitDisplay")) && Math.abs(d) != 1 ? "s" : "");
        if (parts != null) {
          parts.add(part("literal", " "));
          parts.add(part("unit", suffix.substring(1)));
        }
        result += suffix;
      }
      return result;
    }

    Obj part(String type, String value) {
      Obj p = obj();
      p.properties.put("type", type);
      p.properties.put("value", value);
      return p;
    }

    String formatted(Format format, Object v, List<Obj> parts) {
      if (parts == null) return format.format(v);
      var it = format.formatToCharacterIterator(v);
      StringBuilder all = new StringBuilder();
      while (it.getIndex() < it.getEndIndex()) {
        r.tick();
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

    String single(Object x, Object unit) {
      switch (kind) {
        case "RelativeTimeFormat":
          {
            double d = number(x);
            String u = string(unit).replaceFirst("s$", "");
            if (!Double.isFinite(d) || !u.matches("second|minute|hour|day|week|month|quarter|year"))
              throw bad();
            if (getOption("numeric").equals("auto")
                && u.equals("day")
                && Math.abs(d) <= 1
                && d == Math.rint(d)) return d == 0 ? "today" : d < 0 ? "yesterday" : "tomorrow";
            String val =
                NumberFormat.getNumberInstance(locale).format(Math.abs(d))
                    + " "
                    + u
                    + (Math.abs(d) == 1 ? "" : "s");
            return Double.compare(d, 0) < 0 ? val + " ago" : "in " + val;
          }
        case "PluralRules":
          {
            double d = Math.abs(number(x));
            if (getOption("type").equals("ordinal")
                && locale.getLanguage().equals("en")
                && d == Math.floor(d)
                && !(d % 100 >= 11 && d % 100 <= 13))
              return switch ((int) (d % 10)) {
                case 1 -> "one";
                case 2 -> "two";
                case 3 -> "few";
                default -> "other";
              };
            return d == 1 ? "one" : "other";
          }
        case "ListFormat":
          {
            List<String> items = new ArrayList<>();
            if (x != UNDEFINED) {
              var it = r.new Cursor(x, false);
              while (true) {
                r.tick();
                Object v = it.step(false);
                if (it.done) break;
                if (!(v instanceof String)) throw type();
                items.add((String) v);
              }
            }
            if (items.size() < 2 || getOption("type").equals("unit"))
              return String.join(", ", items);
            String last = items.removeLast();
            return String.join(", ", items)
                + (items.size() > 1 ? "," : "")
                + (getOption("type").equals("disjunction") ? " or " : " and ")
                + last;
          }
        case "DurationFormat":
          {
            Obj o = r.requireObject(x);
            boolean any = false;
            List<String> parts = new ArrayList<>();
            int sign = 0;
            for (String n : FIELDS.split(" ")) {
              Object v = r.read(o, n);
              if (v == UNDEFINED) continue;
              any = true;
              double d = number(v);
              if (!Double.isFinite(d) || d != Math.rint(d) || d * sign < 0) throw bad();
              if (d != 0) sign = (int) Math.signum(d);
              if (d != 0 || "always".equals(getOption(n + "Display")))
                parts.add(
                    display(d) + " " + (Math.abs(d) == 1 ? n.substring(0, n.length() - 1) : n));
            }
            if (!any) throw type();
            return String.join(", ", parts);
          }
        default:
          throw type();
      }
    }

    Object run(String n, Object[] args) {
      Object x = arg(args, 0), y = arg(args, 1);
      if (n.equals("compare")) {
        String a = string(x), b = string(y);
        Collator c = Collator.getInstance(locale);
        c.setStrength(
            switch (getOption("sensitivity")) {
              case "base" -> 0;
              case "accent" -> 1;
              default -> 2;
            });
        return (double) c.compare(a, b);
      }
      if (n.equals("of")) {
        String code = string(x);
        String name;
        try {
          name =
              switch (getOption("type")) {
                case "language" -> parse(code).getDisplayName(locale);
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
                  yield Currency.getInstance(code.toUpperCase(Locale.ROOT)).getDisplayName(locale);
                }
                case "calendar" -> {
                  if (!code.matches("[a-zA-Z0-9]{3,8}(-[a-zA-Z0-9]{3,8})*")) throw bad();
                  yield code;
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
          name = code;
        }
        return name.equals(code) && getOption("fallback").equals("none") ? UNDEFINED : name;
      }
      if (n.equals("segment")) {
        String input = string(x);
        BreakIterator it =
            switch (getOption("granularity")) {
              case "word" -> BreakIterator.getWordInstance(locale);
              case "sentence" -> BreakIterator.getSentenceInstance(locale);
              default -> BreakIterator.getCharacterInstance(locale);
            };
        it.setText(input);
        List<Object> parts = new ArrayList<>();
        int start = 0;
        for (int end = it.next(); end != BreakIterator.DONE; end = it.next()) {
          r.tick();
          Obj part = obj();
          String piece = input.substring(start, end);
          part.properties.put("input", input);
          part.properties.put("segment", piece);
          part.properties.put("index", (double) start);
          if (getOption("granularity").equals("word"))
            part.properties.put(
                "isWordLike", piece.codePoints().anyMatch(Character::isLetterOrDigit));
          parts.add(part);
          start = end;
        }
        Obj out = r.elements(parts.toArray());
        r.method(
            out,
            "containing",
            1,
            (s, a) -> {
              int pos = integer(arg(a, 0));
              if (pos < 0 || pos >= input.length()) return UNDEFINED;
              for (Object part : parts.reversed()) {
                r.tick();
                if (integer(((Obj) part).properties.get("index")) <= pos) return part;
              }
              return UNDEFINED;
            });
        return out;
      }
      List<Obj> parts = n.endsWith("Parts") ? new ArrayList<>() : null;
      String result;
      if (n.contains("Range")) {
        if (x == UNDEFINED || y == UNDEFINED) throw type();
        if (kind.equals("DateTimeFormat")) Temporal.checkRange(x, y);
        if (!kind.equals("DateTimeFormat") || !(x instanceof Temporal.Value)) {
          if (!(x instanceof BigInteger)) x = number(x);
          if (!(y instanceof BigInteger)) y = number(y);
        }
        if (Double.valueOf(Double.NaN).equals(x) || Double.valueOf(Double.NaN).equals(y))
          throw bad();
        List<Obj> right = parts == null ? null : new ArrayList<>();
        String a = formatValue(x, UNDEFINED, parts), b = formatValue(y, UNDEFINED, right);
        if (n.equals("selectRange")) return b;
        result = a.equals(b) ? a : a + "–" + b;
        if (parts != null) {
          for (Obj part : parts)
            part.properties.put("source", a.equals(b) ? "shared" : "startRange");
          if (!a.equals(b)) {
            Obj sep = part("literal", "–");
            sep.properties.put("source", "shared");
            parts.add(sep);
            for (Obj part : right) part.properties.put("source", "endRange");
            parts.addAll(right);
          }
        }
      } else result = formatValue(x, y, parts);
      return parts == null ? result : r.elements(parts.toArray());
    }

    String formatValue(Object x, Object y, List<Obj> parts) {
      if (kind.equals("NumberFormat")) return numeric(x, parts);
      if (kind.equals("DateTimeFormat")) return date(x, parts);
      String result = single(x, y);
      if (parts != null && !result.isEmpty()) parts.add(part("literal", result));
      return result;
    }
  }
}
