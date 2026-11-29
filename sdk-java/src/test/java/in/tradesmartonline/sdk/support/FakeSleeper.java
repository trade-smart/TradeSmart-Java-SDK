package in.tradesmartonline.sdk.support;

import in.tradesmartonline.sdk.impl.call.Sleeper;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * A {@link Sleeper} that does not sleep: it records each requested duration and moves a {@link
 * MutableClock} forward to the instant the sleep would end (never backwards, so several threads may
 * share it). Thread-safe.
 */
public final class FakeSleeper implements Sleeper {

  /** Runs inside {@link #sleep}, after the clock moved. */
  @FunctionalInterface
  public interface DuringSleep {
    /** Called with the requested duration. */
    void run(Duration requested) throws InterruptedException;
  }

  private final MutableClock clock;
  private final List<Duration> sleeps = new ArrayList<>();
  private volatile DuringSleep during = requested -> {};

  /** A sleeper that moves {@code clock}. */
  public FakeSleeper(MutableClock clock) {
    this.clock = clock;
  }

  /** Sets what happens during each later sleep (for example another thread's calls). */
  public void during(DuringSleep action) {
    this.during = action;
  }

  @Override
  public void sleep(Duration duration) throws InterruptedException {
    Instant start = clock.instant();
    synchronized (sleeps) {
      sleeps.add(duration);
    }
    clock.advanceTo(start.plus(duration));
    during.run(duration);
  }

  /** Every duration requested so far, in order. */
  public List<Duration> sleeps() {
    synchronized (sleeps) {
      return List.copyOf(sleeps);
    }
  }
}
