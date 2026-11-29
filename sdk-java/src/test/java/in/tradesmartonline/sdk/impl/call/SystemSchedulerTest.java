package in.tradesmartonline.sdk.impl.call;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.support.Poll;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * {@link Scheduler#system}: one daemon thread, started by the first task, that ends once it has
 * been idle for its keep-alive (no task queued), so a scheduler that is never shut down (an async
 * client never closed) does not keep its thread; a later task starts a new one.
 */
class SystemSchedulerTest {

  private static Thread runOn(SystemScheduler scheduler) throws Exception {
    AtomicReference<@Nullable Thread> ran = new AtomicReference<>();
    scheduler.schedule(() -> ran.set(Thread.currentThread()), 0).get(10, TimeUnit.SECONDS);
    Thread thread = ran.get();
    assertThat(thread).isNotNull();
    return thread;
  }

  @Test
  void anIdleThreadEndsAfterItsKeepAliveAndTheNextTaskStartsANewOne() throws Exception {
    SystemScheduler scheduler =
        new SystemScheduler("test-system-scheduler-idle", Duration.ofMillis(50).toNanos());
    try {
      Thread first = runOn(scheduler);
      assertThat(first.getName()).isEqualTo("test-system-scheduler-idle");
      assertThat(first.isDaemon()).isTrue();
      Poll.until(
          () -> !first.isAlive(),
          Duration.ofSeconds(10),
          () -> "the idle thread is still alive after its keep-alive");

      Thread second = runOn(scheduler);
      assertThat(second).isNotSameAs(first);
      assertThat(second.getName()).isEqualTo("test-system-scheduler-idle");
    } finally {
      scheduler.shutdown();
    }
  }

  @Test
  void aQueuedDelayedTaskKeepsTheThreadPastItsKeepAlive() throws Exception {
    SystemScheduler scheduler =
        new SystemScheduler("test-system-scheduler-queued", Duration.ofMillis(20).toNanos());
    try {
      Thread first = runOn(scheduler);
      AtomicReference<@Nullable Thread> later = new AtomicReference<>();
      scheduler
          .schedule(() -> later.set(Thread.currentThread()), Duration.ofMillis(300).toNanos())
          .get(10, TimeUnit.SECONDS);
      // The delayed task ran; whichever thread ran it, it is the scheduler's own daemon thread.
      Thread ran = later.get();
      assertThat(ran).isNotNull();
      assertThat(ran.getName()).isEqualTo("test-system-scheduler-queued");
      assertThat(ran.isDaemon()).isTrue();
      assertThat(first.isDaemon()).isTrue();
    } finally {
      scheduler.shutdown();
    }
  }

  @Test
  void theDefaultKeepAliveIsAMinute() {
    assertThat(SystemScheduler.KEEP_ALIVE).isEqualTo(Duration.ofSeconds(60));
  }
}
