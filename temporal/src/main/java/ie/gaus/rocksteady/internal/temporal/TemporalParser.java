package ie.gaus.rocksteady.internal.temporal;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.string;
import static ie.gaus.rocksteady.internal.temporal.Temporal.CLOCK;
import static ie.gaus.rocksteady.internal.temporal.Temporal.DATE;
import static ie.gaus.rocksteady.internal.temporal.Temporal.DT;
import static ie.gaus.rocksteady.internal.temporal.Temporal.DUR;
import static ie.gaus.rocksteady.internal.temporal.Temporal.EPOCH;
import static ie.gaus.rocksteady.internal.temporal.Temporal.FIELDS;
import static ie.gaus.rocksteady.internal.temporal.Temporal.INS;
import static ie.gaus.rocksteady.internal.temporal.Temporal.ISO;
import static ie.gaus.rocksteady.internal.temporal.Temporal.MD;
import static ie.gaus.rocksteady.internal.temporal.Temporal.TIME;
import static ie.gaus.rocksteady.internal.temporal.Temporal.UTC;
import static ie.gaus.rocksteady.internal.temporal.Temporal.YM;
import static ie.gaus.rocksteady.internal.temporal.Temporal.ZDT;
import static ie.gaus.rocksteady.internal.temporal.Temporal.field;
import static ie.gaus.rocksteady.internal.temporal.Temporal.parts;
import static ie.gaus.rocksteady.internal.temporal.Temporal.range;
import static ie.gaus.rocksteady.internal.temporal.Temporal.type;
import static ie.gaus.rocksteady.internal.temporal.Temporal.zone;
import static ie.gaus.rocksteady.internal.time.CalendarSystem.ISO8601;
import static ie.gaus.rocksteady.internal.time.DurationMath.*;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.Values;
import ie.gaus.rocksteady.internal.temporal.Temporal.Value;
import ie.gaus.rocksteady.internal.time.CalendarSystem;
import ie.gaus.rocksteady.internal.time.TimeZoneId;
import java.time.*;
import java.util.*;
import java.util.regex.*;

final class TemporalParser {
  static boolean ambiguousTime(String text) {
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

  static Value parse(Temporal temporal, String k, String text, Object opts) {
    if (text.length() > 10000 || text.startsWith("-000000")) throw range();
    String zoneName = null;
    CalendarSystem cal = ISO8601;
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
            cal = CalendarSystem.parse(item.substring(5));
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
      if (TemporalParser.ambiguousTime(text)) throw range();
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
        off = TemporalParser.offsetNanos(value);
        minutePrecision = value.length() <= 6 && value.replace(":", "").length() <= 5;
      }
    }
    LocalDateTime dt = date.atTime(time);
    if (k.equals(INS)) {
      if (off == null) throw range();
      return temporal.at(k, dt.toInstant(ZoneOffset.UTC).minusNanos(off), UTC);
    }
    if (k.equals(ZDT)) {
      if (zoneName == null) throw range();
      TemporalArithmetic.checkDate(date);
      TimeZoneId z = zone(zoneName);
      String disambiguation = temporal.disambiguation(opts);
      String offsetMode =
          temporal.choice(opts, "offset", "reject", "reject", "prefer", "use", "ignore");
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
      if (instant == null) instant = temporal.resolve(dt, z, disambiguation);
      temporal.constrain(opts);
      return temporal.at(k, instant, z).calendarIs(cal);
    }
    temporal.constrain(opts);
    if (k.equals(YM)) dt = temporal.firstDay(cal, dt);
    if (k.equals(MD) && cal != ISO8601) {
      TemporalArithmetic.checkDate(date);
      return TemporalParser.referenceMonthDay(temporal, cal, date, true);
    }
    if (k.equals(MD) && cal == ISO8601) dt = dt.withYear(1972);
    return temporal.plain(k, dt).calendarIs(cal);
  }

  static Value from(Temporal temporal, String k, Object source, Object opts) {
    if (k.equals(DUR)) return temporal.durationFrom(source, null);
    if (source instanceof Value v) {
      if (v.kind.equals(k)) {
        if (!k.equals(INS)) {
          if (k.equals(ZDT)) {
            temporal.choice(
                opts, "disambiguation", "compatible", "compatible", "earlier", "later", "reject");
            temporal.choice(opts, "offset", "reject", "reject", "use", "ignore", "prefer");
          }
          temporal.constrain(opts);
        }
        return new Value(temporal.r, temporal.prototypes.get(k), k, v.dt, v.zone, v.epoch, null)
            .calendarIs(v.cal);
      }
      if (k.equals(INS) && v.epoch != null) return temporal.at(INS, v.epoch, UTC);
      if (!k.equals(INS)
          && !k.equals(ZDT)
          && !v.kind.equals(DUR)
          && !v.kind.equals(INS)
          && !v.kind.equals(MD)
          && !v.kind.equals(YM)
          && !v.kind.equals(TIME)
          && (!k.equals(TIME) || !v.kind.equals(DATE))) {
        boolean overflow = temporal.constrain(opts);
        if (k.equals(MD) && v.cal != ISO8601)
          return TemporalParser.referenceMonthDay(temporal, v.cal, v.dt.toLocalDate(), overflow);
        return temporal
            .plain(
                k,
                k.equals(MD) && v.cal == ISO8601
                    ? v.dt.withYear(1972)
                    : k.equals(YM) ? temporal.firstDay(v.cal, v.dt) : v.dt)
            .calendarIs(v.cal);
      }
    }
    if (source instanceof String text) return TemporalParser.parse(temporal, k, text, opts);
    if (!(source instanceof JsObject obj)) throw type();
    if (k.equals(INS)) return TemporalParser.parse(temporal, k, string(obj), opts);
    return TemporalParser.bag(temporal, k, obj, null, opts);
  }

  static Value referenceMonthDay(
      Temporal temporal, CalendarSystem cal, LocalDate date, boolean constrain) {
    var f = cal.fields(date);
    return temporal
        .plain(
            MD, cal.referenceDate(cal.code(f.year(), f.month()), f.day(), constrain).atStartOfDay())
        .calendarIs(cal);
  }

  static Value bag(Temporal temporal, String k, JsObject obj, Value prior, Object opts) {
    boolean relative = k.equals("relative");
    boolean clock = k.equals(TIME),
        ym = k.equals(YM),
        md = k.equals(MD),
        time = relative || clock || k.equals(DT) || k.equals(ZDT);
    CalendarSystem cal = prior == null ? ISO8601 : prior.cal;
    if (prior != null) {
      if (obj instanceof Value
          || temporal.r.read(obj, "calendar") != UNDEFINED
          || temporal.r.read(obj, "timeZone") != UNDEFINED) throw type();
    } else if (!clock) cal = temporal.calendar(temporal.r.read(obj, "calendar"));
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
        Object v = temporal.r.read(obj, key);
        if (v != UNDEFINED) {
          if (key.equals("era")) era = string(v);
          else eraYear = field(v);
          any = true;
        }
        continue;
      }
      if (key.equals("timeZone") || key.equals("offset")) {
        if (!relative && !k.equals(ZDT) || prior != null && key.equals("timeZone")) continue;
        Object v = temporal.r.read(obj, key);
        if (v == UNDEFINED && relative) continue;
        if (key.equals("timeZone")) z = zone(v);
        else if (v != UNDEFINED) {
          if (v instanceof JsObject o) v = Values.primitive(o, "string");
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
          Object value = temporal.r.read(obj, key);
          if (value != UNDEFINED) {
            if (value instanceof JsObject o) value = Values.primitive(o, "string");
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
      Object value = temporal.r.read(obj, key);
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
    String disambiguation = zoned ? temporal.disambiguation(opts) : "compatible";
    String mode =
        zoned
            ? temporal.choice(
                opts,
                "offset",
                prior == null ? "reject" : "prefer",
                "use",
                "prefer",
                "ignore",
                "reject")
            : "reject";
    boolean constrain = temporal.constrain(opts);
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
      return temporal
          .plain(MD, cal.referenceDate(code, fields[2], constrain).atStartOfDay())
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
      if (md) return TemporalParser.referenceMonthDay(temporal, cal, iso, constrain);
      fields[0] = iso.getYear();
      fields[1] = iso.getMonthValue();
      fields[2] = iso.getDayOfMonth();
    }
    LocalDateTime dt = parts(fields, constrain);
    if (relative) {
      if (z == null) return temporal.plain(DATE, dt).calendarIs(cal);
      k = ZDT;
    }
    if (k.equals(ZDT)) {
      if (offset == null && prior != null) offset = z.offset(prior.epoch, false);
      Instant result = temporal.resolve(dt, z, disambiguation);
      if (offset != null) {
        long off = TemporalParser.offsetNanos(offset);
        if (mode.equals("use")
            || !mode.equals("ignore") && TemporalParser.matchesOffset(dt, z, off))
          result = dt.toInstant(ZoneOffset.UTC).minusNanos(off);
        else if (mode.equals("reject")) throw range();
      }
      return temporal.at(k, result, z).calendarIs(cal);
    }
    return temporal.plain(k, md && cal == ISO8601 ? dt.withYear(1972) : dt).calendarIs(cal);
  }

  // Duration fields are integral JS Numbers. Microseconds and nanoseconds can exceed
  // long even when the combined time is below 2^53 seconds.
}
