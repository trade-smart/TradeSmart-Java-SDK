package in.tradesmartonline.sdk.impl.auth;

import in.tradesmartonline.sdk.impl.types.FieldTypes;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoField;
import java.time.temporal.TemporalAccessor;

/**
 * The access-token expiry rule (sdk-behaviour.md §6.3): the first 06:00 IST strictly after the
 * issue instant. IST is a fixed UTC+05:30 with no daylight saving.
 */
public final class Expiry {

  /** India Standard Time. */
  public static final ZoneOffset IST = FieldTypes.IST;

  private static final LocalTime SIX_AM = LocalTime.of(6, 0);

  private Expiry() {}

  /**
   * The first 06:00 IST strictly after {@code issuedAt}, at {@code +05:30}.
   *
   * @param issuedAt an instant: an {@code Instant}, or a date-time with an offset or zone
   * @return the expiry
   * @throws IllegalArgumentException for a date-time without an offset (such as a {@code
   *     LocalDateTime})
   */
  public static OffsetDateTime next(TemporalAccessor issuedAt) {
    Instant instant;
    if (issuedAt instanceof Instant i) {
      instant = i;
    } else if (issuedAt.isSupported(ChronoField.INSTANT_SECONDS)) {
      instant = Instant.from(issuedAt);
    } else {
      throw new IllegalArgumentException("issued_at must be timezone-aware");
    }
    OffsetDateTime local = instant.atOffset(IST);
    OffsetDateTime candidate = local.with(SIX_AM);
    return candidate.isAfter(local) ? candidate : candidate.plusDays(1);
  }
}
