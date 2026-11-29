package in.tradesmartonline.sdk.impl.call;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * How the blocking client waits (the rate-limit wait, the retry back-off), injectable so tests
 * never sleep; the async client waits on a {@link Scheduler} timer instead. Not API.
 */
@FunctionalInterface
public interface Sleeper {

  /**
   * Waits for {@code duration}.
   *
   * @param duration how long to wait
   * @throws InterruptedException when the thread is interrupted before or during a positive wait;
   *     the interrupt flag is then cleared, as {@link Thread#sleep} does
   */
  void sleep(Duration duration) throws InterruptedException;

  /**
   * The real sleeper: {@link TimeUnit#sleep} on the calling thread.
   *
   * @return the system sleeper
   */
  static Sleeper system() {
    return duration -> {
      // Saturates instead of overflowing (about 292 years); the SDK never waits that long.
      TimeUnit.NANOSECONDS.sleep(duration.isNegative() ? 0 : saturatedNanos(duration));
    };
  }

  private static long saturatedNanos(Duration duration) {
    try {
      return duration.toNanos();
    } catch (ArithmeticException e) {
      return Long.MAX_VALUE;
    }
  }
}
