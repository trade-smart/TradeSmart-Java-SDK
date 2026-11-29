package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.impl.types.FieldInputException;
import in.tradesmartonline.sdk.impl.types.TimeConversion;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class TimeConversionTest {

  @Test
  void acceptsInstantsZonedTimesDatesAndIntegers() {
    assertThat(TimeConversion.toEpochSeconds(Instant.parse("2026-11-10T03:45:00.999Z")))
        .isEqualTo(1794282300L);
    assertThat(
            TimeConversion.toEpochSeconds(
                ZonedDateTime.of(2026, 11, 10, 9, 15, 0, 0, ZoneId.of("Asia/Kolkata"))))
        .isEqualTo(1794282300L);
    assertThat(TimeConversion.toEpochSeconds(OffsetDateTime.parse("2026-11-10T03:45Z")))
        .isEqualTo(1794282300L);
    assertThat(TimeConversion.toEpochSeconds(LocalDate.of(2026, 11, 10))).isEqualTo(1794249000L);
    assertThat(TimeConversion.toEpochSeconds(1794282300L)).isEqualTo(1794282300L);
    assertThat(TimeConversion.toEpochSeconds(17)).isEqualTo(17L);
  }

  @Test
  void aFractionIsTruncatedTowardZero() {
    assertThat(TimeConversion.toEpochSeconds(Instant.ofEpochSecond(-2, 100_000_000)))
        .isEqualTo(-1L);
  }

  @Test
  void refusesNaiveTimesTextFloatsAndNullNamingFieldTime() {
    for (Object bad :
        Arrays.asList(
            LocalDateTime.parse("2026-11-10T09:15:00"),
            "1794282300",
            1794282300.0d,
            1.5f,
            new BigDecimal("1794282300"),
            true,
            null)) {
      assertThatThrownBy(() -> TimeConversion.toEpochSeconds(bad))
          .as("%s", bad)
          .isInstanceOfSatisfying(
              FieldInputException.class,
              e -> {
                assertThat(e.field()).isEqualTo("time");
                assertThat(e.kind()).isEqualTo("time");
              });
    }
  }
}
