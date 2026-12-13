package scriptajav;

import java.time.Instant;
import java.time.LocalDateTime;
import scriptajav.internal.time.CalendarMath;
import scriptajav.internal.time.TimeZoneId;

/** Temporal fields used by Intl without invoking any observable JS getters. */
interface TimeValue {
  String kind();

  CalendarMath calendar();

  LocalDateTime dateTime();

  Instant epoch();

  TimeZoneId zone();

  double[] duration();
}
