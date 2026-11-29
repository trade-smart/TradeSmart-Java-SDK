package in.tradesmartonline.sdk.impl.options;

import in.tradesmartonline.sdk.impl.types.FieldTypes;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Expiry instants and year fractions (sdk-behaviour.md §10.2; Python {@code _option_contracts.py}):
 * pure functions, no I/O. A refusal is {@link IllegalArgumentException} (Python's {@code
 * ValueError}). Not API.
 */
public final class ExpiryInstants {

  /** The exchange close (IST) an expiry instant defaults to. */
  public static final Map<String, LocalTime> EXPIRY_CLOSE =
      Map.of(
          "NFO", LocalTime.of(15, 30),
          "BFO", LocalTime.of(15, 30),
          "CDS", LocalTime.of(12, 30),
          "BCD", LocalTime.of(12, 30),
          "MCX", LocalTime.of(23, 30));

  private static final double SECONDS_PER_YEAR = 365 * 86400;

  /** {@code HH:MM} or {@code HH:MM:SS}, ASCII digits. */
  private static final Pattern CLOCK = Pattern.compile("([0-9]{2}):([0-9]{2})(?::([0-9]{2}))?");

  private ExpiryInstants() {}

  /**
   * The expiry instant: {@code expiry} at the exchange close in IST, or at {@code expiryTime} when
   * given.
   *
   * @param exchange the exchange (trimmed, any case); one without a close needs {@code expiryTime}
   * @param expiry the expiry date
   * @param expiryTime {@code HH:MM} or {@code HH:MM:SS} in IST, or {@code null} for the close
   * @return the instant
   * @throws IllegalArgumentException for an unknown exchange without {@code expiryTime}, or a
   *     malformed {@code expiryTime}
   */
  public static Instant instant(String exchange, LocalDate expiry, @Nullable String expiryTime) {
    LocalTime time;
    if (expiryTime == null) {
      time = EXPIRY_CLOSE.get(Whitespace.strip(exchange).toUpperCase(Locale.ROOT));
      if (time == null) {
        throw new IllegalArgumentException("unknown exchange: pass expiryTime explicitly");
      }
    } else {
      time = clock(expiryTime);
    }
    return expiry.atTime(time).toInstant(FieldTypes.IST);
  }

  /**
   * Whether the option has expired: its expiry instant is at or before {@code now}.
   *
   * @param exchange the exchange
   * @param expiry the expiry date
   * @param expiryTime the IST close override, or {@code null}
   * @param now the current instant
   * @return {@code true} once expired
   * @throws IllegalArgumentException as {@link #instant}
   */
  public static boolean hasExpired(
      String exchange, LocalDate expiry, @Nullable String expiryTime, Instant now) {
    return !instant(exchange, expiry, expiryTime).isAfter(now);
  }

  /**
   * The year fraction from {@code start} to {@code end} on a 365-day basis; negative when {@code
   * end} precedes {@code start}.
   *
   * @param start the start
   * @param end the end
   * @return the years
   */
  public static double yearsBetween(Instant start, Instant end) {
    Duration d = Duration.between(start, end);
    double seconds = d.getSeconds() + d.getNano() / 1e9;
    return seconds / SECONDS_PER_YEAR;
  }

  /**
   * Checks an {@code expiryTime} override before anything is read or sent ({@code optionGreeks}'s
   * step 0).
   *
   * @param expiryTime {@code HH:MM} or {@code HH:MM:SS} in IST, or {@code null} for the close
   * @throws IllegalArgumentException for a malformed {@code expiryTime}
   */
  public static void checkExpiryTime(@Nullable String expiryTime) {
    if (expiryTime != null) {
      clock(expiryTime);
    }
  }

  private static LocalTime clock(String text) {
    Matcher m = CLOCK.matcher(text);
    if (!m.matches()) {
      throw new IllegalArgumentException("expiryTime must be HH:MM[:SS] in IST");
    }
    int hour = Integer.parseInt(m.group(1));
    int minute = Integer.parseInt(m.group(2));
    String secondText = m.group(3);
    int second = secondText == null ? 0 : Integer.parseInt(secondText);
    if (hour > 23 || minute > 59 || second > 59) {
      throw new IllegalArgumentException("expiryTime must be HH:MM[:SS] in IST");
    }
    return LocalTime.of(hour, minute, second);
  }
}
