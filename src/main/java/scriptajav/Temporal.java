package scriptajav;

import static scriptajav.CalendarMath.ISO8601;
import static scriptajav.Engine.*;

import java.math.*;
import java.time.*;
import java.time.temporal.*;
import java.util.*;
import java.util.regex.*;
import scriptajav.Engine.Error;

/** ISO calendar and nanosecond time values. Each realm owns its intrinsic prototypes. */
final class Temporal {
  private static final String DATE = "PlainDate",
      DT = "PlainDateTime",
      TIME = "PlainTime",
      YM = "PlainYearMonth",
      MD = "PlainMonthDay",
      ZDT = "ZonedDateTime",
      INS = "Instant",
      DUR = "Duration";
  private static final String[] UNITS =
      "year month week day hour minute second millisecond microsecond nanosecond".split(" ");
  private static final String[] FIELDS =
      "year month day hour minute second millisecond microsecond nanosecond".split(" ");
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
  private static final BigInteger BILLION = BigInteger.valueOf(1000000000),
      MAX = new BigInteger("8640000000000000000000");
  private static final LocalDate EPOCH = LocalDate.ofEpochDay(0);
  private static final TimeZoneId UTC = new TimeZoneId("UTC", "UTC", ZoneId.of("UTC"));
  private final Realm r;
  private final Map<String, Obj> prototypes = new HashMap<>();

  private static Error type() {
    return new Error("TypeError", "Invalid Temporal value or receiver");
  }

  private static Error range() {
    return new Error("RangeError", "Temporal value out of range");
  }

  private static long whole(Object v) {
    double d = number(v);
    if (!Double.isFinite(d) || Math.abs(d) >= Long.MAX_VALUE) throw range();
    return (long) d;
  }

  private static int field(Object v) {
    long x = whole(v);
    if (x != (int) x) throw range();
    return (int) x;
  }

  private static int check(int x, int lo, int hi, boolean constrain) {
    if (!constrain && (x < lo || x > hi)) throw range();
    return Math.clamp(x, lo, hi);
  }

  private static int val(Object[] a, int i, int fallback) {
    return arg(a, i) == UNDEFINED ? fallback : field(a[i]);
  }

  private static String pad(int n) {
    return n < 10 ? "0" + n : Integer.toString(n);
  }

  private static String year(int y) {
    return y >= 0 && y <= 9999
        ? Integer.toString(y + 10000).substring(1)
        : (y < 0 ? "-" : "+") + Integer.toString(Math.abs(y) + 1000000).substring(1);
  }

  private static BigInteger ns(Instant instant) {
    return BigInteger.valueOf(instant.getEpochSecond())
        .multiply(BILLION)
        .add(BigInteger.valueOf(instant.getNano()));
  }

  private static Instant instant(BigInteger value) {
    if (value.abs().compareTo(MAX) > 0) throw range();
    BigInteger[] x = value.divideAndRemainder(BILLION);
    return Instant.ofEpochSecond(x[0].longValue(), x[1].intValue());
  }

  private static Instant dayStart(Value t, int days) {
    Instant instant = t.zone.start(t.dt.toLocalDate().plusDays(days));
    if (ns(instant).abs().compareTo(MAX) > 0) throw range();
    return instant;
  }

  private static String zoneId(TimeZoneId z) {
    return z.id();
  }

  static final class Value extends Obj {
    final String kind;
    final LocalDateTime dt;
    final TimeZoneId zone;
    final Instant epoch;
    final double[] duration;
    CalendarMath cal = ISO8601;
    CalendarMath.Fields cachedFields;

    Value calendarIs(CalendarMath calendar) {
      if (!kind.equals(TIME) && !kind.equals(INS) && !kind.equals(DUR)) cal = calendar;
      return this;
    }

    Value(
        Realm r,
        Obj proto,
        String k,
        LocalDateTime dt,
        TimeZoneId zone,
        Instant epoch,
        double[] duration) {
      super(r, proto);
      this.kind = k;
      this.dt = dt;
      this.zone = zone;
      this.epoch = epoch;
      this.duration = duration;
    }
  }

  static void checkRange(Object first, Object second) {
    if (first instanceof Value || second instanceof Value) {
      if (!(first instanceof Value a && second instanceof Value b && a.kind.equals(b.kind)))
        throw type();
      if (a.cal != b.cal) throw range();
    }
  }

  private static Value require(Object self, String k) {
    if (self instanceof Value v && v.kind.equals(k)) return v;
    throw type();
  }

  private static TimeZoneId zone(Object o) {
    if (o instanceof Value v && v.kind.equals(ZDT)) return v.zone;
    if (!(o instanceof String s)) throw type();
    if (s.startsWith("-000000")) throw range();
    if (s.length() > 10000) throw range();
    for (int i = 0; i < s.length(); i++) if (s.charAt(i) > 127) throw range();
    Matcher date = ISO.matcher(s);
    if (!s.contains("[") && date.matches()) {
      LocalDate.of(
          Integer.parseInt(date.group(1)),
          Integer.parseInt(date.group(3)),
          Integer.parseInt(date.group(4)));
      if (date.group(5) == null) throw range();
      Matcher time = CLOCK.matcher(date.group(5));
      if (!time.matches() || time.group(6) == null) throw range();
      if (Integer.parseInt(time.group(1)) > 23
          || time.group(3) != null && Integer.parseInt(time.group(3)) > 59
          || time.group(4) != null && Integer.parseInt(time.group(4)) > 60) throw range();
      s = time.group(6);
      if (s.equalsIgnoreCase("Z")) return UTC;
    }
    if (s.contains("[")) {
      int i = s.indexOf('['), j = s.indexOf(']', i);
      if (j < 0) throw range();
      s = s.substring(i + 1, j);
      if (s.startsWith("!")) s = s.substring(1);
    }
    try {
      return TimeZoneId.parse(s);
    } catch (DateTimeException ex) {
      throw range();
    }
  }

  private static CalendarMath calendarId(Object v) {
    if (v == UNDEFINED) return ISO8601;
    if (!(v instanceof String id)) throw type();
    return CalendarMath.parse(id);
  }

  private CalendarMath calendar(Object v) {
    if (v == UNDEFINED) return ISO8601;
    if (v instanceof Value t && !Set.of(DUR, INS, TIME).contains(t.kind)) return t.cal;
    if (!(v instanceof String s)) throw type();
    String base = s.split("\\[", 2)[0];
    if (ISO.matcher(base).matches())
      return parse(
              DATE,
              base.endsWith("Z") || base.endsWith("z")
                  ? base.substring(0, base.length() - 1) + s.substring(base.length())
                  : s,
              UNDEFINED)
          .cal;
    String clock = base.startsWith("t") || base.startsWith("T") ? base.substring(1) : base;
    if (CLOCK.matcher(clock).matches() && !ambiguousTime(base))
      return parse(DATE, "1970-01-01T" + clock + s.substring(base.length()), UNDEFINED).cal;
    if (base.matches("(?:--)?[0-9]{2}-?[0-9]{2}")) return parse(MD, s, UNDEFINED).cal;
    if (base.matches("(?:[+-][0-9]{6}|[0-9]{4})-?[0-9]{2}")) return parse(YM, s, UNDEFINED).cal;
    return CalendarMath.parse(s);
  }

  Value fromDate(long millis) {
    return at(INS, Instant.ofEpochMilli(millis), UTC);
  }

  private Value at(String kind, Instant epoch, TimeZoneId zone) {
    if (ns(epoch).abs().compareTo(MAX) > 0) throw range();
    return new Value(r, prototypes.get(kind), kind, zone.local(epoch), zone, epoch, null);
  }

  private Value plain(String kind, LocalDateTime dt) {
    if (kind.equals(TIME)) dt = EPOCH.atTime(dt.toLocalTime());
    if (kind.equals(DATE) || kind.equals(YM) || kind.equals(MD))
      dt = dt.toLocalDate().atStartOfDay();
    if (kind.equals(YM)) {
      long month = dt.getYear() * 12L + dt.getMonthValue();
      if (month < -271821L * 12 + 4 || month > 275760L * 12 + 9) throw range();
    } else if (dt.toLocalDate().toEpochDay() < -100000001L
        || dt.toLocalDate().toEpochDay() > 100000000L
        || kind.equals(DT)
            && dt.toLocalDate().toEpochDay() == -100000001L
            && dt.toLocalTime().equals(LocalTime.MIDNIGHT)) throw range();
    return new Value(r, prototypes.get(kind), kind, dt, null, null, null);
  }

  private static LocalDateTime parts(int[] v, boolean constrain) {
    int month = check(v[1], 1, 12, constrain);
    LocalDate date = LocalDate.of(v[0], month, 1);
    date = date.withDayOfMonth(check(v[2], 1, date.lengthOfMonth(), constrain));
    for (int i = 3; i < 9; i++) v[i] = check(v[i], 0, i == 3 ? 23 : i < 6 ? 59 : 999, constrain);
    return date.atTime(v[3], v[4], v[5], v[6] * 1000000 + v[7] * 1000 + v[8]);
  }

  private static int[] parts(LocalDateTime dt) {
    return new int[] {
      dt.getYear(),
      dt.getMonthValue(),
      dt.getDayOfMonth(),
      dt.getHour(),
      dt.getMinute(),
      dt.getSecond(),
      dt.getNano() / 1000000,
      dt.getNano() / 1000 % 1000,
      dt.getNano() % 1000
    };
  }

  private Value construct(String k, Object[] a) {
    if (k.equals(DUR)) {
      double[] v = new double[10];
      for (int i = 0; i < 10; i++) if (arg(a, i) != UNDEFINED) v[i] = durationPart(a[i]);
      return duration(v);
    }
    CalendarMath cal = ISO8601;
    if (k.equals(INS) || k.equals(ZDT)) {
      BigInteger n = BigInts.from(numericPrimitive(arg(a, 0)), false);
      Instant instant = instant(n);
      if (k.equals(ZDT)
          && arg(a, 1) instanceof String id
          && (id.contains("[") || ISO.matcher(id).matches())) throw range();
      TimeZoneId zone = k.equals(INS) ? UTC : zone(arg(a, 1));
      if (k.equals(ZDT)) cal = calendarId(arg(a, 2));
      return at(k, instant, zone).calendarIs(cal);
    }
    int[] v = {1970, 1, 1, 0, 0, 0, 0, 0, 0};
    if (k.equals(MD)) {
      v[1] = field(arg(a, 0));
      v[2] = field(arg(a, 1));
      cal = calendarId(arg(a, 2));
      v[0] = val(a, 3, 1972);
    } else if (k.equals(YM)) {
      v[0] = field(arg(a, 0));
      v[1] = field(arg(a, 1));
      cal = calendarId(arg(a, 2));
      v[2] = val(a, 3, 1);
    } else {
      if (!k.equals(TIME)) for (int i = 0; i < 3; i++) v[i] = field(arg(a, i));
      if (!k.equals(DATE)) for (int i = 3; i < 9; i++) v[i] = val(a, k.equals(TIME) ? i - 3 : i, 0);
      if (!k.equals(TIME)) cal = calendarId(arg(a, k.equals(DATE) ? 3 : 9));
    }
    return plain(k, parts(v, false)).calendarIs(cal);
  }

  private Object get(Value t, String name) {
    if (t.duration != null) {
      if (name.equals("sign")) return (double) sign(t.duration);
      if (name.equals("blank")) return sign(t.duration) == 0;
      for (int i = 0; i < 10; i++)
        if (name.equals(UNITS[i] + "s")) return t.duration[i] == 0 ? 0d : t.duration[i];
    }
    LocalDateTime d = t.dt;
    if (t.cal != ISO8601) {
      CalendarMath cal = t.cal;
      LocalDate date = d.toLocalDate();
      if (t.cachedFields == null) t.cachedFields = cal.fields(date);
      var f = t.cachedFields;
      int y = f.year(), m = f.month();
      switch (name) {
        case "calendarId":
          return cal.id;
        case "year":
          return (double) y;
        case "month":
          return (double) m;
        case "monthCode":
          return cal.code(y, m);
        case "day":
          return (double) f.day();
        case "dayOfYear":
          return (double) (date.toEpochDay() - cal.start(y) + 1);
        case "daysInMonth":
          return (double) cal.length(y, m);
        case "daysInYear":
          return (double) cal.days(y);
        case "monthsInYear":
          return (double) cal.months(y);
        case "inLeapYear":
          return cal.eastAsian() || cal == CalendarMath.HEBREW
              ? cal.months(y) == 13
              : cal.days(y) == 355 || cal.days(y) == 366;
        case "era":
          if (!cal.hasEra()) return UNDEFINED;
          return cal.era(date, y);
        case "eraYear":
          if (!cal.hasEra()) return UNDEFINED;
          return (double) cal.eraYear(cal.era(date, y), y);
        case "weekOfYear", "yearOfWeek":
          return UNDEFINED;
      }
    }
    for (int i = 0; i < 9; i++) if (FIELDS[i].equals(name)) return (double) parts(d)[i];
    return switch (name) {
      case "calendarId" -> "iso8601";
      case "era", "eraYear" -> UNDEFINED;
      case "monthCode" -> "M" + pad(d.getMonthValue());
      case "dayOfWeek" -> (double) d.getDayOfWeek().getValue();
      case "dayOfYear" -> (double) d.getDayOfYear();
      case "weekOfYear" -> (double) d.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR);
      case "yearOfWeek" -> (double) d.get(IsoFields.WEEK_BASED_YEAR);
      case "daysInWeek" -> 7d;
      case "monthsInYear" -> 12d;
      case "daysInMonth" -> (double) d.toLocalDate().lengthOfMonth();
      case "daysInYear" -> (double) d.toLocalDate().lengthOfYear();
      case "inLeapYear" -> d.toLocalDate().isLeapYear();
      case "epochMilliseconds" -> (double) t.epoch.toEpochMilli();
      case "epochNanoseconds" -> ns(t.epoch);
      case "timeZoneId" -> zoneId(t.zone);
      case "offset" -> t.zone.offset(t.epoch, false);
      case "offsetNanoseconds" -> t.zone.seconds(t.epoch) * 1e9;
      case "hoursInDay" ->
          java.time.Duration.between(dayStart(t, 0), dayStart(t, 1)).toSeconds() / 3600d;
      default -> throw type();
    };
  }

  private Object option(Object options, String key) {
    if (options == UNDEFINED) return UNDEFINED;
    return r.read(r.requireObject(options), key);
  }

  private String choice(Object opts, String key, String fallback, String... allowed) {
    Object value = option(opts, key);
    if (value == UNDEFINED) return fallback;
    String s = string(value);
    for (String a : allowed) if (s.equals(a)) return s;
    throw range();
  }

  private boolean constrain(Object opts) {
    return choice(opts, "overflow", "constrain", "constrain", "reject").equals("constrain");
  }

  private static final Pattern ISO =
      Pattern.compile("([+-][0-9]{6}|[0-9]{4})(-?)([0-9]{2})\\2([0-9]{2})(?:[Tt ](.*))?");
  private static final Pattern CLOCK =
      Pattern.compile(
          "([0-9]{2})(?:(:?)([0-9]{2})(?:\\2([0-9]{2})(?:[.,]([0-9]{1,9}))?)?)?([Zz]|[+-][0-9]{2}(?::?[0-9]{2}(?::?[0-9]{2}(?:[.,][0-9]{1,9})?)?)?)?");

  private static boolean ambiguousTime(String text) {
    if (text.matches("[0-9]{4}-?[0-9]{2}")) {
      int month = Integer.parseInt(text.substring(text.length() - 2));
      return month >= 1 && month <= 12;
    }
    if (text.matches("[0-9]{2}-?[0-9]{2}")) {
      int month = Integer.parseInt(text.substring(0, 2)),
          day = Integer.parseInt(text.substring(text.length() - 2));
      return month >= 1 && month <= 12 && day >= 1 && day <= Month.of(month).maxLength();
    }
    return false;
  }

  // Numeric offsets may span almost 24 hours and carry a fractional second.
  // java.time.ZoneOffset represents only whole seconds through 18 hours.
  private static long offsetNanos(String value) {
    if (value.equals("Z")) return 0;
    Matcher m = CLOCK.matcher(value.substring(1));
    if (!m.matches() || m.group(6) != null) throw range();
    String frac = m.group(5);
    long n =
        LocalTime.of(
                Integer.parseInt(m.group(1)),
                m.group(3) == null ? 0 : Integer.parseInt(m.group(3)),
                m.group(4) == null ? 0 : Integer.parseInt(m.group(4)),
                frac == null ? 0 : Integer.parseInt((frac + "000000000").substring(0, 9)))
            .toNanoOfDay();
    return value.startsWith("-") ? -n : n;
  }

  private static boolean matchesOffset(LocalDateTime d, TimeZoneId zone, long nanos) {
    for (ZoneOffset off : zone.getRules().getValidOffsets(d))
      if (nanos == (off.getTotalSeconds() + zone.shift()) * 1000000000L) return true;
    return false;
  }

  private Value parse(String k, String text, Object opts) {
    if (text.length() > 10000 || text.startsWith("-000000")) throw range();
    String zoneName = null;
    CalendarMath cal = ISO8601;
    int bracket = text.indexOf('[');
    if (bracket >= 0) {
      String annotations = text.substring(bracket);
      text = text.substring(0, bracket);
      boolean seenCalendar = false, criticalCalendar = false;
      for (int i = 0; i < annotations.length(); ) {
        int end = annotations.indexOf(']', i);
        if (end < 0 || annotations.charAt(i) != '[') throw range();
        String item = annotations.substring(i + 1, end);
        boolean critical = item.startsWith("!");
        if (critical) item = item.substring(1);
        if (item.startsWith("u-ca=")) {
          if (!item.substring(5).matches("[A-Za-z0-9]+(?:-[A-Za-z0-9]+)*")) throw range();
          if ((critical || criticalCalendar) && seenCalendar) throw range();
          if (!seenCalendar && !k.equals(TIME) && !k.equals(INS))
            cal = CalendarMath.parse(item.substring(5));
          criticalCalendar = critical;
          seenCalendar = true;
        } else if (!item.contains("=")) {
          if (i != 0
              || !item.matches(
                  "(?:[A-Za-z._][A-Za-z0-9._+-]*(?:/[A-Za-z._][A-Za-z0-9._+-]*)*|[+-](?:[01][0-9]|2[0-3])(?::?[0-5][0-9])?)"))
            throw range();
          zoneName = item;
        } else if (critical || !item.matches("[a-z_][a-z_0-9-]*=[A-Za-z0-9]+(?:-[A-Za-z0-9]+)*"))
          throw range();
        i = end + 1;
      }
    }
    if (k.equals(YM) && text.matches("(?:[+-][0-9]{6}|[0-9]{4})-?[0-9]{2}")) {
      if (cal != ISO8601) throw range();
      text += text.substring(1).contains("-") ? "-01" : "01";
    }
    if (k.equals(MD) && text.matches("(?:--)?[0-9]{2}-?[0-9]{2}")) {
      if (cal != ISO8601) throw range();
      text =
          "1972-" + text.replace("-", "").substring(0, 2) + "-" + text.substring(text.length() - 2);
    }
    Matcher m = ISO.matcher(text);
    LocalDate date = EPOCH;
    String clock = null;
    if (m.matches()) {
      date =
          LocalDate.of(
              Integer.parseInt(m.group(1)),
              Integer.parseInt(m.group(3)),
              Integer.parseInt(m.group(4)));
      clock = m.group(5);
    } else if (k.equals(TIME)) {
      if (ambiguousTime(text)) throw range();
      clock = text.startsWith("T") || text.startsWith("t") ? text.substring(1) : text;
    } else throw range();
    if (clock == null && (k.equals(TIME) || k.equals(INS))) throw range();
    LocalTime time = LocalTime.MIDNIGHT;
    Long off = null;
    boolean minutePrecision = false;
    if (clock != null) {
      Matcher c = CLOCK.matcher(clock);
      if (!c.matches()) throw range();
      int h = Integer.parseInt(c.group(1)),
          min = c.group(3) == null ? 0 : Integer.parseInt(c.group(3)),
          sec = c.group(4) == null ? 0 : Integer.parseInt(c.group(4));
      String frac = c.group(5);
      int nano = frac == null ? 0 : Integer.parseInt((frac + "000000000").substring(0, 9));
      time = LocalTime.of(h, min, sec == 60 ? 59 : sec, nano);
      if (c.group(6) != null) {
        String value = c.group(6).toUpperCase(Locale.ROOT);
        if (value.equals("Z") && !k.equals(INS) && !k.equals(ZDT)) throw range();
        off = offsetNanos(value);
        minutePrecision = value.length() <= 6 && value.replace(":", "").length() <= 5;
      }
    }
    LocalDateTime dt = date.atTime(time);
    if (k.equals(INS)) {
      if (off == null) throw range();
      return at(k, dt.toInstant(ZoneOffset.UTC).minusNanos(off), UTC);
    }
    if (k.equals(ZDT)) {
      if (zoneName == null) throw range();
      checkDate(date);
      TimeZoneId z = zone(zoneName);
      String disambiguation = disambiguation(opts);
      String offsetMode = choice(opts, "offset", "reject", "reject", "prefer", "use", "ignore");
      if (date.toEpochDay() < -100000000L
          && !offsetMode.equals("use")
          && !offsetMode.equals("ignore")) throw range();
      Instant instant = clock == null ? z.start(date) : null;
      if (off != null && !offsetMode.equals("ignore")) {
        if (offsetMode.equals("use") || clock.endsWith("Z") || clock.endsWith("z"))
          instant = dt.toInstant(ZoneOffset.UTC).minusNanos(off);
        else {
          for (ZoneOffset candidate : z.getRules().getValidOffsets(dt)) {
            int seconds = candidate.getTotalSeconds() + z.shift();
            int rounded = Integer.signum(seconds) * ((Math.abs(seconds) + 30) / 60) * 60;
            if (off == seconds * 1000000000L || minutePrecision && off == rounded * 1000000000L) {
              instant = dt.toInstant(candidate).minusSeconds(z.shift());
              break;
            }
          }
          if (instant == null && offsetMode.equals("reject")) throw range();
        }
      }
      if (instant == null) instant = resolve(dt, z, disambiguation);
      constrain(opts);
      return at(k, instant, z).calendarIs(cal);
    }
    constrain(opts);
    if (k.equals(YM)) dt = firstDay(cal, dt);
    if (k.equals(MD) && cal != ISO8601) {
      checkDate(date);
      return referenceMonthDay(cal, date, true);
    }
    if (k.equals(MD) && cal == ISO8601) dt = dt.withYear(1972);
    return plain(k, dt).calendarIs(cal);
  }

  private LocalDateTime firstDay(CalendarMath cal, LocalDateTime d) {
    return cal == ISO8601
        ? d.withDayOfMonth(1)
        : d.minusDays(cal.fields(d.toLocalDate()).day() - 1);
  }

  private String disambiguation(Object opts) {
    return choice(opts, "disambiguation", "compatible", "earlier", "later", "compatible", "reject");
  }

  private Instant resolve(LocalDateTime dt, TimeZoneId zone, String mode) {
    if (zone.shift() != 0) return zone.instant(dt);
    var offsets = zone.getRules().getValidOffsets(dt);
    if (offsets.size() == 1) return dt.toInstant(offsets.getFirst());
    if (mode.equals("reject")) throw range();
    if (offsets.isEmpty() && mode.equals("earlier"))
      return dt.toInstant(zone.getRules().getTransition(dt).getOffsetAfter());
    return mode.equals("later")
        ? dt.atZone(zone.zone()).withLaterOffsetAtOverlap().toInstant()
        : dt.atZone(zone.zone()).toInstant();
  }

  private Value from(String k, Object source, Object opts) {
    if (k.equals(DUR)) return durationFrom(source, null);
    if (source instanceof Value v) {
      if (v.kind.equals(k)) {
        if (!k.equals(INS)) {
          if (k.equals(ZDT)) {
            choice(
                opts, "disambiguation", "compatible", "compatible", "earlier", "later", "reject");
            choice(opts, "offset", "reject", "reject", "use", "ignore", "prefer");
          }
          constrain(opts);
        }
        return new Value(r, prototypes.get(k), k, v.dt, v.zone, v.epoch, null).calendarIs(v.cal);
      }
      if (k.equals(INS) && v.epoch != null) return at(INS, v.epoch, UTC);
      if (!k.equals(INS)
          && !k.equals(ZDT)
          && !v.kind.equals(DUR)
          && !v.kind.equals(INS)
          && !v.kind.equals(MD)
          && !v.kind.equals(YM)
          && !v.kind.equals(TIME)
          && (!k.equals(TIME) || !v.kind.equals(DATE))) {
        boolean overflow = constrain(opts);
        if (k.equals(MD) && v.cal != ISO8601)
          return referenceMonthDay(v.cal, v.dt.toLocalDate(), overflow);
        return plain(
                k,
                k.equals(MD) && v.cal == ISO8601
                    ? v.dt.withYear(1972)
                    : k.equals(YM) ? firstDay(v.cal, v.dt) : v.dt)
            .calendarIs(v.cal);
      }
    }
    if (source instanceof String text) return parse(k, text, opts);
    if (!(source instanceof Obj obj)) throw type();
    if (k.equals(INS)) return parse(k, string(obj), opts);
    return bag(k, obj, null, opts);
  }

  private Value referenceMonthDay(CalendarMath cal, LocalDate date, boolean constrain) {
    var f = cal.fields(date);
    return plain(
            MD, cal.referenceDate(cal.code(f.year(), f.month()), f.day(), constrain).atStartOfDay())
        .calendarIs(cal);
  }

  private Value bag(String k, Obj obj, Value prior, Object opts) {
    boolean relative = k.equals("relative");
    boolean clock = k.equals(TIME),
        ym = k.equals(YM),
        md = k.equals(MD),
        time = relative || clock || k.equals(DT) || k.equals(ZDT);
    CalendarMath cal = prior == null ? ISO8601 : prior.cal;
    if (prior != null) {
      if (obj instanceof Value
          || r.read(obj, "calendar") != UNDEFINED
          || r.read(obj, "timeZone") != UNDEFINED) throw type();
    } else if (!clock) cal = calendar(r.read(obj, "calendar"));
    int[] fields =
        prior == null ? new int[] {md ? 1972 : 1970, 1, 1, 0, 0, 0, 0, 0, 0} : parts(prior.dt);
    boolean any = false, year = false, month = false, day = false;
    String code = null, era = null;
    Integer eraYear = null;
    if (cal != ISO8601) {
      if (prior != null) {
        var f = cal.fields(prior.dt.toLocalDate());
        fields[0] = f.year();
        fields[1] = f.month();
        fields[2] = ym ? 1 : f.day();
      } else if (md) fields[0] = cal.fields(LocalDate.of(1972, 12, 31)).year();
    }
    TimeZoneId z = prior == null ? null : prior.zone;
    String offset = null;
    for (String key :
        List.of(
            "day",
            "era",
            "eraYear",
            "hour",
            "microsecond",
            "millisecond",
            "minute",
            "month",
            "monthCode",
            "nanosecond",
            "offset",
            "second",
            "timeZone",
            "year")) {
      if (key.equals("era") || key.equals("eraYear")) {
        if (!cal.hasEra()) continue;
        Object v = r.read(obj, key);
        if (v != UNDEFINED) {
          if (key.equals("era")) era = string(v);
          else eraYear = field(v);
          any = true;
        }
        continue;
      }
      if (key.equals("timeZone") || key.equals("offset")) {
        if (!relative && !k.equals(ZDT) || prior != null && key.equals("timeZone")) continue;
        Object v = r.read(obj, key);
        if (v == UNDEFINED && relative) continue;
        if (key.equals("timeZone")) z = zone(v);
        else if (v != UNDEFINED) {
          if (v instanceof Obj o) v = Engine.primitive(o, "string");
          if (!(v instanceof String)) throw type();
          offset = (String) v;
          if (!offset.matches("[+-][0-9]{2}(?::?[0-9]{2}(?::?[0-9]{2}(?:[.,][0-9]{1,9})?)?)?"))
            throw range();
          any = true;
        }
        continue;
      }
      if (key.equals("monthCode")) {
        if (!clock) {
          Object value = r.read(obj, key);
          if (value != UNDEFINED) {
            if (value instanceof Obj o) value = Engine.primitive(o, "string");
            if (!(value instanceof String str)) throw type();
            if (!str.matches("M[0-9]{2}L?")) throw range();
            code = str;
            any = true;
          }
        }
        continue;
      }
      int i = Arrays.asList(FIELDS).indexOf(key);
      if (i < 3 && clock || i >= 3 && !time || ym && i == 2) continue;
      Object value = r.read(obj, key);
      if (value == UNDEFINED) continue;
      any = true;
      int x;
      if (i == 0 && md && cal == ISO8601) {
        // Only leap-year status matters when constraining an ISO month-day.
        double n = number(value);
        if (!Double.isFinite(n)) throw range();
        x = 2000 + (int) (n % 400);
      } else x = field(value);
      if ((i == 1 || i == 2) && x <= 0) throw range();
      fields[i] = x;
      if (i == 0) year = true;
      if (i == 1) month = true;
      if (i == 2) day = true;
    }
    if (!any) throw type();
    boolean zoned = k.equals(ZDT) || relative && z != null;
    String disambiguation = zoned ? disambiguation(opts) : "compatible";
    String mode =
        zoned
            ? choice(
                opts,
                "offset",
                prior == null ? "reject" : "prefer",
                "use",
                "prefer",
                "ignore",
                "reject")
            : "reject";
    boolean constrain = constrain(opts);
    if (prior == null
        && !clock
        && (!year && era == null && !md || !day && !ym || !month && code == null)) throw type();
    if ((era == null) != (eraYear == null)) throw type();
    if (era != null) {
      int y = cal.year(era, eraYear);
      if (year && fields[0] != y) throw range();
      fields[0] = y;
      year = true;
    }
    if (prior != null && year && !month && code == null && cal != ISO8601) {
      var priorDate = cal.fields(prior.dt.toLocalDate());
      code = cal.code(priorDate.year(), priorDate.month());
    }
    if (md && cal != ISO8601 && !year) {
      if (month) throw type();
      if (code == null && prior != null) code = cal.code(fields[0], fields[1]);
      if (code == null || !day && prior == null) throw type();
      return plain(MD, cal.referenceDate(code, fields[2], constrain).atStartOfDay())
          .calendarIs(cal);
    }
    if (code != null) {
      int n = cal.month(fields[0], code, constrain);
      if (month && n != fields[1]) throw range();
      fields[1] = n;
      month = true;
    }

    if (cal != ISO8601) {
      LocalDate iso = cal.date(fields[0], fields[1], fields[2], constrain);
      if (md) return referenceMonthDay(cal, iso, constrain);
      fields[0] = iso.getYear();
      fields[1] = iso.getMonthValue();
      fields[2] = iso.getDayOfMonth();
    }
    LocalDateTime dt = parts(fields, constrain);
    if (relative) {
      if (z == null) return plain(DATE, dt).calendarIs(cal);
      k = ZDT;
    }
    if (k.equals(ZDT)) {
      if (offset == null && prior != null) offset = z.offset(prior.epoch, false);
      Instant result = resolve(dt, z, disambiguation);
      if (offset != null) {
        long off = offsetNanos(offset);
        if (mode.equals("use") || !mode.equals("ignore") && matchesOffset(dt, z, off))
          result = dt.toInstant(ZoneOffset.UTC).minusNanos(off);
        else if (mode.equals("reject")) throw range();
      }
      return at(k, result, z).calendarIs(cal);
    }
    return plain(k, md && cal == ISO8601 ? dt.withYear(1972) : dt).calendarIs(cal);
  }

  // Duration fields are integral JS Numbers. Microseconds and nanoseconds can exceed
  // long even when the combined time is below 2^53 seconds.
  private static double durationPart(Object v) {
    double n = number(v);
    if (!Double.isFinite(n) || n != Math.rint(n)) throw range();
    return n == 0 ? 0 : n;
  }

  static BigInteger exactInteger(double n) {
    if (n >= -0x1p63 && n < 0x1p63) return BigInteger.valueOf((long) n);
    return new BigDecimal(n).toBigIntegerExact();
  }

  private static int sign(double[] v) {
    for (double x : v) if (x != 0) return (int) Math.signum(x);
    return 0;
  }

  private static BigInteger nanos(double[] v, int start) {
    BigInteger sum = BigInteger.ZERO;
    for (int i = start; i < 10; i++)
      sum = sum.add(exactInteger(v[i]).multiply(BigInteger.valueOf(SCALE[i])));
    return sum;
  }

  private Value duration(double[] v) {
    int sign = sign(v);
    for (int i = 0; i < 10; i++)
      if (v[i] != 0 && (Math.signum(v[i]) != sign || i < 3 && Math.abs(v[i]) >= 4294967296L))
        throw range();
    if (nanos(v, 3).abs().compareTo(BILLION.shiftLeft(53)) >= 0) throw range();
    return new Value(r, prototypes.get(DUR), DUR, null, null, null, v);
  }

  private static final Pattern DURATION =
      Pattern.compile(
          "([+-]?)P(?:([0-9]+)Y)?(?:([0-9]+)M)?(?:([0-9]+)W)?(?:([0-9]+)D)?(?:T(?:([0-9]+(?:[.,][0-9]{1,9})?)H)?(?:([0-9]+(?:[.,][0-9]{1,9})?)M)?(?:([0-9]+(?:[.,][0-9]{1,9})?)S)?)?",
          Pattern.CASE_INSENSITIVE);

  static double[] parseDuration(String text) {
    double[] v = new double[10];
    boolean any = false;
    try {
      Matcher m = DURATION.matcher(text);
      if (text.length() > 256 || !m.matches() || text.endsWith("T") || text.endsWith("t"))
        throw range();
      int sign = m.group(1).equals("-") ? -1 : 1;
      boolean fractional = false;
      for (int i = 0; i < 7; i++) {
        String raw = m.group(i + 2);
        if (raw == null) continue;
        if (fractional) throw range();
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
      if (!any) throw range();
    } catch (ArithmeticException e) {
      throw range();
    }
    return v;
  }

  private Value durationFrom(Object source, Value prior) {
    double[] v = prior == null ? new double[10] : prior.duration.clone();
    if (prior == null && source instanceof Value t && t.duration != null)
      return duration(t.duration.clone());
    boolean any = false;
    if (source instanceof String text && prior == null) {
      return duration(parseDuration(text));
    } else {
      Obj obj = r.requireObject(source);
      for (int i : new int[] {3, 4, 8, 7, 5, 1, 9, 6, 2, 0}) {
        Object x = r.read(obj, UNITS[i] + "s");
        if (x != UNDEFINED) {
          v[i] = durationPart(x);
          any = true;
        }
      }
      if (!any) throw type();
    }
    return duration(v);
  }

  private static String fraction(int nanos, int precision) {
    String digits = Integer.toString(nanos + 1000000000).substring(1);
    if (precision < 0) {
      precision = 9;
      while (precision > 0 && digits.charAt(precision - 1) == '0') precision--;
    }
    return precision == 0 ? "" : "." + digits.substring(0, precision);
  }

  private static String durationString(double[] v, int precision) {
    StringBuilder b = new StringBuilder(sign(v) < 0 ? "-P" : "P");
    for (int i = 0; i < 4; i++)
      if (v[i] != 0) b.append(Math.abs((long) v[i])).append("YMWD".charAt(i));
    if (nanos(v, 4).signum() != 0 || sign(v) == 0 || precision >= 0) {
      b.append('T');
      if (v[4] != 0) b.append(Math.abs((long) v[4])).append('H');
      if (v[5] != 0) b.append(Math.abs((long) v[5])).append('M');
      BigInteger[] sec = nanos(v, 6).abs().divideAndRemainder(BILLION);
      if (sec[0].signum() != 0 || sec[1].signum() != 0 || sign(v) == 0 || precision >= 0)
        b.append(sec[0]).append(fraction(sec[1].intValue(), precision)).append('S');
    }
    return b.toString();
  }

  private String format(Value t, Object opts) {
    String k = t.kind;
    boolean calendar = !k.equals(TIME) && !k.equals(INS) && !k.equals(DUR);
    String cal =
        calendar
            ? choice(opts, "calendarName", "auto", "auto", "always", "never", "critical")
            : "never";
    String annotation =
        cal.equals("never") || cal.equals("auto") && t.cal == ISO8601
            ? ""
            : "[" + (cal.equals("critical") ? "!" : "") + "u-ca=" + t.cal.id + "]";
    LocalDateTime d = t.dt;
    if (k.equals(DATE) || k.equals(YM) || k.equals(MD)) {
      return (k.equals(MD) && t.cal == ISO8601 && annotation.isEmpty()
              ? ""
              : year(d.getYear()) + "-")
          + pad(d.getMonthValue())
          + (k.equals(YM) && t.cal == ISO8601 && annotation.isEmpty()
              ? ""
              : "-" + pad(d.getDayOfMonth()))
          + annotation;
    }
    Object digits = option(opts, "fractionalSecondDigits");
    int precision = -1;
    if (digits instanceof Double x) {
      if (!(x >= 0 && x < 10)) throw range();
      precision = x.intValue();
    } else if (digits != UNDEFINED && !string(digits).equals("auto")) throw range();
    boolean showOffset =
        k.equals(ZDT) && !choice(opts, "offset", "auto", "auto", "never").equals("never");
    String mode = roundMode(opts, "trunc");
    int small = unitOpt(opts, "smallestUnit", -1);
    Object zoneOption = k.equals(INS) ? option(opts, "timeZone") : UNDEFINED;
    String zoneName =
        k.equals(ZDT) ? choice(opts, "timeZoneName", "auto", "auto", "never", "critical") : "never";
    if (small != -1 && small < 5) throw range();
    boolean minute = small == 5;
    if (small >= 5) precision = Math.max(0, (small - 6) * 3);
    if (k.equals(DUR)) {
      if (minute) throw range();
      if (precision < 0 || precision == 9) return durationString(t.duration, precision);
      int start = Math.clamp(largest(t.duration), 3, 6);
      double[] rounded =
          balance(round(nanos(t.duration, 3), (long) Math.pow(10, 9 - precision), mode), start);
      System.arraycopy(t.duration, 0, rounded, 0, 3);
      return durationString(duration(rounded).duration, precision);
    }
    TimeZoneId zone = t.zone;
    if (zoneOption != UNDEFINED) {
      zone = zone(zoneOption);
      d = zone.local(t.epoch);
    }
    Instant displayEpoch = t.epoch;
    if (precision >= 0) {
      long step = minute ? SCALE[5] : (long) Math.pow(10, 9 - precision);
      if (k.equals(ZDT)) {
        BigInteger elapsed = BigInteger.valueOf(d.toLocalTime().toNanoOfDay());
        displayEpoch = instant(ns(t.epoch).add(round(elapsed, step, mode).subtract(elapsed)));
        d = zone.local(displayEpoch);
      } else {
        long n = d.toLocalTime().toNanoOfDay();
        d =
            d.toLocalDate()
                .atStartOfDay()
                .plusNanos(round(BigInteger.valueOf(n), step, mode).longValue());
        if (k.equals(DT)) plain(DT, d);
      }
    }
    String result =
        (k.equals(TIME)
                ? ""
                : year(d.getYear())
                    + "-"
                    + pad(d.getMonthValue())
                    + "-"
                    + pad(d.getDayOfMonth())
                    + "T")
            + pad(d.getHour())
            + ":"
            + pad(d.getMinute())
            + (minute ? "" : ":" + pad(d.getSecond()) + fraction(d.getNano(), precision));
    if (k.equals(INS)) return result + (zoneOption == UNDEFINED ? "Z" : zone.offset(t.epoch, true));
    if (k.equals(ZDT)) {
      if (showOffset) result += zone.offset(displayEpoch, true);
      String name = zoneName;
      if (!name.equals("never"))
        result += "[" + (name.equals("critical") ? "!" : "") + zoneId(zone) + "]";
    }
    return result + annotation;
  }

  private String roundMode(Object opts, String fallback) {
    return choice(
        opts,
        "roundingMode",
        fallback,
        "ceil",
        "floor",
        "expand",
        "trunc",
        "halfCeil",
        "halfFloor",
        "halfExpand",
        "halfTrunc",
        "halfEven");
  }

  private static BigInteger round(BigInteger x, long step, String mode) {
    return round(x, BigInteger.valueOf(step), mode);
  }

  private static BigInteger round(BigInteger x, BigInteger base, String mode) {
    BigInteger[] qr = x.divideAndRemainder(base);
    int sign = x.signum();
    if (qr[1].signum() == 0) return x;
    boolean away =
        switch (mode) {
          case "ceil" -> sign > 0;
          case "floor" -> sign < 0;
          case "expand" -> true;
          case "trunc" -> false;
          default -> {
            int cmp = qr[1].abs().shiftLeft(1).compareTo(base);
            yield cmp > 0
                || cmp == 0
                    && switch (mode) {
                      case "halfCeil" -> sign > 0;
                      case "halfFloor" -> sign < 0;
                      case "halfEven" -> qr[0].testBit(0);
                      case "halfExpand" -> true;
                      default -> false;
                    };
          }
        };
    return qr[0].add(BigInteger.valueOf(away ? sign : 0)).multiply(base);
  }

  private static int unit(String name) {
    for (int i = 0; i < 10; i++) if (name.equals(UNITS[i]) || name.equals(UNITS[i] + "s")) return i;
    throw range();
  }

  private int unitOpt(Object opts, String name, int fallback) {
    Object x = option(opts, name);
    if (x == UNDEFINED) return fallback;
    String s = string(x);
    if (name.equals("largestUnit") && s.equals("auto")) return fallback;
    return unit(s);
  }

  private static int largest(double[] v) {
    int i = 0;
    while (i < 9 && v[i] == 0) i++;
    return i;
  }

  private long increment(Object opts) {
    Object v = option(opts, "roundingIncrement");
    long n = v == UNDEFINED ? 1 : whole(v);
    if (n < 1 || n > 1000000000L) throw range();

    return n;
  }

  private static void validateIncrement(int small, long n, boolean instant) {
    if (small > 3) {
      long max = (instant ? SCALE[3] : SCALE[small - 1]) / SCALE[small];
      if (n > max || !instant && n == max || max % n != 0) throw range();
    }
  }

  private static double[] balance(BigInteger n, int start) {
    double[] v = new double[10];
    for (int i = start; i < 10; i++) {
      BigInteger[] pair = n.divideAndRemainder(BigInteger.valueOf(SCALE[i]));
      v[i] = pair[0].doubleValue();
      n = pair[1];
    }
    return v;
  }

  private Value shift(Value t, double[] v, int dir, Object opts) {
    String k = t.kind;
    if (k.equals(DUR)) {
      int start = Math.min(largest(t.duration), largest(v));
      if (start < 3) throw range();
      return duration(
          balance(nanos(t.duration, 3).add(nanos(v, 3).multiply(BigInteger.valueOf(dir))), start));
    }
    if (k.equals(INS)) {
      if (largest(v) < 4) throw range();
      return at(k, instant(ns(t.epoch).add(nanos(v, 4).multiply(BigInteger.valueOf(dir)))), UTC);
    }
    boolean constrain = k.equals(TIME) || constrain(opts);
    if (k.equals(YM)) {
      for (int i = 2; i < v.length; i++) if (v[i] != 0) throw range();
      checkDate(firstDay(t.cal, t.dt).toLocalDate());
    }
    LocalDateTime d = t.dt;
    if (t.cal != ISO8601) {
      var cal = t.cal;
      LocalDate date = d.toLocalDate();
      if (k.equals(YM)) {
        var f = cal.fields(date);
        date =
            cal.date(
                f.year(),
                f.month(),
                sign(v) * dir < 0 && (v[2] != 0 || v[3] != 0) ? cal.length(f.year(), f.month()) : 1,
                false);
      }
      date = cal.shift(date, dir * (long) v[0], dir * (long) v[1], constrain);
      d = date.plusWeeks(dir * (long) v[2]).plusDays(dir * (long) v[3]).atTime(d.toLocalTime());
    } else if (!k.equals(TIME)) {
      if (k.equals(YM)) d = d.withDayOfMonth(1);
      int before = d.getDayOfMonth();
      d = d.plusMonths(dir * (long) (12 * v[0] + v[1]));
      if (!constrain && d.getDayOfMonth() != before) throw range();
      d = d.plusWeeks(dir * (long) v[2]).plusDays(dir * (long) v[3]);
    }
    BigInteger count = nanos(v, 4).multiply(BigInteger.valueOf(dir));
    if (k.equals(ZDT)) {
      Instant epoch = largest(v) > 3 ? t.epoch : t.zone.instant(d);
      return at(k, instant(ns(epoch).add(count)), t.zone).calendarIs(t.cal);
    }
    BigInteger[] split = count.divideAndRemainder(BigInteger.valueOf(SCALE[3]));
    if (!k.equals(TIME)) d = d.plusDays(split[0].longValueExact());
    if (!k.equals(DATE) && !k.equals(YM)) d = d.plusNanos(split[1].longValue());
    if (k.equals(YM)) {
      checkDate(d.toLocalDate());
      d = firstDay(t.cal, d);
    }
    return plain(k, d).calendarIs(t.cal);
  }

  private static BigInteger stamp(Value t) {
    return ns(t.epoch == null ? t.dt.toInstant(ZoneOffset.UTC) : t.epoch);
  }

  private static void checkDate(LocalDate date) {
    long day = date.toEpochDay();
    if (day < -100000001L || day > 100000000L) throw range();
  }

  private BigInteger calendarStamp(Value t, long retained, int unit, long count) {
    LocalDate date =
        t.cal.shift(t.dt.toLocalDate(), unit == 0 ? count : retained, unit == 1 ? count : 0, true);
    checkDate(date);
    LocalDateTime local = date.atTime(t.dt.toLocalTime());
    return ns(t.zone == null ? local.toInstant(ZoneOffset.UTC) : t.zone.instant(local));
  }

  private Value difference(Value t, Value other, int dir, Object opts) {
    String k = t.kind;
    int min = k.equals(TIME) || k.equals(INS) ? 4 : 0;
    int max = k.equals(DATE) ? 3 : k.equals(YM) ? 1 : 9;
    int usual = k.equals(YM) ? 0 : k.equals(TIME) || k.equals(ZDT) ? 4 : k.equals(INS) ? 6 : 3;
    int requested = unitOpt(opts, "largestUnit", -1);
    long inc = increment(opts);
    String mode = roundMode(opts, "trunc");
    int small = unitOpt(opts, "smallestUnit", max);
    int large = requested < 0 ? Math.min(usual, small) : requested;
    if (large < min || small > max || large > small) throw range();
    return difference(t, other, dir, small, large, inc, mode);
  }

  private Value difference(
      Value t, Value other, int dir, int small, int large, long inc, String mode) {
    String k = t.kind;
    validateIncrement(small, inc, false);
    if (k.equals(ZDT) && large < 4 && !t.zone.equivalent(other.zone)) throw range();
    if (t.cal != other.cal) throw range();
    if (k.equals(YM)) {
      if (firstDay(t.cal, t.dt).equals(firstDay(other.cal, other.dt)))
        return duration(new double[10]);
      checkDate(firstDay(t.cal, t.dt).toLocalDate());
      checkDate(firstDay(other.cal, other.dt).toLocalDate());
    }
    BigInteger delta = stamp(other).subtract(stamp(t));
    LocalDateTime anchor = t.dt;
    long months = 0, years = 0;
    if (large <= 1) {
      LocalDateTime shifted;
      if (t.cal != ISO8601) {
        var c = t.cal;
        var left = c.fields(t.dt.toLocalDate());
        var right = c.fields(other.dt.toLocalDate());
        // Compare unconstrained day fields first. A clamped anniversary
        // (January 31 to February 28) is not a complete calendar month.
        int order = Integer.compare(right.day(), left.day());
        if (order == 0) order = other.dt.toLocalTime().compareTo(t.dt.toLocalTime());
        int direction = delta.signum();
        int anchorYear = left.year(), anchorMonth = left.month();
        if (large == 0) {
          String code = c.code(left.year(), left.month());
          int monthOrder = c.code(right.year(), right.month()).compareTo(code);
          if (Integer.signum(monthOrder) == direction
              && c.month(right.year(), code, true) == right.month()) monthOrder = 0;
          years = right.year() - left.year();
          if (years != 0 && Integer.signum(monthOrder == 0 ? order : monthOrder) == -direction)
            years -= direction;
          anchorYear += Math.toIntExact(years);
          anchorMonth = c.month(anchorYear, code, true);
        }
        months = c.serial(right.year()) + right.month() - c.serial(anchorYear) - anchorMonth;
        if (months != 0 && Integer.signum(order) == -Long.signum(months))
          months -= Long.signum(months);
        shifted = c.shift(t.dt.toLocalDate(), years, months, true).atTime(t.dt.toLocalTime());
      } else {
        months = ChronoUnit.MONTHS.between(t.dt, other.dt);
        shifted = t.dt.plusMonths(months);
        if (large == 0) {
          years = months / 12;
          months %= 12;
        }
      }
      if (small <= 1) {
        long whole = small == 0 ? years : months;
        long blocks = whole / inc;
        long retained = small == 0 ? 0 : years;
        long near = blocks * inc;
        BigInteger rem = stamp(other).subtract(calendarStamp(t, retained, small, near));
        if (inc > 1 && rem.signum() == 0)
          calendarStamp(t, retained, small, near + (delta.signum() < 0 ? -inc : inc));
        if (rem.signum() != 0) {
          int sign = delta.signum();
          if (sign != 0) {
            BigInteger width =
                calendarStamp(t, retained, small, near + sign * inc)
                    .subtract(calendarStamp(t, retained, small, near))
                    .abs();
            BigInteger numerator =
                width
                    .multiply(BigInteger.valueOf(blocks))
                    .add(rem)
                    .multiply(BigInteger.valueOf(dir));
            near = round(numerator, width, mode).divide(width).longValueExact() * dir * inc;
          }
        }
        double[] v = new double[10];
        if (small == 0) v[0] = near * dir;
        else {
          if (large == 0 && t.cal == ISO8601) {
            retained += near / 12;
            near %= 12;
          }
          v[0] = retained * dir;
          v[1] = near * dir;
        }
        return duration(v);
      }
      anchor = shifted;
      delta =
          stamp(other)
              .subtract(
                  ns(k.equals(ZDT) ? t.zone.instant(shifted) : shifted.toInstant(ZoneOffset.UTC)));
    }
    if (k.equals(ZDT) && large <= 3) {
      return zonedBalance(t, other, anchor, dir, small, large, inc, mode, years, months);
    }
    int start = large <= 1 && small != 2 ? 3 : Math.max(2, large);
    double[] v =
        balance(
            round(
                delta.multiply(BigInteger.valueOf(dir)),
                BigInteger.valueOf(inc).multiply(BigInteger.valueOf(SCALE[small])),
                mode),
            start);
    v[0] = years * dir;
    v[1] = months * dir;
    if (large <= 1 && small > 3) carryRoundedMonth(t, anchor, large, dir, v);
    return duration(v);
  }

  private static void carryRoundedMonth(
      Value t, LocalDateTime anchor, int large, int dir, double[] fields) {
    if (fields[3] == 0 || t.cal != ISO8601) return;
    int sign = (int) Math.signum(fields[3]);
    LocalDate next =
        t.dt.toLocalDate().plusMonths(dir * (long) (12 * fields[0] + fields[1] + sign));
    if (anchor.toLocalDate().plusDays((long) fields[3] * dir).equals(next)) {
      fields[3] = 0;
      fields[1] += sign;
      if (large == 0) {
        fields[0] += (long) fields[1] / 12;
        fields[1] %= 12;
      }
    }
  }

  private static BigInteger zonedPoint(Value t, LocalDateTime anchor, long days) {
    // Preserve the original side of an overlap when no calendar units were added.
    if (days == 0 && anchor.equals(t.dt)) return stamp(t);
    return ns(t.zone.instant(anchor.plusDays(days)));
  }

  private Value zonedBalance(
      Value t,
      Value other,
      LocalDateTime anchor,
      int dir,
      int small,
      int large,
      long inc,
      String mode,
      long years,
      long months) {
    BigInteger end = stamp(other);
    int sign = end.compareTo(stamp(t));
    if (sign == 0) sign = 1;
    long days = ChronoUnit.DAYS.between(anchor, other.dt);
    long stride = small <= 3 ? inc * (small == 2 ? 7 : 1) : 1;
    days = days / stride * stride;
    BigInteger near = zonedPoint(t, anchor, days);
    if (near.compareTo(end) == sign) {
      days -= sign * stride;
      near = zonedPoint(t, anchor, days);
    }
    BigInteger rest = end.subtract(near).multiply(BigInteger.valueOf(dir));
    if (small != 9 || inc != 1) {
      BigInteger far = zonedPoint(t, anchor, days + sign * stride);
      if (far.abs().compareTo(MAX) > 0) throw range();
      BigInteger width = far.subtract(near).abs();
      if (small <= 3) {
        if (width.signum() == 0) throw range();
        BigInteger count = BigInteger.valueOf(dir * (days / stride));
        days =
            round(width.multiply(count).add(rest), width, mode).divide(width).longValueExact()
                * dir
                * stride;
        rest = BigInteger.ZERO;
      } else {
        BigInteger step = BigInteger.valueOf(SCALE[small]).multiply(BigInteger.valueOf(inc));
        rest = round(rest, step, mode);
        if (rest.abs().compareTo(width) >= 0) {
          days += sign;
          rest =
              round(
                  rest.subtract(far.subtract(near).multiply(BigInteger.valueOf(dir))), step, mode);
        }
      }
    }
    double[] fields = balance(rest, 4);
    fields[0] = years * dir;
    fields[1] = months * dir;
    if (large == 2 || small == 2) {
      fields[2] = days / 7 * dir;
      days %= 7;
    }
    fields[3] = days * dir;
    if (large <= 1 && small > 3) carryRoundedMonth(t, anchor, large, dir, fields);
    return duration(fields);
  }

  private Value relativeTo(Object opts) {
    Object x = option(opts, "relativeTo");
    if (x == UNDEFINED) return null;
    if (x instanceof Value v) {
      if (v.kind.equals(ZDT)) return v;
      if (!v.kind.equals(DATE) && !v.kind.equals(DT)) throw type();
      return plain(DATE, v.dt).calendarIs(v.cal);
    }
    if (x instanceof String text) {
      int i = text.indexOf('[');
      boolean zoned =
          i >= 0
              && !text.substring(i, text.indexOf(']', i) < 0 ? text.length() : text.indexOf(']', i))
                  .contains("=");
      Value result = parse(zoned ? ZDT : DATE, text, UNDEFINED);
      if (zoned) return result;
      return result;
    }
    return bag("relative", r.requireObject(x), null, UNDEFINED);
  }

  private Value midnight(Value start) {
    return start.kind.equals(DATE) ? plain(DT, start.dt).calendarIs(start.cal) : start;
  }

  private static double quotient(BigInteger n, BigInteger d) {
    return new BigDecimal(n).divide(new BigDecimal(d), MathContext.DECIMAL128).doubleValue();
  }

  private BigInteger unitPoint(Value start, int unit, long count) {
    double[] amounts = new double[10];
    amounts[unit] = count;
    return stamp(shift(start, amounts, 1, UNDEFINED));
  }

  private double total(Value t, Object arg) {
    if (arg == UNDEFINED) throw type();
    boolean shorthand = arg instanceof String;
    Value start = shorthand ? null : relativeTo(arg);
    int unit = shorthand ? unit((String) arg) : unitOpt(arg, "unit", -1);
    if (unit < 0) throw range();
    if (start == null) {
      if (unit < 3 || largest(t.duration) < 3) throw range();
      return quotient(nanos(t.duration, 3), BigInteger.valueOf(SCALE[unit]));
    }
    if (sign(t.duration) == 0) {
      if (unit <= 3 && start.kind.equals(ZDT)) unitPoint(start, unit, 1);
      return 0;
    }
    start = midnight(start);
    Value end = shift(start, t.duration, 1, UNDEFINED);
    BigInteger delta = stamp(end).subtract(stamp(start));
    if (unit >= 4) return quotient(delta, BigInteger.valueOf(SCALE[unit]));
    if (delta.signum() == 0) return 0;
    long whole;
    if (unit <= 1) {
      var cal = start.cal;
      var a = cal.fields(start.dt.toLocalDate());
      var b = cal.fields(end.dt.toLocalDate());
      whole =
          unit == 0
              ? b.year() - a.year()
              : cal.serial(b.year()) - cal.serial(a.year()) + b.month() - a.month();
    } else
      whole =
          ChronoUnit.DAYS.between(start.dt.toLocalDate(), end.dt.toLocalDate())
              / (unit == 2 ? 7 : 1);
    int direction = delta.signum();
    BigInteger near = unitPoint(start, unit, whole);
    if (near.compareTo(stamp(end)) == direction) {
      whole -= direction;
      near = unitPoint(start, unit, whole);
    }
    BigInteger remainder = stamp(end).subtract(near);
    if (remainder.signum() == 0) return whole;
    BigInteger width = unitPoint(start, unit, whole + direction).subtract(near).abs();
    return quotient(width.multiply(BigInteger.valueOf(whole)).add(remainder), width);
  }

  private Value roundDuration(Value t, Object arg) {
    if (arg == UNDEFINED) throw type();
    Object opts = arg instanceof String ? UNDEFINED : arg;
    Object largestOption = option(opts, "largestUnit");
    String requested = largestOption == UNDEFINED ? "auto" : string(largestOption);
    Value start = relativeTo(opts);
    Object increment = option(opts, "roundingIncrement");
    long inc = increment == UNDEFINED ? 1 : whole(increment);
    if (inc < 1 || inc > 1000000000L) throw range();
    String mode = roundMode(opts, "halfExpand");
    int small = arg instanceof String text ? unit(text) : unitOpt(opts, "smallestUnit", -1);
    if (small < 0 && largestOption == UNDEFINED) throw range();
    if (small < 0) small = 9;
    int large = requested.equals("auto") ? Math.min(small, largest(t.duration)) : unit(requested);
    if (large > small || inc > 1 && small <= 3 && large != small) throw range();
    if (start != null) {
      if (sign(t.duration) == 0 && start.kind.equals(DATE)) return duration(new double[10]);
      start = midnight(start);
      Value end = shift(start, t.duration, 1, UNDEFINED);
      return difference(start, end, 1, small, large, inc, mode);
    }
    if (large < 3 || largest(t.duration) < 3) throw range();
    validateIncrement(small, inc, false);
    return duration(
        balance(
            round(
                nanos(t.duration, 3),
                BigInteger.valueOf(SCALE[small]).multiply(BigInteger.valueOf(inc)),
                mode),
            large));
  }

  private Object rounded(Value t, Object arg) {
    if (t.duration != null) return roundDuration(t, arg);
    boolean shortForm = arg instanceof String;
    Object opts = shortForm ? UNDEFINED : arg;
    if (arg == UNDEFINED) throw type();
    long inc = increment(opts);
    String mode = roundMode(opts, "halfExpand");
    int small = shortForm ? unit((String) arg) : unitOpt(opts, "smallestUnit", -1);
    if (small < 3 || small == 3 && (t.kind.equals(INS) || t.kind.equals(TIME))) throw range();
    validateIncrement(small, inc, t.kind.equals(INS));
    if (small == 3 && inc != 1) throw range();
    if (small == 3 && t.kind.equals(ZDT)) {
      BigInteger start = ns(dayStart(t, 0)), end = ns(dayStart(t, 1));
      // A backward transition can cross midnight after the next day already started.
      BigInteger span = end.subtract(start);
      BigInteger sinceStart = ns(t.epoch).subtract(start).min(span.subtract(BigInteger.ONE));
      BigInteger delta = round(sinceStart, span, mode);
      return at(ZDT, instant(start.add(delta)), t.zone).calendarIs(t.cal);
    }
    long step = Math.multiplyExact(inc, SCALE[small]);
    if (t.kind.equals(INS)) {
      // Instants round on a positive time line, including for dates before 1970.
      String positive =
          switch (mode) {
            case "expand" -> "ceil";
            case "trunc" -> "floor";
            case "halfExpand" -> "halfCeil";
            case "halfTrunc" -> "halfFloor";
            default -> mode;
          };
      return at(INS, instant(round(ns(t.epoch), step, positive)), UTC);
    }
    long n = t.dt.toLocalTime().toNanoOfDay();
    LocalDateTime result =
        t.dt
            .toLocalDate()
            .atStartOfDay()
            .plusNanos(round(BigInteger.valueOf(n), step, mode).longValue());
    if (t.kind.equals(ZDT))
      return at(
          ZDT,
          ZonedDateTime.ofLocal(result, t.zone.zone(), t.zone.getRules().getOffset(t.epoch))
              .toInstant()
              .minusSeconds(t.zone.shift()),
          t.zone);
    return plain(t.kind, result);
  }

  private Object method(Value t, String name, Object[] a) {
    Object x = arg(a, 0), y = arg(a, 1);
    String k = t.kind;
    switch (name) {
      case "valueOf":
        throw type();
      case "toString":
      case "toJSON":
        return format(t, name.equals("toString") ? x : UNDEFINED);
      case "toLocaleString":
        return r.international().localTemporal(t, a);
      case "equals":
        {
          Value b = from(k, x, UNDEFINED);
          if (t.cal != b.cal) return false;
          return t.epoch == null
              ? t.dt.equals(b.dt)
              : t.epoch.equals(b.epoch) && t.zone.equivalent(b.zone);
        }
      case "with":
        return k.equals(DUR) ? durationFrom(x, t) : bag(k, r.requireObject(x), t, y);
      case "withCalendar":
        if (x == UNDEFINED) throw type();
        return from(k, t, UNDEFINED).calendarIs(calendar(x));
      case "withTimeZone":
        return at(k, t.epoch, zone(x)).calendarIs(t.cal);
      case "toInstant":
        return at(INS, t.epoch, UTC);
      case "toZonedDateTimeISO":
        return at(ZDT, t.epoch, zone(x));
      case "toZonedDateTime":
        {
          TimeZoneId z;
          boolean startOfDay = k.equals(DATE);
          LocalDateTime d = t.dt;
          if (k.equals(DATE) && x instanceof Obj o && !(x instanceof Value)) {
            z = zone(r.read(o, "timeZone"));
            Object time = r.read(o, "plainTime");
            startOfDay = time == UNDEFINED;
            if (time != UNDEFINED)
              d = d.toLocalDate().atTime(from(TIME, time, UNDEFINED).dt.toLocalTime());
          } else z = zone(x);
          if (startOfDay) return at(ZDT, z.start(d.toLocalDate()), z).calendarIs(t.cal);
          return at(ZDT, resolve(d, z, k.equals(DT) ? disambiguation(y) : "compatible"), z)
              .calendarIs(t.cal);
        }
      case "toPlainDate":
        {
          LocalDateTime d = t.dt;
          if (k.equals(MD) || k.equals(YM)) {
            Obj o = r.requireObject(x);
            Integer eraDate = null;
            if (k.equals(MD) && t.cal.hasEra()) {
              Object rawEra = r.read(o, "era");
              String era = rawEra == UNDEFINED ? null : string(rawEra);
              Object rawYear = r.read(o, "eraYear");
              Integer eraYear = rawYear == UNDEFINED ? null : field(rawYear);
              if ((era == null) != (eraYear == null)) throw type();
              if (era != null) eraDate = t.cal.year(era, eraYear);
            }
            Object supplied = r.read(o, k.equals(MD) ? "year" : "day");
            if (eraDate != null) {
              if (supplied != UNDEFINED && field(supplied) != eraDate) throw range();
              supplied = eraDate.doubleValue();
            }
            if (supplied == UNDEFINED) throw type();
            if (t.cal != ISO8601) {
              var f = t.cal.fields(d.toLocalDate());
              int year = k.equals(MD) ? field(supplied) : f.year();
              int month = t.cal.month(year, t.cal.code(f.year(), f.month()), true);
              int day = k.equals(YM) ? field(supplied) : f.day();
              d = t.cal.date(year, month, day, true).atStartOfDay();
            } else if (k.equals(MD)) d = d.withYear(field(supplied));
            else {
              int day = field(supplied);
              if (day <= 0) throw range();
              d = d.withDayOfMonth(Math.min(day, d.toLocalDate().lengthOfMonth()));
            }
          }
          return plain(DATE, d).calendarIs(t.cal);
        }
      case "toPlainTime":
        return plain(TIME, t.dt);
      case "toPlainMonthDay":
        if (t.cal != ISO8601) return referenceMonthDay(t.cal, t.dt.toLocalDate(), true);
        return plain(MD, t.cal == ISO8601 ? t.dt.withYear(1972) : t.dt).calendarIs(t.cal);
      case "toPlainYearMonth":
        return plain(YM, firstDay(t.cal, t.dt)).calendarIs(t.cal);
      case "withPlainTime":
      case "toPlainDateTime":
        {
          if (k.equals(ZDT) && name.equals("toPlainDateTime"))
            return plain(DT, t.dt).calendarIs(t.cal);
          if (k.equals(ZDT) && x == UNDEFINED)
            return at(ZDT, dayStart(t, 0), t.zone).calendarIs(t.cal);
          LocalTime time =
              x == UNDEFINED ? LocalTime.MIDNIGHT : from(TIME, x, UNDEFINED).dt.toLocalTime();
          LocalDateTime d = t.dt.toLocalDate().atTime(time);
          return (k.equals(ZDT) ? at(k, t.zone.instant(d), t.zone) : plain(DT, d))
              .calendarIs(t.cal);
        }
      case "startOfDay":
        return at(ZDT, dayStart(t, 0), t.zone);
      case "getTimeZoneTransition":
        {
          if (x == UNDEFINED) throw type();
          Object direction = x instanceof String ? x : option(x, "direction");
          if (direction == UNDEFINED) throw range();
          var transition =
              switch (string(direction)) {
                case "next" -> t.zone.getRules().nextTransition(t.epoch);
                case "previous" -> t.zone.getRules().previousTransition(t.epoch);
                default -> throw range();
              };
          return transition == null || ns(transition.getInstant()).abs().compareTo(MAX) > 0
              ? null
              : at(k, transition.getInstant(), t.zone).calendarIs(t.cal);
        }
      case "add":
      case "subtract":
        return shift(t, durationFrom(x, null).duration, name.equals("add") ? 1 : -1, y);
      case "until":
      case "since":
        return difference(t, from(k, x, UNDEFINED), name.equals("until") ? 1 : -1, y);
      case "round":
        return rounded(t, x);
      case "abs":
      case "negated":
        {
          double[] v = t.duration.clone();
          for (int i = 0; i < 10; i++) v[i] = name.equals("abs") ? Math.abs(v[i]) : -v[i];
          return duration(v);
        }
      case "total":
        return total(t, x);
      default:
        throw type();
    }
  }

  private Object compare(String k, Object[] a) {
    Value one = from(k, arg(a, 0), UNDEFINED), two = from(k, arg(a, 1), UNDEFINED);
    if (k.equals(DUR)) {
      Value start = relativeTo(arg(a, 2));
      if (Arrays.equals(one.duration, two.duration)) return 0d;
      int largest = Math.min(largest(one.duration), largest(two.duration));
      if (largest < 3 || largest == 3 && start != null && start.kind.equals(ZDT)) {
        if (start == null) throw range();
        start = midnight(start);
        one = shift(start, one.duration, 1, UNDEFINED);
        two = shift(start, two.duration, 1, UNDEFINED);
      } else return (double) nanos(one.duration, 3).compareTo(nanos(two.duration, 3));
    }
    return (double)
        Integer.signum(
            one.epoch != null ? one.epoch.compareTo(two.epoch) : one.dt.compareTo(two.dt));
  }

  private static NativeBody safe(NativeBody body) {
    return (s, a) -> {
      try {
        return body.apply(s, a);
      } catch (DateTimeException | ArithmeticException | NumberFormatException ex) {
        throw range();
      }
    };
  }

  private void tag(Obj o, String tag) {
    o.properties.put(r.tagKey, tag);
    o.setAttributes(r.tagKey, Attributes.INFO);
  }

  private void define(Obj o, String name, Object value) {
    o.properties.put(name, value);
    o.setAttributes(name, Attributes.METHOD);
  }

  Temporal(Realm realm) {
    r = realm;
    Obj namespace = new Obj(r, r.objectPrototype);
    tag(namespace, "Temporal");
    r.install("Temporal", namespace);
    for (String k : List.of(DATE, DT, YM, MD, TIME, INS, ZDT, DUR)) {
      Obj p = new Obj(r, r.objectPrototype);
      prototypes.put(k, p);
      tag(p, "Temporal." + k);
      int arity =
          switch (k) {
            case DATE, DT -> 3;
            case YM, MD, ZDT -> 2;
            case INS -> 1;
            default -> 0;
          };
      Builtin ctor =
          new Builtin(
              r,
              k,
              arity,
              (s, a) -> {
                throw type();
              });
      ctor.construct = safe((s, a) -> construct(k, a));
      define(namespace, k, ctor);
      ctor.properties.put("prototype", p);
      define(p, "constructor", ctor);
      r.method(ctor, "from", 1, safe((s, a) -> from(k, arg(a, 0), arg(a, 1))));
      if (!k.equals(MD)) r.method(ctor, "compare", 2, safe((s, a) -> compare(k, a)));
      if (k.equals(INS)) {
        r.method(
            ctor,
            "fromEpochMilliseconds",
            1,
            safe(
                (s, a) ->
                    at(
                        INS,
                        instant(
                            exactInteger(durationPart(arg(a, 0)))
                                .multiply(BigInteger.valueOf(1000000))),
                        UTC)));
        r.method(ctor, "fromEpochNanoseconds", 1, safe((s, a) -> construct(INS, a)));
      }
      String getters =
          switch (k) {
            case DUR ->
                "years months weeks days hours minutes seconds milliseconds microseconds"
                    + " nanoseconds sign blank";
            case INS -> "epochMilliseconds epochNanoseconds";
            case MD -> "calendarId monthCode day";
            case YM ->
                "calendarId era eraYear year month monthCode daysInMonth daysInYear monthsInYear"
                    + " inLeapYear";
            default ->
                (k.equals(TIME)
                        ? ""
                        : "calendarId era eraYear year month monthCode day dayOfWeek dayOfYear"
                            + " weekOfYear yearOfWeek daysInWeek daysInMonth daysInYear"
                            + " monthsInYear inLeapYear ")
                    + (k.equals(DATE)
                        ? ""
                        : "hour minute second millisecond microsecond nanosecond ")
                    + (k.equals(ZDT)
                        ? "timeZoneId epochMilliseconds epochNanoseconds offset offsetNanoseconds"
                            + " hoursInDay"
                        : "");
          };
      for (String name : getters.split(" ")) {
        p.properties.put(
            name,
            new Accessor(
                new Builtin(r, "get " + name, 0, safe((s, a) -> get(require(s, k), name))), null));
        p.setAttributes(name, Attributes.INFO);
      }
      String methods =
          "toString toJSON toLocaleString valueOf "
              + (k.equals(DUR)
                  ? "abs negated with add subtract round total"
                  : "equals "
                      + (k.equals(MD)
                          ? "with toPlainDate"
                          : "add subtract until since "
                              + switch (k) {
                                case INS -> "round toZonedDateTimeISO";
                                case TIME -> "round with";
                                case YM -> "with toPlainDate";
                                case DATE ->
                                    "with withCalendar toPlainDateTime toPlainYearMonth"
                                        + " toPlainMonthDay toZonedDateTime";
                                case DT ->
                                    "with withCalendar withPlainTime toPlainDate toPlainTime"
                                        + " toZonedDateTime round";
                                case ZDT ->
                                    "with withCalendar withPlainTime withTimeZone toPlainDate"
                                        + " toPlainTime toPlainDateTime toInstant round startOfDay"
                                        + " getTimeZoneTransition";
                                default -> throw type();
                              }));
      for (String name : methods.split(" ")) {
        int n =
            switch (name) {
              case "toPlainDate" -> k.equals(MD) || k.equals(YM) ? 1 : 0;
              case "add",
                  "subtract",
                  "until",
                  "since",
                  "with",
                  "withTimeZone",
                  "withCalendar",
                  "round",
                  "equals",
                  "total",
                  "toZonedDateTimeISO",
                  "toZonedDateTime",
                  "getTimeZoneTransition" ->
                  1;
              default -> 0;
            };
        r.method(p, name, n, safe((s, a) -> method(require(s, k), name, a)));
      }
    }
    Obj now = new Obj(r, r.objectPrototype);
    define(namespace, "Now", now);
    tag(now, "Temporal.Now");
    r.method(now, "timeZoneId", 0, (s, a) -> ZoneId.systemDefault().getId());
    r.method(now, "instant", 0, (s, a) -> at(INS, Instant.now(), UTC));
    for (String k : List.of(DATE, DT, TIME, ZDT))
      r.method(
          now,
          Character.toLowerCase(k.charAt(0)) + k.substring(1) + "ISO",
          0,
          safe(
              (s, a) -> {
                TimeZoneId z =
                    arg(a, 0) == UNDEFINED
                        ? TimeZoneId.parse(ZoneId.systemDefault().getId())
                        : zone(a[0]);
                Instant epoch = Instant.now();
                return k.equals(ZDT) ? at(k, epoch, z) : plain(k, z.local(epoch));
              }));
  }
}
