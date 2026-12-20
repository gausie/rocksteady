package ie.gaus.rocksteady.internal.time;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.zone.ZoneRules;
import java.util.*;

// Keep a zone's observable name separate from its comparison key and JVM rules.
public record TimeZoneId(String id, String primary, ZoneId zone, int shift) {
  public TimeZoneId(String id, String primary, ZoneId zone) {
    this(id, primary, zone, 0);
  }

  // ZoneOffset stops at 18 hours. A fixed offset outside Java's range uses
  // UTC rules and an explicit displacement when converting to or from local time.
  public LocalDateTime local(Instant t) {
    return LocalDateTime.ofInstant(t.plusSeconds(shift), zone);
  }

  public Instant instant(LocalDateTime t) {
    return t.atZone(zone).toInstant().minusSeconds(shift);
  }

  public Instant start(LocalDate date) {
    return date.atStartOfDay(zone).toInstant().minusSeconds(shift);
  }

  public int seconds(Instant t) {
    return zone.getRules().getOffset(t).getTotalSeconds() + shift;
  }

  public String offset(Instant t, boolean round) {
    int n = seconds(t);
    if (round) n = Integer.signum(n) * ((Math.abs(n) + 30) / 60) * 60;
    if (shift != 0) return id;
    return n == 0 ? "+00:00" : ZoneOffset.ofTotalSeconds(n).getId();
  }

  public java.util.TimeZone javaZone() {
    return shift == 0
        ? java.util.TimeZone.getTimeZone(zone)
        : new java.util.SimpleTimeZone(shift * 1000, id);
  }

  private static final java.util.regex.Pattern OFFSET =
      java.util.regex.Pattern.compile("[+-][0-9]{2}(?::?[0-9]{2})?");

  private record Entry(String id, String primary) {}

  private static final class Names {
    static final Map<String, Entry> names = new HashMap<>();
    static final Set<String> primary = new TreeSet<>();

    static {
      try (var in =
          new BufferedReader(
              new InputStreamReader(
                  TimeZoneId.class.getResourceAsStream(
                      "/ie/gaus/rocksteady/internal/time/zones.txt"),
                  StandardCharsets.US_ASCII))) {
        for (String line; (line = in.readLine()) != null; ) {
          if (line.startsWith("#")) continue;
          String[] pair = line.split(" ");
          String key = pair.length == 1 ? pair[0] : pair[1];
          names.put(pair[0].toLowerCase(Locale.ROOT), new Entry(pair[0], key));
          primary.add(key);
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }

  public static Set<String> primaryNames() {
    return Collections.unmodifiableSet(Names.primary);
  }

  /** Resolve the host default to a primary name, preserving aliases requested by guests. */
  public static String systemIdentifier() {
    TimeZone host = TimeZone.getDefault();
    String id = ZoneId.SHORT_IDS.getOrDefault(host.getID(), host.getID());
    Entry entry = Names.names.get(id.toLowerCase(Locale.ROOT));
    if (entry != null) return entry.primary;

    // The current offset is all we can represent for a JVM-only zone such as
    // GMT+05:30 or a legacy SystemV zone with no corresponding IANA rules.
    int minutes = host.getOffset(System.currentTimeMillis()) / 60_000;
    if (minutes == 0) return "UTC";
    return String.format(
        Locale.ROOT,
        "%c%02d:%02d",
        minutes < 0 ? '-' : '+',
        Math.abs(minutes) / 60,
        Math.abs(minutes) % 60);
  }

  public static TimeZoneId parse(String name) {
    if (OFFSET.matcher(name).matches()) {
      String digits = name.substring(1).replace(":", "");
      int hour = Integer.parseInt(digits.substring(0, 2)),
          minute = digits.length() == 2 ? 0 : Integer.parseInt(digits.substring(2));
      if (hour > 23 || minute > 59) throw new DateTimeException("Invalid offset");
      int total = (hour * 3600 + minute * 60) * (name.startsWith("-") ? -1 : 1);
      if (Math.abs(total) > 18 * 3600) {
        String id = String.format(Locale.ROOT, "%c%02d:%02d", name.charAt(0), hour, minute);
        return new TimeZoneId(id, id, ZoneOffset.UTC, total);
      }
      ZoneOffset offset = ZoneOffset.ofTotalSeconds(total);
      String id = offset.equals(ZoneOffset.UTC) ? "+00:00" : offset.getId();
      return new TimeZoneId(id, id, offset);
    }
    if (!name.chars().allMatch(c -> c < 128)) throw new DateTimeException("Invalid zone");
    Entry entry = Names.names.get(name.toLowerCase(Locale.ROOT));
    if (entry == null) throw new DateTimeException("Unknown zone");
    ZoneId zone = ZoneId.of(entry.primary);
    return new TimeZoneId(entry.id, entry.primary, zone);
  }

  public ZoneRules getRules() {
    return zone.getRules();
  }

  public boolean equivalent(TimeZoneId other) {
    return primary.equals(other.primary);
  }
}
