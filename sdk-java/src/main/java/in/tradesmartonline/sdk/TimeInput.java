package in.tradesmartonline.sdk;

import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.impl.types.FieldInputException;
import in.tradesmartonline.sdk.impl.types.TimeConversion;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAccessor;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A request time of {@code historicalData} and {@code dailyHistory} (sdk-behaviour.md §2.3): an
 * instant ({@link Instant}, {@link OffsetDateTime}, {@link ZonedDateTime}; a fraction of a second
 * is dropped), a {@link LocalDate} (00:00 IST that day) or whole epoch seconds. Immutable.
 *
 * <pre>{@code
 * TimeInput.of(LocalDate.of(2026, 11, 10))                 // 00:00 IST
 * TimeInput.of(OffsetDateTime.parse("2026-11-10T09:15:00+05:30"))
 * TimeInput.ofEpochSecond(1762746300L)
 * }</pre>
 *
 * <p>A time without an offset ({@link LocalDateTime}) or any other kind of {@code TemporalAccessor}
 * is never guessed: the call that receives it throws {@link RequestValidationException} on field
 * {@code time} and sends nothing.
 *
 * @since 2.1.0
 */
public final class TimeInput {

  /** Why a time is refused (Python's {@code to_epoch} message). */
  private static final String RULE =
      "must be a timezone-aware datetime, a date or an integer epoch in seconds";

  /** A {@code TemporalAccessor} or a {@code Long}; {@code null} only when given as such. */
  private final @Nullable Object value;

  private TimeInput(@Nullable Object value) {
    this.value = value;
  }

  /**
   * A time from a {@code java.time} value. An {@link Instant}, {@link OffsetDateTime} or {@link
   * ZonedDateTime} is that instant; a {@link LocalDate} is 00:00 IST that day. Anything else (a
   * {@link LocalDateTime}: it has no offset) is accepted here and refused by the call.
   *
   * @param time the time
   * @return the input
   */
  public static TimeInput of(TemporalAccessor time) {
    return new TimeInput(time);
  }

  /**
   * A time as whole seconds since 1970-01-01T00:00Z.
   *
   * @param seconds the epoch seconds
   * @return the input
   */
  public static TimeInput ofEpochSecond(long seconds) {
    return new TimeInput(seconds);
  }

  /**
   * The epoch seconds this time stands for (Python's {@code to_epoch}).
   *
   * @return whole seconds, truncated toward zero
   * @throws RequestValidationException on field {@code time} for a time without an offset or
   *     another kind of value
   */
  public long toEpochSecond() {
    try {
      return TimeConversion.toEpochSeconds(value);
    } catch (FieldInputException e) {
      throw new RequestValidationException(
          List.of(new RequestValidationException.FieldError(List.of("time"), RULE, "value_error")),
          RULE);
    }
  }

  @Override
  public boolean equals(@Nullable Object other) {
    return other instanceof TimeInput that && Objects.equals(value, that.value);
  }

  @Override
  public int hashCode() {
    return Objects.hashCode(value);
  }

  /** {@return {@code TimeInput[<value>]}} */
  @Override
  public String toString() {
    return "TimeInput[" + value + "]";
  }
}
