package ie.gaus.rocksteady.internal.time;

import java.time.*;
import java.time.chrono.HijrahDate;
import java.util.*;

/** Calendar arithmetic on a common proleptic ISO epoch-day axis. */
public enum CalendarSystem {
  ISO8601,
  GREGORY,
  JAPANESE,
  ROC,
  BUDDHIST,
  ETHIOPIC,
  ETHIOAA,
  COPTIC,
  INDIAN,
  PERSIAN,
  ISLAMIC_CIVIL,
  ISLAMIC_TBLA,
  ISLAMIC_UMALQURA,
  CHINESE,
  DANGI,
  HEBREW;

  public boolean eastAsian() {
    return this == CHINESE || this == DANGI;
  }

  public boolean hasEra() {
    return this != ISO8601 && !eastAsian();
  }

  public final String id = name().toLowerCase(Locale.ROOT).replace('_', '-');

  public static CalendarSystem parse(String id) {
    for (int i = 0; i < id.length(); i++) if (id.charAt(i) > 127) throw invalid();
    if (id.equalsIgnoreCase("ethiopic-amete-alem")) return ETHIOAA;
    if (id.equalsIgnoreCase("islamicc")) return ISLAMIC_CIVIL;
    for (var cal : values()) if (cal.id.equalsIgnoreCase(id)) return cal;
    throw invalid();
  }

  static DateTimeException invalid() {
    return new DateTimeException("Invalid calendar date");
  }

  public record Fields(int year, int month, int day) {}

  private static long hebrewMonths(int y) {
    return Math.floorDiv(235L * y - 234, 19);
  }

  private static long molad(int y) {
    long m = hebrewMonths(y), d = 29 * m + Math.floorDiv(12084 + 13753 * m, 25920);
    return Math.floorMod(3 * (d + 1), 7) < 3 ? d + 1 : d;
  }

  private static long rosh(int y) {
    long d = molad(y);
    return d + (molad(y + 1) - d == 356 ? 2 : d - molad(y - 1) == 382 ? 1 : 0);
  }

  private static long persianDays(int y) {
    return 365L * (y - 1) + Math.floorDiv(8L * y + 21, 33);
  }

  public long start(int y) {
    if (y < -400000 || y > 400000) throw invalid();
    return switch (this) {
      case ISO8601, GREGORY, JAPANESE, ROC, BUDDHIST ->
          LocalDate.of(y + (this == ROC ? 1911 : this == BUDDHIST ? -543 : 0), 1, 1).toEpochDay();
      case INDIAN -> LocalDate.of(y + 78, 3, Year.isLeap(y + 78) ? 21 : 22).toEpochDay();
      case COPTIC, ETHIOPIC, ETHIOAA -> {
        int n = y - (this == ETHIOAA ? 5500 : 0);
        long epoch =
            LocalDate.of(this == COPTIC ? 284 : 8, 8, this == COPTIC ? 29 : 27).toEpochDay();
        yield epoch + 365L * (n - 1) + Math.floorDiv(n, 4);
      }
      case CHINESE, DANGI -> LunisolarCalendar.of(this).start(y);
      case HEBREW -> LocalDate.of(2023, 9, 16).toEpochDay() + rosh(y) - rosh(5784);
      case PERSIAN -> LocalDate.of(2021, 3, 21).toEpochDay() + persianDays(y) - persianDays(1400);
      case ISLAMIC_TBLA, ISLAMIC_CIVIL, ISLAMIC_UMALQURA -> {
        if (this == ISLAMIC_UMALQURA && y >= 1300 && y <= 1600)
          yield HijrahDate.of(y, 1, 1).toEpochDay();
        yield LocalDate.of(622, 7, this == ISLAMIC_TBLA ? 18 : 19).toEpochDay()
            + 354L * (y - 1)
            + Math.floorDiv(11L * y + 3, 30);
      }
    };
  }

  public long serial(int y) {
    return switch (this) {
      case CHINESE, DANGI -> LunisolarCalendar.of(this).serial(y);
      case HEBREW -> hebrewMonths(y);
      case COPTIC, ETHIOPIC, ETHIOAA -> 13L * y;
      default -> 12L * y;
    };
  }

  public int months(int y) {
    return (int) (serial(y + 1) - serial(y));
  }

  public int days(int y) {
    return (int) (start(y + 1) - start(y));
  }

  public int length(int y, int m) {
    return switch (this) {
      case ISLAMIC_UMALQURA, ISLAMIC_CIVIL, ISLAMIC_TBLA -> {
        if (this == ISLAMIC_UMALQURA && y >= 1300 && y <= 1600)
          yield HijrahDate.of(y, m, 1).lengthOfMonth();
        yield m == 12 ? days(y) - 325 : 29 + m % 2;
      }
      case COPTIC, ETHIOPIC, ETHIOAA -> m == 13 ? days(y) - 360 : 30;
      case INDIAN -> m == 1 ? days(y) - 335 : m <= 6 ? 31 : 30;
      case PERSIAN -> m <= 6 ? 31 : m == 12 ? days(y) - 336 : 30;
      case CHINESE, DANGI -> LunisolarCalendar.of(this).length(y, m);
      case HEBREW -> {
        if (m == 2) yield days(y) % 10 == 5 ? 30 : 29;
        if (m == 3) yield days(y) % 10 == 3 ? 29 : 30;
        if (months(y) == 13 && m == 6) yield 30;
        yield 29 + (m > 5 && months(y) == 13 ? m - 1 : m) % 2;
      }
      default -> Month.of(m).length(days(y) == 366);
    };
  }

  int yearContaining(long n, boolean month) {
    if (month && this != HEBREW && !eastAsian())
      return Math.toIntExact(Math.floorDiv(n, months(1)));
    int lo = -399999, hi = 399999;
    while (lo + 1 < hi) {
      int mid = (lo + hi) >> 1;
      if ((month ? serial(mid) : start(mid)) <= n) lo = mid;
      else hi = mid;
    }
    return lo;
  }

  public Fields fields(LocalDate date) {
    if (this == GREGORY || this == BUDDHIST || this == ROC || this == JAPANESE || this == ISO8601)
      return new Fields(
          date.getYear() + (this == BUDDHIST ? 543 : this == ROC ? -1911 : 0),
          date.getMonthValue(),
          date.getDayOfMonth());
    long epoch = date.toEpochDay();
    int y = yearContaining(epoch, false), m = 1, d = Math.toIntExact(epoch - start(y)) + 1;
    while (m < months(y) && d > length(y, m)) d -= length(y, m++);
    if (d > length(y, m)) throw invalid();
    return new Fields(y, m, d);
  }

  public LocalDate date(int y, int m, int d, boolean constrain) {
    if (m < 1 || d < 1 || y < -399999 || y > 399999) throw invalid();
    if (constrain) m = Math.min(m, months(y));
    if (m > months(y)) throw invalid();
    int limit = length(y, m);
    if (d > limit && !constrain) throw invalid();
    long epoch = start(y) + Math.min(d, limit) - 1;
    for (int i = 1; i < m; i++) epoch += length(y, i);
    return LocalDate.ofEpochDay(epoch);
  }

  public String code(int y, int m) {
    if (eastAsian()) {
      int leap = LunisolarCalendar.of(this).leap(y);
      if (leap != 0 && m > leap) {
        m--;
        if (m == leap) return "M" + (m < 10 ? "0" : "") + m + "L";
      }
    }
    if (this == HEBREW && months(y) == 13 && m >= 6) {
      if (m == 6) return "M05L";
      m--;
    }
    return "M" + (m < 10 ? "0" : "") + m;
  }

  public int month(int y, String code, boolean constrain) {
    if (eastAsian()) {
      if (!code.matches("M(0[1-9]|1[0-2])L?")) throw invalid();
      int m = Integer.parseInt(code.substring(1, 3));
      int leap = LunisolarCalendar.of(this).leap(y);
      if (code.endsWith("L")) {
        if (leap == m) return m + 1;
        if (!constrain) throw invalid();
      }
      return leap != 0 && m > leap ? m + 1 : m;
    }
    if (this == HEBREW && code.equals("M05L") && (months(y) == 13 || constrain)) return 6;
    if (!code.matches("M(0[1-9]|1[0-3])")) throw invalid();
    int m = Integer.parseInt(code.substring(1));
    if (this == HEBREW && months(y) == 13 && m >= 6) m++;
    if (m > months(y)) throw invalid();
    return m;
  }

  // TC39 Intl Era and MonthCode, NonISOMonthDayToISOReferenceDate, Table 6.
  // Search by ISO reference year, since the end of a lunar year can be in January.
  public LocalDate referenceDate(String code, int day, boolean constrain) {
    if (!eastAsian()) {
      if (day < 1) throw invalid();
      LocalDate ceiling = LocalDate.of(1972, 12, 31);
      int y = fields(ceiling).year();
      LocalDate best = null;
      int longest = 0;
      // Find the most recent occurrence, retaining the longest valid day
      // for constrain. This spans the tabular Islamic and Hebrew leap cycles.
      for (int i = 0; i < 40; i++, y--) {
        if (this == HEBREW && code.equals("M05L") && months(y) != 13) continue;
        int m = month(y, code, false);
        int d = Math.min(day, length(y, m));
        if (d <= longest) continue;
        LocalDate candidate = date(y, m, d, false);
        if (candidate.isAfter(ceiling)) continue;
        if (d == day) return candidate;
        longest = d;
        best = candidate;
      }
      if (!constrain || best == null) throw invalid();
      return best;
    }
    if (!code.matches("M(0[1-9]|1[0-2])L?") || day < 1 || (!constrain && day > 30)) throw invalid();
    day = Math.min(day, 30);
    int n = Integer.parseInt(code.substring(1, 3));
    if (code.endsWith("L")) {
      int year =
          switch (n) {
            case 2 -> day == 30 ? 0 : 1947;
            case 3 -> day == 30 ? 1955 : 1966;
            case 4 -> day == 30 ? 1944 : 1963;
            case 5 -> day == 30 ? 1952 : 1971;
            case 6 -> day == 30 ? 1941 : 1960;
            case 7 -> day == 30 ? 1938 : 1968;
            case 8 -> day == 30 ? 0 : 1957;
            case 9 -> day == 30 ? 0 : 2014;
            case 10 -> day == 30 ? 0 : 1984;
            case 11 -> day == 30 ? 0 : 2033;
            default -> 0;
          };
      if (year != 0) return date(year, month(year, code, false), day, false);
      if (!constrain) throw invalid();
      code = code.substring(0, 3);
    }
    for (int y = 1972; y >= 1900; y--) {
      int m = month(y, code, false);
      if (day > length(y, m)) continue;
      LocalDate date = date(y, m, day, false);
      if (date.getYear() <= 1972) return date;
    }
    throw invalid();
  }

  public LocalDate shift(LocalDate date, long years, long months, boolean constrain) {
    var f = fields(date);
    int y = Math.toIntExact(Math.addExact(f.year, years));
    if (y < -399999 || y > 399999) throw invalid();
    int m = month(y, code(f.year, f.month), constrain);
    long ordinal = Math.addExact(serial(y) + m - 1, months);
    y = yearContaining(ordinal, true);
    return date(y, Math.toIntExact(ordinal - serial(y) + 1), f.day, constrain);
  }

  private static final LocalDate[] TRANSITIONS = {
    LocalDate.of(1868, 1, 1),
    LocalDate.of(1912, 7, 30),
    LocalDate.of(1926, 12, 25),
    LocalDate.of(1989, 1, 8),
    LocalDate.of(2019, 5, 1)
  };
  private static final List<String> ERAS = List.of("meiji", "taisho", "showa", "heisei", "reiwa");

  public String era(LocalDate date, int y) {
    return switch (this) {
      case ISO8601, CHINESE, DANGI -> null;
      case JAPANESE, GREGORY -> {
        // Modern era labels begin with the Gregorian reform in Meiji 6.
        if (this == JAPANESE && y >= 1873)
          for (int i = TRANSITIONS.length - 1; i >= 0; i--)
            if (!date.isBefore(TRANSITIONS[i])) yield ERAS.get(i);
        yield y > 0 ? "ce" : "bce";
      }
      case ROC -> y > 0 ? "roc" : "broc";
      case BUDDHIST -> "be";
      case ETHIOAA -> "aa";
      case ETHIOPIC -> y > 0 ? "am" : "aa";
      case HEBREW, COPTIC -> "am";
      case ISLAMIC_CIVIL, ISLAMIC_TBLA, ISLAMIC_UMALQURA -> y > 0 ? "ah" : "bh";
      case INDIAN -> "shaka";
      case PERSIAN -> "ap";
    };
  }

  public int eraYear(String era, int y) {
    if (this == JAPANESE && ERAS.contains(era))
      return y - TRANSITIONS[ERAS.indexOf(era)].getYear() + 1;
    if (this == ETHIOPIC && era.equals("aa")) return y + 5500;
    return era.equals("bce") || era.equals("broc") || era.equals("bh") ? 1 - y : y;
  }

  public int year(String era, int n) {
    if (this == JAPANESE || this == GREGORY)
      era =
          switch (era) {
            case "ad" -> "ce";
            case "bc" -> "bce";
            default -> era;
          };
    if (this == JAPANESE && ERAS.contains(era))
      return n + TRANSITIONS[ERAS.indexOf(era)].getYear() - 1;
    if (this == ETHIOPIC && era.equals("aa")) return n - 5500;
    if (!era.equals(era(LocalDate.of(1, 1, 1), 1)) && !era.equals(era(LocalDate.of(1, 1, 1), 0)))
      throw invalid();
    return eraYear(era, n);
  }
}
