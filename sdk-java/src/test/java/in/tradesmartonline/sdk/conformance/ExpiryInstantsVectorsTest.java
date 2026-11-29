package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.impl.options.ExpiryInstants;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code expiry_instants.json} (sdk-behaviour.md §10.2): {@code expiry_instant} is compared as its
 * ISO text at {@code +05:30}, {@code option_has_expired} as a boolean with {@code now} from the
 * case.
 */
class ExpiryInstantsVectorsTest {

  private static final ZoneOffset IST = ZoneOffset.ofHoursMinutes(5, 30);
  private static final DateTimeFormatter ISO =
      DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ssXXX");

  static Stream<Arguments> cases() {
    return VectorFiles.load("expiry_instants.json").cases().stream()
        .map(c -> Arguments.of(c.name(), c));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    String exchange = (String) input.get("exchange");
    LocalDate date = LocalDate.parse((String) input.get("date"));
    String expiryTime = (String) input.get("expiry_time");
    if ("ValueError".equals(expected.get("error"))) {
      VectorFiles.assertKeys("expected", expected, "error");
      assertThatThrownBy(() -> ExpiryInstants.instant(exchange, date, expiryTime))
          .isInstanceOf(IllegalArgumentException.class);
      return;
    }
    switch ((String) input.get("function")) {
      case "expiry_instant" -> {
        VectorFiles.assertKeys("expected", expected, "instant");
        assertThat(ExpiryInstants.instant(exchange, date, expiryTime).atOffset(IST).format(ISO))
            .isEqualTo(expected.get("instant"));
      }
      case "option_has_expired" -> {
        VectorFiles.assertKeys("expected", expected, "expired");
        Instant now = OffsetDateTime.parse((String) input.get("now")).toInstant();
        assertThat(ExpiryInstants.hasExpired(exchange, date, expiryTime, now))
            .isEqualTo(expected.get("expired"));
      }
      default -> throw new AssertionError("unknown function in " + name);
    }
  }

  @Test
  void theCloseTableIsTheContracts() {
    assertThat(ExpiryInstants.EXPIRY_CLOSE)
        .containsOnlyKeys("NFO", "BFO", "CDS", "BCD", "MCX")
        .containsEntry("NFO", java.time.LocalTime.of(15, 30))
        .containsEntry("BFO", java.time.LocalTime.of(15, 30))
        .containsEntry("CDS", java.time.LocalTime.of(12, 30))
        .containsEntry("BCD", java.time.LocalTime.of(12, 30))
        .containsEntry("MCX", java.time.LocalTime.of(23, 30));
  }

  @Test
  void anExpiryTimeMayCarrySeconds() {
    assertThat(
            ExpiryInstants.instant("NSE", LocalDate.of(2026, 11, 26), "15:29:45")
                .atOffset(IST)
                .format(ISO))
        .isEqualTo("2026-11-26T15:29:45+05:30");
  }

  @Test
  void aMalformedExpiryTimeIsRefused() {
    LocalDate day = LocalDate.of(2026, 11, 26);
    for (String bad : new String[] {"", "9:00", "24:00", "12:60", "12:00:60", "12:00Z", "noon"}) {
      assertThatThrownBy(() -> ExpiryInstants.instant("NFO", day, bad))
          .as(bad)
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void yearsAreOn365DaysAndNegativeAfterExpiry() {
    Instant start = Instant.parse("2026-01-01T00:00:00Z");
    assertThat(ExpiryInstants.yearsBetween(start, start.plusSeconds(365L * 86400))).isEqualTo(1.0);
    assertThat(ExpiryInstants.yearsBetween(start.plusSeconds(365L * 43200), start)).isEqualTo(-0.5);
  }
}
