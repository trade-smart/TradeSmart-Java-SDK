package in.tradesmartonline.sdk.impl.stream;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.impl.call.Scheduler;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.stream.StreamState;
import in.tradesmartonline.sdk.support.FakeScheduler;
import in.tradesmartonline.sdk.support.MutableClock;
import in.tradesmartonline.sdk.support.Poll;
import in.tradesmartonline.sdk.support.TestWebSocketServer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The heartbeat's ticks on fake time (sdk-behaviour.md §9.5): an {@code Error} in one tick does not
 * end the ticks (one WARNING), a {@code VirtualMachineError} other than {@code StackOverflowError}
 * passes through and ends them, and every connect restarts ticks that ended. In this package to
 * reach {@link Heartbeat}.
 */
class HeartbeatTest {

  /** Every fake clock of the test, closed after it (a bounded-wait failure is rethrown there). */
  private final List<FakeScheduler> fakes = new ArrayList<>();

  private FakeScheduler fakeScheduler() {
    FakeScheduler fake = new FakeScheduler();
    fakes.add(fake);
    return fake;
  }

  @AfterEach
  void closeFakeSchedulers() throws InterruptedException {
    for (FakeScheduler fake : fakes) {
      fake.close();
    }
  }

  private static final Duration INTERVAL = Duration.ofSeconds(1);
  private static final Duration WAIT = Duration.ofSeconds(20);

  private final CapturedLog log = CapturedLog.create("tradesmart.stream");

  @Test
  void heartbeatSurvivesAnErrorInTick() throws Exception {
    FakeScheduler fake = fakeScheduler();
    AtomicInteger ticks = new AtomicInteger();
    Heartbeat heartbeat =
        new Heartbeat(
            fake.scheduler(),
            1.0,
            () -> {
              if (ticks.incrementAndGet() <= 2) {
                throw new StackOverflowError("synthetic");
              }
            },
            log.log());
    heartbeat.start();

    fake.advance(INTERVAL);
    assertThat(ticks).hasValue(1);
    fake.advance(INTERVAL);
    assertThat(ticks).as("the next tick still runs").hasValue(2);
    fake.advance(INTERVAL);
    assertThat(ticks).hasValue(3);
    // One WARNING for the stream's life, naming only the type.
    assertThat(log.messages("WARN"))
        .containsExactly("stream heartbeat tick failed: StackOverflowError; still sending");
    heartbeat.stop();
  }

  @Test
  void aVirtualMachineErrorEndsTheTicksAndStartBeginsThemAgain() throws Exception {
    FakeScheduler fake = fakeScheduler();
    AtomicInteger ticks = new AtomicInteger();
    Heartbeat heartbeat =
        new Heartbeat(
            fake.scheduler(),
            1.0,
            () -> {
              if (ticks.incrementAndGet() == 1) {
                throw new OutOfMemoryError("synthetic");
              }
            },
            log.log());
    heartbeat.start();

    fake.advance(INTERVAL);
    fake.advance(INTERVAL);
    assertThat(ticks).as("the error passed through: the ticks ended").hasValue(1);
    assertThat(log.messages("ERROR"))
        .containsExactly("stream heartbeat tick failed: OutOfMemoryError");

    heartbeat.start(); // what a (re)connect does
    fake.advance(INTERVAL);
    assertThat(ticks).hasValue(2);
    heartbeat.stop();
  }

  @Test
  void startWhileTickingIsANoOp() throws Exception {
    FakeScheduler fake = fakeScheduler();
    AtomicInteger ticks = new AtomicInteger();
    Heartbeat heartbeat = new Heartbeat(fake.scheduler(), 1.0, ticks::incrementAndGet, log.log());
    heartbeat.start();
    heartbeat.start();
    fake.advance(INTERVAL);
    assertThat(ticks).as("one tick per interval, not two").hasValue(1);
    heartbeat.stop();
    fake.advance(INTERVAL);
    assertThat(ticks).hasValue(1);
  }

  /**
   * The engine restarts the heartbeat on every connect: here the first connection's ticks end (an
   * error escapes them), the connection goes silent (no {@code h}, so no {@code hk}) and is
   * replaced, and the new connection gets its heartbeat again.
   */
  @Test
  void afterAReconnectTheHeartbeatIsRescheduled() throws Exception {
    FakeScheduler fake = fakeScheduler();
    AtomicBoolean failNextTick = new AtomicBoolean(true);
    try (TestWebSocketServer server = TestWebSocketServer.start()) {
      server.onText(TestWebSocketServer.autoAck());
      ClientConfig config =
          ClientConfig.builder()
              .wsUrl(server.url())
              .wsAuthTimeout(15.0)
              .heartbeatInterval(0.25)
              .reconnectBackoffBase(0.01)
              .reconnectBackoffCap(0.02)
              .build();
      StreamEngine.Seams seams =
          new StreamEngine.Seams(log.log(), () -> 1.0, new MutableClock())
              .withScheduler(() -> new FirstTickFails(fake.scheduler(), failNextTick));
      StreamEngine engine =
          new StreamEngine(
              StreamEngine.Credentials.of("TEST1", "tok-SECRET-0123456789"),
              config,
              event -> {},
              seams);
      try {
        engine.connect().get(WAIT.toSeconds(), TimeUnit.SECONDS);
        fake.advance(Duration.ofMillis(250)); // the first tick fails: the ticks end
        assertThat(server.peer(0).textsOfType("h")).isEmpty();
        fake.advance(Duration.ofMillis(250)); // silent for 2 x 0.25 s: reconnect
        await(() -> fake.hasTimerWithin(Duration.ofMillis(20)), "the reconnect timer");
        fake.advance(Duration.ofMillis(20));
        await(() -> engine.reconnectCount() >= 1, "the reconnect");
        assertThat(engine.state()).isEqualTo(StreamState.CONNECTED);

        fake.advance(Duration.ofMillis(250));
        assertThat(server.peer(1).awaitTexts(2)).contains("{\"t\":\"h\"}");
      } finally {
        engine.close().get(WAIT.toSeconds(), TimeUnit.SECONDS);
      }
    }
  }

  private static void await(BooleanSupplier condition, String what) throws InterruptedException {
    Poll.until(condition, WAIT, () -> "timed out waiting for " + what);
  }

  /** A scheduler whose next repetition's first run throws: the error escapes the ticks. */
  private static final class FirstTickFails implements Scheduler {
    private final Scheduler delegate;
    private final AtomicBoolean failNext;

    FirstTickFails(Scheduler delegate, AtomicBoolean failNext) {
      this.delegate = delegate;
      this.failNext = failNext;
    }

    @Override
    public long nanoTime() {
      return delegate.nanoTime();
    }

    @Override
    public Future<?> schedule(Runnable task, long delayNanos) {
      return delegate.schedule(task, delayNanos);
    }

    @Override
    public Future<?> scheduleWithFixedDelay(
        Runnable task, long initialDelayNanos, long delayNanos) {
      return delegate.scheduleWithFixedDelay(
          () -> {
            if (failNext.compareAndSet(true, false)) {
              throw new OutOfMemoryError("synthetic");
            }
            task.run();
          },
          initialDelayNanos,
          delayNanos);
    }

    @Override
    public void execute(Runnable task) {
      delegate.execute(task);
    }

    @Override
    public void shutdown() {
      delegate.shutdown();
    }

    @Override
    public boolean await(Future<?> future, long timeoutNanos) throws InterruptedException {
      return delegate.await(future, timeoutNanos);
    }

    @Override
    public boolean join(Thread thread, long timeoutNanos) throws InterruptedException {
      return delegate.join(thread, timeoutNanos);
    }
  }
}
