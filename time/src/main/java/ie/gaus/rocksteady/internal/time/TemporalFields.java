package ie.gaus.rocksteady.internal.time;

import java.time.Instant;
import java.time.LocalDateTime;

/** Temporal fields used by Intl without invoking any observable JS getters. */
public interface TemporalFields {
  public interface Formatter {
    public Object localTemporal(TemporalFields value, Object[] args);
  }

  public String kind();

  public CalendarSystem calendar();

  public LocalDateTime dateTime();

  public Instant epoch();

  public TimeZoneId zone();

  public double[] duration();
}
