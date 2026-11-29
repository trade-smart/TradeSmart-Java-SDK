package in.tradesmartonline.sdk.impl.stream;

import in.tradesmartonline.sdk.impl.call.Scheduler;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * The heartbeat and the liveness watchdog (sdk-behaviour.md §9.5), on the engine's scheduler: a
 * tick every {@code heartbeat_interval} (the engine sends {@code {"t":"h"}} while CONNECTED), and,
 * per connection, a check that some frame arrived within 2 × {@code heartbeat_interval}.
 */
final class Heartbeat {

  private final Scheduler scheduler;
  private final long intervalNanos;
  private final Runnable tick;
  private final SdkLog log;
  private final AtomicBoolean warned = new AtomicBoolean();
  private @Nullable Future<?> ticks; // guarded by this
  private volatile @Nullable Future<?> watch;

  /**
   * @param scheduler where the ticks and checks run, and the time the silence is measured on
   * @param intervalSeconds {@code heartbeat_interval}
   * @param tick run every interval; the engine turns a {@code RuntimeException} into the end of the
   *     stream, so only an {@code Error} reaches {@link #runTick}
   * @param log {@code tradesmart.stream}
   */
  Heartbeat(Scheduler scheduler, double intervalSeconds, Runnable tick, SdkLog log) {
    this.scheduler = scheduler;
    this.intervalNanos = nanos(intervalSeconds);
    this.tick = tick;
    this.log = log;
  }

  /** The silence that marks a connection dead: 2 × {@code heartbeat_interval}, in nanoseconds. */
  long silenceNanos() {
    return intervalNanos > Long.MAX_VALUE / 2 ? Long.MAX_VALUE : 2 * intervalNanos;
  }

  /**
   * Starts the ticks, the first one interval from now, unless they are running: called on every
   * connect, so ticks that ended (an error passed through) begin again with the next connection.
   */
  synchronized void start() {
    Future<?> running = ticks;
    if (running != null && !running.isDone()) {
      return;
    }
    try {
      ticks = scheduler.scheduleWithFixedDelay(this::runTick, intervalNanos, intervalNanos);
    } catch (RejectedExecutionException e) {
      // the stream has ended
    }
  }

  /**
   * One tick. Every throwable is caught (the ticks go on, one WARNING for the stream's life, naming
   * the type only), except a {@code VirtualMachineError} other than {@code StackOverflowError}: it
   * is logged at ERROR and passes through, which ends the ticks until the next connect.
   */
  private void runTick() {
    try {
      tick.run();
    } catch (Throwable e) {
      String type = e.getClass().getSimpleName();
      if (e instanceof VirtualMachineError && !(e instanceof StackOverflowError)) {
        log.error("stream heartbeat tick failed: {}", type);
        throw e;
      }
      if (warned.compareAndSet(false, true)) {
        log.warn("stream heartbeat tick failed: {}; still sending", type);
      } else {
        log.debug("stream heartbeat tick failed: {}", type);
      }
    }
  }

  /** Stops the ticks and the liveness watch. */
  synchronized void stop() {
    cancel(ticks);
    stopWatch();
  }

  /** Stops the liveness watch (its next check is cancelled). */
  void stopWatch() {
    cancel(watch);
  }

  /**
   * Watches {@code connection} (replacing any earlier watch) until it is lost: when no frame
   * arrived for {@link #silenceNanos()}, {@code onSilent} is called once and the watch ends.
   */
  void watch(Connection connection, Consumer<Connection> onSilent) {
    stopWatch();
    scheduleCheck(connection, onSilent, silenceNanos());
  }

  private void check(Connection connection, Consumer<Connection> onSilent) {
    if (connection.isLost()) {
      return;
    }
    long idle = scheduler.nanoTime() - connection.lastFrameNanos();
    long silence = silenceNanos();
    if (idle >= silence) {
      onSilent.accept(connection);
    } else {
      scheduleCheck(connection, onSilent, silence - idle);
    }
  }

  private void scheduleCheck(Connection connection, Consumer<Connection> onSilent, long nanos) {
    try {
      watch = scheduler.schedule(() -> check(connection, onSilent), nanos);
    } catch (RejectedExecutionException e) {
      // the stream has ended: nothing more to watch
    }
  }

  private static void cancel(@Nullable Future<?> task) {
    if (task != null) {
      task.cancel(false);
    }
  }

  /** Seconds as nanoseconds, at least 1 and saturated at {@code Long.MAX_VALUE}. */
  static long nanos(double seconds) {
    double nanos = seconds * 1e9;
    if (nanos >= Long.MAX_VALUE) {
      return Long.MAX_VALUE;
    }
    return Math.max(1, (long) nanos);
  }
}
