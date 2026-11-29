package in.tradesmartonline.sdk.impl.stream;

import java.util.function.DoubleSupplier;
import org.jspecify.annotations.Nullable;

/**
 * The reconnect budget and back-off (sdk-behaviour.md §9.5): the delay before 0-based attempt
 * {@code n} is {@code min(cap, base · 2^n) · (0.5 + U/2)} with {@code U} uniform in {@code [0, 1)},
 * slept before every attempt (the first included); at most {@code reconnect_max_attempts}
 * consecutive attempts ({@code null}: unlimited); the count is reset only after a connection that
 * stayed up for 2 × the heartbeat interval. Not thread-safe: the engine guards it.
 */
public final class ReconnectPolicy {

  private final @Nullable Integer maxAttempts;
  private final double baseSeconds;
  private final double capSeconds;
  private final DoubleSupplier random;
  private int attempts;

  /**
   * A policy with no attempt made.
   *
   * @param maxAttempts {@code reconnect_max_attempts}, or {@code null} for no limit
   * @param baseSeconds {@code reconnect_backoff_base}
   * @param capSeconds {@code reconnect_backoff_cap}
   * @param random the jitter {@code U} in {@code [0, 1)}
   */
  public ReconnectPolicy(
      @Nullable Integer maxAttempts, double baseSeconds, double capSeconds, DoubleSupplier random) {
    this.maxAttempts = maxAttempts;
    this.baseSeconds = baseSeconds;
    this.capSeconds = capSeconds;
    this.random = random;
  }

  /** {@code min(cap, base · 2^attempt) · (0.5 + u/2)} in seconds. */
  public static double delaySeconds(int attempt, double baseSeconds, double capSeconds, double u) {
    double ceiling = Math.min(capSeconds, baseSeconds * Math.pow(2, Math.min(attempt, 1100)));
    return ceiling * (0.5 + u / 2);
  }

  /** Whether another attempt is allowed: fewer than {@code reconnect_max_attempts} were made. */
  public boolean hasAttemptsLeft() {
    Integer limit = maxAttempts;
    return limit == null || attempts < limit;
  }

  /** The delay before the next attempt, in nanoseconds (saturated at {@code Long.MAX_VALUE}). */
  public long nextDelayNanos() {
    double seconds = delaySeconds(attempts, baseSeconds, capSeconds, random.getAsDouble());
    double nanos = seconds * 1e9;
    return nanos >= Long.MAX_VALUE ? Long.MAX_VALUE : (long) nanos;
  }

  /** Counts one attempt; returns the attempts made so far (1-based number of this attempt). */
  public int recordAttempt() {
    if (attempts < Integer.MAX_VALUE) {
      attempts++;
    }
    return attempts;
  }

  /** Forgets the attempts made (after a connection that stayed up long enough). */
  public void reset() {
    attempts = 0;
  }

  /** The attempts made since the last reset. */
  public int attempts() {
    return attempts;
  }
}
