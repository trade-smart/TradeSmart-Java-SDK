package in.tradesmartonline.sdk.impl.transport;

import in.tradesmartonline.sdk.impl.transport.FailureKinds.Phase;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The SDK's connection cap: {@code max_connections} permits in front of the JDK client, which has
 * no per-client limit of its own. Waiting for a permit is the pool wait of sdk-behaviour.md §3.3;
 * running out of time fails with the {@code pool_timeout} kind, which proves that nothing was sent.
 * Not API.
 *
 * <p>Waiters are served first come, first served. No lock is held while waiting or while a waiter
 * is handed its permit, so the waiting thread can be a virtual thread.
 */
public final class ConnectionPermits {

  /** One permit; {@link #release()} gives it back once (later calls do nothing). */
  public final class Permit {

    private final AtomicBoolean released = new AtomicBoolean();

    private Permit() {}

    /** Gives the permit back: to the longest waiter, else to the pool. Idempotent. */
    public void release() {
      if (released.compareAndSet(false, true)) {
        give();
      }
    }
  }

  private final ReentrantLock lock = new ReentrantLock();
  private final ArrayDeque<CompletableFuture<Permit>> waiters = new ArrayDeque<>();
  private int free;

  /**
   * Creates the permits.
   *
   * @param max how many requests may be in flight at once ({@code max_connections}, at least 1)
   */
  public ConnectionPermits(int max) {
    if (max < 1) {
      throw new IllegalArgumentException("max must be at least 1");
    }
    this.free = max;
  }

  /**
   * Waits up to {@code wait} for a permit.
   *
   * @param wait the pool-wait timeout
   * @return the permit
   * @throws InterruptedException when the thread is interrupted while waiting (no permit is taken)
   * @throws TransportFailure of kind {@code POOL_TIMEOUT} when no permit came in time
   */
  public Permit acquire(Duration wait) throws InterruptedException, TransportFailure {
    CompletableFuture<Permit> waiter;
    lock.lock();
    try {
      if (free > 0) {
        free--;
        return new Permit();
      }
      waiter = new CompletableFuture<>();
      waiters.add(waiter);
    } finally {
      lock.unlock();
    }
    try {
      return waiter.get(nanos(wait), TimeUnit.NANOSECONDS);
    } catch (TimeoutException e) {
      if (abandon(waiter)) {
        throw TransportFailure.of(e, Phase.POOL);
      }
      return waiter.join(); // granted at the last moment
    } catch (InterruptedException e) {
      if (!abandon(waiter)) {
        waiter.join().release(); // granted at the last moment: give it back
      }
      throw e;
    } catch (ExecutionException e) {
      throw new IllegalStateException("a permit waiter failed", e); // waiters never fail
    }
  }

  /**
   * Waits up to {@code wait} for a permit without blocking. The future fails with a {@link
   * TransportFailure} of kind {@code POOL_TIMEOUT} when no permit came in time; cancelling it stops
   * the wait. It may complete on the thread that released the permit or on a {@code timers} thread.
   *
   * @param wait the pool-wait timeout
   * @param timers runs the timeout
   * @return the permit's future
   * @throws RejectedExecutionException when {@code timers} is shut down (no permit is taken)
   */
  @SuppressWarnings("FutureReturnValueIgnored") // the whenComplete stage only cleans up
  public CompletableFuture<Permit> acquireAsync(Duration wait, ScheduledExecutorService timers) {
    CompletableFuture<Permit> waiter = new CompletableFuture<>();
    lock.lock();
    try {
      if (free > 0) {
        free--;
        waiter.complete(new Permit());
        return waiter;
      }
      waiters.add(waiter);
    } finally {
      lock.unlock();
    }
    ScheduledFuture<?> timeout;
    try {
      timeout =
          timers.schedule(
              () -> {
                waiter.completeExceptionally(
                    TransportFailure.of(new TimeoutException(), Phase.POOL));
              },
              nanos(wait),
              TimeUnit.NANOSECONDS);
    } catch (RejectedExecutionException e) {
      if (!abandon(waiter)) {
        waiter.join().release();
      }
      throw e;
    }
    // Cancelled or timed out: leave the queue. Granted: stop the timer.
    waiter.whenComplete(
        (permit, error) -> {
          timeout.cancel(false);
          if (error != null) {
            forget(waiter);
          }
        });
    return waiter;
  }

  /** Hands a released permit to the first waiter still waiting, else back to the pool. */
  private void give() {
    while (true) {
      CompletableFuture<Permit> next;
      lock.lock();
      try {
        next = waiters.poll();
        if (next == null) {
          free++;
          return;
        }
      } finally {
        lock.unlock();
      }
      // Completed outside the lock: the waiter's own continuation may run on this thread.
      if (next.complete(new Permit())) {
        return;
      }
      // That waiter timed out or was cancelled meanwhile: try the next one.
    }
  }

  /** Withdraws {@code waiter}; {@code false} when it was granted a permit first. */
  private boolean abandon(CompletableFuture<Permit> waiter) {
    boolean withdrawn = waiter.cancel(false);
    if (withdrawn) {
      forget(waiter);
    }
    return withdrawn;
  }

  @SuppressWarnings("UndefinedEquals") // CompletableFuture keeps Object's identity equals
  private void forget(CompletableFuture<Permit> waiter) {
    lock.lock();
    try {
      waiters.remove(waiter);
    } finally {
      lock.unlock();
    }
  }

  /** {@code wait} in nanoseconds, saturated (a very long wait does not overflow). */
  private static long nanos(Duration wait) {
    try {
      return Math.max(0, wait.toNanos());
    } catch (ArithmeticException e) {
      return Long.MAX_VALUE;
    }
  }
}
