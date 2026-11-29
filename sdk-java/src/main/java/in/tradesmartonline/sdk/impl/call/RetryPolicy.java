package in.tradesmartonline.sdk.impl.call;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.errors.NetworkException;
import in.tradesmartonline.sdk.errors.RateLimitException;
import in.tradesmartonline.sdk.errors.RequestTimeoutException;
import in.tradesmartonline.sdk.errors.ServerException;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Read retries (sdk-behaviour.md §5.1): which failures are retried, how often, and the delay before
 * each retry. The sans-IO part shared by both clients; thread-safe. Not API.
 *
 * <p>Retried: {@link NetworkException}, {@link RequestTimeoutException}, a server 429 {@link
 * RateLimitException} and {@link ServerException}, on a read only, while {@code attempt <
 * max_retries}. The delay before retry {@code attempt} (0-based) is a finite {@code Retry-After}
 * clamped to {@code [0, backoff_cap]} (no jitter), else {@code min(cap, base * 2^attempt) * (0.5 +
 * U/2)} with {@code U} uniform in [0, 1). A client-side {@link RateLimitException} (no HTTP status)
 * is not retried (§3.4).
 */
public final class RetryPolicy {

  /** What an attempt failed with, as far as the retry decision is concerned. */
  public enum Failure {
    /** A {@link NetworkException}: retried on a read. */
    NETWORK,
    /** A {@link RequestTimeoutException}: retried on a read. */
    REQUEST_TIMEOUT,
    /** A server (HTTP 429) {@link RateLimitException}: retried on a read. */
    RATE_LIMIT,
    /** A {@link ServerException}: retried on a read. */
    SERVER,
    /** Anything else, the client-side rate limit included: never retried. */
    OTHER;

    /**
     * The kind of {@code error}, by its exception class (the transport failures arrive as {@link
     * NetworkException} / {@link RequestTimeoutException}, the reply classification as the {@code
     * APIException} subclasses).
     *
     * @param error what the attempt threw
     * @return its kind; {@link #OTHER} for every type §5.1 does not retry
     */
    public static Failure of(Throwable error) {
      if (error instanceof NetworkException) {
        return NETWORK;
      }
      if (error instanceof RequestTimeoutException) {
        return REQUEST_TIMEOUT;
      }
      if (error instanceof RateLimitException rateLimit) {
        // No HTTP status: the client-side limiter, which is not retried (§3.4).
        return rateLimit.httpStatus() != null ? RATE_LIMIT : OTHER;
      }
      if (error instanceof ServerException) {
        return SERVER;
      }
      return OTHER;
    }
  }

  /** A decimal number of seconds: optional sign, digits with an optional point, exponent. */
  private static final Pattern SECONDS =
      Pattern.compile("[+-]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?");

  private static final BigDecimal NANOS_PER_SECOND = BigDecimal.valueOf(1_000_000_000L);
  private static final BigDecimal MAX_SECONDS = BigDecimal.valueOf(Long.MAX_VALUE);

  private final int maxRetries;
  private final long baseNanos;
  private final long capNanos;
  private final DoubleSupplier uniform;

  /**
   * A policy with {@code max_retries}, {@code backoff_base} and {@code backoff_cap} from {@code
   * config} and a thread-safe random source.
   *
   * @param config the client configuration
   */
  public RetryPolicy(ClientConfig config) {
    this(config, () -> ThreadLocalRandom.current().nextDouble());
  }

  /**
   * A policy with an injected random source (tests pin the jitter).
   *
   * @param config the client configuration
   * @param uniform gives {@code U}, uniform in [0, 1); called from any thread
   */
  public RetryPolicy(ClientConfig config, DoubleSupplier uniform) {
    this.maxRetries = config.maxRetries();
    this.baseNanos = nanos(config.backoffBase());
    this.capNanos = nanos(config.backoffCap());
    this.uniform = uniform;
  }

  /**
   * Whether to retry after a failed attempt, and after how long.
   *
   * @param attempt the failed attempt, 0-based (the first call is attempt 0)
   * @param retryAfter the failure's {@code Retry-After}, or {@code null}
   * @param kind what the attempt failed with ({@link Failure#of})
   * @param stateChanging whether the call is state-changing; such a call is never retried (§5.2)
   * @return the delay before the next attempt, or empty when the failure is final
   */
  public Optional<Duration> next(
      int attempt, @Nullable Duration retryAfter, Failure kind, boolean stateChanging) {
    if (stateChanging || attempt >= maxRetries || kind == Failure.OTHER) {
      return Optional.empty();
    }
    return Optional.of(delay(attempt, retryAfter));
  }

  /**
   * The delay before retry {@code attempt}.
   *
   * @param attempt 0-based
   * @param retryAfter a {@code Retry-After}, or {@code null} for the back-off schedule
   * @return {@code retryAfter} clamped to {@code [0, cap]}, else the jittered back-off, strictly
   *     below {@code min(cap, base * 2^attempt)} and at least half of it
   * @throws IllegalArgumentException when {@code attempt} is negative
   */
  public Duration delay(int attempt, @Nullable Duration retryAfter) {
    if (attempt < 0) {
      throw new IllegalArgumentException("attempt must be >= 0");
    }
    if (retryAfter != null) {
      // A negative server value means "now".
      if (retryAfter.isNegative()) {
        return Duration.ZERO;
      }
      Duration cap = Duration.ofNanos(capNanos);
      return retryAfter.compareTo(cap) > 0 ? cap : retryAfter;
    }
    double scaled = baseNanos * Math.scalb(1.0, attempt);
    long ceiling = scaled >= capNanos ? capNanos : (long) scaled;
    long delay = (long) (ceiling * (0.5 + uniform.getAsDouble() / 2));
    // A U just below 1 can round the factor up to exactly 1.0; the bound is exclusive.
    if (ceiling > 0 && delay >= ceiling) {
      delay = ceiling - 1;
    }
    return Duration.ofNanos(delay);
  }

  /**
   * The {@code Retry-After} of a response: read only on an HTTP 429, only as a finite decimal
   * number of seconds (surrounding whitespace ignored, sign kept). An HTTP date, {@code nan},
   * {@code inf}, a value too large for a double, or any other text gives {@code null}.
   *
   * @param httpStatus the response status
   * @param header the {@code Retry-After} header value, or {@code null} when absent
   * @return the wait, or {@code null}
   */
  public static @Nullable Duration retryAfterHeader(int httpStatus, @Nullable String header) {
    if (httpStatus != 429 || header == null) {
      return null;
    }
    String text = Whitespace.strip(header);
    if (!SECONDS.matcher(text).matches()) {
      return null;
    }
    double seconds = Double.parseDouble(text);
    if (!Double.isFinite(seconds)) {
      return null;
    }
    return duration(seconds);
  }

  /** {@code seconds} as a {@link Duration}, to the nearest nanosecond, saturating when huge. */
  static Duration duration(double seconds) {
    BigDecimal exact = new BigDecimal(seconds);
    if (exact.abs().compareTo(MAX_SECONDS) > 0) {
      return Duration.ofSeconds(exact.signum() > 0 ? Long.MAX_VALUE : Long.MIN_VALUE);
    }
    BigDecimal[] split =
        exact
            .movePointRight(9)
            .setScale(0, RoundingMode.HALF_EVEN)
            .divideAndRemainder(NANOS_PER_SECOND);
    return Duration.ofSeconds(split[0].longValueExact(), split[1].longValueExact());
  }

  /**
   * Non-negative finite {@code seconds} (a validated {@link ClientConfig} setting) as nanoseconds,
   * to the nearest one, saturating at {@link Long#MAX_VALUE}.
   */
  static long nanos(double seconds) {
    BigDecimal value =
        new BigDecimal(seconds).movePointRight(9).setScale(0, RoundingMode.HALF_EVEN);
    return value.compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) > 0
        ? Long.MAX_VALUE
        : value.longValueExact();
  }
}
