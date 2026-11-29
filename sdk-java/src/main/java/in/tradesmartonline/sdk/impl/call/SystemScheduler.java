package in.tradesmartonline.sdk.impl.call;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * {@link Scheduler#system}: {@link System#nanoTime()} and a one-thread scheduled executor. Its
 * daemon thread starts with the first task and ends after {@link #KEEP_ALIVE} with no task queued
 * (a delayed task keeps it), so a scheduler never shut down does not keep a thread for good.
 */
final class SystemScheduler implements Scheduler {

  /** How long the thread stays with no task queued. */
  static final Duration KEEP_ALIVE = Duration.ofSeconds(60);

  private final ScheduledThreadPoolExecutor executor;

  SystemScheduler(String threadName) {
    this(threadName, KEEP_ALIVE.toNanos());
  }

  /** As {@link #SystemScheduler(String)}, with the keep-alive in nanoseconds (tests). */
  SystemScheduler(String threadName, long keepAliveNanos) {
    this.executor =
        new ScheduledThreadPoolExecutor(
            1,
            runnable -> {
              Thread thread = new Thread(runnable, threadName);
              thread.setDaemon(true);
              return thread;
            });
    executor.setRemoveOnCancelPolicy(true);
    executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    executor.setKeepAliveTime(keepAliveNanos, TimeUnit.NANOSECONDS);
    executor.allowCoreThreadTimeOut(true);
  }

  @Override
  public long nanoTime() {
    return System.nanoTime();
  }

  @Override
  public Future<?> schedule(Runnable task, long delayNanos) {
    return executor.schedule(task, delayNanos, TimeUnit.NANOSECONDS);
  }

  @Override
  public Future<?> scheduleWithFixedDelay(Runnable task, long initialDelayNanos, long delayNanos) {
    return executor.scheduleWithFixedDelay(
        task, initialDelayNanos, delayNanos, TimeUnit.NANOSECONDS);
  }

  @Override
  public void execute(Runnable task) {
    executor.execute(task);
  }

  @Override
  public void shutdown() {
    executor.shutdown();
  }

  @Override
  public boolean await(Future<?> future, long timeoutNanos) throws InterruptedException {
    try {
      future.get(Math.max(0, timeoutNanos), TimeUnit.NANOSECONDS);
      return true;
    } catch (TimeoutException e) {
      return false;
    } catch (ExecutionException e) {
      return true; // completed exceptionally: the caller reads the failure where it needs it
    }
  }

  @Override
  public boolean join(Thread thread, long timeoutNanos) throws InterruptedException {
    thread.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(timeoutNanos)));
    return !thread.isAlive();
  }
}
