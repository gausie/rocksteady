package ie.gaus.rocksteady.internal.intl;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.intl.Intl.bad;
import static ie.gaus.rocksteady.internal.intl.Intl.type;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;

import ie.gaus.rocksteady.internal.intl.Intl.Digits;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.time.CalendarSystem;
import ie.gaus.rocksteady.internal.time.TemporalFields;
import ie.gaus.rocksteady.internal.time.TimeZoneId;
import java.text.*;
import java.time.*;
import java.util.*;

final class IntlDateTimeFormat {
  static String calendarName(IntlValue formatter, String value) {
    if (value == null) return null;
    try {
      return CalendarSystem.parse(value).id;
    } catch (DateTimeException e) {
      return null;
    }
  }

  static void dateOptions(IntlValue formatter) {
    String calExt =
        IntlDateTimeFormat.calendarName(formatter, formatter.locale.getUnicodeLocaleType("ca"));
    String numExt = formatter.locale.getUnicodeLocaleType("nu");
    String hcExt = formatter.locale.getUnicodeLocaleType("hc");
    if (hcExt != null && !hcExt.matches("h11|h12|h23|h24")) hcExt = null;
    if (numExt != null && !Digits.ZERO.containsKey(numExt)) numExt = null;
    String cal = formatter.intl.opt(formatter.opts, "calendar", null, null);
    if (cal != null && !cal.matches("[a-zA-Z0-9]{3,8}(-[a-zA-Z0-9]{3,8})*")) throw bad();
    cal = IntlDateTimeFormat.calendarName(formatter, cal);
    if (cal == null) cal = calExt == null ? "gregory" : calExt;
    String num = formatter.intl.opt(formatter.opts, "numberingSystem", null, null);
    if (num != null && !num.matches("[a-zA-Z0-9]{3,8}(-[a-zA-Z0-9]{3,8})*")) throw bad();
    if (num == null || !Digits.ZERO.containsKey(num)) num = numExt == null ? "latn" : numExt;
    Object hour = formatter.intl.r.read(formatter.opts, "hour12");
    String cycle = formatter.intl.opt(formatter.opts, "hourCycle", null, "h11 h12 h23 h24");
    if (cycle == null) cycle = hcExt;
    if (hour != UNDEFINED)
      cycle = truth(hour) ? (formatter.locale.getLanguage().equals("ja") ? "h11" : "h12") : "h23";
    Locale.Builder selected = new Locale.Builder().setLocale(formatter.locale.stripExtensions());
    if (cal.equals(calExt)) selected.setUnicodeLocaleKeyword("ca", cal);
    if (num.equals(numExt)) selected.setUnicodeLocaleKeyword("nu", num);
    if (hcExt != null && hcExt.equals(cycle) && hour == UNDEFINED)
      selected.setUnicodeLocaleKeyword("hc", cycle);
    formatter.locale = selected.build();
    formatter.settings.put("locale", formatter.locale.toLanguageTag());
    formatter.settings.put("numberingSystem", num);
    formatter.settings.put("calendar", cal);
    String zone = formatter.setting("timeZone", null, null);
    formatter.explicitZone = zone != null;
    try {
      formatter.settings.put(
          "timeZone", zone == null ? TimeZoneId.systemIdentifier() : TimeZoneId.parse(zone).id());
    } catch (DateTimeException e) {
      throw bad();
    }
    boolean components = false;
    for (String n :
        "weekday era year month day dayPeriod hour minute second fractionalSecondDigits timeZoneName"
            .split(" ")) {
      if (n.equals("fractionalSecondDigits")) {
        Object v = formatter.intl.r.read(formatter.opts, n);
        if (v != UNDEFINED) {
          formatter.settings.put(n, (double) IntlNumberFormat.boundDigit(formatter, v, 1, 3, 0));
          components = true;
        }
        continue;
      }
      if (formatter.setting(
              n,
              null,
              switch (n) {
                case "weekday", "era", "dayPeriod" -> "long short narrow";
                case "month" -> "numeric 2-digit long short narrow";
                case "timeZoneName" -> "long short shortOffset longOffset shortGeneric longGeneric";
                default -> "numeric 2-digit";
              })
          != null) components = true;
    }
    formatter.intl.matcher(formatter.opts, "formatMatcher", "basic");
    String ds = formatter.setting("dateStyle", null, "full long medium short"),
        ts = formatter.setting("timeStyle", null, "full long medium short");
    formatter.defaultDate =
        ds == null
            && ts == null
            && Collections.disjoint(
                formatter.settings.keySet(),
                List.of(
                    "weekday",
                    "year",
                    "month",
                    "day",
                    "dayPeriod",
                    "hour",
                    "minute",
                    "second",
                    "fractionalSecondDigits"));
    if (ds != null || ts != null) {
      if (components) throw type();
    } else if (formatter.defaultDate)
      for (String n : List.of("year", "month", "day")) formatter.settings.put(n, "numeric");
    if (cycle == null)
      cycle =
          DateFormat.getTimeInstance(DateFormat.SHORT, formatter.locale)
                      instanceof SimpleDateFormat f
                  && f.toPattern().contains("a")
              ? "h12"
              : "h23";
    formatter.hourCycle = cycle;
    formatter.twelveHour = cycle.startsWith("h1");
    if (formatter.settings.containsKey("hour") || ts != null) {
      formatter.settings.put("hourCycle", cycle);
      formatter.settings.put("hour12", formatter.twelveHour);
    }
  }

  static String temporalDate(IntlValue formatter, TemporalFields t, List<JsObject> parts) {
    String kind = t.kind();
    boolean instant = t.epoch() != null,
        time = kind.equals("PlainTime"),
        ym = kind.equals("PlainYearMonth"),
        md = kind.equals("PlainMonthDay");
    if ((!instant || kind.equals("ZonedDateTime"))
        && !time
        && (ym || md || t.calendar() != CalendarSystem.ISO8601)
        && !t.calendar().id.equals(formatter.getOption("calendar"))) throw bad();
    boolean clock = instant || time || kind.equals("PlainDateTime");

    Instant point =
        instant
            ? t.epoch()
            : (time
                    ? LocalDate.of(1970, 1, 1).atTime(t.dateTime().toLocalTime())
                    : clock ? t.dateTime() : t.dateTime().toLocalDate().atTime(12, 0))
                .toInstant(ZoneOffset.UTC);
    Map<String, Object> fields = new LinkedHashMap<>(formatter.settings);
    if (!instant) {
      fields.remove("timeZoneName");
      fields.put("timeZone", "UTC");
    }
    boolean defaults =
        formatter.defaultDate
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
      if (fields.remove("dateStyle") instanceof String style) {
        fields.put(
            "month",
            switch (style) {
              case "medium" -> "short";
              case "short" -> "numeric";
              default -> "long";
            });
        fields.put(ym ? "year" : "day", "numeric");
      }
    }
    if (defaults && clock) {
      for (String n : List.of("hour", "minute", "second")) fields.put(n, "numeric");
      fields.put("hour12", formatter.twelveHour);
      fields.put("hourCycle", formatter.hourCycle);
      if (kind.equals("ZonedDateTime")) fields.putIfAbsent("timeZoneName", "short");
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
    return IntlDateTimeFormat.renderDate(formatter, point.toEpochMilli(), fields, parts);
  }

  static String date(IntlValue formatter, Object x, List<JsObject> parts) {
    if (x instanceof TemporalFields t) {
      if (t.kind().equals("Duration") || t.kind().equals("ZonedDateTime")) throw type();
      return IntlDateTimeFormat.temporalDate(formatter, t, parts);
    }
    double d = x == UNDEFINED ? System.currentTimeMillis() : number(x);
    if (!(Math.abs(d) <= 8.64e15)) throw bad();
    return IntlDateTimeFormat.renderDate(formatter, (long) d, formatter.settings, parts);
  }

  static String renderDate(
      IntlValue formatter, long d, Map<String, Object> fields, List<JsObject> parts) {
    String nu = formatter.getOption("numberingSystem");
    boolean period =
        fields.containsKey("dayPeriod")
            && (!fields.containsKey("hour") || Boolean.TRUE.equals(fields.get("hour12")));
    boolean fraction = fields.containsKey("fractionalSecondDigits");
    boolean english = formatter.locale.getLanguage().equals("en");
    int ds = IntlDateTimeFormat.dateStyle(formatter, fields, "dateStyle"),
        ts = IntlDateTimeFormat.dateStyle(formatter, fields, "timeStyle");
    DateFormat f;
    if (ds >= 0 || ts >= 0)
      f =
          ds < 0
              ? DateFormat.getTimeInstance(ts, formatter.locale)
              : ts < 0
                  ? DateFormat.getDateInstance(ds, formatter.locale)
                  : DateFormat.getDateTimeInstance(ds, ts, formatter.locale);
    else {
      String patternOrder =
          DateFormat.getDateInstance(DateFormat.SHORT, formatter.locale)
                  instanceof SimpleDateFormat shortDate
              ? shortDate.toPattern()
              : "y/M/d";
      String separator = patternOrder.contains(".") ? "." : patternOrder.contains("-") ? "-" : "/";
      boolean namedMonth =
          Set.of("short", "long", "narrow").contains(Objects.toString(fields.get("month"), ""));
      if (namedMonth) separator = " ";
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
      String dateText = date.toString();
      if (english
          && namedMonth
          && fields.containsKey("day")
          && fields.containsKey("year")
          && dateText.contains(" ")) {
        int space = dateText.lastIndexOf(' ');
        dateText = dateText.substring(0, space) + "," + dateText.substring(space);
      }
      if (fields.containsKey("hour")) {
        String hour =
            switch (Objects.toString(fields.get("hourCycle"), twelve ? "h12" : "h23")) {
              case "h11" -> "K";
              case "h12" -> "h";
              case "h24" -> "k";
              default -> "H";
            };
        time.add(!twelve || "2-digit".equals(fields.get("hour")) ? hour + hour : hour);
      }
      if (fields.containsKey("minute")) time.add("mm");
      if (fields.containsKey("second"))
        time.add(time.length() > 0 || "2-digit".equals(fields.get("second")) ? "ss" : "s");
      String timeText = time.toString();
      if (fraction)
        timeText +=
            (timeText.isEmpty()
                    ? ""
                    : "arab".equals(nu)
                        ? "٫"
                        : String.valueOf(
                            DecimalFormatSymbols.getInstance(formatter.locale)
                                .getDecimalSeparator()))
                + "SSS";
      String pattern =
          ((fields.containsKey("weekday")
                      ? ("short".equals(fields.get("weekday")) ? "EEE" : "EEEE")
                          + (date.length() == 0 ? "" : ", ")
                      : "")
                  + dateText
                  + (fields.containsKey("era") ? " G" : "")
                  + (date.length() > 0
                          && time.length() > 0
                          && formatter.locale.getLanguage().equals("en")
                      ? ", "
                      : " ")
                  + timeText
                  + (period
                      ? " a"
                      : twelve && fields.containsKey("hour")
                          ? (english && !"hanidec".equals(nu) ? "\u202fa" : " a")
                          : "")
                  + (fields.containsKey("timeZoneName")
                      ? "long".equals(fields.get("timeZoneName")) ? " zzzz" : " z"
                      : ""))
              .trim();
      f = new SimpleDateFormat(pattern, formatter.locale);
    }
    if (english && ts >= 0 && f instanceof SimpleDateFormat fmt) {
      String pattern = fmt.toPattern();
      if (!Boolean.TRUE.equals(fields.get("hour12")))
        pattern = pattern.replaceFirst("h+", "HH").replaceAll("[ \u202f]a", "");
      else pattern = pattern.replace(" a", "\u202fa");
      fmt.applyPattern(pattern);
    }
    if (f.getCalendar() instanceof GregorianCalendar g)
      g.setGregorianChange(new Date(Long.MIN_VALUE));
    TimeZoneId selectedZone = TimeZoneId.parse((String) fields.get("timeZone"));
    f.setTimeZone(selectedZone.javaZone());
    CalendarSystem calendar = CalendarSystem.parse(formatter.getOption("calendar"));
    boolean custom = calendar != CalendarSystem.ISO8601 && calendar != CalendarSystem.GREGORY;
    boolean numericZone =
        selectedZone.zone() instanceof ZoneOffset && fields.containsKey("timeZoneName");
    if (!numericZone && !custom && !fraction && !period && "latn".equals(nu))
      return formatter.formatted(f, new Date(d), parts);
    List<JsObject> pieces = new ArrayList<>();
    formatter.formatted(f, new Date(d), pieces);
    if (custom)
      IntlDateTimeFormat.calendarParts(
          formatter,
          pieces,
          calendar,
          selectedZone.local(Instant.ofEpochMilli(d)).toLocalDate(),
          fields);
    StringBuilder out = new StringBuilder();
    for (JsObject piece : pieces) {
      String value = (String) piece.get("value");
      String key = (String) piece.get("type");
      if (key.equals("fractionalSecond") && fraction)
        value = value.substring(0, ((Double) fields.get("fractionalSecondDigits")).intValue());
      if (period && key.equals("dayPeriod")) {
        var local = selectedZone.local(Instant.ofEpochMilli(d));
        String width = (String) fields.get("dayPeriod");
        value =
            java.time.format.DateTimeFormatter.ofPattern(
                    width.equals("narrow") ? "BBBBB" : width.equals("long") ? "BBBB" : "B",
                    formatter.locale)
                .format(local);
        if (english && local.toLocalTime().equals(LocalTime.MIDNIGHT)) value = "at night";
      }
      if (numericZone && key.equals("timeZoneName")) {
        int minutes = selectedZone.seconds(Instant.ofEpochMilli(d)) / 60;
        value = "GMT";
        if (minutes != 0) {
          int magnitude = Math.abs(minutes);
          value += (minutes < 0 ? "-" : "+") + Integer.toString(magnitude / 60);
          if (magnitude % 60 != 0) value += String.format(Locale.ROOT, ":%02d", magnitude % 60);
        }
      }
      value = Digits.localize(value, nu);
      piece.properties.put("value", value);
      out.append(value);
    }
    if (parts != null) parts.addAll(pieces);
    return out.toString();
  }

  static void calendarParts(
      IntlValue formatter,
      List<JsObject> parts,
      CalendarSystem calendar,
      LocalDate date,
      Map<String, Object> fields) {
    CalendarSystem.Fields local = calendar.fields(date);
    int year = local.year(), month = local.month();
    String era = calendar.era(date, year);
    for (int i = 0; i < parts.size(); i++) {
      JsObject piece = parts.get(i);
      String key = (String) piece.get("type");
      String value;
      switch (key) {
        case "year" -> {
          if (calendar.eastAsian()) {
            piece.properties.put("type", "relatedYear");
            if (formatter.locale.getLanguage().equals("zh")) {
              String name =
                  ""
                      + "甲乙丙丁戊己庚辛壬癸".charAt(Math.floorMod(year - 4, 10))
                      + "子丑寅卯辰巳午未申酉戌亥".charAt(Math.floorMod(year - 4, 12));
              parts.add(++i, formatter.part("yearName", name));
              parts.add(++i, formatter.part("literal", "年"));
            } else if (!fields.containsKey("month") && !fields.containsKey("day")) {
              String[] stems = "jia yi bing ding wu ji geng xin ren gui".split(" ");
              String[] branches = "zi chou yin mao chen si wu wei shen you xu hai".split(" ");
              parts.add(++i, formatter.part("literal", "("));
              parts.add(
                  ++i,
                  formatter.part(
                      "yearName",
                      stems[Math.floorMod(year - 4, 10)]
                          + "-"
                          + branches[Math.floorMod(year - 4, 12)]));
              parts.add(++i, formatter.part("literal", ")"));
            }
          }
          value = Integer.toString(era == null ? year : calendar.eraYear(era, year));
        }
        case "month" -> {
          String code = calendar.code(year, month);
          int number = Integer.parseInt(code.substring(1, 3));
          if (calendar.id.startsWith("islamic-")
              && ("long".equals(fields.get(key))
                  || Set.of("long", "full")
                      .contains(Objects.toString(fields.get("dateStyle"), "")))) {
            value =
                java.time.format.DateTimeFormatter.ofPattern("MMMM", formatter.locale)
                    .format(java.time.chrono.HijrahDate.of(1440, month, 1));
          } else if (calendar.eastAsian()) value = number + (code.endsWith("L") ? "bis" : "");
          else if (calendar == CalendarSystem.HEBREW)
            value =
                code.endsWith("L")
                    ? "Adar I"
                    : List.of(
                            "Tishri", "Heshvan", "Kislev", "Tevet", "Shevat", "Adar", "Nisan",
                            "Iyar", "Sivan", "Tamuz", "Av", "Elul")
                        .get(number - 1);
          else if ("short".equals(fields.get(key)) || "long".equals(fields.get(key))) continue;
          else value = Integer.toString(month);
        }
        case "day" -> value = Integer.toString(local.day());
        case "era" -> {
          if (era == null) {
            parts.remove(i--);
            if (i >= 0 && parts.get(i).get("type").equals("literal")) parts.remove(i--);
            continue;
          }
          value = era.toUpperCase(Locale.ROOT);
        }
        default -> {
          continue;
        }
      }
      if ("2-digit".equals(fields.get(key))) value = ("0" + value).substring(value.length() - 1);
      piece.properties.put("value", value);
    }
  }

  static int dateStyle(IntlValue formatter, Map<String, Object> fields, String n) {
    return List.of("full", "long", "medium", "short").indexOf(Objects.toString(fields.get(n), ""));
  }

  static Object dateRange(IntlValue formatter, Object x, Object y, boolean split) {
    List<JsObject> left = new ArrayList<>(), right = new ArrayList<>();
    String first = IntlDateTimeFormat.date(formatter, x, left),
        last = IntlDateTimeFormat.date(formatter, y, right);
    int start = 0, end = left.size();
    if (first.equals(last)) start = end;
    else if (formatter.locale.getLanguage().equals("en") && end == right.size()) {
      int hour = -1;
      for (int i = 0; i < end; i++) {
        if (left.get(i).get("type").equals("hour")) {
          hour = i;
          break;
        }
        if (!left.get(i).get("value").equals(right.get(i).get("value"))) break;
      }
      if (hour > 0) start = hour;
      else if (Set.of("short", "long", "narrow")
          .contains(Objects.toString(formatter.settings.get("month"), ""))) {
        // English named-month ranges share the trailing year and, within a month, its name.
        if (end >= 3
            && left.get(end - 1).get("type").equals("year")
            && left.get(end - 2).get("type").equals("literal")
            && left.get(end - 1).get("value").equals(right.get(end - 1).get("value"))) {
          end -= 2;
          if (end >= 3
              && left.get(0).get("type").equals("month")
              && left.get(1).get("type").equals("literal")
              && left.get(0).get("value").equals(right.get(0).get("value"))) start = 2;
        }
      }
    }
    List<JsObject> result = new ArrayList<>();
    for (int i = 0; i < end; i++) {
      JsObject p = left.get(i);
      p.properties.put("source", i < start ? "shared" : "startRange");
      result.add(p);
    }
    if (!first.equals(last)) {
      JsObject delimiter = formatter.part("literal", "–");
      delimiter.properties.put("source", "shared");
      result.add(delimiter);
      for (int i = start; i < right.size(); i++) {
        JsObject p = right.get(i);
        p.properties.put("source", i >= right.size() - (left.size() - end) ? "shared" : "endRange");
        result.add(p);
      }
    }
    if (split) return formatter.intl.r.elements(result.toArray());
    StringBuilder text = new StringBuilder();
    for (JsObject p : result) text.append(p.get("value"));
    return text.toString();
  }
}
