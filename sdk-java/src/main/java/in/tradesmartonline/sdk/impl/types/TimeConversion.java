package in.tradesmartonline.sdk.impl.types;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import org.jspecify.annotations.Nullable;

/** Request times to epoch seconds (§2.3, {@code time_conversion.json} {@code to_epoch}). */
public final class TimeConversion {

  private TimeConversion() {}

  /**
   * Converts a request time to epoch seconds: an {@code Instant}, {@code OffsetDateTime} or {@code
   * ZonedDateTime} (a fraction of a second is truncated toward zero), a {@code LocalDate} (00:00
   * IST that day) or epoch seconds as a {@code Long} or {@code Integer}.
   *
   * @throws FieldInputException naming field {@code time} (§2.3, whichever argument it was) for
   *     anything else: a {@code LocalDateTime} (no offset), text, a {@code Double}, any other type,
   *     or {@code null}
   */
  public static long toEpochSeconds(@Nullable Object input) {
    if (input instanceof Instant instant) {
      return truncatedSeconds(instant);
    }
    if (input instanceof OffsetDateTime time) {
      return truncatedSeconds(time.toInstant());
    }
    if (input instanceof ZonedDateTime time) {
      return truncatedSeconds(time.toInstant());
    }
    if (input instanceof LocalDate date) {
      return date.atStartOfDay().toEpochSecond(FieldTypes.IST);
    }
    if (input instanceof Long seconds) {
      return seconds;
    }
    if (input instanceof Integer seconds) {
      return seconds;
    }
    throw new FieldInputException("time", "time");
  }

  /** Whole seconds, truncated toward zero (Python's {@code int(dt.timestamp())}). */
  private static long truncatedSeconds(Instant instant) {
    long seconds = instant.getEpochSecond();
    return seconds < 0 && instant.getNano() > 0 ? seconds + 1 : seconds;
  }
}
