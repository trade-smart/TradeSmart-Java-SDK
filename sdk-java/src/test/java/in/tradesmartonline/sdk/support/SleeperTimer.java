package in.tradesmartonline.sdk.support;

import in.tradesmartonline.sdk.impl.call.Scheduler;
import in.tradesmartonline.sdk.impl.call.Sleeper;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;

/**
 * The async client's timer for a test that times the client with a {@link Sleeper} (the {@link
 * Harness}): each timer waits through that sleeper on a short-lived daemon thread ({@code
 * sleeper-timer-N}), then runs. With {@link FakeSleeper} a timer moves the limiter clock and runs
 * at once, and the sleep is recorded, as the blocking client's waits are. Cancelling follows the
 * real scheduler's {@code FutureTask}: a timer that has not run is cancelled (its sleep is
 * interrupted, so a sleeper that blocks until interrupted sees it) and never runs; a timer that is
 * running can still be cancelled ({@code cancel} returns true, the task runs on, its result is
 * dropped, and only {@code cancel(true)} interrupts it); a finished one cannot. Only one-shot
 * timers.
 */
public final class SleeperTimer implements Scheduler {

  private static final int WAITING = 0;
  private static final int RUNNING = 1;
  private static final int CANCELLED = 2;
  private static final int DONE = 3;

  private static final AtomicInteger THREADS = new AtomicInteger();

  private final Sleeper sleeper;

  /** A timer that waits through {@code sleeper}. */
  public SleeperTimer(Sleeper sleeper) {
    this.sleeper = sleeper;
  }

  @Override
  public long nanoTime() {
    return System.nanoTime();
  }

  @Override
  public Future<?> schedule(Runnable task, long delayNanos) {
    Timer timer = new Timer(task, Math.max(0, delayNanos));
    timer.start();
    return timer;
  }

  @Override
  public Future<?> scheduleWithFixedDelay(Runnable task, long initialDelayNanos, long delayNanos) {
    throw new UnsupportedOperationException("one-shot timers only");
  }

  @Override
  public void execute(Runnable task) {
    schedule(task, 0);
  }

  @Override
  public void shutdown() {}

  @Override
  public boolean await(Future<?> future, long timeoutNanos) throws InterruptedException {
    try {
      future.get(Math.max(0, timeoutNanos), TimeUnit.NANOSECONDS);
      return true;
    } catch (TimeoutException e) {
      return false;
    } catch (ExecutionException e) {
      return true;
    }
  }

  @Override
  public boolean join(Thread thread, long timeoutNanos) throws InterruptedException {
    thread.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(timeoutNanos)));
    return !thread.isAlive();
  }

  /** One timer: its sleep, then its task. */
  private final class Timer implements Future<Object> {
    private final AtomicInteger state = new AtomicInteger(WAITING);
    private final CompletableFuture<@Nullable Object> done = new CompletableFuture<>();
    private final Thread thread;

    Timer(Runnable task, long delayNanos) {
      this.thread =
          new Thread(
              () -> {
                try {
                  sleeper.sleep(Duration.ofNanos(delayNanos));
                } catch (InterruptedException e) {
                  if (state.get() == CANCELLED) {
                    return;
                  }
                }
                if (!state.compareAndSet(WAITING, RUNNING)) {
                  return;
                }
                @Nullable Throwable failure = null;
                try {
                  task.run();
                } catch (RuntimeException | Error e) {
                  failure = e;
                }
                if (state.compareAndSet(RUNNING, DONE)) {
                  if (failure == null) {
                    done.complete(null);
                  } else {
                    done.completeExceptionally(failure);
                  }
                }
              },
              "sleeper-timer-" + THREADS.incrementAndGet());
      thread.setDaemon(true);
    }

    void start() {
      thread.start();
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
      if (state.compareAndSet(WAITING, CANCELLED)) {
        done.cancel(false);
        thread.interrupt(); // ends the sleep: the task never runs
        return true;
      }
      if (state.compareAndSet(RUNNING, CANCELLED)) {
        done.cancel(false); // as FutureTask: the running task goes on, its result is dropped
        if (mayInterruptIfRunning) {
          thread.interrupt();
        }
        return true;
      }
      return false;
    }

    @Override
    public boolean isCancelled() {
      return state.get() == CANCELLED;
    }

    @Override
    public boolean isDone() {
      return done.isDone();
    }

    @Override
    public @Nullable Object get() throws InterruptedException, ExecutionException {
      return done.get();
    }

    @Override
    public @Nullable Object get(long timeout, TimeUnit unit)
        throws InterruptedException, ExecutionException, TimeoutException {
      return done.get(timeout, unit);
    }
  }
}
