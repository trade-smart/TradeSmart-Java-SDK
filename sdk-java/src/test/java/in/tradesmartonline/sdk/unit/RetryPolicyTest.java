package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.errors.NetworkException;
import in.tradesmartonline.sdk.errors.OrderRejectedException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.RateLimitException;
import in.tradesmartonline.sdk.errors.RequestTimeoutException;
import in.tradesmartonline.sdk.errors.ServerException;
import in.tradesmartonline.sdk.errors.TransportException;
import in.tradesmartonline.sdk.impl.call.RetryPolicy;
import in.tradesmartonline.sdk.impl.call.RetryPolicy.Failure;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The read retry schedule (sdk-behaviour.md §5.1) beyond the shared vectors. */
class RetryPolicyTest {

  private static final ClientConfig DEFAULTS = ClientConfig.defaults();

  @Test
  void failureKindsOfTheRetriedErrors() {
    assertThat(Failure.of(new NetworkException("x"))).isEqualTo(Failure.NETWORK);
    assertThat(Failure.of(new RequestTimeoutException("x"))).isEqualTo(Failure.REQUEST_TIMEOUT);
    assertThat(Failure.of(new ServerException("x", "Limits", 502, null, null, null)))
        .isEqualTo(Failure.SERVER);
    assertThat(Failure.of(new RateLimitException("x", "Limits", 429, null, null, null, null)))
        .isEqualTo(Failure.RATE_LIMIT);
  }

  @Test
  void theClientSideRateLimitIsNotRetried() {
    // §3.4: a client-side RateLimitError (no HTTP status) is not retried.
    RateLimitException clientSide =
        new RateLimitException(
            "client-side rate limit for quotes (100 per second)",
            "GetQuotes",
            null,
            null,
            null,
            null,
            Duration.ofSeconds(1));
    assertThat(Failure.of(clientSide)).isEqualTo(Failure.OTHER);
  }

  @Test
  void everyOtherThrowableIsNotRetried() {
    assertThat(Failure.of(new TransportException("x"))).isEqualTo(Failure.OTHER);
    assertThat(Failure.of(new OrderStatusUnknownException("PlaceOrder", "x")))
        .isEqualTo(Failure.OTHER);
    assertThat(Failure.of(new OrderRejectedException("x", "PlaceOrder", 200, null, null, null)))
        .isEqualTo(Failure.OTHER);
    assertThat(Failure.of(new IllegalStateException("x"))).isEqualTo(Failure.OTHER);
    assertThat(Failure.of(new CancellationException("x"))).isEqualTo(Failure.OTHER);
  }

  @Test
  void nextGivesTheDelayWhileRetriesRemain() {
    RetryPolicy policy = new RetryPolicy(DEFAULTS, () -> 0.0);
    assertThat(policy.next(0, null, Failure.SERVER, false)).contains(Duration.ofMillis(250));
    assertThat(policy.next(1, null, Failure.REQUEST_TIMEOUT, false))
        .contains(Duration.ofMillis(500));
    assertThat(policy.next(2, null, Failure.NETWORK, false)).isEmpty();
    assertThat(policy.next(0, Duration.ofSeconds(3), Failure.RATE_LIMIT, false))
        .contains(Duration.ofSeconds(3));
  }

  @Test
  void nextNeverRetriesAStateChangingCallOrAnotherFailure() {
    RetryPolicy policy = new RetryPolicy(DEFAULTS, () -> 0.0);
    for (Failure kind : Failure.values()) {
      assertThat(policy.next(0, null, kind, true)).as("%s", kind).isEqualTo(Optional.empty());
    }
    assertThat(policy.next(0, null, Failure.OTHER, false)).isEmpty();
  }

  @Test
  void aNegativeAttemptIsAProgrammingError() {
    RetryPolicy policy = new RetryPolicy(DEFAULTS, () -> 0.0);
    assertThatThrownBy(() -> policy.delay(-1, null)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void configSecondsAreRoundedToTheNearestNanosecond() {
    // 0.3 is 0.29999999999999998889... as a double; truncating would give 0.149999999 s.
    RetryPolicy policy =
        new RetryPolicy(ClientConfig.builder().backoffBase(0.3).build(), () -> 0.0);
    assertThat(policy.delay(0, null)).isEqualTo(Duration.ofMillis(150));
  }

  @Test
  void aLargeAttemptStaysAtTheCap() {
    RetryPolicy policy = new RetryPolicy(DEFAULTS, () -> 0.0);
    assertThat(policy.delay(64, null)).isEqualTo(Duration.ofSeconds(4));
    assertThat(policy.delay(5000, null)).isEqualTo(Duration.ofSeconds(4));
  }

  @Test
  void theJitterNeverReachesTheUpperBound() {
    RetryPolicy policy = new RetryPolicy(DEFAULTS, () -> Math.nextDown(1.0));
    assertThat(policy.delay(0, null)).isLessThan(Duration.ofMillis(500));
    assertThat(policy.delay(9, null)).isLessThan(Duration.ofSeconds(8));
  }

  @Test
  void theDefaultRandomSourceStaysInsideTheBounds() {
    RetryPolicy policy = new RetryPolicy(DEFAULTS);
    for (int i = 0; i < 200; i++) {
      assertThat(policy.delay(1, null))
          .isGreaterThanOrEqualTo(Duration.ofMillis(500))
          .isLessThan(Duration.ofSeconds(1));
    }
  }

  @ParameterizedTest(name = "[{0}]")
  @CsvSource(
      delimiter = '|',
      nullValues = "NULL",
      value = {
        "+2|PT2S",
        "1e3|PT16M40S",
        "2.|PT2S",
        ".5|PT0.5S",
        "0.1|PT0.1S",
        "' 2　'|PT2S",
        "-0.25|PT-0.25S",
        "''|NULL",
        "abc|NULL",
        "0x10|NULL",
        "2 s|NULL",
        "1_000|NULL",
        "Infinity|NULL",
        "-inf|NULL",
        "1e400|NULL",
      })
  void retryAfterHeaderForms(String header, String expected) {
    Duration result = RetryPolicy.retryAfterHeader(429, header);
    assertThat(result).isEqualTo(expected == null ? null : Duration.parse(expected));
  }

  @Test
  void aHugeRetryAfterIsKeptAndCappedInTheDelay() {
    Duration huge = RetryPolicy.retryAfterHeader(429, "1e300");
    assertThat(huge).isNotNull();
    assertThat(huge).isGreaterThan(Duration.ofDays(365L * 1000));
    RetryPolicy policy = new RetryPolicy(DEFAULTS, () -> 0.0);
    assertThat(policy.delay(0, huge)).isEqualTo(Duration.ofSeconds(8));
    assertThat(policy.delay(0, RetryPolicy.retryAfterHeader(429, "-1e300")))
        .isEqualTo(Duration.ZERO);
  }
}
