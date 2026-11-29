package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.errors.APIException;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.NetworkException;
import in.tradesmartonline.sdk.errors.NotFoundException;
import in.tradesmartonline.sdk.errors.RateLimitException;
import in.tradesmartonline.sdk.errors.RequestTimeoutException;
import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.errors.ServerException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.call.RetryPolicy;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code retry_schedule.json}: the read retry schedule (sdk-behaviour.md §5.1).
 *
 * <p>{@code delay} runs every case with several pinned uniform values {@code U} (README: assert
 * {@code min <= delay < max}, or {@code delay == min} when they are equal), including 0 (the lower
 * bound) and the largest double below 1. A non-finite {@code retry_after} ({@code "NaN"}, {@code
 * "Infinity"}) cannot be held by a {@link Duration}: the only producer of a {@code retryAfter},
 * {@link RetryPolicy#retryAfterHeader}, gives {@code null} for those (its own cases below), so the
 * case runs with {@code null}, through {@link Skips#SUBSTITUTED}. {@code should_retry} builds an
 * exception of the named type and maps it with {@link RetryPolicy.Failure#of}, so the mapping is
 * tested too.
 */
class RetryScheduleVectorsTest {

  private static final double[] UNIFORMS = {0.0, 0.25, 0.5, 0.999999, Math.nextDown(1.0)};

  static Stream<Arguments> cases() {
    VectorFiles.VectorFile file = VectorFiles.load("retry_schedule.json");
    assertThat(file.tolerance()).isNotNull();
    BigDecimal tolerance = file.tolerance().abs();
    return file.cases().stream().map(c -> Arguments.of(c.name(), c, tolerance));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c, BigDecimal tolerance) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    switch ((String) input.get("function")) {
      case "delay" -> delay(name, input, expected, tolerance);
      case "should_retry" -> shouldRetry(input, expected);
      case "retry_after_header" -> retryAfterHeader(input, expected);
      default -> throw new AssertionError("unknown function in " + name);
    }
  }

  private static void delay(
      String name, Map<?, ?> input, Map<?, ?> expected, BigDecimal tolerance) {
    ClientConfig config =
        ClientConfig.builder()
            .backoffBase(number(input.get("base")).doubleValue())
            .backoffCap(number(input.get("cap")).doubleValue())
            .build();
    int attempt = number(input.get("attempt")).intValueExact();
    Duration retryAfter = retryAfter(name, input.get("retry_after"));
    BigDecimal min = number(expected.get("min"));
    BigDecimal max = number(expected.get("max"));
    for (double u : UNIFORMS) {
      RetryPolicy policy = new RetryPolicy(config, () -> u);
      BigDecimal delay = seconds(policy.delay(attempt, retryAfter));
      if (min.compareTo(max) == 0) {
        assertThat(delay.subtract(min).abs()).as("U=%s", u).isLessThanOrEqualTo(tolerance);
      } else {
        assertThat(delay).as("U=%s", u).isGreaterThanOrEqualTo(min.subtract(tolerance));
        assertThat(delay).as("U=%s", u).isLessThan(max);
      }
      if (u == 0.0 && min.compareTo(max) != 0) {
        assertThat(delay.subtract(min).abs())
            .as("U=0 is the lower bound")
            .isLessThanOrEqualTo(tolerance);
      }
    }
  }

  private static void shouldRetry(Map<?, ?> input, Map<?, ?> expected) {
    ClientConfig config =
        ClientConfig.builder().maxRetries(number(input.get("max_retries")).intValueExact()).build();
    RetryPolicy policy = new RetryPolicy(config, () -> 0.5);
    int attempt = number(input.get("attempt")).intValueExact();
    boolean stateChanging = (Boolean) input.get("state_changing");
    RetryPolicy.Failure kind = RetryPolicy.Failure.of(error((String) input.get("error")));
    Optional<Duration> next = policy.next(attempt, null, kind, stateChanging);
    assertThat(next.isPresent()).isEqualTo(expected.get("retry"));
    next.ifPresent(d -> assertThat(d).isEqualTo(policy.delay(attempt, null)));
  }

  private static void retryAfterHeader(Map<?, ?> input, Map<?, ?> expected) {
    int status = number(input.get("http_status")).intValueExact();
    Duration result = RetryPolicy.retryAfterHeader(status, (String) input.get("header"));
    Object want = expected.get("retry_after");
    if (want == null) {
      assertThat(result).isNull();
    } else {
      assertThat(result).isNotNull();
      assertThat(seconds(result)).isEqualByComparingTo(number(want));
    }
  }

  private static TradeSmartException error(String name) {
    return switch (name) {
      case "APIError" -> new APIException("x failed", "UserDetails", 200, "x", null, null);
      case "AuthenticationError" ->
          new AuthenticationException("x failed", "UserDetails", 401, null, null, null);
      case "NetworkError" -> new NetworkException("UserDetails: connection failed");
      case "NotFoundError" ->
          new NotFoundException("x failed", "UserDetails", 404, null, null, null);
      case "RateLimitError" ->
          new RateLimitException("x failed", "UserDetails", 429, null, null, null, null);
      case "RequestTimeoutError" -> new RequestTimeoutException("UserDetails: timed out");
      case "ResponseParseError" -> new ResponseParseException("x", "UserDetails", 200, "<html>");
      case "ServerError" -> new ServerException("x failed", "UserDetails", 503, null, null, null);
      default -> throw new AssertionError("unknown error type " + name);
    };
  }

  private static @Nullable Duration retryAfter(String name, @Nullable Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof String) {
      // "NaN" / "Infinity": not representable as a Duration (class comment); pinned in Skips.
      Skips.substitute("retry_schedule.json", name);
      return null;
    }
    BigDecimal seconds = number(value);
    return Duration.ofNanos(seconds.movePointRight(9).longValueExact());
  }

  private static BigDecimal number(@Nullable Object value) {
    return new BigDecimal(((JsonNumber) value).text());
  }

  private static BigDecimal seconds(Duration duration) {
    return BigDecimal.valueOf(duration.getSeconds()).add(BigDecimal.valueOf(duration.getNano(), 9));
  }
}
