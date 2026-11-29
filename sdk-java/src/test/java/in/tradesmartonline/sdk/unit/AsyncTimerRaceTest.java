package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.call.Scheduler;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import in.tradesmartonline.sdk.params.RequestParams;
import in.tradesmartonline.sdk.support.FakeScheduler;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import in.tradesmartonline.sdk.support.Poll;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The async client's timer re-entry while the timer fires (docs/threads-and-cancellation.md): a
 * cancel or a {@code close()} that lands inside the timer's rate-limit try, or while the timer task
 * is already running, sends nothing; a call that is closed fails as closed ({@code not_sent} for an
 * order), and a cancelled one is cancelled with no outcome line. A timer that throws fails the call
 * instead of leaving it incomplete. Everything is on fake time: the limiter clock is the fake
 * scheduler's, and the hooks run on the timer's own thread at a known point.
 */
class AsyncTimerRaceTest {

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

  private static final String ID = "TEST123";
  private static final String TOKEN = "synthetic-token";
  private static final RequestParams READ = RequestParams.builder().stateChanging(false).build();
  private static final String ACK =
      "{\"stat\":\"Ok\",\"norenordno\":\"26111000000001\",\"request_time\":\"10:00:00 10-11-2026\"}";
  private static final Duration WAIT = Duration.ofSeconds(20);

  /** One order per second, and room to wait for it: the second order waits on a timer. */
  private static final ClientConfig ONE_PER_SECOND =
      ClientConfig.builder().orderRateLimitPerSecond(1).orderRateLimitMaxWait(5).build();

  private static final PlaceOrderParams ORDER =
      PlaceOrderParams.builder()
          .exchange(Exchange.NSE)
          .tradingsymbol("INFY-EQ")
          .quantity(1)
          .transactionType(TransactionType.BUY)
          .product(Product.CNC)
          .orderType(OrderType.LIMIT)
          .price("1500")
          .build();

  /**
   * The rate limiter's clock on fake time, with a hook: once armed, the {@code n}-th read runs an
   * action (each rate-limit try reads the clock once, under the limiter's lock).
   */
  private static final class HookClock extends Clock {
    private final FakeScheduler fake;
    private final AtomicInteger countdown = new AtomicInteger();
    private final AtomicReference<@Nullable Runnable> action = new AtomicReference<>();

    HookClock(FakeScheduler fake) {
      this.fake = fake;
    }

    void onRead(int n, Runnable then) {
      countdown.set(n);
      action.set(then);
    }

    @Override
    public Instant instant() {
      if (action.get() != null && countdown.decrementAndGet() == 0) {
        Runnable then = action.getAndSet(null);
        if (then != null) {
          then.run();
        }
      }
      return Instant.EPOCH.plusNanos(fake.nanoTime());
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      throw new UnsupportedOperationException();
    }
  }

  /**
   * The fake scheduler with a hook that runs, once, on the timer's thread just before the next
   * timer's own task: the timer is then already running (its {@code cancel(false)} still returns
   * true, as the real executor's {@code FutureTask} does).
   */
  private static final class BeforeRun implements Scheduler {
    private final Scheduler delegate;
    private final boolean cancelsRunningTasks;
    private final AtomicReference<@Nullable Runnable> before = new AtomicReference<>();

    BeforeRun(Scheduler delegate) {
      this(delegate, true);
    }

    /**
     * @param cancelsRunningTasks false for a timer whose {@code cancel} returns false once its task
     *     runs (a scheduler other than the JDK's): {@code wakeForClose} then cannot fail the call
     */
    BeforeRun(Scheduler delegate, boolean cancelsRunningTasks) {
      this.delegate = delegate;
      this.cancelsRunningTasks = cancelsRunningTasks;
    }

    void next(Runnable action) {
      before.set(action);
    }

    @Override
    public long nanoTime() {
      return delegate.nanoTime();
    }

    @Override
    public Future<?> schedule(Runnable task, long delayNanos) {
      AtomicBoolean started = new AtomicBoolean();
      Future<?> inner =
          delegate.schedule(
              () -> {
                started.set(true);
                Runnable action = before.getAndSet(null);
                if (action != null) {
                  action.run();
                }
                task.run();
              },
              delayNanos);
      if (cancelsRunningTasks) {
        return inner;
      }
      return new Future<Object>() {
        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
          return !started.get() && inner.cancel(mayInterruptIfRunning);
        }

        @Override
        public boolean isCancelled() {
          return inner.isCancelled();
        }

        @Override
        public boolean isDone() {
          return inner.isDone();
        }

        @Override
        public @Nullable Object get() throws InterruptedException, ExecutionException {
          return inner.get();
        }

        @Override
        public @Nullable Object get(long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, java.util.concurrent.TimeoutException {
          return inner.get(timeout, unit);
        }
      };
    }

    @Override
    public Future<?> scheduleWithFixedDelay(
        Runnable task, long initialDelayNanos, long delayNanos) {
      return delegate.scheduleWithFixedDelay(task, initialDelayNanos, delayNanos);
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

  /** A timer that refuses every task with an unexpected exception. */
  private static final class ThrowingTimer implements Scheduler {
    private final Scheduler delegate;

    ThrowingTimer(Scheduler delegate) {
      this.delegate = delegate;
    }

    @Override
    public long nanoTime() {
      return delegate.nanoTime();
    }

    @Override
    public Future<?> schedule(Runnable task, long delayNanos) {
      throw new IllegalStateException("synthetic timer failure");
    }

    @Override
    public Future<?> scheduleWithFixedDelay(
        Runnable task, long initialDelayNanos, long delayNanos) {
      throw new IllegalStateException("synthetic timer failure");
    }

    @Override
    public void execute(Runnable task) {
      throw new IllegalStateException("synthetic timer failure");
    }

    @Override
    public void shutdown() {}

    @Override
    public boolean await(Future<?> future, long timeoutNanos) throws InterruptedException {
      return delegate.await(future, timeoutNanos);
    }

    @Override
    public boolean join(Thread thread, long timeoutNanos) throws InterruptedException {
      return delegate.join(thread, timeoutNanos);
    }
  }

  private static AsyncTradeSmart client(
      Harness h, Clock limiterClock, Scheduler timer, ClientConfig config) {
    ClientCore.Wiring wiring =
        new ClientCore.Wiring(
                h.transport,
                h.wallClock,
                limiterClock,
                duration -> {
                  throw new AssertionError("the async client never sleeps");
                },
                h.orders.log(),
                h.transportLog.log(),
                h.root.log(),
                h.wiring().instrumentsLog())
            .withTimer(timer);
    return TestClients.async(
        ID, TradeSmart.Options.builder().accessToken(TOKEN).config(config).build(), wiring);
  }

  private static void awaitTimers(FakeScheduler fake, int count) throws InterruptedException {
    Poll.until(
        () -> fake.pendingTimers() == count,
        WAIT,
        () -> "expected " + count + " pending timer(s), found " + fake.pendingTimers());
  }

  private static Throwable failure(CompletableFuture<?> future) throws Exception {
    try {
      future.get(WAIT.toSeconds(), TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      assertThat(cause).isNotNull();
      return cause;
    }
    throw new AssertionError("the future completed normally");
  }

  /** Places the first order (it takes the second's slot) and clears what it left behind. */
  private static void firstOrder(Harness h, AsyncTradeSmart ts) throws Exception {
    ts.placeOrder(ORDER).get(WAIT.toSeconds(), TimeUnit.SECONDS);
    h.orders.clear();
    h.transport.clearRequests();
  }

  // ---------------------------------------------------------------- inside the timer's try

  /**
   * A cancel inside the timer's rate-limit try (the second try of the waiting order, on the timer's
   * thread): the try still takes the slot, but the call stops before building and sending.
   */
  @Test
  void aCancelInsideTheTimersRateLimitTrySendsNothing() throws Exception {
    FakeScheduler fake = fakeScheduler();
    HookClock clock = new HookClock(fake);
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok(ACK), InMemoryTransport.ok(ACK));
    AtomicReference<@Nullable CompletableFuture<?>> pending = new AtomicReference<>();
    try (AsyncTradeSmart ts = client(h, clock, fake.scheduler(), ONE_PER_SECOND)) {
      firstOrder(h, ts);
      int calls = h.transport.calls();
      // Read 1: the waiting order's first try (refused). Read 2: its try from the timer.
      clock.onRead(2, () -> pending.get().cancel(true));
      CompletableFuture<?> waiting = ts.placeOrder(ORDER);
      pending.set(waiting);
      awaitTimers(fake, 1);

      fake.advance(Duration.ofSeconds(1)); // the timer fires; the cancel lands inside its try

      assertThatThrownBy(() -> waiting.get(WAIT.toSeconds(), TimeUnit.SECONDS))
          .isInstanceOf(CancellationException.class);
      Thread.sleep(200); // a send after the cancellation would have happened by now
      assertThat(h.transport.calls()).as("never handed to the transport").isEqualTo(calls);
      assertThat(h.orders.lines()).isEmpty();
      assertThat(fake.pendingTimers()).isZero();

      // The slot the cancelled call took is spent; the next second's order is sent once.
      fake.advance(Duration.ofSeconds(1));
      ts.placeOrder(ORDER).get(WAIT.toSeconds(), TimeUnit.SECONDS);
      assertThat(h.transport.calls()).isEqualTo(calls + 1);
    }
  }

  /**
   * A {@code close()} inside the timer's rate-limit try: the order fails as closed, nothing is
   * sent, and its outcome line is {@code not_sent}.
   */
  @Test
  void aCloseInsideTheTimersRateLimitTryFailsAsClosedAndSendsNothing() throws Exception {
    FakeScheduler fake = fakeScheduler();
    HookClock clock = new HookClock(fake);
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok(ACK), InMemoryTransport.ok(ACK));
    AsyncTradeSmart ts = client(h, clock, fake.scheduler(), ONE_PER_SECOND);
    firstOrder(h, ts);
    int calls = h.transport.calls();
    clock.onRead(2, ts::close);
    CompletableFuture<?> waiting = ts.placeOrder(ORDER);
    awaitTimers(fake, 1);

    fake.advance(Duration.ofSeconds(1));

    assertThat(failure(waiting))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage("client is closed; create a new client");
    assertThat(h.transport.calls()).as("never handed to the transport").isEqualTo(calls);
    assertThat(h.outcomeLines()).containsExactly("PlaceOrder not_sent order_id=-");
    assertThat(fake.pendingTimers()).isZero();
  }

  // ---------------------------------------------------------------- while the timer task runs

  /**
   * {@code close()} while the order's timer is already running: {@code wakeForClose} cancels the
   * running timer (true, as on the real executor) and fails the call as closed; the timer still
   * runs, sees the closed flag and sends nothing.
   */
  @Test
  void aCloseWhileTheOrderTimerRunsFailsAsClosedAndSendsNothing() throws Exception {
    FakeScheduler fake = fakeScheduler();
    BeforeRun timer = new BeforeRun(fake.scheduler());
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok(ACK), InMemoryTransport.ok(ACK));
    AsyncTradeSmart ts = client(h, clockOf(fake), timer, ONE_PER_SECOND);
    firstOrder(h, ts);
    int calls = h.transport.calls();
    CompletableFuture<?> waiting = ts.placeOrder(ORDER);
    awaitTimers(fake, 1);
    timer.next(ts::close);

    fake.advance(Duration.ofSeconds(1));

    assertThat(failure(waiting))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage("client is closed; create a new client");
    Thread.sleep(200); // a send from the running timer would have happened by now
    assertThat(h.transport.calls()).as("never handed to the transport").isEqualTo(calls);
    assertThat(h.outcomeLines()).containsExactly("PlaceOrder not_sent order_id=-");
  }

  /**
   * As above, on a timer whose {@code cancel} returns false once its task runs: {@code close()}
   * cannot fail the call itself, so the running timer's own closed checks must (fire's, then the
   * one before the send). The order fails as closed and nothing is sent.
   */
  @Test
  void aCloseWhileATimerThatCannotBeCancelledRunsFailsAsClosedAndSendsNothing() throws Exception {
    FakeScheduler fake = fakeScheduler();
    BeforeRun timer = new BeforeRun(fake.scheduler(), false);
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok(ACK), InMemoryTransport.ok(ACK));
    AsyncTradeSmart ts = client(h, clockOf(fake), timer, ONE_PER_SECOND);
    firstOrder(h, ts);
    int calls = h.transport.calls();
    CompletableFuture<?> waiting = ts.placeOrder(ORDER);
    awaitTimers(fake, 1);
    timer.next(ts::close);

    fake.advance(Duration.ofSeconds(1));

    assertThat(failure(waiting))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage("client is closed; create a new client");
    Thread.sleep(200);
    assertThat(h.transport.calls()).as("never handed to the transport").isEqualTo(calls);
    assertThat(h.outcomeLines()).containsExactly("PlaceOrder not_sent order_id=-");
  }

  /** A cancel while the order's timer is already running: cancelled, nothing sent, no line. */
  @Test
  void aCancelWhileTheOrderTimerRunsSendsNothing() throws Exception {
    FakeScheduler fake = fakeScheduler();
    BeforeRun timer = new BeforeRun(fake.scheduler());
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok(ACK), InMemoryTransport.ok(ACK));
    try (AsyncTradeSmart ts = client(h, clockOf(fake), timer, ONE_PER_SECOND)) {
      firstOrder(h, ts);
      int calls = h.transport.calls();
      CompletableFuture<?> waiting = ts.placeOrder(ORDER);
      awaitTimers(fake, 1);
      timer.next(() -> waiting.cancel(true));

      fake.advance(Duration.ofSeconds(1));

      assertThat(waiting.isCancelled()).isTrue();
      Thread.sleep(200);
      assertThat(h.transport.calls()).isEqualTo(calls);
      assertThat(h.orders.lines()).isEmpty();
    }
  }

  /** {@code close()} while a read's back-off timer is already running: no retry, fails closed. */
  @Test
  void aCloseWhileTheBackOffTimerRunsSendsNoRetryAndFailsAsClosed() throws Exception {
    FakeScheduler fake = fakeScheduler();
    BeforeRun timer = new BeforeRun(fake.scheduler());
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.status(503, "busy"), InMemoryTransport.ok("{}"));
    AsyncTradeSmart ts = client(h, clockOf(fake), timer, ClientConfig.defaults());
    CompletableFuture<Object> read = ts.request("Limits", Map.of(), READ);
    awaitTimers(fake, 1); // the back-off
    timer.next(ts::close);

    fake.advance(Duration.ofSeconds(10));

    assertThat(failure(read))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage("client is closed; create a new client");
    Thread.sleep(200);
    assertThat(h.transport.calls()).as("no retry").isOne();
  }

  // ---------------------------------------------------------------- a timer that throws

  /** The order's timer throws on arming: the order fails (nothing sent, no line), never hangs. */
  @Test
  void aTimerThatThrowsFailsTheWaitingOrderAndSendsNothing() throws Exception {
    FakeScheduler fake = fakeScheduler();
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok(ACK), InMemoryTransport.ok(ACK));
    try (AsyncTradeSmart ts =
        client(h, clockOf(fake), new ThrowingTimer(fake.scheduler()), ONE_PER_SECOND)) {
      firstOrder(h, ts);
      int calls = h.transport.calls();

      assertThat(failure(ts.placeOrder(ORDER)))
          .isExactlyInstanceOf(IllegalStateException.class)
          .hasMessage("synthetic timer failure");
      assertThat(h.transport.calls()).isEqualTo(calls);
      assertThat(h.orders.lines()).isEmpty();
    }
  }

  /** The read's back-off timer throws on arming: the read fails, no retry, never hangs. */
  @Test
  void aTimerThatThrowsFailsTheReadInItsBackOff() throws Exception {
    FakeScheduler fake = fakeScheduler();
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.status(503, "busy"), InMemoryTransport.ok("{}"));
    try (AsyncTradeSmart ts =
        client(h, clockOf(fake), new ThrowingTimer(fake.scheduler()), ClientConfig.defaults())) {
      assertThat(failure(ts.request("Limits", Map.of(), READ)))
          .isExactlyInstanceOf(IllegalStateException.class)
          .hasMessage("synthetic timer failure");
      assertThat(h.transport.calls()).isOne();
    }
  }

  /** The limiter clock on fake time, without a hook. */
  private static Clock clockOf(FakeScheduler fake) {
    return new HookClock(fake);
  }
}
