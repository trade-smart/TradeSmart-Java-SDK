package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.impl.auth.Expiry;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAccessor;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code token_expiry.json}: the first 06:00 IST strictly after the issue instant, and {@code
 * is_expired} (sdk-behaviour.md §6.3). The naive date-time case maps to Java's naive form, {@link
 * LocalDateTime}, which the expiry rule refuses with {@link IllegalArgumentException} (Python's
 * {@code ValueError}).
 */
class TokenExpiryVectorsTest {

  static Stream<Arguments> cases() {
    return VectorFiles.load("token_expiry.json").cases().stream()
        .map(c -> Arguments.of(c.name(), c));
  }

  /** An ISO 8601 text with an offset as {@link OffsetDateTime}; a naive one as LocalDateTime. */
  private static TemporalAccessor dateTime(String text) {
    try {
      return OffsetDateTime.parse(text);
    } catch (DateTimeParseException e) {
      return LocalDateTime.parse(text);
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    TemporalAccessor issuedAt = dateTime((String) input.get("issued_at"));
    switch ((String) input.get("function")) {
      case "next_expiry" -> {
        if (expected.containsKey("error")) {
          assertThat(expected.get("error")).isEqualTo("ValueError");
          assertThatThrownBy(() -> Expiry.next(issuedAt))
              .isExactlyInstanceOf(IllegalArgumentException.class)
              .hasMessage("issued_at must be timezone-aware");
          return;
        }
        OffsetDateTime want = OffsetDateTime.parse((String) expected.get("expires_at"));
        OffsetDateTime got = Expiry.next(issuedAt);
        // The same local time and offset (+05:30), not only the same instant.
        assertThat(got.toString()).isEqualTo(want.toString());
        assertThat(got.getOffset()).isEqualTo(ZoneOffset.ofHoursMinutes(5, 30));
        AccessToken token = AccessToken.of("synthetic-token", (OffsetDateTime) issuedAt);
        assertThat(token.expiresAt().toString()).isEqualTo(want.toString());
      }
      case "is_expired" -> {
        AccessToken token =
            AccessToken.of(
                "synthetic-token",
                (OffsetDateTime) issuedAt,
                OffsetDateTime.parse((String) input.get("expires_at")));
        OffsetDateTime now = OffsetDateTime.parse((String) input.get("now"));
        Clock clock = Clock.fixed(now.toInstant(), ZoneOffset.UTC);
        assertThat(token.isExpired(clock)).isEqualTo(expected.get("expired"));
      }
      default -> throw new AssertionError("unknown function in " + name);
    }
  }
}
