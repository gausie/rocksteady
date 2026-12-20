package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.internal.objects.JsObject.EMPTY_PROPERTIES;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.string;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.OptionalLibraries;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.time.*;
import java.time.format.*;
import java.util.*;

public final class JsDate extends JsObject {
  private static final ZoneId UTC = ZoneOffset.UTC, LOCAL = ZoneId.systemDefault();
  private static final DateTimeFormatter ISO =
      new DateTimeFormatterBuilder().appendInstant(3).toFormatter(Locale.ROOT);
  private static final DateTimeFormatter
      DATE = DateTimeFormatter.ofPattern("EEE MMM dd uuuu", Locale.US),
      CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss 'GMT'xx '('zzzz')'", Locale.US),
      GMT = DateTimeFormatter.ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US);
  private double time;

  private JsDate(RuntimeRealm r, JsObject proto, double time) {
    super(r, proto, EMPTY_PROPERTIES);
    this.time = clip(time);
  }

  private static double clip(double value) {
    return Math.abs(value) <= 8.64e15 ? (double) (long) value : Double.NaN;
  }

  private static GuestException invalid() {
    return new GuestException("TypeError", "Incompatible Date receiver");
  }

  private static JsDate date(Object o) {
    if (o instanceof JsDate d) return d;
    throw invalid();
  }

  private static ZonedDateTime at(double t, ZoneId zone) {
    return Instant.ofEpochMilli((long) t).atZone(zone);
  }

  private static final java.util.regex.Pattern LOCAL_TIME =
      java.util.regex.Pattern.compile(
          "([+-][0-9]{6}|[0-9]{4})-([0-9]{1,2})-([0-9]{1,2})"
              + " ([0-9]{1,2}):([0-9]{1,2})(?::([0-9]{1,2})([.][0-9]{1,9})?)?(Z|[+-][0-9]{2}(?::?[0-9]{2})?)?");

  private static double parse(String text) {
    String s = JsString.trim(text, true, true);
    if (s.startsWith("-000000")) return Double.NaN;
    try {
      if (s.endsWith(" GMT"))
        return clip(LocalDateTime.parse(s, GMT).toInstant(ZoneOffset.UTC).toEpochMilli());
      if (s.contains(" GMT"))
        return clip(
            OffsetDateTime.parse(
                    s.contains(" (") ? s.substring(0, s.indexOf(" (")) : s,
                    DateTimeFormatter.ofPattern("EEE MMM dd uuuu HH:mm:ss 'GMT'xx", Locale.US))
                .toInstant()
                .toEpochMilli());
      if (s.indexOf(' ') >= 0) {
        var m = LOCAL_TIME.matcher(s);
        if (!m.matches()) return Double.NaN;
        String zone = m.group(8);
        if (zone == null) zone = "";
        if (zone.length() == 3) zone += ":00";
        if (zone.length() == 5) zone = zone.substring(0, 3) + ":" + zone.substring(3);
        s =
            String.format(
                Locale.ROOT,
                "%s-%02d-%02dT%02d:%02d:%02d%s%s",
                m.group(1),
                Integer.parseInt(m.group(2)),
                Integer.parseInt(m.group(3)),
                Integer.parseInt(m.group(4)),
                Integer.parseInt(m.group(5)),
                m.group(6) == null ? 0 : Integer.parseInt(m.group(6)),
                m.group(7) == null ? "" : m.group(7),
                zone);
      }
      if (s.indexOf('T') >= 0) {
        if (s.length() >= 3
            && s.length() - 3 > s.indexOf((char) 84)
            && "+-".indexOf(s.charAt(s.length() - 3)) >= 0) return Double.NaN;
        if (s.contains("T24:00")) {
          String adjusted = s.replace("T24:00", "T00:00");
          if (!adjusted
              .substring(adjusted.indexOf('T'))
              .matches("T00:00(:00([.]0+)?)?(Z|[+-][0-9]{2}:[0-9]{2})?")) return Double.NaN;
          double start = parse(adjusted);
          return clip(start + 86400000);
        }
        if (s.endsWith("Z")
            || s.indexOf('+', s.indexOf('T')) >= 0
            || s.indexOf('-', s.indexOf('T')) >= 0)
          return clip(OffsetDateTime.parse(s).toInstant().toEpochMilli());
        return clip(LocalDateTime.parse(s).atZone(LOCAL).toInstant().toEpochMilli());
      }
      int digits = s.startsWith("+") || s.startsWith("-") ? 7 : 4;
      if (s.length() == digits) s += "-01-01";
      else if (s.length() == digits + 3) s += "-01";
      return clip(LocalDate.parse(s).toEpochDay() * 86400000d);
    } catch (DateTimeException | ArithmeticException e) {
      return Double.NaN;
    }
  }

  private static double[] fields(ZonedDateTime z) {
    return new double[] {
      z.getYear(),
      z.getMonthValue() - 1,
      z.getDayOfMonth(),
      z.getHour(),
      z.getMinute(),
      z.getSecond(),
      z.getNano() / 1000000
    };
  }

  private static double make(double[] v, ZoneId zone, boolean legacy) {
    for (int i = 0; i < v.length; i++) {
      if (!Double.isFinite(v[i])) return Double.NaN;
      v[i] = v[i] < 0 ? Math.ceil(v[i]) : Math.floor(v[i]);
    }
    if (legacy && v[0] >= 0 && v[0] <= 99) v[0] += 1900;
    try {
      double year = v[0] + Math.floor(v[1] / 12);
      if (Math.abs(year) > 999999999) return Double.NaN;
      LocalDate day = LocalDate.of((int) year, Math.floorMod((long) v[1], 12) + 1, 1);
      double ms =
          (day.toEpochDay() + (v[2] - 1)) * 86400000
              + (v[3] * 3600000 + v[4] * 60000 + v[5] * 1000 + v[6]);
      if (Math.abs(ms) > 8.64e15 + 86400000) return Double.NaN;
      if (zone == UTC) return clip(ms);
      return clip(
          LocalDateTime.ofInstant(Instant.ofEpochMilli((long) ms), ZoneOffset.UTC)
              .atZone(zone)
              .toInstant()
              .toEpochMilli());
    } catch (DateTimeException | ArithmeticException ex) {
      return Double.NaN;
    }
  }

  private static double construct(Object[] a, boolean utc) {
    if (!utc) {
      if (a.length == 0) return System.currentTimeMillis();
      if (a.length == 1) {
        Object v = a[0];
        if (v instanceof JsDate d) return d.time;
        if (v instanceof JsObject obj) v = Values.primitive(obj, "default");
        return v instanceof String text ? parse(text) : number(v);
      }
    }
    double[] fields = {number(arg(a, 0)), 0, 1, 0, 0, 0, 0};
    for (int i = 1; i < Math.min(7, a.length); i++) fields[i] = number(a[i]);
    return make(fields, utc ? UTC : LOCAL, true);
  }

  private double set(int start, int count, ZoneId zone, Object[] a, boolean legacy) {
    double old = time;
    double[] parts = fields(at(Double.isNaN(old) ? 0 : old, Double.isNaN(old) ? UTC : zone));
    for (int i = 0; i < count && (i == 0 || i < a.length); i++)
      parts[start + i] = number(arg(a, i));
    if (Double.isNaN(old) && start != 0) return Double.NaN;
    return time = make(parts, zone, legacy);
  }

  private static String format(double t, String method) {
    if (Double.isNaN(t)) {
      if (method.equals("toISOString"))
        throw new GuestException("RangeError", "Invalid time value");
      return "Invalid Date";
    }
    if (method.equals("toISOString")) {
      String text = ISO.format(Instant.ofEpochMilli((long) t));
      if (text.startsWith("+") || text.startsWith("-")) {
        int digits = text.indexOf('-', 1) - 1;
        return text.substring(0, 1) + "0".repeat(6 - digits) + text.substring(1);
      }
      return text;
    }
    if (method.equals("toUTCString")) return GMT.format(at(t, UTC));
    ZonedDateTime z = at(t, LOCAL);
    if (method.equals("toDateString")) return DATE.format(z);
    if (method.equals("toTimeString")) return CLOCK.format(z);
    return DATE.format(z) + " " + CLOCK.format(z);
  }

  public static void install(RuntimeRealm r) {
    JsObject proto = new JsObject(r, r.objectPrototype);
    r.recordPrototype("Date", proto);
    Builtin ctor =
        new Builtin(r, "Date", 7, (s, a) -> format(System.currentTimeMillis(), "toString"));
    ctor.construct = (s, a) -> new JsDate(r, proto, construct(a, false));
    r.install("Date", ctor);
    ctor.properties.put("prototype", proto);
    proto.properties.put("constructor", ctor);
    proto.setAttributes("constructor", PropertyAttributes.METHOD);
    if (OptionalLibraries.TEMPORAL != null)
      r.method(
          proto,
          "toTemporalInstant",
          0,
          (s, a) -> {
            double millis = date(s).time;
            if (!Double.isFinite(millis))
              throw new GuestException("RangeError", "Invalid time value");
            return r.temporal().fromDate((long) millis);
          });
    r.method(ctor, "now", 0, (s, a) -> (double) System.currentTimeMillis());
    r.method(ctor, "parse", 1, (s, a) -> parse(string(arg(a, 0))));
    r.method(ctor, "UTC", 7, (s, a) -> construct(a, true));
    for (String key : List.of("valueOf", "getTime"))
      r.method(proto, key, 0, (s, a) -> date(s).time);
    for (String name : List.of("toLocaleString", "toLocaleDateString", "toLocaleTimeString"))
      r.method(
          proto,
          name,
          0,
          (s, a) -> {
            double t = date(s).time;
            if (OptionalLibraries.INTL == null)
              return format(
                  t,
                  switch (name) {
                    case "toLocaleDateString" -> "toDateString";
                    case "toLocaleTimeString" -> "toTimeString";
                    default -> "toString";
                  });
            return Double.isNaN(t) ? "Invalid Date" : r.international().localDate(t, name, a);
          });
    r.method(proto, "setTime", 1, (s, a) -> date(s).time = clip(number(arg(a, 0))));
    r.method(
        proto,
        "getTimezoneOffset",
        0,
        (s, a) -> {
          double t = date(s).time;
          return Double.isNaN(t) ? t : 0d - at(t, LOCAL).getOffset().getTotalSeconds() / 60;
        });
    for (boolean utc : List.of(false, true)) {
      ZoneId zone = utc ? UTC : LOCAL;
      String prefix = utc ? "UTC" : "";
      r.method(
          proto,
          "get" + prefix + "Day",
          0,
          (s, a) -> {
            double t = date(s).time;
            return Double.isNaN(t) ? t : (double) (at(t, zone).getDayOfWeek().getValue() % 7);
          });
      List<String> names =
          List.of("FullYear", "Month", "Date", "Hours", "Minutes", "Seconds", "Milliseconds");
      for (int i = 0; i < names.size(); i++) {
        int index = i, count = (i < 3 ? 3 : 7) - i;
        String field = prefix + names.get(i);
        r.method(
            proto,
            "get" + field,
            0,
            (s, a) -> {
              double t = date(s).time;
              return Double.isNaN(t) ? t : fields(at(t, zone))[index];
            });
        r.method(proto, "set" + field, count, (s, a) -> date(s).set(index, count, zone, a, false));
      }
    }
    r.method(
        proto,
        "getYear",
        0,
        (s, a) -> {
          double t = date(s).time;
          return Double.isNaN(t) ? t : at(t, LOCAL).getYear() - 1900d;
        });
    r.method(proto, "setYear", 1, (s, a) -> date(s).set(0, 1, LOCAL, a, true));
    for (String name :
        List.of("toISOString", "toString", "toDateString", "toTimeString", "toUTCString"))
      r.method(proto, name, 0, (s, a) -> format(date(s).time, name));
    proto.properties.put("toGMTString", proto.get("toUTCString"));
    proto.setAttributes("toGMTString", PropertyAttributes.METHOD);
    r.method(
        proto,
        "toJSON",
        1,
        (s, a) -> {
          JsObject o = r.box(s);
          Object n = Values.primitive(o, "number");
          if (n instanceof Double d && !Double.isFinite(d)) return null;
          return r.invokeCallback(r.read(o, "toISOString"), o);
        });
    proto.properties.put(
        r.primitiveKey,
        new Builtin(
            r,
            "[Symbol.toPrimitive]",
            1,
            (s, a) -> {
              JsObject obj = r.requireObject(s);
              Object hint = arg(a, 0);
              if ("number".equals(hint)) return Values.ordinaryPrimitive(obj, false);
              if ("string".equals(hint) || "default".equals(hint))
                return Values.ordinaryPrimitive(obj, true);
              throw invalid();
            }));
    proto.setAttributes(r.primitiveKey, PropertyAttributes.INFO);
  }
}
