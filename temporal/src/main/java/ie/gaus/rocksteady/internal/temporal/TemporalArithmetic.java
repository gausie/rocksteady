package ie.gaus.rocksteady.internal.temporal;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.string;
import static ie.gaus.rocksteady.internal.temporal.Temporal.DATE;
import static ie.gaus.rocksteady.internal.temporal.Temporal.DT;
import static ie.gaus.rocksteady.internal.temporal.Temporal.DUR;
import static ie.gaus.rocksteady.internal.temporal.Temporal.INS;
import static ie.gaus.rocksteady.internal.temporal.Temporal.MAX;
import static ie.gaus.rocksteady.internal.temporal.Temporal.TIME;
import static ie.gaus.rocksteady.internal.temporal.Temporal.UNITS;
import static ie.gaus.rocksteady.internal.temporal.Temporal.UTC;
import static ie.gaus.rocksteady.internal.temporal.Temporal.YM;
import static ie.gaus.rocksteady.internal.temporal.Temporal.ZDT;
import static ie.gaus.rocksteady.internal.temporal.Temporal.dayStart;
import static ie.gaus.rocksteady.internal.temporal.Temporal.instant;
import static ie.gaus.rocksteady.internal.temporal.Temporal.nanos;
import static ie.gaus.rocksteady.internal.temporal.Temporal.ns;
import static ie.gaus.rocksteady.internal.temporal.Temporal.range;
import static ie.gaus.rocksteady.internal.temporal.Temporal.sign;
import static ie.gaus.rocksteady.internal.temporal.Temporal.type;
import static ie.gaus.rocksteady.internal.temporal.Temporal.whole;
import static ie.gaus.rocksteady.internal.time.CalendarSystem.ISO8601;
import static ie.gaus.rocksteady.internal.time.DurationMath.*;
import static ie.gaus.rocksteady.internal.time.DurationMath.nanosPerUnit;

import ie.gaus.rocksteady.internal.temporal.Temporal.Value;
import java.math.*;
import java.time.*;
import java.time.temporal.*;

final class TemporalArithmetic {
  static String roundMode(Temporal temporal, Object opts, String fallback) {
    return temporal.choice(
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

  static BigInteger round(BigInteger x, long step, String mode) {
    return round(x, BigInteger.valueOf(step), mode);
  }

  static BigInteger round(BigInteger x, BigInteger base, String mode) {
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

  static int unitOpt(Temporal temporal, Object opts, String name, int fallback) {
    Object x = temporal.option(opts, name);
    if (x == UNDEFINED) return fallback;
    String s = string(x);
    if (name.equals("largestUnit") && s.equals("auto")) return fallback;
    return unit(s);
  }

  static int largest(double[] v) {
    int i = 0;
    while (i < 9 && v[i] == 0) i++;
    return i;
  }

  static long increment(Temporal temporal, Object opts) {
    Object v = temporal.option(opts, "roundingIncrement");
    long n = v == UNDEFINED ? 1 : whole(v);
    if (n < 1 || n > 1000000000L) throw range();

    return n;
  }

  private static void validateIncrement(int small, long n, boolean instant) {
    if (small > 3) {
      long max = (instant ? nanosPerUnit(3) : nanosPerUnit(small - 1)) / nanosPerUnit(small);
      if (n > max || !instant && n == max || max % n != 0) throw range();
    }
  }

  static double[] balance(BigInteger n, int start) {
    double[] v = new double[10];
    for (int i = start; i < 10; i++) {
      BigInteger[] pair = n.divideAndRemainder(BigInteger.valueOf(nanosPerUnit(i)));
      v[i] = pair[0].doubleValue();
      n = pair[1];
    }
    return v;
  }

  static Value shift(Temporal temporal, Value t, double[] v, int dir, Object opts) {
    String k = t.kind;
    if (k.equals(DUR)) {
      int start = Math.min(largest(t.duration), largest(v));
      if (start < 3) throw range();
      return temporal.duration(
          balance(nanos(t.duration, 3).add(nanos(v, 3).multiply(BigInteger.valueOf(dir))), start));
    }
    if (k.equals(INS)) {
      if (largest(v) < 4) throw range();
      return temporal.at(
          k, instant(ns(t.epoch).add(nanos(v, 4).multiply(BigInteger.valueOf(dir)))), UTC);
    }
    boolean constrain = k.equals(TIME) || temporal.constrain(opts);
    if (k.equals(YM)) {
      for (int i = 2; i < v.length; i++) if (v[i] != 0) throw range();
      checkDate(temporal.firstDay(t.cal, t.dt).toLocalDate());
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
      return temporal.at(k, instant(ns(epoch).add(count)), t.zone).calendarIs(t.cal);
    }
    BigInteger[] split = count.divideAndRemainder(BigInteger.valueOf(nanosPerUnit(3)));
    if (!k.equals(TIME)) d = d.plusDays(split[0].longValueExact());
    if (!k.equals(DATE) && !k.equals(YM)) d = d.plusNanos(split[1].longValue());
    if (k.equals(YM)) {
      checkDate(d.toLocalDate());
      d = temporal.firstDay(t.cal, d);
    }
    return temporal.plain(k, d).calendarIs(t.cal);
  }

  private static BigInteger stamp(Value t) {
    return ns(t.epoch == null ? t.dt.toInstant(ZoneOffset.UTC) : t.epoch);
  }

  static void checkDate(LocalDate date) {
    long day = date.toEpochDay();
    if (day < -100000001L || day > 100000000L) throw range();
  }

  static BigInteger calendarStamp(Temporal temporal, Value t, long retained, int unit, long count) {
    LocalDate date =
        t.cal.shift(t.dt.toLocalDate(), unit == 0 ? count : retained, unit == 1 ? count : 0, true);
    checkDate(date);
    LocalDateTime local = date.atTime(t.dt.toLocalTime());
    return ns(t.zone == null ? local.toInstant(ZoneOffset.UTC) : t.zone.instant(local));
  }

  static Value difference(Temporal temporal, Value t, Value other, int dir, Object opts) {
    String k = t.kind;
    int min = k.equals(TIME) || k.equals(INS) ? 4 : 0;
    int max = k.equals(DATE) ? 3 : k.equals(YM) ? 1 : 9;
    int usual = k.equals(YM) ? 0 : k.equals(TIME) || k.equals(ZDT) ? 4 : k.equals(INS) ? 6 : 3;
    int requested = unitOpt(temporal, opts, "largestUnit", -1);
    long inc = increment(temporal, opts);
    String mode = roundMode(temporal, opts, "trunc");
    int small = unitOpt(temporal, opts, "smallestUnit", max);
    int large = requested < 0 ? Math.min(usual, small) : requested;
    if (large < min || small > max || large > small) throw range();
    return difference(temporal, t, other, dir, small, large, inc, mode);
  }

  static Value difference(
      Temporal temporal,
      Value t,
      Value other,
      int dir,
      int small,
      int large,
      long inc,
      String mode) {
    String k = t.kind;
    validateIncrement(small, inc, false);
    if (k.equals(ZDT) && large < 4 && !t.zone.equivalent(other.zone)) throw range();
    if (t.cal != other.cal) throw range();
    if (k.equals(YM)) {
      if (temporal.firstDay(t.cal, t.dt).equals(temporal.firstDay(other.cal, other.dt)))
        return temporal.duration(new double[10]);
      checkDate(temporal.firstDay(t.cal, t.dt).toLocalDate());
      checkDate(temporal.firstDay(other.cal, other.dt).toLocalDate());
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
        BigInteger rem = stamp(other).subtract(calendarStamp(temporal, t, retained, small, near));
        if (inc > 1 && rem.signum() == 0)
          calendarStamp(temporal, t, retained, small, near + (delta.signum() < 0 ? -inc : inc));
        if (rem.signum() != 0) {
          int sign = delta.signum();
          if (sign != 0) {
            BigInteger width =
                calendarStamp(temporal, t, retained, small, near + sign * inc)
                    .subtract(calendarStamp(temporal, t, retained, small, near))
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
        return temporal.duration(v);
      }
      anchor = shifted;
      delta =
          stamp(other)
              .subtract(
                  ns(k.equals(ZDT) ? t.zone.instant(shifted) : shifted.toInstant(ZoneOffset.UTC)));
    }
    if (k.equals(ZDT) && large <= 3) {
      return zonedBalance(temporal, t, other, anchor, dir, small, large, inc, mode, years, months);
    }
    int start = large <= 1 && small != 2 ? 3 : Math.max(2, large);
    double[] v =
        balance(
            round(
                delta.multiply(BigInteger.valueOf(dir)),
                BigInteger.valueOf(inc).multiply(BigInteger.valueOf(nanosPerUnit(small))),
                mode),
            start);
    v[0] = years * dir;
    v[1] = months * dir;
    if (large <= 1 && small > 3) carryRoundedMonth(t, anchor, large, dir, v);
    return temporal.duration(v);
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

  static Value zonedBalance(
      Temporal temporal,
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
        BigInteger step = BigInteger.valueOf(nanosPerUnit(small)).multiply(BigInteger.valueOf(inc));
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
    return temporal.duration(fields);
  }

  static Value relativeTo(Temporal temporal, Object opts) {
    Object x = temporal.option(opts, "relativeTo");
    if (x == UNDEFINED) return null;
    if (x instanceof Value v) {
      if (v.kind.equals(ZDT)) return v;
      if (!v.kind.equals(DATE) && !v.kind.equals(DT)) throw type();
      return temporal.plain(DATE, v.dt).calendarIs(v.cal);
    }
    if (x instanceof String text) {
      int i = text.indexOf('[');
      boolean zoned =
          i >= 0
              && !text.substring(i, text.indexOf(']', i) < 0 ? text.length() : text.indexOf(']', i))
                  .contains("=");
      Value result = TemporalParser.parse(temporal, zoned ? ZDT : DATE, text, UNDEFINED);
      if (zoned) return result;
      return result;
    }
    return TemporalParser.bag(temporal, "relative", temporal.r.requireObject(x), null, UNDEFINED);
  }

  static Value midnight(Temporal temporal, Value start) {
    return start.kind.equals(DATE) ? temporal.plain(DT, start.dt).calendarIs(start.cal) : start;
  }

  private static double quotient(BigInteger n, BigInteger d) {
    return new BigDecimal(n).divide(new BigDecimal(d), MathContext.DECIMAL128).doubleValue();
  }

  static BigInteger unitPoint(Temporal temporal, Value start, int unit, long count) {
    double[] amounts = new double[10];
    amounts[unit] = count;
    return stamp(shift(temporal, start, amounts, 1, UNDEFINED));
  }

  static double total(Temporal temporal, Value t, Object arg) {
    if (arg == UNDEFINED) throw type();
    boolean shorthand = arg instanceof String;
    Value start = shorthand ? null : relativeTo(temporal, arg);
    int unit = shorthand ? unit((String) arg) : unitOpt(temporal, arg, "unit", -1);
    if (unit < 0) throw range();
    if (start == null) {
      if (unit < 3 || largest(t.duration) < 3) throw range();
      return quotient(nanos(t.duration, 3), BigInteger.valueOf(nanosPerUnit(unit)));
    }
    if (sign(t.duration) == 0) {
      if (unit <= 3 && start.kind.equals(ZDT)) unitPoint(temporal, start, unit, 1);
      return 0;
    }
    start = midnight(temporal, start);
    Value end = shift(temporal, start, t.duration, 1, UNDEFINED);
    BigInteger delta = stamp(end).subtract(stamp(start));
    if (unit >= 4) return quotient(delta, BigInteger.valueOf(nanosPerUnit(unit)));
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
    BigInteger near = unitPoint(temporal, start, unit, whole);
    if (near.compareTo(stamp(end)) == direction) {
      whole -= direction;
      near = unitPoint(temporal, start, unit, whole);
    }
    BigInteger remainder = stamp(end).subtract(near);
    if (remainder.signum() == 0) return whole;
    BigInteger width = unitPoint(temporal, start, unit, whole + direction).subtract(near).abs();
    return quotient(width.multiply(BigInteger.valueOf(whole)).add(remainder), width);
  }

  static Value roundDuration(Temporal temporal, Value t, Object arg) {
    if (arg == UNDEFINED) throw type();
    Object opts = arg instanceof String ? UNDEFINED : arg;
    Object largestOption = temporal.option(opts, "largestUnit");
    String requested = largestOption == UNDEFINED ? "auto" : string(largestOption);
    Value start = relativeTo(temporal, opts);
    Object increment = temporal.option(opts, "roundingIncrement");
    long inc = increment == UNDEFINED ? 1 : whole(increment);
    if (inc < 1 || inc > 1000000000L) throw range();
    String mode = roundMode(temporal, opts, "halfExpand");
    int small =
        arg instanceof String text ? unit(text) : unitOpt(temporal, opts, "smallestUnit", -1);
    if (small < 0 && largestOption == UNDEFINED) throw range();
    if (small < 0) small = 9;
    int large = requested.equals("auto") ? Math.min(small, largest(t.duration)) : unit(requested);
    if (large > small || inc > 1 && small <= 3 && large != small) throw range();
    if (start != null) {
      if (sign(t.duration) == 0 && start.kind.equals(DATE))
        return temporal.duration(new double[10]);
      start = midnight(temporal, start);
      Value end = shift(temporal, start, t.duration, 1, UNDEFINED);
      return difference(temporal, start, end, 1, small, large, inc, mode);
    }
    if (large < 3 || largest(t.duration) < 3) throw range();
    validateIncrement(small, inc, false);
    return temporal.duration(
        balance(
            round(
                nanos(t.duration, 3),
                BigInteger.valueOf(nanosPerUnit(small)).multiply(BigInteger.valueOf(inc)),
                mode),
            large));
  }

  static Object rounded(Temporal temporal, Value t, Object arg) {
    if (t.duration != null) return roundDuration(temporal, t, arg);
    boolean shortForm = arg instanceof String;
    Object opts = shortForm ? UNDEFINED : arg;
    if (arg == UNDEFINED) throw type();
    long inc = increment(temporal, opts);
    String mode = roundMode(temporal, opts, "halfExpand");
    int small = shortForm ? unit((String) arg) : unitOpt(temporal, opts, "smallestUnit", -1);
    if (small < 3 || small == 3 && (t.kind.equals(INS) || t.kind.equals(TIME))) throw range();
    validateIncrement(small, inc, t.kind.equals(INS));
    if (small == 3 && inc != 1) throw range();
    if (small == 3 && t.kind.equals(ZDT)) {
      BigInteger start = ns(dayStart(t, 0)), end = ns(dayStart(t, 1));
      // A backward transition can cross midnight after the next day already started.
      BigInteger span = end.subtract(start);
      BigInteger sinceStart = ns(t.epoch).subtract(start).min(span.subtract(BigInteger.ONE));
      BigInteger delta = round(sinceStart, span, mode);
      return temporal.at(ZDT, instant(start.add(delta)), t.zone).calendarIs(t.cal);
    }
    long step = Math.multiplyExact(inc, nanosPerUnit(small));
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
      return temporal.at(INS, instant(round(ns(t.epoch), step, positive)), UTC);
    }
    long n = t.dt.toLocalTime().toNanoOfDay();
    LocalDateTime result =
        t.dt
            .toLocalDate()
            .atStartOfDay()
            .plusNanos(round(BigInteger.valueOf(n), step, mode).longValue());
    if (t.kind.equals(ZDT))
      return temporal.at(
          ZDT,
          ZonedDateTime.ofLocal(result, t.zone.zone(), t.zone.getRules().getOffset(t.epoch))
              .toInstant()
              .minusSeconds(t.zone.shift()),
          t.zone);
    return temporal.plain(t.kind, result);
  }
}
