package ie.gaus.rocksteady.internal.temporal;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.string;
import static ie.gaus.rocksteady.internal.temporal.Temporal.BILLION;
import static ie.gaus.rocksteady.internal.temporal.Temporal.DATE;
import static ie.gaus.rocksteady.internal.temporal.Temporal.DT;
import static ie.gaus.rocksteady.internal.temporal.Temporal.DUR;
import static ie.gaus.rocksteady.internal.temporal.Temporal.INS;
import static ie.gaus.rocksteady.internal.temporal.Temporal.MD;
import static ie.gaus.rocksteady.internal.temporal.Temporal.TIME;
import static ie.gaus.rocksteady.internal.temporal.Temporal.YM;
import static ie.gaus.rocksteady.internal.temporal.Temporal.ZDT;
import static ie.gaus.rocksteady.internal.temporal.Temporal.instant;
import static ie.gaus.rocksteady.internal.temporal.Temporal.nanos;
import static ie.gaus.rocksteady.internal.temporal.Temporal.ns;
import static ie.gaus.rocksteady.internal.temporal.Temporal.pad;
import static ie.gaus.rocksteady.internal.temporal.Temporal.range;
import static ie.gaus.rocksteady.internal.temporal.Temporal.sign;
import static ie.gaus.rocksteady.internal.temporal.Temporal.year;
import static ie.gaus.rocksteady.internal.temporal.Temporal.zone;
import static ie.gaus.rocksteady.internal.temporal.Temporal.zoneId;
import static ie.gaus.rocksteady.internal.time.CalendarSystem.ISO8601;
import static ie.gaus.rocksteady.internal.time.DurationMath.*;
import static ie.gaus.rocksteady.internal.time.DurationMath.nanosPerUnit;

import ie.gaus.rocksteady.internal.temporal.Temporal.Value;
import ie.gaus.rocksteady.internal.time.TimeZoneId;
import java.math.*;
import java.time.*;

final class TemporalFormatting {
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
        b.append(sec[0])
            .append(TemporalFormatting.fraction(sec[1].intValue(), precision))
            .append('S');
    }
    return b.toString();
  }

  static String format(Temporal temporal, Value t, Object opts) {
    String k = t.kind;
    boolean calendar = !k.equals(TIME) && !k.equals(INS) && !k.equals(DUR);
    String cal =
        calendar
            ? temporal.choice(opts, "calendarName", "auto", "auto", "always", "never", "critical")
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
    Object digits = temporal.option(opts, "fractionalSecondDigits");
    int precision = -1;
    if (digits instanceof Double x) {
      if (!(x >= 0 && x < 10)) throw range();
      precision = x.intValue();
    } else if (digits != UNDEFINED && !string(digits).equals("auto")) throw range();
    boolean showOffset =
        k.equals(ZDT) && !temporal.choice(opts, "offset", "auto", "auto", "never").equals("never");
    String mode = TemporalArithmetic.roundMode(temporal, opts, "trunc");
    int small = TemporalArithmetic.unitOpt(temporal, opts, "smallestUnit", -1);
    Object zoneOption = k.equals(INS) ? temporal.option(opts, "timeZone") : UNDEFINED;
    String zoneName =
        k.equals(ZDT)
            ? temporal.choice(opts, "timeZoneName", "auto", "auto", "never", "critical")
            : "never";
    if (small != -1 && small < 5) throw range();
    boolean minute = small == 5;
    if (small >= 5) precision = Math.max(0, (small - 6) * 3);
    if (k.equals(DUR)) {
      if (minute) throw range();
      if (precision < 0 || precision == 9)
        return TemporalFormatting.durationString(t.duration, precision);
      int start = Math.clamp(TemporalArithmetic.largest(t.duration), 3, 6);
      double[] rounded =
          TemporalArithmetic.balance(
              TemporalArithmetic.round(
                  nanos(t.duration, 3), (long) Math.pow(10, 9 - precision), mode),
              start);
      System.arraycopy(t.duration, 0, rounded, 0, 3);
      return TemporalFormatting.durationString(temporal.duration(rounded).duration, precision);
    }
    TimeZoneId zone = t.zone;
    if (zoneOption != UNDEFINED) {
      zone = zone(zoneOption);
      d = zone.local(t.epoch);
    }
    Instant displayEpoch = t.epoch;
    if (precision >= 0) {
      long step = minute ? nanosPerUnit(5) : (long) Math.pow(10, 9 - precision);
      if (k.equals(ZDT)) {
        BigInteger elapsed = BigInteger.valueOf(d.toLocalTime().toNanoOfDay());
        displayEpoch =
            instant(
                ns(t.epoch).add(TemporalArithmetic.round(elapsed, step, mode).subtract(elapsed)));
        d = zone.local(displayEpoch);
      } else {
        long n = d.toLocalTime().toNanoOfDay();
        d =
            d.toLocalDate()
                .atStartOfDay()
                .plusNanos(TemporalArithmetic.round(BigInteger.valueOf(n), step, mode).longValue());
        if (k.equals(DT)) temporal.plain(DT, d);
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
            + (minute
                ? ""
                : ":" + pad(d.getSecond()) + TemporalFormatting.fraction(d.getNano(), precision));
    if (k.equals(INS)) return result + (zoneOption == UNDEFINED ? "Z" : zone.offset(t.epoch, true));
    if (k.equals(ZDT)) {
      if (showOffset) result += zone.offset(displayEpoch, true);
      String name = zoneName;
      if (!name.equals("never"))
        result += "[" + (name.equals("critical") ? "!" : "") + zoneId(zone) + "]";
    }
    return result + annotation;
  }
}
