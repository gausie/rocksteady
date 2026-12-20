package ie.gaus.rocksteady.internal.temporal;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.objects.JsObject.EMPTY_PROPERTIES;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.numericPrimitive;
import static ie.gaus.rocksteady.internal.runtime.Values.string;
import static ie.gaus.rocksteady.internal.time.CalendarSystem.ISO8601;
import static ie.gaus.rocksteady.internal.time.DurationMath.*;
import static ie.gaus.rocksteady.internal.time.DurationMath.exactInteger;
import static ie.gaus.rocksteady.internal.time.DurationMath.nanosPerUnit;
import static ie.gaus.rocksteady.internal.time.DurationMath.parseDuration;

import ie.gaus.rocksteady.internal.builtins.BigInt;
import ie.gaus.rocksteady.internal.builtins.Intrinsics;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.NativeBody;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.OptionalLibraries;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.time.CalendarSystem;
import ie.gaus.rocksteady.internal.time.TemporalFields;
import ie.gaus.rocksteady.internal.time.TimeZoneId;
import java.math.*;
import java.time.*;
import java.time.temporal.*;
import java.util.*;
import java.util.regex.*;

/** ISO calendar and nanosecond time values. Each realm owns its intrinsic prototypes. */
public final class Temporal implements OptionalLibraries.Dates {
  public static final class Factory implements OptionalLibraries.DateFactory {
    @Override
    public Temporal create(RuntimeRealm realm) {
      return new Temporal(realm);
    }
  }

  static final String DATE = "PlainDate",
      DT = "PlainDateTime",
      TIME = "PlainTime",
      YM = "PlainYearMonth",
      MD = "PlainMonthDay",
      ZDT = "ZonedDateTime",
      INS = "Instant",
      DUR = "Duration";
  static final String[] UNITS =
      "year month week day hour minute second millisecond microsecond nanosecond".split(" ");
  static final String[] FIELDS =
      "year month day hour minute second millisecond microsecond nanosecond".split(" ");
  static final BigInteger BILLION = BigInteger.valueOf(1000000000),
      MAX = new BigInteger("8640000000000000000000");
  static final LocalDate EPOCH = LocalDate.ofEpochDay(0);
  static final TimeZoneId UTC = new TimeZoneId("UTC", "UTC", ZoneId.of("UTC"));
  final RuntimeRealm r;
  final Map<String, JsObject> prototypes = new HashMap<>();

  static GuestException type() {
    return new GuestException("TypeError", "Invalid Temporal value or receiver");
  }

  static GuestException range() {
    return new GuestException("RangeError", "Temporal value out of range");
  }

  static long whole(Object v) {
    double d = number(v);
    if (!Double.isFinite(d) || Math.abs(d) >= Long.MAX_VALUE) throw range();
    return (long) d;
  }

  static int field(Object v) {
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

  static String pad(int n) {
    return n < 10 ? "0" + n : Integer.toString(n);
  }

  static String year(int y) {
    return y >= 0 && y <= 9999
        ? Integer.toString(y + 10000).substring(1)
        : (y < 0 ? "-" : "+") + Integer.toString(Math.abs(y) + 1000000).substring(1);
  }

  static BigInteger ns(Instant instant) {
    return BigInteger.valueOf(instant.getEpochSecond())
        .multiply(BILLION)
        .add(BigInteger.valueOf(instant.getNano()));
  }

  static Instant instant(BigInteger value) {
    if (value.abs().compareTo(MAX) > 0) throw range();
    BigInteger[] x = value.divideAndRemainder(BILLION);
    return Instant.ofEpochSecond(x[0].longValue(), x[1].intValue());
  }

  static Instant dayStart(Value t, int days) {
    Instant instant = t.zone.start(t.dt.toLocalDate().plusDays(days));
    if (ns(instant).abs().compareTo(MAX) > 0) throw range();
    return instant;
  }

  static String zoneId(TimeZoneId z) {
    return z.id();
  }

  static final class Value extends JsObject implements TemporalFields {
    final String kind;
    final LocalDateTime dt;
    final TimeZoneId zone;
    final Instant epoch;
    final double[] duration;
    CalendarSystem cal = ISO8601;
    CalendarSystem.Fields cachedFields;

    @Override
    public String kind() {
      return kind;
    }

    @Override
    public CalendarSystem calendar() {
      return cal;
    }

    @Override
    public LocalDateTime dateTime() {
      return dt;
    }

    @Override
    public Instant epoch() {
      return epoch;
    }

    @Override
    public TimeZoneId zone() {
      return zone;
    }

    @Override
    public double[] duration() {
      return duration;
    }

    Value calendarIs(CalendarSystem calendar) {
      if (!kind.equals(TIME) && !kind.equals(INS) && !kind.equals(DUR)) cal = calendar;
      return this;
    }

    Value(
        RuntimeRealm r,
        JsObject proto,
        String k,
        LocalDateTime dt,
        TimeZoneId zone,
        Instant epoch,
        double[] duration) {
      super(r, proto, EMPTY_PROPERTIES);
      this.kind = k;
      this.dt = dt;
      this.zone = zone;
      this.epoch = epoch;
      this.duration = duration;
    }
  }

  private static Value require(Object self, String k) {
    if (self instanceof Value v && v.kind.equals(k)) return v;
    throw type();
  }

  static TimeZoneId zone(Object o) {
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

  private static CalendarSystem calendarId(Object v) {
    if (v == UNDEFINED) return ISO8601;
    if (!(v instanceof String id)) throw type();
    return CalendarSystem.parse(id);
  }

  CalendarSystem calendar(Object v) {
    if (v == UNDEFINED) return ISO8601;
    if (v instanceof Value t && !Set.of(DUR, INS, TIME).contains(t.kind)) return t.cal;
    if (!(v instanceof String s)) throw type();
    String base = s.split("\\[", 2)[0];
    if (ISO.matcher(base).matches())
      return TemporalParser.parse(
              this,
              DATE,
              base.endsWith("Z") || base.endsWith("z")
                  ? base.substring(0, base.length() - 1) + s.substring(base.length())
                  : s,
              UNDEFINED)
          .cal;
    String clock = base.startsWith("t") || base.startsWith("T") ? base.substring(1) : base;
    if (CLOCK.matcher(clock).matches() && !TemporalParser.ambiguousTime(base))
      return TemporalParser.parse(
              this, DATE, "1970-01-01T" + clock + s.substring(base.length()), UNDEFINED)
          .cal;
    if (base.matches("(?:--)?[0-9]{2}-?[0-9]{2}"))
      return TemporalParser.parse(this, MD, s, UNDEFINED).cal;
    if (base.matches("(?:[+-][0-9]{6}|[0-9]{4})-?[0-9]{2}"))
      return TemporalParser.parse(this, YM, s, UNDEFINED).cal;
    return CalendarSystem.parse(s);
  }

  @Override
  public Value fromDate(long millis) {
    return at(INS, Instant.ofEpochMilli(millis), UTC);
  }

  Value at(String kind, Instant epoch, TimeZoneId zone) {
    if (ns(epoch).abs().compareTo(MAX) > 0) throw range();
    return new Value(r, prototypes.get(kind), kind, zone.local(epoch), zone, epoch, null);
  }

  Value plain(String kind, LocalDateTime dt) {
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

  static LocalDateTime parts(int[] v, boolean constrain) {
    int month = check(v[1], 1, 12, constrain);
    LocalDate date = LocalDate.of(v[0], month, 1);
    date = date.withDayOfMonth(check(v[2], 1, date.lengthOfMonth(), constrain));
    for (int i = 3; i < 9; i++) v[i] = check(v[i], 0, i == 3 ? 23 : i < 6 ? 59 : 999, constrain);
    return date.atTime(v[3], v[4], v[5], v[6] * 1000000 + v[7] * 1000 + v[8]);
  }

  static int[] parts(LocalDateTime dt) {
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
    CalendarSystem cal = ISO8601;
    if (k.equals(INS) || k.equals(ZDT)) {
      BigInteger n = BigInt.from(numericPrimitive(arg(a, 0)), false);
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
      CalendarSystem cal = t.cal;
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
          return cal.eastAsian() || cal == CalendarSystem.HEBREW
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

  Object option(Object options, String key) {
    if (options == UNDEFINED) return UNDEFINED;
    return r.read(r.requireObject(options), key);
  }

  String choice(Object opts, String key, String fallback, String... allowed) {
    Object value = option(opts, key);
    if (value == UNDEFINED) return fallback;
    String s = string(value);
    for (String a : allowed) if (s.equals(a)) return s;
    throw range();
  }

  boolean constrain(Object opts) {
    return choice(opts, "overflow", "constrain", "constrain", "reject").equals("constrain");
  }

  static final Pattern ISO =
      Pattern.compile("([+-][0-9]{6}|[0-9]{4})(-?)([0-9]{2})\\2([0-9]{2})(?:[Tt ](.*))?");
  static final Pattern CLOCK =
      Pattern.compile(
          "([0-9]{2})(?:(:?)([0-9]{2})(?:\\2([0-9]{2})(?:[.,]([0-9]{1,9}))?)?)?([Zz]|[+-][0-9]{2}(?::?[0-9]{2}(?::?[0-9]{2}(?:[.,][0-9]{1,9})?)?)?)?");

  LocalDateTime firstDay(CalendarSystem cal, LocalDateTime d) {
    return cal == ISO8601
        ? d.withDayOfMonth(1)
        : d.minusDays(cal.fields(d.toLocalDate()).day() - 1);
  }

  String disambiguation(Object opts) {
    return choice(opts, "disambiguation", "compatible", "earlier", "later", "compatible", "reject");
  }

  Instant resolve(LocalDateTime dt, TimeZoneId zone, String mode) {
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

  private static double durationPart(Object v) {
    double n = number(v);
    if (!Double.isFinite(n) || n != Math.rint(n)) throw range();
    return n == 0 ? 0 : n;
  }

  static int sign(double[] v) {
    for (double x : v) if (x != 0) return (int) Math.signum(x);
    return 0;
  }

  static BigInteger nanos(double[] v, int start) {
    BigInteger sum = BigInteger.ZERO;
    for (int i = start; i < 10; i++)
      sum = sum.add(exactInteger(v[i]).multiply(BigInteger.valueOf(nanosPerUnit(i))));
    return sum;
  }

  Value duration(double[] v) {
    int sign = sign(v);
    for (int i = 0; i < 10; i++)
      if (v[i] != 0 && (Math.signum(v[i]) != sign || i < 3 && Math.abs(v[i]) >= 4294967296L))
        throw range();
    if (nanos(v, 3).abs().compareTo(BILLION.shiftLeft(53)) >= 0) throw range();
    return new Value(r, prototypes.get(DUR), DUR, null, null, null, v);
  }

  Value durationFrom(Object source, Value prior) {
    double[] v = prior == null ? new double[10] : prior.duration.clone();
    if (prior == null && source instanceof Value t && t.duration != null)
      return duration(t.duration.clone());
    boolean any = false;
    if (source instanceof String text && prior == null) {
      return duration(parseDuration(text));
    } else {
      JsObject obj = r.requireObject(source);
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

  private Object method(Value t, String name, Object[] a) {
    Object x = arg(a, 0), y = arg(a, 1);
    String k = t.kind;
    switch (name) {
      case "valueOf":
        throw type();
      case "toString":
      case "toJSON":
        return TemporalFormatting.format(this, t, name.equals("toString") ? x : UNDEFINED);
      case "toLocaleString":
        if (OptionalLibraries.INTL == null) return TemporalFormatting.format(this, t, UNDEFINED);
        return ((TemporalFields.Formatter) r.international()).localTemporal(t, a);
      case "equals":
        {
          Value b = TemporalParser.from(this, k, x, UNDEFINED);
          if (t.cal != b.cal) return false;
          return t.epoch == null
              ? t.dt.equals(b.dt)
              : t.epoch.equals(b.epoch) && t.zone.equivalent(b.zone);
        }
      case "with":
        return k.equals(DUR)
            ? durationFrom(x, t)
            : TemporalParser.bag(this, k, r.requireObject(x), t, y);
      case "withCalendar":
        if (x == UNDEFINED) throw type();
        return TemporalParser.from(this, k, t, UNDEFINED).calendarIs(calendar(x));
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
          if (k.equals(DATE) && x instanceof JsObject o && !(x instanceof Value)) {
            z = zone(r.read(o, "timeZone"));
            Object time = r.read(o, "plainTime");
            startOfDay = time == UNDEFINED;
            if (time != UNDEFINED)
              d =
                  d.toLocalDate()
                      .atTime(TemporalParser.from(this, TIME, time, UNDEFINED).dt.toLocalTime());
          } else z = zone(x);
          if (startOfDay) return at(ZDT, z.start(d.toLocalDate()), z).calendarIs(t.cal);
          return at(ZDT, resolve(d, z, k.equals(DT) ? disambiguation(y) : "compatible"), z)
              .calendarIs(t.cal);
        }
      case "toPlainDate":
        {
          LocalDateTime d = t.dt;
          if (k.equals(MD) || k.equals(YM)) {
            JsObject o = r.requireObject(x);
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
        if (t.cal != ISO8601)
          return TemporalParser.referenceMonthDay(this, t.cal, t.dt.toLocalDate(), true);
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
              x == UNDEFINED
                  ? LocalTime.MIDNIGHT
                  : TemporalParser.from(this, TIME, x, UNDEFINED).dt.toLocalTime();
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
        return TemporalArithmetic.shift(
            this, t, durationFrom(x, null).duration, name.equals("add") ? 1 : -1, y);
      case "until":
      case "since":
        return TemporalArithmetic.difference(
            this, t, TemporalParser.from(this, k, x, UNDEFINED), name.equals("until") ? 1 : -1, y);
      case "round":
        return TemporalArithmetic.rounded(this, t, x);
      case "abs":
      case "negated":
        {
          double[] v = t.duration.clone();
          for (int i = 0; i < 10; i++) v[i] = name.equals("abs") ? Math.abs(v[i]) : -v[i];
          return duration(v);
        }
      case "total":
        return TemporalArithmetic.total(this, t, x);
      default:
        throw type();
    }
  }

  private Object compare(String k, Object[] a) {
    Value one = TemporalParser.from(this, k, arg(a, 0), UNDEFINED),
        two = TemporalParser.from(this, k, arg(a, 1), UNDEFINED);
    if (k.equals(DUR)) {
      Value start = TemporalArithmetic.relativeTo(this, arg(a, 2));
      if (Arrays.equals(one.duration, two.duration)) return 0d;
      int largest =
          Math.min(
              TemporalArithmetic.largest(one.duration), TemporalArithmetic.largest(two.duration));
      if (largest < 3 || largest == 3 && start != null && start.kind.equals(ZDT)) {
        if (start == null) throw range();
        start = TemporalArithmetic.midnight(this, start);
        one = TemporalArithmetic.shift(this, start, one.duration, 1, UNDEFINED);
        two = TemporalArithmetic.shift(this, start, two.duration, 1, UNDEFINED);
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

  private void tag(JsObject o, String tag) {
    o.properties.put(r.tagKey, tag);
    o.setAttributes(r.tagKey, PropertyAttributes.INFO);
  }

  Temporal(RuntimeRealm realm) {
    r = realm;
    JsObject namespace = Intrinsics.namespace(r, "Temporal");
    for (String k : List.of(DATE, DT, YM, MD, TIME, INS, ZDT, DUR)) {
      JsObject p = new JsObject(r, r.objectPrototype);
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
      Intrinsics.constructor(namespace, k, ctor, p);
      r.method(ctor, "from", 1, safe((s, a) -> TemporalParser.from(this, k, arg(a, 0), arg(a, 1))));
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
        Intrinsics.getter(p, name, safe((s, a) -> get(require(s, k), name)));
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
    JsObject now = new JsObject(r, r.objectPrototype);
    Intrinsics.define(namespace, "Now", now, PropertyAttributes.METHOD);
    tag(now, "Temporal.Now");
    r.method(now, "timeZoneId", 0, (s, a) -> TimeZoneId.systemIdentifier());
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
                        ? TimeZoneId.parse(TimeZoneId.systemIdentifier())
                        : zone(a[0]);
                Instant epoch = Instant.now();
                return k.equals(ZDT) ? at(k, epoch, z) : plain(k, z.local(epoch));
              }));
  }
}
