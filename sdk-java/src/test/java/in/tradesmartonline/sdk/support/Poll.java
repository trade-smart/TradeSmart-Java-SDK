package in.tradesmartonline.sdk.support;

import java.time.Duration;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * The tests' one real-time condition poll: checks every few milliseconds until the condition holds
 * or a generous deadline passes. For what happens on real threads (sockets, callback threads);
 * timers run on {@link FakeScheduler} time instead.
 */
public final class Poll {

  private static final long STEP_MILLIS = 5;

  private Poll() {}

  /**
   * Waits until {@code condition} holds.
   *
   * @param condition what to wait for
   * @param limit the longest real wait
   * @param failure the message of the {@code AssertionError} thrown after {@code limit} (built only
   *     then, so it may describe the state at the time)
   * @throws InterruptedException when the waiting thread is interrupted
   */
  public static void until(BooleanSupplier condition, Duration limit, Supplier<String> failure)
      throws InterruptedException {
    long deadline = System.nanoTime() + limit.toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError(failure.get());
      }
      pause();
    }
  }

  /** As {@link #until}, rethrowing an interrupt as an {@code AssertionError} (flag kept). */
  public static void untilUninterruptibly(
      BooleanSupplier condition, Duration limit, Supplier<String> failure) {
    try {
      until(condition, limit, failure);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", e);
    }
  }

  /** One poll step: a few milliseconds of real time. */
  private static void pause() throws InterruptedException {
    Thread.sleep(STEP_MILLIS);
  }
}
