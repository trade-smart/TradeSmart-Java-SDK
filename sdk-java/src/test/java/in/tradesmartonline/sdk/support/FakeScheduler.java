package in.tradesmartonline.sdk.support;

import in.tradesmartonline.sdk.impl.call.Scheduler;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Fake time for the SDK's {@link Scheduler}: a clock that stands still until the test calls {@link
 * #advance}, and the timers that come due as it moves. Tasks run on one real daemon thread ({@code
 * fake-scheduler}), one at a time, as the real scheduler's single thread runs them: a task due now
 * ({@code execute}, a zero delay) runs at once, a delayed one only once {@link #advance} reaches
 * its instant. {@link #advance} runs the due tasks in time order and waits for each (and whatever
 * it queued) before moving on, so the test sees the state after them.
 *
 * <p>{@link #supplier()} hands out one {@link Scheduler} per engine, sharing this clock and thread:
 * shutting one down (the engine's end) drops its own delayed tasks only. The bounded waits ({@link
 * Scheduler#await}, {@link Scheduler#join}) end when their thing completes or this clock passes
 * their deadline.
 *
 * <p>Everything else stays real (sockets, the WebSocket's threads, the callback threads): after
 * {@link #advance} a test still waits, with a condition poll, for what a timer set off over the
 * network.
 */
public final class FakeScheduler {

  /** How long the test thread waits in real time for the task thread to go idle. */
  private static final long IDLE_LIMIT_NANOS = TimeUnit.SECONDS.toNanos(60);

  private final Object lock = new Object();
  private final PriorityQueue<Task> delayed = new PriorityQueue<>();
  private final ArrayDeque<Task> ready = new ArrayDeque<>();
  private final Thread thread;

  // Guarded by lock.
  private long now = TimeUnit.DAYS.toNanos(1); // arbitrary; positive, far from overflow
  private long sequence;
  private int armed; // delayed tasks ever scheduled (repetitions not counted again)
  private boolean running;
  private final List<Handle> handles = new ArrayList<>();

  /** The first bounded wait that gave up after {@link #REAL_WAIT_LIMIT_NANOS}, if any. */
  private @Nullable AssertionError failure;

  /**
   * How long a bounded wait ({@link Scheduler#await}, {@link Scheduler#join}) may wait in real time
   * for this clock to reach its deadline before it fails: a test that forgot to move the clock, or
   * code that waits where it should not, fails the build instead of hanging it.
   */
  private static final long REAL_WAIT_LIMIT_NANOS = TimeUnit.SECONDS.toNanos(60);

  /** The threads in a bounded wait on this clock, by kind ({@code "await"}, {@code "join"}). */
  private final java.util.Map<Thread, String> waiters =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** A fake clock at an arbitrary instant, with its task thread started. */
  public FakeScheduler() {
    thread = new Thread(this::work, "fake-scheduler");
    thread.setDaemon(true);
    thread.start();
  }

  /**
   * Stops the task thread (for a test's tear-down). Throws the failure of a bounded wait that gave
   * up after 60 s of real time, if one did (it may have been thrown on an SDK thread no test sees).
   */
  public void close() throws InterruptedException {
    thread.interrupt();
    thread.join(TimeUnit.SECONDS.toMillis(10));
    AssertionError error;
    synchronized (lock) {
      error = failure;
    }
    if (error != null) {
      throw error;
    }
  }

  /** The delayed tasks still waiting, as milliseconds from now (the lock is held). */
  private String pendingDescription() {
    List<Long> out = new ArrayList<>();
    for (Task task : delayed) {
      if (!task.isCancelled()) {
        out.add(TimeUnit.NANOSECONDS.toMillis(task.due - now));
      }
    }
    out.sort(null);
    return out.toString();
  }

  /** {@return a factory of schedulers on this fake time, for {@code StreamEngine.Seams}} */
  public Supplier<Scheduler> supplier() {
    return this::scheduler;
  }

  /** {@return a new scheduler on this fake time (its own shutdown)} */
  public Scheduler scheduler() {
    Handle handle = new Handle();
    synchronized (lock) {
      handles.add(handle);
    }
    return handle;
  }

  /** {@return the fake time, nanoseconds} */
  public long nanoTime() {
    synchronized (lock) {
      return now;
    }
  }

  /** {@return the fake time passed since {@code start} (an earlier {@link #nanoTime()})} */
  public Duration since(long start) {
    return Duration.ofNanos(nanoTime() - start);
  }

  /** {@return how many delayed tasks wait for the clock (not cancelled, not dropped)} */
  public int pendingTimers() {
    synchronized (lock) {
      int count = 0;
      for (Task task : delayed) {
        if (!task.isCancelled()) {
          count++;
        }
      }
      return count;
    }
  }

  /**
   * {@return how many delayed tasks were ever scheduled on this clock} A test that knows the order
   * in which the code under test arms its timers waits for the count before moving the clock.
   */
  public int timersArmed() {
    synchronized (lock) {
      return armed;
    }
  }

  /**
   * {@return whether a delayed task (not cancelled) is due within {@code window} from now} A test
   * waits for this before advancing past a timer that another thread arms (the reconnect back-off
   * is armed just after the state turns RECONNECTING): advancing first would leave the timer
   * behind.
   */
  public boolean hasTimerWithin(Duration window) {
    synchronized (lock) {
      long limit = now + window.toNanos();
      for (Task task : delayed) {
        if (!task.isCancelled() && task.due <= limit) {
          return true;
        }
      }
      return false;
    }
  }

  /** {@return whether every scheduler handed out so far was shut down (each engine ended)} */
  public boolean allShutDown() {
    synchronized (lock) {
      for (Handle handle : handles) {
        if (!handle.shutDown) {
          return false;
        }
      }
      return true;
    }
  }

  /**
   * Waits (real time) until some thread is in a bounded wait of {@code kind} on this clock: {@code
   * "await"} (a future, {@link Scheduler#await}) or {@code "join"} (a thread, {@link
   * Scheduler#join}). Only then is moving the clock past its deadline a real timeout: what it waits
   * for was given the chance to finish first.
   */
  public void awaitWaiter(String kind, Duration limit) throws InterruptedException {
    Poll.until(
        () -> waiters.containsValue(kind),
        limit,
        () -> "no thread entered a fake-time " + kind + " within " + limit);
  }

  /**
   * Moves the clock forward by {@code amount}: every task that comes due runs, in time order, the
   * clock standing at its instant while it (and the tasks it queued for now) runs.
   */
  public void advance(Duration amount) throws InterruptedException {
    long target;
    synchronized (lock) {
      target = now + amount.toNanos();
    }
    while (true) {
      awaitIdle();
      synchronized (lock) {
        Task next = nextDue(target);
        if (next == null) {
          now = Math.max(now, target);
          lock.notifyAll(); // the bounded waits read the clock
          break;
        }
        now = Math.max(now, next.due);
        ready.add(next);
        lock.notifyAll();
      }
    }
    awaitIdle();
  }

  private @Nullable Task nextDue(long target) {
    while (true) {
      Task head = delayed.peek();
      if (head == null || head.due > target) {
        return null;
      }
      delayed.poll();
      if (!head.isCancelled()) {
        return head;
      }
    }
  }

  /** Waits (real time) until no task is queued or running. */
  private void awaitIdle() throws InterruptedException {
    long deadline = System.nanoTime() + IDLE_LIMIT_NANOS;
    synchronized (lock) {
      while (running || !ready.isEmpty()) {
        long left = deadline - System.nanoTime();
        if (left <= 0) {
          throw new AssertionError("a fake-scheduler task did not finish within 60 s");
        }
        TimeUnit.NANOSECONDS.timedWait(lock, Math.min(left, TimeUnit.MILLISECONDS.toNanos(50)));
      }
    }
  }

  private void work() {
    while (true) {
      Task task;
      synchronized (lock) {
        while (ready.isEmpty()) {
          try {
            lock.wait();
          } catch (InterruptedException e) {
            return;
          }
        }
        task = ready.poll();
        running = true;
      }
      try {
        task.run();
      } finally {
        synchronized (lock) {
          running = false;
          lock.notifyAll();
        }
      }
    }
  }

  /** One scheduled task: once, or repeated with a fixed delay. */
  private final class Task implements Future<Object>, Comparable<Task> {
    final Handle owner;
    final Runnable body;
    final long period; // 0: once
    long due; // guarded by lock
    final long order;
    private volatile boolean cancelled;
    private volatile boolean done;
    private volatile @Nullable Throwable failure;

    Task(Handle owner, Runnable body, long due, long period) {
      this.owner = owner;
      this.body = body;
      this.due = due;
      this.period = period;
      this.order = sequence++;
    }

    void run() {
      if (cancelled) {
        return;
      }
      try {
        body.run();
      } catch (RuntimeException | Error e) {
        failure = e; // as a scheduled executor: kept in the future, the repetition ends
        finish();
        return;
      }
      if (period == 0) {
        finish();
        return;
      }
      synchronized (lock) {
        if (!cancelled && !owner.shutDown) {
          due = now + period;
          delayed.add(this);
        }
      }
    }

    private void finish() {
      synchronized (lock) {
        done = true;
        lock.notifyAll();
      }
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
      synchronized (lock) {
        if (done || cancelled) {
          return false;
        }
        cancelled = true;
        delayed.remove(this);
        ready.remove(this);
        lock.notifyAll();
        return true;
      }
    }

    @Override
    public boolean isCancelled() {
      return cancelled;
    }

    @Override
    public boolean isDone() {
      return done || cancelled;
    }

    @Override
    public @Nullable Object get() throws InterruptedException, ExecutionException {
      synchronized (lock) {
        while (!isDone()) {
          lock.wait();
        }
      }
      return result();
    }

    @Override
    public @Nullable Object get(long timeout, TimeUnit unit)
        throws InterruptedException, ExecutionException, TimeoutException {
      long deadline = System.nanoTime() + unit.toNanos(timeout);
      synchronized (lock) {
        while (!isDone()) {
          long left = deadline - System.nanoTime();
          if (left <= 0) {
            throw new TimeoutException();
          }
          TimeUnit.NANOSECONDS.timedWait(lock, left);
        }
      }
      return result();
    }

    private @Nullable Object result() throws ExecutionException {
      if (cancelled) {
        throw new CancellationException();
      }
      Throwable error = failure;
      if (error != null) {
        throw new ExecutionException(error);
      }
      return null;
    }

    @Override
    public int compareTo(Task other) {
      int byTime = Long.compare(due, other.due);
      return byTime != 0 ? byTime : Long.compare(order, other.order);
    }
  }

  /** The scheduler one engine gets. */
  private final class Handle implements Scheduler {
    volatile boolean shutDown; // written under lock

    @Override
    public long nanoTime() {
      return FakeScheduler.this.nanoTime();
    }

    @Override
    public Future<?> schedule(Runnable task, long delayNanos) {
      return add(task, delayNanos, 0);
    }

    @Override
    public Future<?> scheduleWithFixedDelay(
        Runnable task, long initialDelayNanos, long delayNanos) {
      if (delayNanos <= 0) {
        throw new IllegalArgumentException("delay must be positive");
      }
      return add(task, initialDelayNanos, delayNanos);
    }

    @Override
    public void execute(Runnable task) {
      add(task, 0, 0);
    }

    private Task add(Runnable body, long delayNanos, long period) {
      synchronized (lock) {
        if (shutDown) {
          throw new RejectedExecutionException("fake scheduler shut down");
        }
        Task task = new Task(this, body, now + Math.max(0, delayNanos), period);
        if (delayNanos <= 0) {
          ready.add(task);
          lock.notifyAll();
        } else {
          delayed.add(task);
          armed++;
        }
        return task;
      }
    }

    @Override
    public void shutdown() {
      synchronized (lock) {
        shutDown = true;
        // As the real scheduler: delayed tasks not yet due are dropped; tasks due now still run.
        for (Task task : new ArrayList<>(delayed)) {
          if (task.owner == this) {
            delayed.remove(task);
            task.cancelled = true;
          }
        }
        lock.notifyAll();
      }
    }

    @Override
    public boolean await(Future<?> future, long timeoutNanos) throws InterruptedException {
      long deadline = nanoTime() + timeoutNanos;
      long realLimit = System.nanoTime() + REAL_WAIT_LIMIT_NANOS;
      if (!future.isDone()) {
        waiters.put(Thread.currentThread(), "await");
      }
      try {
        return awaitUntil(future, deadline, realLimit);
      } finally {
        waiters.remove(Thread.currentThread());
      }
    }

    private boolean awaitUntil(Future<?> future, long deadline, long realLimit)
        throws InterruptedException {
      while (true) {
        if (future.isDone()) {
          try {
            future.get();
          } catch (ExecutionException e) {
            // completed exceptionally
          }
          return true;
        }
        if (!waitBefore(deadline, realLimit, "await")) {
          return future.isDone();
        }
      }
    }

    @Override
    public boolean join(Thread thread, long timeoutNanos) throws InterruptedException {
      long deadline = nanoTime() + timeoutNanos;
      long realLimit = System.nanoTime() + REAL_WAIT_LIMIT_NANOS;
      waiters.put(Thread.currentThread(), "join");
      try {
        while (thread.isAlive()) {
          if (!waitBefore(deadline, realLimit, "join")) {
            return !thread.isAlive();
          }
        }
        return true;
      } finally {
        waiters.remove(Thread.currentThread());
      }
    }

    /**
     * Waits a little real time; {@code false} once the fake clock reached {@code deadline}. After
     * {@code realLimit} (60 s of real time) it fails instead of hanging the build: the test never
     * moved the clock that far (the failure is kept and thrown again by {@link
     * FakeScheduler#close()}).
     */
    private boolean waitBefore(long deadline, long realLimit, String kind)
        throws InterruptedException {
      synchronized (lock) {
        if (now >= deadline) {
          return false;
        }
        if (System.nanoTime() - realLimit > 0) {
          AssertionError error =
              new AssertionError(
                  "a fake-time "
                      + kind
                      + " waited 60 s of real time for the clock to move "
                      + TimeUnit.NANOSECONDS.toMillis(deadline - now)
                      + " ms further; pending timers (ms from now): "
                      + pendingDescription());
          if (failure == null) {
            failure = error;
          }
          throw error;
        }
        lock.wait(5);
      }
      return true;
    }
  }
}
