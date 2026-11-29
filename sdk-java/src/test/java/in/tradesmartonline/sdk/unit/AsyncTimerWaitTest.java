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
import in.tradesmartonline.sdk.impl.call.Sleeper;
import in.tradesmartonline.sdk.impl.transport.PreparedRequest;
import in.tradesmartonline.sdk.impl.transport.RawResponse;
import in.tradesmartonline.sdk.impl.transport.Transport;
import in.tradesmartonline.sdk.models.Quote;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import in.tradesmartonline.sdk.params.RequestParams;
import in.tradesmartonline.sdk.support.FakeScheduler;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import in.tradesmartonline.sdk.support.Poll;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

/**
 * The async client's waits are timers, not threads (docs/threads-and-cancellation.md): a call that
 * waits for the rate limiter, or for its retry back-off, holds no thread while it waits, and is
 * re-entered from the timer. Everything runs on fake time: the rate limiter's clock is the fake
 * scheduler's, so the test, not the machine's speed, moves time. Cancelling or closing during such
 * a wait sends nothing. Isolated: the thread count looks at every live thread.
 */
@Isolated
class AsyncTimerWaitTest {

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
  private static final Path FIXTURES = Path.of("..", "specifications", "test-fixtures");
  private static final RequestParams READ = RequestParams.builder().stateChanging(false).build();
  private static final String ACK =
      "{\"stat\":\"Ok\",\"norenordno\":\"26111000000001\",\"request_time\":\"10:00:00 10-11-2026\"}";
  private static final Duration WAIT = Duration.ofSeconds(20);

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

  /** A {@link Clock} on the fake scheduler's time: the rate limiter and the timers agree. */
  private static Clock clockOf(FakeScheduler fake) {
    return new Clock() {
      @Override
      public Instant instant() {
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
    };
  }

  /**
   * A sleeper that waits on a real thread until the fake time has moved past its end: what a
   * thread-per-wait implementation would do. The timer-based async client never calls it.
   */
  private static Sleeper parkingSleeper(FakeScheduler fake, AtomicInteger sleeps) {
    return duration -> {
      sleeps.incrementAndGet();
      long end = fake.nanoTime() + duration.toNanos();
      while (fake.nanoTime() < end) {
        Thread.sleep(1);
      }
    };
  }

  private static ClientCore.Wiring fakeTimeWiring(Harness h, Transport transport, FakeScheduler f) {
    return fakeTimeWiring(h, transport, f, new AtomicInteger());
  }

  private static ClientCore.Wiring fakeTimeWiring(
      Harness h, Transport transport, FakeScheduler f, AtomicInteger sleeps) {
    return new ClientCore.Wiring(
            transport,
            h.wallClock,
            clockOf(f),
            parkingSleeper(f, sleeps),
            h.orders.log(),
            h.transportLog.log(),
            h.root.log(),
            h.wiring().instrumentsLog())
        .withTimer(f.scheduler());
  }

  private static AsyncTradeSmart client(ClientCore.Wiring wiring, ClientConfig config) {
    return TestClients.async(
        ID, TradeSmart.Options.builder().accessToken(TOKEN).config(config).build(), wiring);
  }

  /** Waits (real time) until the call arms its timer: it then waits on fake time, on no thread. */
  private static void awaitTimers(FakeScheduler fake, int count) throws InterruptedException {
    Poll.until(
        () -> fake.pendingTimers() == count,
        WAIT,
        () -> "expected " + count + " pending timer(s), found " + fake.pendingTimers());
  }

  // ---------------------------------------------------------------- R1: no thread per wait

  /**
   * 2,000 {@code quote()} calls against the quotes limits (100 per second, 1,000 per minute): 1,900
   * of them must wait, for up to about 70 s, and every call completes, no sooner than the
   * per-minute window allows. They wait on timers, not threads:
   *
   * <ul>
   *   <li>with the fake time frozen just after the burst, every call not done yet is a pending
   *       timer, and fewer than 50 live platform threads (ThreadMXBean: their stacks) are waiting
   *       for a call: none is inside a sleep (a thread-per-wait design shows about 1,900 there);
   *   <li>the sleeper is never called;
   *   <li>the burst adds fewer than 500 live platform threads (the peak, against the count before).
   *       This bound is loose on purpose: the cached pool grows by how many calls run at once, not
   *       by how many wait, and on a saturated CPU it grew by 53 once. A thread per waiting call
   *       adds about 1,900.
   * </ul>
   *
   * <p>A warm-up round of 300 calls runs first and is not counted: a cold JVM (class loading, the
   * interpreter) makes the first calls slow.
   */
  @Test
  void asyncRateLimitWaitDoesNotParkAThread() throws Exception {
    FakeScheduler fake = fakeScheduler();
    Harness h = new Harness();
    String body =
        Files.readString(FIXTURES.resolve("get_quotes_success.json"), StandardCharsets.UTF_8);
    InlineTransport transport = new InlineTransport(body);
    ThreadMXBean threads = ManagementFactory.getThreadMXBean();
    AtomicInteger sleeps = new AtomicInteger();
    try (AsyncTradeSmart ts =
        client(fakeTimeWiring(h, transport, fake, sleeps), ClientConfig.defaults())) {
      runToTheEnd(fake, quotes(ts, 300));
      long start = fake.nanoTime();
      int before = threads.getThreadCount();
      threads.resetPeakThreadCount();
      List<CompletableFuture<Quote>> calls = quotes(ts, 2000);

      // Frozen time: each call is done (its slot was free) or waits. Waiting means a timer.
      Poll.until(
          () -> done(calls) + fake.pendingTimers() == 2000,
          WAIT,
          () ->
              "done "
                  + done(calls)
                  + ", timers "
                  + fake.pendingTimers()
                  + ", threads waiting in the sleeper "
                  + threadsInTheSleeper(threads));
      assertThat(fake.pendingTimers()).as("waiting calls").isGreaterThanOrEqualTo(1000);
      assertThat(threadsInTheSleeper(threads)).as("threads waiting for a call").isLessThan(50);

      runToTheEnd(fake, calls);
      int peak = threads.getPeakThreadCount();
      for (CompletableFuture<Quote> call : calls) {
        assertThat(call.get(1, TimeUnit.SECONDS)).isNotNull();
      }
      assertThat(sleeps).as("sleeper calls").hasValue(0);
      assertThat(peak - before)
          .as("live platform threads added (before %d, peak %d)", before, peak)
          .isLessThan(500);
      assertThat(transport.sends()).isEqualTo(2300);
      // 1,000 per rolling minute: the second thousand cannot start before 60 s of fake time.
      assertThat(fake.since(start)).isGreaterThanOrEqualTo(Duration.ofSeconds(60));
    }
  }

  /** The live threads whose stack is inside {@link #parkingSleeper}: threads waiting for a call. */
  private static long threadsInTheSleeper(ThreadMXBean threads) {
    long count = 0;
    for (ThreadInfo info : threads.dumpAllThreads(false, false)) {
      for (StackTraceElement frame : info.getStackTrace()) {
        if (frame.getClassName().equals(AsyncTimerWaitTest.class.getName())
            && frame.getMethodName().startsWith("lambda$parkingSleeper")) {
          count++;
          break;
        }
      }
    }
    return count;
  }

  private static List<CompletableFuture<Quote>> quotes(AsyncTradeSmart ts, int count) {
    List<CompletableFuture<Quote>> calls = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      calls.add(ts.quote(Exchange.NSE, "11536"));
    }
    return calls;
  }

  /** Moves the fake time a second at a time until every call is done (at most 120 s real). */
  private static void runToTheEnd(FakeScheduler fake, List<? extends CompletableFuture<?>> calls)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
    while (!calls.stream().allMatch(CompletableFuture::isDone)) {
      assertThat(System.nanoTime() - deadline)
          .as("calls done within 120 s of real time; done: %d of %d", done(calls), calls.size())
          .isNegative();
      fake.advance(Duration.ofSeconds(1));
      Thread.sleep(2); // lets the re-entered calls arm their next timer
    }
  }

  private static long done(List<? extends CompletableFuture<?>> calls) {
    return calls.stream().filter(CompletableFuture::isDone).count();
  }

  // ---------------------------------------------------------------- cancellation (order safety)

  /**
   * An order waiting on the order limiter (one per second here) waits on a timer; cancelling it
   * cancels the timer: the future completes cancelled, nothing reaches the transport (not even a
   * cancelled hand-over), no outcome line is written, and no timer is left to fire later.
   */
  @Test
  void cancelDuringTimerWaitSendsNothing() throws Exception {
    FakeScheduler fake = fakeScheduler();
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok(ACK), InMemoryTransport.ok("{\"stat\":\"Ok\"}"));
    ClientConfig config =
        ClientConfig.builder().orderRateLimitPerSecond(1).orderRateLimitMaxWait(5).build();
    try (AsyncTradeSmart ts = client(fakeTimeWiring(h, h.transport, fake), config)) {
      ts.placeOrder(ORDER).get(WAIT.toSeconds(), TimeUnit.SECONDS);
      h.orders.clear();
      h.transport.clearRequests();
      int calls = h.transport.calls();

      CompletableFuture<?> waiting = ts.placeOrder(ORDER);
      awaitTimers(fake, 1); // the order waits on a timer, not on a thread
      assertThat(waiting.cancel(true)).isTrue();

      assertThatThrownBy(() -> waiting.get(WAIT.toSeconds(), TimeUnit.SECONDS))
          .isInstanceOf(CancellationException.class);
      assertThat(waiting.isCancelled()).isTrue();
      assertThat(fake.pendingTimers()).as("the timer was cancelled").isZero();
      fake.advance(Duration.ofMinutes(2)); // nothing is left to fire
      assertThat(h.transport.calls()).as("never handed to the transport").isEqualTo(calls);
      assertThat(h.transport.count()).isZero();
      assertThat(h.orders.lines()).isEmpty();
      // The client still works.
      ts.request("Limits", Map.of(), READ).get(WAIT.toSeconds(), TimeUnit.SECONDS);
    }
  }

  /**
   * A read waiting for its retry back-off waits on a timer; cancelling it sends no retry, even once
   * the back-off would have ended.
   */
  @Test
  void cancelDuringTheBackOffTimerSendsNoRetry() throws Exception {
    FakeScheduler fake = fakeScheduler();
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.status(503, "busy"), InMemoryTransport.ok("{}"));
    try (AsyncTradeSmart ts =
        client(fakeTimeWiring(h, h.transport, fake), ClientConfig.defaults())) {
      CompletableFuture<Object> read = ts.request("Limits", Map.of(), READ);
      awaitTimers(fake, 1); // the back-off is a timer
      assertThat(h.transport.count()).isOne();
      assertThat(read.cancel(true)).isTrue();

      assertThat(read.isCancelled()).isTrue();
      assertThat(fake.pendingTimers()).isZero();
      fake.advance(Duration.ofMinutes(2));
      assertThat(h.transport.calls()).as("no retry").isOne();
    }
  }

  /**
   * The back-off timer ends: the retry is sent from the timer's re-entry and completes the future
   * on an SDK thread.
   */
  @Test
  void theRetryAfterTheBackOffTimerCompletesOnAnSdkThread() throws Exception {
    FakeScheduler fake = fakeScheduler();
    Harness h = new Harness();
    h.transport.reply(
        InMemoryTransport.status(503, "busy"), InMemoryTransport.ok("{\"stat\":\"Ok\"}"));
    AtomicReference<@Nullable String> thread = new AtomicReference<>();
    try (AsyncTradeSmart ts =
        client(fakeTimeWiring(h, h.transport, fake), ClientConfig.defaults())) {
      CompletableFuture<Object> read = ts.request("Limits", Map.of(), READ);
      awaitTimers(fake, 1);
      CompletableFuture<Object> seen =
          read.whenComplete((v, e) -> thread.set(Thread.currentThread().getName()));
      fake.advance(Duration.ofSeconds(10)); // past any back-off of the first retry
      assertThat(seen.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isEqualTo(Map.of("stat", "Ok"));
      assertThat(thread.get()).startsWith("tradesmart-async-");
      assertThat(h.transport.count()).isEqualTo(2);
    }
  }

  /**
   * {@code close()} during a timer wait: the order fails as closed on an SDK thread, nothing was
   * sent, the outcome line is {@code not_sent}, and no timer is left.
   */
  @Test
  void closeDuringATimerWaitFailsTheOrderAsClosedAndSendsNothing() throws Exception {
    FakeScheduler fake = fakeScheduler();
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok(ACK));
    ClientConfig config =
        ClientConfig.builder().orderRateLimitPerSecond(1).orderRateLimitMaxWait(5).build();
    AtomicReference<@Nullable String> thread = new AtomicReference<>();
    AsyncTradeSmart ts = client(fakeTimeWiring(h, h.transport, fake), config);
    ts.placeOrder(ORDER).get(WAIT.toSeconds(), TimeUnit.SECONDS);
    h.orders.clear();
    h.transport.clearRequests();

    CompletableFuture<?> waiting = ts.placeOrder(ORDER);
    awaitTimers(fake, 1);
    CompletableFuture<?> seen =
        waiting.whenComplete((v, e) -> thread.set(Thread.currentThread().getName()));
    ts.close();

    Throwable failure = failure(seen);
    assertThat(failure)
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage("client is closed; create a new client");
    assertThat(thread.get()).startsWith("tradesmart-async-");
    assertThat(fake.pendingTimers()).isZero();
    fake.advance(Duration.ofMinutes(1));
    assertThat(h.transport.count()).isZero();
    assertThat(h.outcomeLines()).containsExactly("PlaceOrder not_sent order_id=-");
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

  /** Answers every request at once, on the sending thread: no transport thread is counted. */
  private static final class InlineTransport implements Transport {
    private final String body;
    private final AtomicInteger sends = new AtomicInteger();

    InlineTransport(String body) {
      this.body = body;
    }

    int sends() {
      return sends.get();
    }

    @Override
    public RawResponse send(PreparedRequest request, SendOptions options) {
      throw new AssertionError("the async client never sends blocking");
    }

    @Override
    public CompletableFuture<RawResponse> sendAsync(PreparedRequest request, SendOptions options) {
      sends.incrementAndGet();
      options.onSent().run();
      return CompletableFuture.completedFuture(new RawResponse(200, Map.of(), body));
    }

    @Override
    public boolean isClosed() {
      return false;
    }

    @Override
    public void close() {}
  }
}
