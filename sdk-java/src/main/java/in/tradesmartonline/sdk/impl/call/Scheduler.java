package in.tradesmartonline.sdk.impl.call;

import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;

/**
 * The SDK's monotonic time and its timers: when something is due, the tasks that run then, and the
 * bounded waits measured on that time. One per stream engine ({@link #system}); tests replace it
 * with a scheduler whose time moves only when the test moves it, so a heartbeat, a back-off or a
 * close timeout never depends on how loaded the machine is. Not API.
 */
public interface Scheduler {

  /**
   * The monotonic time.
   *
   * @return nanoseconds from an arbitrary origin ({@link System#nanoTime()} for the real one)
   */
  long nanoTime();

  /**
   * Runs {@code task} once, {@code delayNanos} from now, on the scheduler's thread.
   *
   * @param task what to run
   * @param delayNanos the delay; zero or less runs it as soon as possible
   * @return the task's future ({@code cancel(false)} stops a task not yet started)
   * @throws RejectedExecutionException once the scheduler is shut down
   */
  Future<?> schedule(Runnable task, long delayNanos);

  /**
   * Runs {@code task} first after {@code initialDelayNanos}, then {@code delayNanos} after each run
   * ends, until cancelled or shut down; a run that throws ends the repetition.
   *
   * @param task what to run
   * @param initialDelayNanos the delay before the first run
   * @param delayNanos the delay between the end of one run and the start of the next
   * @return the repetition's future ({@code cancel(false)} stops it)
   * @throws RejectedExecutionException once the scheduler is shut down
   */
  Future<?> scheduleWithFixedDelay(Runnable task, long initialDelayNanos, long delayNanos);

  /**
   * Runs {@code task} as soon as possible on the scheduler's thread.
   *
   * @param task what to run
   * @throws RejectedExecutionException once the scheduler is shut down
   */
  void execute(Runnable task);

  /**
   * Stops: delayed tasks not yet due are dropped, nothing new is accepted, and the thread ends once
   * the tasks already due have run. The waits below still work.
   */
  void shutdown();

  /**
   * Waits up to {@code timeoutNanos} of this scheduler's time for {@code future}.
   *
   * @param future what to wait for
   * @param timeoutNanos the longest wait (zero or less: no wait)
   * @return whether it completed (normally or exceptionally)
   * @throws InterruptedException when the waiting thread is interrupted
   * @throws java.util.concurrent.CancellationException when it was cancelled
   */
  boolean await(Future<?> future, long timeoutNanos) throws InterruptedException;

  /**
   * Waits up to {@code timeoutNanos} of this scheduler's time for {@code thread} to end.
   *
   * @param thread a started thread
   * @param timeoutNanos the longest wait
   * @return whether it has ended
   * @throws InterruptedException when the waiting thread is interrupted
   */
  boolean join(Thread thread, long timeoutNanos) throws InterruptedException;

  /**
   * The real scheduler: {@link System#nanoTime()} and one daemon thread named {@code threadName} (a
   * {@link ScheduledThreadPoolExecutor}, cancelled tasks removed at once, delayed tasks dropped at
   * shutdown), started on the first task.
   *
   * @param threadName the thread's name
   * @return a new scheduler
   */
  static Scheduler system(String threadName) {
    return new SystemScheduler(threadName);
  }
}
