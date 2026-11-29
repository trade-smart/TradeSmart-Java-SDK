package in.tradesmartonline.sdk.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.NetworkException;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.impl.stream.StreamEngine;
import in.tradesmartonline.sdk.models.StreamMessage;
import in.tradesmartonline.sdk.models.TouchlineFeed;
import in.tradesmartonline.sdk.stream.AsyncTradeSmartStream;
import in.tradesmartonline.sdk.stream.ScripKey;
import in.tradesmartonline.sdk.stream.StreamState;
import in.tradesmartonline.sdk.stream.TestStreams;
import in.tradesmartonline.sdk.support.FakeScheduler;
import in.tradesmartonline.sdk.support.Poll;
import in.tradesmartonline.sdk.support.TestWebSocketServer;
import in.tradesmartonline.sdk.support.TestWebSocketServer.Peer;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code AsyncTradeSmartStream} against the loopback test server (sdk-behaviour.md §9.6, §9.7): the
 * callback option names, async callbacks that never complete, the {@code messages()} publisher
 * (demand, backlog merge, terminal error, one subscriber) and the blocking iterator.
 */
@Timeout(120) // a fake-time wait never moved past its deadline fails after 60 s (FakeScheduler)
class AsyncStreamTest {

  private static final String CLIENT = "TEST1";
  private static final String TOKEN = "tok-SECRET-0123456789";
  private static final Duration WAIT = Duration.ofSeconds(20);
  private static final Duration CONNECT_WAIT = Duration.ofSeconds(30);

  private final TestWebSocketServer server = TestWebSocketServer.start();
  private final CapturedLog log = CapturedLog.create("tradesmart.stream");
  private final List<AsyncTradeSmartStream> streams = new ArrayList<>();

  /** The fake time of the streams built after {@link #fakeTime()}, or {@code null}: real time. */
  private @Nullable FakeScheduler time;

  @AfterEach
  void tearDown() throws Exception {
    for (AsyncTradeSmartStream stream : streams) {
      stream.close().get(10, TimeUnit.SECONDS);
    }
    server.close();
    assertThat(server.protocolErrors()).as("unmasked client frames").isZero();
    FakeScheduler fake = time;
    if (fake != null) {
      fake.close();
    }
  }

  // --- helpers -----------------------------------------------------------------------------------

  private ClientConfig.Builder config() {
    return ClientConfig.builder()
        .wsUrl(server.url())
        .wsAuthTimeout(15.0)
        .heartbeatInterval(30.0)
        .reconnectBackoffBase(0.01)
        .reconnectBackoffCap(0.02);
  }

  private AsyncTradeSmartStream stream(AsyncTradeSmartStream.Options options) {
    FakeScheduler fake = time;
    AsyncTradeSmartStream stream =
        fake == null
            ? TestStreams.async(CLIENT, TOKEN, options, log.log())
            : TestStreams.async(
                CLIENT,
                TOKEN,
                options,
                new StreamEngine.Seams(log.log(), () -> 1.0, Clock.systemUTC())
                    .withScheduler(fake.supplier()));
    streams.add(stream);
    return stream;
  }

  private AsyncTradeSmartStream connected(AsyncTradeSmartStream.Options options) throws Exception {
    server.onText(TestWebSocketServer.autoAck());
    AsyncTradeSmartStream stream = stream(options);
    // Longer than the 15 s auth timeout: under load the connect itself was once slower than 10 s.
    stream.connect().get(CONNECT_WAIT.toSeconds(), TimeUnit.SECONDS);
    assertThat(stream.state()).isEqualTo(StreamState.CONNECTED);
    return stream;
  }

  private void await(BooleanSupplier condition, String what) throws InterruptedException {
    Poll.until(
        condition,
        WAIT,
        () ->
            "timed out waiting for "
                + what
                + "; log "
                + log.lines()
                + "\nthreads:\n"
                + TestWebSocketServer.threadDump());
  }

  /** The streams built from now on run their timers and close waits on fake time. */
  private FakeScheduler fakeTime() {
    FakeScheduler fake = new FakeScheduler();
    time = fake;
    return fake;
  }

  /**
   * One heartbeat interval of fake time, then a (real-time) wait for its {@code hk}: the liveness
   * check never sees a false silence, however slow the machine.
   */
  private void heartbeat(AsyncTradeSmartStream stream, FakeScheduler fake, Duration interval)
      throws InterruptedException {
    long acks = stream.heartbeatAcks();
    fake.advance(interval);
    await(() -> stream.heartbeatAcks() > acks, "the hk of the heartbeat");
  }

  private static String tf(String token, String lp) {
    return "{\"t\":\"tf\",\"e\":\"NSE\",\"tk\":\"" + token + "\",\"lp\":\"" + lp + "\"}";
  }

  private static @Nullable Object lp(@Nullable Map<String, String> snapshot) {
    return snapshot == null ? null : snapshot.get("lp");
  }

  /** A subscriber that records what it gets and requests only when told to. */
  private static final class Recorder implements Flow.Subscriber<StreamMessage> {
    final List<StreamMessage> items = new CopyOnWriteArrayList<>();
    final AtomicReference<@Nullable Throwable> error = new AtomicReference<>();
    final AtomicInteger completed = new AtomicInteger();
    final AtomicReference<Flow.@Nullable Subscription> subscription = new AtomicReference<>();
    final List<String> threads = new CopyOnWriteArrayList<>();

    @Override
    public void onSubscribe(Flow.Subscription s) {
      subscription.set(s);
    }

    @Override
    public void onNext(StreamMessage item) {
      threads.add(Thread.currentThread().getName());
      items.add(item);
    }

    @Override
    public void onError(Throwable throwable) {
      error.set(throwable);
    }

    @Override
    public void onComplete() {
      completed.incrementAndGet();
    }

    void request(long n) {
      Flow.Subscription s = subscription.get();
      assertThat(s).isNotNull();
      s.request(n);
    }
  }

  private static List<@Nullable Object> lps(List<StreamMessage> items) {
    List<@Nullable Object> out = new ArrayList<>();
    for (StreamMessage item : items) {
      out.add(item.raw().get("lp"));
    }
    return out;
  }

  // --- options -----------------------------------------------------------------------------------

  @Test
  void plainLambdasNeedNoCastAndBothFormsOfOneCallbackAreRefused() throws Exception {
    List<StreamMessage> messages = new CopyOnWriteArrayList<>();
    List<StreamState> states = new CopyOnWriteArrayList<>();
    // Compiles without a cast: onMessage and onMessageAsync are separate names.
    AsyncTradeSmartStream stream =
        connected(
            AsyncTradeSmartStream.Options.builder()
                .config(config().build())
                .onMessage(m -> messages.add(m))
                .onStateChange(s -> states.add(s))
                .build());
    server.peer(0).send(tf("22", "1"));
    await(() -> messages.size() == 1, "the message");
    assertThat(messages.get(0)).isInstanceOf(TouchlineFeed.class);
    stream.close().get(10, TimeUnit.SECONDS);
    await(() -> states.contains(StreamState.CLOSED), "CLOSED");
    assertThat(states)
        .containsExactly(
            StreamState.CONNECTING,
            StreamState.AUTHENTICATING,
            StreamState.CONNECTED,
            StreamState.CLOSED);

    assertThatThrownBy(
            () ->
                AsyncTradeSmartStream.Options.builder()
                    .onMessage(m -> {})
                    .onMessageAsync(m -> CompletableFuture.completedFuture(null))
                    .build())
        .isInstanceOf(ConfigurationException.class);
    assertThatThrownBy(
            () ->
                AsyncTradeSmartStream.Options.builder()
                    .onStateChange(s -> {})
                    .onStateChangeAsync(s -> CompletableFuture.completedFuture(null))
                    .build())
        .isInstanceOf(ConfigurationException.class);
  }

  @Test
  void connectAndCloseFuturesCompleteOnSdkThreads() throws Exception {
    // The server holds its acknowledgement until the callback is attached: on a fast host the
    // connect future could otherwise complete first, and whenComplete would then run the callback
    // on this test thread (first seen on a GitHub macOS runner), not on the SDK thread under test.
    CountDownLatch attached = new CountDownLatch(1);
    BiConsumer<Peer, String> ack = TestWebSocketServer.autoAck();
    server.onText(
        (peer, text) -> {
          try {
            attached.await(10, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          ack.accept(peer, text);
        });
    AsyncTradeSmartStream stream =
        stream(AsyncTradeSmartStream.Options.builder().config(config().build()).build());
    AtomicReference<String> connectThread = new AtomicReference<>();
    stream.connect().whenComplete((v, e) -> connectThread.set(Thread.currentThread().getName()));
    attached.countDown();
    await(() -> connectThread.get() != null, "connect");
    assertThat(connectThread.get()).startsWith("tradesmart-");
    assertThat(stream.state()).isEqualTo(StreamState.CONNECTED);
  }

  // --- async callbacks (§9.6, §9.7) --------------------------------------------------------------

  /**
   * On fake time: the heartbeats are three 0.1 s steps (each answered before the next), and the
   * close waits exactly its {@code CLOSE_TIMEOUT} of fake time for the stuck stage, however long
   * the socket's close takes in real time. The real-time version measured 1.9-5 s on the wall clock
   * with a real 0.1 s heartbeat, which a loaded host could also turn into a false silence.
   */
  @Test
  void anOnMessageStageThatNeverCompletesDoesNotBlockReadingAndCloseEndsAfterCloseTimeout()
      throws Exception {
    FakeScheduler fake = fakeTime();
    AtomicInteger calls = new AtomicInteger();
    AtomicReference<@Nullable Thread> dispatcher = new AtomicReference<>();
    AsyncTradeSmartStream stream =
        connected(
            AsyncTradeSmartStream.Options.builder()
                .config(config().heartbeatInterval(0.1).build())
                .onMessageAsync(
                    m -> {
                      calls.incrementAndGet();
                      dispatcher.set(Thread.currentThread());
                      return new CompletableFuture<Void>(); // never completes
                    })
                .build());
    Peer peer = server.peer(0);
    for (int i = 0; i < 20; i++) {
      peer.send(tf("22", Integer.toString(i)));
    }
    await(() -> "19".equals(lp(stream.snapshot("NSE|22"))), "every message read");
    long acks = stream.heartbeatAcks();
    for (int i = 0; i < 3; i++) {
      heartbeat(stream, fake, Duration.ofMillis(100));
    }
    await(() -> stream.heartbeatAcks() >= acks + 3, "heartbeats answered");
    assertThat(stream.state()).isEqualTo(StreamState.CONNECTED);
    assertThat(calls.get()).isEqualTo(1); // awaiting the first stage

    long start = fake.nanoTime();
    CompletableFuture<Void> closing = stream.close();
    fake.awaitWaiter("join", WAIT); // close() waits for the stuck dispatcher
    fake.advance(Duration.ofMillis(1900));
    assertThat(closing).isNotDone();
    fake.advance(Duration.ofMillis(100));
    closing.get(WAIT.toSeconds(), TimeUnit.SECONDS);
    Duration took = fake.since(start);

    assertThat(took).isBetween(Duration.ofMillis(1900), Duration.ofSeconds(5));
    assertThat(stream.state()).isEqualTo(StreamState.CLOSED);
    assertThat(calls.get()).isEqualTo(1);
    assertThat(log.anyContains("still running 2.0s after close()")).isTrue();
    // The abandoned dispatcher is interrupted out of its wait, so its thread ends.
    Thread thread = dispatcher.get();
    assertThat(thread).isNotNull();
    await(() -> !thread.isAlive(), "the abandoned dispatcher thread to end");
  }

  @Test
  void anOnMessageThatThrowsOrFailsIsLoggedAndDeliveryContinues() throws Exception {
    List<String> seen = new CopyOnWriteArrayList<>();
    connected(
        AsyncTradeSmartStream.Options.builder()
            .config(config().build())
            .onMessageAsync(
                m -> {
                  String lp = String.valueOf(m.raw().get("lp"));
                  seen.add(lp);
                  if (lp.equals("1")) {
                    throw new IllegalStateException("thrown");
                  }
                  return CompletableFuture.failedFuture(new IllegalArgumentException("failed"));
                })
            .build());
    Peer peer = server.peer(0);
    peer.send(tf("22", "1"));
    peer.send(tf("22", "2"));
    peer.send(tf("22", "3"));
    await(() -> seen.size() == 3, "every message");
    await(() -> log.messages("ERROR").size() >= 3, "the errors");
    assertThat(log.messages("ERROR"))
        .contains(
            "onMessage callback raised: IllegalStateException",
            "onMessage callback raised: IllegalArgumentException");
  }

  /**
   * On fake time: had close() waited for a {@code CLOSE_TIMEOUT}, it could not end without the test
   * moving the clock; it ends with the clock standing still.
   */
  @Test
  void anErrorThrownByOnMessageIsLoggedAndDeliveryAndIterationStillEnd() throws Exception {
    FakeScheduler fake = fakeTime();
    AtomicInteger calls = new AtomicInteger();
    AsyncTradeSmartStream stream =
        connected(
            AsyncTradeSmartStream.Options.builder()
                .config(config().build())
                .onMessage(
                    m -> {
                      calls.incrementAndGet();
                      throw new AssertionError("user error");
                    })
                .build());
    Iterator<StreamMessage> iterator = stream.blockingIterator();
    Peer peer = server.peer(0);
    peer.send(tf("22", "1"));
    peer.send(tf("22", "2"));
    CompletableFuture<List<@Nullable Object>> two =
        CompletableFuture.supplyAsync(
            () -> List.of(iterator.next().raw().get("lp"), iterator.next().raw().get("lp")));
    assertThat(two.get(10, TimeUnit.SECONDS)).containsExactly("1", "2");
    assertThat(calls.get()).isEqualTo(2); // the dispatcher survived the first Error
    assertThat(log.messages("ERROR")).contains("onMessage callback raised: AssertionError");

    CompletableFuture<Boolean> more = CompletableFuture.supplyAsync(iterator::hasNext);
    long start = fake.nanoTime();
    stream.close().get(WAIT.toSeconds(), TimeUnit.SECONDS);
    assertThat(fake.since(start)).isLessThan(Duration.ofMillis(1500));
    assertThat(more.get(10, TimeUnit.SECONDS)).isFalse();
  }

  @Test
  void anOnMessageThatInterruptsItsOwnThreadDoesNotEndDelivery() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    AsyncTradeSmartStream stream =
        connected(
            AsyncTradeSmartStream.Options.builder()
                .config(config().build())
                .onMessage(
                    m -> {
                      calls.incrementAndGet();
                      Thread.currentThread().interrupt();
                    })
                .build());
    Iterator<StreamMessage> iterator = stream.blockingIterator();
    Peer peer = server.peer(0);
    peer.send(tf("22", "1"));
    peer.send(tf("22", "2"));
    peer.send(tf("22", "3"));
    CompletableFuture<List<@Nullable Object>> three =
        CompletableFuture.supplyAsync(
            () ->
                List.of(
                    iterator.next().raw().get("lp"),
                    iterator.next().raw().get("lp"),
                    iterator.next().raw().get("lp")));
    assertThat(three.get(10, TimeUnit.SECONDS)).containsExactly("1", "2", "3");
    assertThat(calls.get()).isEqualTo(3);
    assertThat(stream.state()).isEqualTo(StreamState.CONNECTED);
    CompletableFuture<Boolean> more = CompletableFuture.supplyAsync(iterator::hasNext);
    Thread.sleep(200);
    assertThat(more).isNotDone(); // iteration did not end early
    assertThat(log.messages("WARN"))
        .containsOnlyOnce(
            "a stream callback left its thread interrupted; the interrupt flag was cleared");
    stream.close().get(10, TimeUnit.SECONDS);
    assertThat(more.get(10, TimeUnit.SECONDS)).isFalse();
  }

  /** On fake time, as {@link #anErrorThrownByOnMessageIsLoggedAndDeliveryAndIterationStillEnd}. */
  @Test
  void anErrorThrownByOnStateChangeIsLoggedAndCloseDoesNotWaitForIt() throws Exception {
    FakeScheduler fake = fakeTime();
    List<StreamState> states = new CopyOnWriteArrayList<>();
    AsyncTradeSmartStream stream =
        connected(
            AsyncTradeSmartStream.Options.builder()
                .config(config().build())
                .onStateChange(
                    s -> {
                      states.add(s);
                      throw new AssertionError("user error");
                    })
                .build());
    long start = fake.nanoTime();
    stream.close().get(WAIT.toSeconds(), TimeUnit.SECONDS);
    assertThat(fake.since(start)).isLessThan(Duration.ofMillis(1500));
    await(() -> states.contains(StreamState.CLOSED), "CLOSED reported");
    assertThat(states)
        .containsExactly(
            StreamState.CONNECTING,
            StreamState.AUTHENTICATING,
            StreamState.CONNECTED,
            StreamState.CLOSED);
    assertThat(log.messages("ERROR")).contains("onStateChange callback raised: AssertionError");
    assertThat(log.anyContains("still running")).isFalse();
  }

  /** On fake time: the state callbacks' wait is exactly {@code CLOSE_TIMEOUT} of the clock. */
  @Test
  void anAsyncStateCallbackThatNeverCompletesIsAbandonedAtClose() throws Exception {
    FakeScheduler fake = fakeTime();
    AsyncTradeSmartStream stream =
        connected(
            AsyncTradeSmartStream.Options.builder()
                .config(config().build())
                .onStateChangeAsync(s -> new CompletableFuture<Void>())
                .build());
    long start = fake.nanoTime();
    CompletableFuture<Void> closing = stream.close();
    fake.awaitWaiter("await", WAIT); // close() waits for the state callbacks
    fake.advance(Duration.ofMillis(1900));
    assertThat(closing).isNotDone();
    fake.advance(Duration.ofMillis(100));
    closing.get(WAIT.toSeconds(), TimeUnit.SECONDS);
    Duration took = fake.since(start);
    assertThat(took).isBetween(Duration.ofMillis(1900), Duration.ofSeconds(5));
    assertThat(log.messages("WARN"))
        .anyMatch(m -> m.contains("onStateChange callback(s) still running 2.0s after close()"));
  }

  /**
   * After a stuck {@code onMessage} used up its {@code CLOSE_TIMEOUT}, the state callbacks still
   * get their own: a CLOSED stage that takes 2.5 s (longer than the dispatcher wait) is awaited,
   * with no "abandoned" WARNING for it. close() is called only once {@code onMessage} has been
   * entered: a message still queued at close() is discarded, the dispatcher wait is then ~0 and the
   * 2.5 s stage would rightly be abandoned after its own 2 s.
   *
   * <p>On fake time: the dispatcher wait gets its 2 s of the clock, then the CLOSED stage is still
   * waited for 1.5 s later (3.5 s after close(), so past the first 2 s) and completes by hand.
   */
  @Test
  void theStateCallbacksGetTheirOwnCloseTimeoutAfterAStuckOnMessage() throws Exception {
    FakeScheduler fake = fakeTime();
    AtomicReference<@Nullable CompletableFuture<Void>> closedStage = new AtomicReference<>();
    AtomicInteger entered = new AtomicInteger();
    AsyncTradeSmartStream stream =
        connected(
            AsyncTradeSmartStream.Options.builder()
                .config(config().build())
                .onMessageAsync(
                    m -> {
                      entered.incrementAndGet();
                      return new CompletableFuture<Void>(); // never completes
                    })
                .onStateChangeAsync(
                    s -> {
                      if (s != StreamState.CLOSED) {
                        return CompletableFuture.completedFuture(null);
                      }
                      CompletableFuture<Void> stage = new CompletableFuture<>(); // the test ends it
                      closedStage.set(stage);
                      return stage;
                    })
                .build());
    server.peer(0).send(tf("22", "1"));
    await(() -> entered.get() == 1, "onMessage entered (the dispatcher is now stuck)");
    CompletableFuture<Void> closing = stream.close();
    fake.awaitWaiter("join", WAIT); // the stuck dispatcher
    fake.advance(Duration.ofSeconds(2)); // its CLOSE_TIMEOUT: abandoned
    fake.awaitWaiter("await", WAIT); // now the state callbacks, with their own CLOSE_TIMEOUT
    fake.advance(Duration.ofMillis(1500)); // 3.5 s after close(), 1.5 s into their own wait
    assertThat(closing).isNotDone();
    java.util.Objects.requireNonNull(closedStage.get()).complete(null); // the 2.5 s stage ends
    closing.get(WAIT.toSeconds(), TimeUnit.SECONDS);
    CompletableFuture<Void> stage = closedStage.get();
    assertThat(stage).isNotNull();
    assertThat(stage).isDone();
    // The stuck onMessage used up its own CLOSE_TIMEOUT first ...
    assertThat(log.messages("WARN"))
        .contains("onMessage callback still running 2.0s after close(); abandoned");
    // ... and the CLOSED stage still got its 2 s afterwards.
    assertThat(log.messages("WARN")).noneMatch(m -> m.contains("onStateChange callback(s)"));
  }

  /** A CompletionStage whose {@code toCompletableFuture()} is unsupported (a third-party stage). */
  @SuppressWarnings("unchecked")
  private static <T> CompletionStage<T> opaque(CompletableFuture<T> backing) {
    return (CompletionStage<T>)
        Proxy.newProxyInstance(
            CompletionStage.class.getClassLoader(),
            new Class<?>[] {CompletionStage.class},
            (proxy, method, args) -> {
              if (method.getName().equals("toCompletableFuture")) {
                throw new UnsupportedOperationException("toCompletableFuture");
              }
              try {
                return method.invoke(backing, args);
              } catch (InvocationTargetException e) {
                throw e.getCause();
              }
            });
  }

  @Test
  void aThirdPartyStageWithoutToCompletableFutureIsAwaitedInOrder() throws Exception {
    List<String> seen = new CopyOnWriteArrayList<>();
    List<StreamState> states = new CopyOnWriteArrayList<>();
    AsyncTradeSmartStream stream =
        connected(
            AsyncTradeSmartStream.Options.builder()
                .config(config().build())
                .onMessageAsync(
                    m -> {
                      String lp = String.valueOf(m.raw().get("lp"));
                      seen.add("start " + lp);
                      return opaque(
                          CompletableFuture.runAsync(
                              () -> seen.add("end " + lp),
                              CompletableFuture.delayedExecutor(100, TimeUnit.MILLISECONDS)));
                    })
                .onStateChangeAsync(
                    s -> {
                      states.add(s);
                      return opaque(CompletableFuture.<Void>completedFuture(null));
                    })
                .build());
    Peer peer = server.peer(0);
    peer.send(tf("22", "1"));
    peer.send(tf("22", "2"));
    await(() -> seen.size() == 4, "both messages handled");
    assertThat(seen).containsExactly("start 1", "end 1", "start 2", "end 2");
    stream.close().get(10, TimeUnit.SECONDS);
    await(() -> states.contains(StreamState.CLOSED), "CLOSED");
    assertThat(log.messages("ERROR")).isEmpty();
  }

  @Test
  void aNullSnapshotKeyIsARequestValidationError() {
    AsyncTradeSmartStream stream =
        stream(AsyncTradeSmartStream.Options.builder().config(config().build()).build());
    assertThatThrownBy(() -> stream.snapshot((String) null))
        .isInstanceOf(RequestValidationException.class);
    assertThatThrownBy(() -> stream.snapshot((ScripKey) null))
        .isInstanceOf(RequestValidationException.class);
  }

  // --- messages() --------------------------------------------------------------------------------

  @Test
  void thePublisherHonoursDemandAndMergesPerTheBacklogRule() throws Exception {
    AsyncTradeSmartStream stream =
        connected(
            AsyncTradeSmartStream.Options.builder()
                .config(config().streamBacklogLimit(2).build())
                .build());
    Recorder subscriber = new Recorder();
    stream.messages().subscribe(subscriber);
    await(() -> subscriber.subscription.get() != null, "onSubscribe");
    Peer peer = server.peer(0);
    for (int i = 1; i <= 10; i++) {
      peer.send(tf("22", Integer.toString(i)));
    }
    await(() -> "10".equals(lp(stream.snapshot("NSE|22"))), "every message read");
    Thread.sleep(100);
    assertThat(subscriber.items).isEmpty(); // no demand yet

    subscriber.request(1);
    await(() -> subscriber.items.size() == 1, "one message");
    Thread.sleep(100);
    assertThat(lps(subscriber.items)).containsExactly("1");

    subscriber.request(Long.MAX_VALUE);
    await(() -> subscriber.items.size() == 2, "the merged message");
    Thread.sleep(100);
    // lp 2..10 were merged into one waiting entry (limit 2: lp 1 and lp 2 waiting).
    assertThat(lps(subscriber.items)).containsExactly("1", "10");
    assertThat(log.messages("WARN"))
        .anyMatch(m -> m.startsWith("Stream consumer is falling behind"));
    assertThat(subscriber.threads).allMatch(name -> name.startsWith("tradesmart-"));
  }

  @Test
  void aSecondSubscriberGetsIllegalStateException() throws Exception {
    AsyncTradeSmartStream stream =
        connected(AsyncTradeSmartStream.Options.builder().config(config().build()).build());
    Recorder first = new Recorder();
    Recorder second = new Recorder();
    stream.messages().subscribe(first);
    stream.messages().subscribe(second);
    await(
        () -> second.error.get() != null && first.subscription.get() != null,
        "the second subscriber's error");
    assertThat(second.error.get()).isInstanceOf(IllegalStateException.class);
    assertThat(second.subscription.get()).isNotNull();
    assertThat(first.error.get()).isNull();

    // After the first cancels, another may subscribe.
    Flow.Subscription s = first.subscription.get();
    assertThat(s).isNotNull();
    s.cancel();
    Recorder third = new Recorder();
    stream.messages().subscribe(third);
    await(() -> third.subscription.get() != null, "onSubscribe");
    third.request(1);
    server.peer(0).send(tf("22", "1"));
    await(() -> third.items.size() == 1, "the third subscriber's message");
    assertThat(third.error.get()).isNull();
  }

  @Test
  void aTerminalErrorReachesTheSubscriberAfterTheEarlierMessages() throws Exception {
    AsyncTradeSmartStream stream =
        connected(
            AsyncTradeSmartStream.Options.builder()
                .config(config().reconnectMaxAttempts(0).build())
                .build());
    Recorder subscriber = new Recorder();
    stream.messages().subscribe(subscriber);
    await(() -> subscriber.subscription.get() != null, "onSubscribe");
    Peer peer = server.peer(0);
    peer.send(tf("22", "1"));
    peer.send(tf("22", "2"));
    await(() -> "2".equals(lp(stream.snapshot("NSE|22"))), "both messages read");
    peer.sendClose(1001);
    await(() -> stream.state() == StreamState.CLOSED, "CLOSED");
    Thread.sleep(100);
    assertThat(subscriber.error.get()).isNull(); // waits behind the undelivered messages

    subscriber.request(Long.MAX_VALUE);
    await(() -> subscriber.error.get() != null, "the terminal error");
    assertThat(lps(subscriber.items)).containsExactly("1", "2");
    assertThat(subscriber.error.get())
        .isInstanceOf(NetworkException.class)
        .hasMessageContaining("reconnect attempts exhausted");
    assertThat(subscriber.completed.get()).isZero();
  }

  @Test
  void requestingZeroIsAnError() throws Exception {
    AsyncTradeSmartStream stream =
        connected(AsyncTradeSmartStream.Options.builder().config(config().build()).build());
    Recorder subscriber = new Recorder();
    stream.messages().subscribe(subscriber);
    await(() -> subscriber.subscription.get() != null, "onSubscribe");
    subscriber.request(0);
    await(() -> subscriber.error.get() != null, "the error");
    assertThat(subscriber.error.get()).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void theBlockingIteratorEndsAfterClose() throws Exception {
    AsyncTradeSmartStream stream =
        connected(AsyncTradeSmartStream.Options.builder().config(config().build()).build());
    Iterator<StreamMessage> iterator = stream.blockingIterator();
    Peer peer = server.peer(0);
    peer.send(tf("22", "1"));
    peer.send(tf("22", "2"));
    assertThat(iterator.hasNext()).isTrue();
    assertThat(iterator.next().raw().get("lp")).isEqualTo("1");
    assertThat(iterator.next().raw().get("lp")).isEqualTo("2");

    CompletableFuture<Boolean> more = CompletableFuture.supplyAsync(iterator::hasNext);
    Thread.sleep(100);
    assertThat(more).isNotDone();
    stream.close().get(10, TimeUnit.SECONDS);

    assertThat(more.get(10, TimeUnit.SECONDS)).isFalse();
    assertThat(iterator.hasNext()).isFalse();
  }

  // --- subscriptions -----------------------------------------------------------------------------

  @Test
  void subscriptionFuturesSendTheRequestsAndFailAfterClose() throws Exception {
    AsyncTradeSmartStream stream =
        connected(AsyncTradeSmartStream.Options.builder().config(config().build()).build());
    stream.subscribeTouchline("NSE|22").get(10, TimeUnit.SECONDS);
    stream.subscribePositions().get(10, TimeUnit.SECONDS);
    assertThat(server.peer(0).awaitTexts(3).subList(1, 3))
        .containsExactly("{\"t\":\"t\",\"k\":\"NSE|22\"}", "{\"t\":\"p\",\"uid\":\"TEST1\"}");

    CompletableFuture<Void> invalid = stream.subscribeDepth("not-a-key");
    assertThatThrownBy(invalid::get)
        .isInstanceOf(ExecutionException.class)
        .cause()
        .isInstanceOf(TradeSmartException.class);

    stream.close().get(10, TimeUnit.SECONDS);
    assertThatThrownBy(() -> stream.subscribeOrders().get(10, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .cause()
        .isInstanceOf(TradeSmartException.class)
        .hasMessage("stream is closed; create a new stream");
  }
}
