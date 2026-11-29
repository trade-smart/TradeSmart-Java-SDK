package in.tradesmartonline.sdk.support;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

/**
 * A {@link Clock} that stands still until a test moves it. Thread-safe; it never moves backwards
 * unless {@link #set} is called. It also remembers, per thread, the last instant that thread read,
 * so a test can learn the instant code under test used without asking it.
 */
public final class MutableClock extends Clock {

  private final AtomicReference<Instant> now;
  private final ThreadLocal<Instant> lastRead = new ThreadLocal<>();

  /** A clock at {@code start}. */
  public MutableClock(Instant start) {
    this.now = new AtomicReference<>(start);
  }

  /** A clock at a fixed, arbitrary instant. */
  public MutableClock() {
    this(Instant.parse("2026-11-18T09:15:00Z"));
  }

  /** Moves the clock forward by {@code amount}. */
  public void advance(Duration amount) {
    now.updateAndGet(current -> current.plus(amount));
  }

  /** Moves the clock to {@code target} unless it is already later. */
  public void advanceTo(Instant target) {
    now.updateAndGet(current -> target.isAfter(current) ? target : current);
  }

  /** Puts the clock at {@code instant}. */
  public void set(Instant instant) {
    now.set(instant);
  }

  /** The last instant the calling thread read from this clock, or {@code null}. */
  public @Nullable Instant lastReadByThisThread() {
    return lastRead.get();
  }

  @Override
  public Instant instant() {
    Instant instant = now.get();
    lastRead.set(instant);
    return instant;
  }

  @Override
  public ZoneId getZone() {
    return ZoneOffset.UTC;
  }

  @Override
  public Clock withZone(ZoneId zone) {
    throw new UnsupportedOperationException("MutableClock has a single zone");
  }
}
