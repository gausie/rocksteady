package scriptajav;

import java.time.Instant;
import java.time.LocalDateTime;
import scriptajav.internal.time.CalendarSystem;
import scriptajav.internal.time.TimeZoneId;

/** Temporal fields used by Intl without invoking any observable JS getters. */
interface TemporalFields {
  interface Formatter {
    Object localTemporal(TemporalFields value, Object[] args);
  }

  String kind();

  CalendarSystem calendar();

  LocalDateTime dateTime();

  Instant epoch();

  TimeZoneId zone();

  double[] duration();
}
