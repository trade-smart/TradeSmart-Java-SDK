package in.tradesmartonline.sdk.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.NetworkException;
import in.tradesmartonline.sdk.errors.RequestTimeoutException;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.impl.stream.StreamEngine;
import in.tradesmartonline.sdk.models.OrderUpdate;
import in.tradesmartonline.sdk.models.StreamMessage;
import in.tradesmartonline.sdk.stream.ScripKey;
import in.tradesmartonline.sdk.stream.StreamListener;
import in.tradesmartonline.sdk.stream.StreamState;
import in.tradesmartonline.sdk.stream.TestStreams;
import in.tradesmartonline.sdk.stream.TradeSmartStream;
import in.tradesmartonline.sdk.support.FakeScheduler;
import in.tradesmartonline.sdk.support.Poll;
import in.tradesmartonline.sdk.support.TestWebSocketServer;
import in.tradesmartonline.sdk.support.TestWebSocketServer.Peer;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code TradeSmartStream} against the loopback test server (sdk-behaviour.md §9.8): callback order
 * and thread, {@code stop()} and the skipped count, the connect / disconnect pairing, callbacks
 * that throw or block forever, {@code runForever()} and subscriptions inside callbacks.
 */
@Timeout(120) // a fake-time wait never moved past its deadline fails after 60 s (FakeScheduler)
class SyncStreamTest {

  private static final String CLIENT = "TEST1";
  private static final String TOKEN = "tok-SECRET-0123456789";
  private static final Duration WAIT = Duration.ofSeconds(20);

  private final TestWebSocketServer server = TestWebSocketServer.start();
  private final CapturedLog log = CapturedLog.create("tradesmart.stream");
  private final List<TradeSmartStream> streams = new ArrayList<>();
  private final List<String> events = new CopyOnWriteArrayList<>();
  private final List<String> threads = new CopyOnWriteArrayList<>();
  private final CountDownLatch release = new CountDownLatch(1);

  /** The fake time of the streams built after {@link #fakeTime()}, or {@code null}: real time. */
  private @Nullable FakeScheduler time;

  @AfterEach
  void tearDown() throws Exception {
    release.countDown();
    for (TradeSmartStream stream : streams) {
      stream.stop(Duration.ofSeconds(5));
    }
    server.close();
    FakeScheduler fake = time;
    if (fake != null) {
      fake.close();
    }
    assertThat(server.protocolErrors()).as("unmasked client frames").isZero();
    assertThat(String.join("\n", log.messages("ERROR"))).doesNotContain(TOKEN);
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

  private TradeSmartStream stream(ClientConfig config, StreamListener listener) {
    FakeScheduler fake = time;
    TradeSmartStream stream =
        fake == null
            ? TestStreams.sync(CLIENT, TOKEN, config, listener, log.log())
            : TestStreams.sync(
                CLIENT,
                TOKEN,
                config,
                listener,
                new StreamEngine.Seams(log.log(), () -> 1.0, Clock.systemUTC())
                    .withScheduler(fake.supplier()));
    streams.add(stream);
    return stream;
  }

  private TradeSmartStream started(ClientConfig config, StreamListener listener) {
    server.onText(TestWebSocketServer.autoAck());
    TradeSmartStream stream = stream(config, listener);
    stream.start();
    assertThat(stream.state()).isEqualTo(StreamState.CONNECTED);
    return stream;
  }

  /** Records every callback as {@code name} or {@code name:t}, and the thread it ran on. */
  private class Recorder implements StreamListener {
    void record(String event) {
      events.add(event);
      threads.add(Thread.currentThread().getName());
    }

    @Override
    public void onMessage(StreamMessage message) {
      record("message:" + message.t());
    }

    @Override
    public void onTouchline(StreamMessage message) {
      record("touchline:" + message.t());
    }

    @Override
    public void onDepth(StreamMessage message) {
      record("depth:" + message.t());
    }

    @Override
    public void onOrderUpdate(OrderUpdate update) {
      record("order:" + update.t());
    }

    @Override
    public void onPosition(StreamMessage message) {
      record("position:" + message.t());
    }

    @Override
    public void onConnect() {
      record("connect");
    }

    @Override
    public void onDisconnect() {
      record("disconnect");
    }

    @Override
    public void onReconnect() {
      record("reconnect");
    }

    @Override
    public void onError(Throwable error) {
      record("error:" + error.getClass().getSimpleName());
    }
  }

  private void await(BooleanSupplier condition, String what) throws InterruptedException {
    Poll.until(
        condition,
        WAIT,
        () ->
            "timed out waiting for "
                + what
                + "; events "
                + events
                + ", log "
                + log.lines()
                + "\nthreads:\n"
                + TestWebSocketServer.threadDump());
  }

  /** The streams built from now on run their timers and stop waits on fake time. */
  private FakeScheduler fakeTime() {
    FakeScheduler fake = new FakeScheduler();
    time = fake;
    return fake;
  }

  private static String tf(String token, String lp) {
    return "{\"t\":\"tf\",\"e\":\"NSE\",\"tk\":\"" + token + "\",\"lp\":\"" + lp + "\"}";
  }

  // --- order and thread (§9.8) -------------------------------------------------------------------

  @Test
  void callbacksRunOneAtATimeInArrivalOrderOnTheCallbackThread() throws Exception {
    started(config().build(), new Recorder());
    Peer peer = server.peer(0);
    peer.send("{\"t\":\"tk\",\"e\":\"NSE\",\"tk\":\"22\",\"lp\":\"100.5\"}");
    peer.send(tf("22", "100.6"));
    peer.send("{\"t\":\"dk\",\"e\":\"NSE\",\"tk\":\"22\",\"bp1\":\"100.5\"}");
    peer.send("{\"t\":\"df\",\"e\":\"NSE\",\"tk\":\"22\",\"bp1\":\"100.6\"}");
    peer.send("{\"t\":\"om\",\"norenordno\":\"24110700000001\",\"status\":\"OPEN\"}");
    peer.send("{\"t\":\"pk\",\"uid\":\"TEST1\"}");
    peer.send("{\"t\":\"pm\",\"exch\":\"NSE\",\"token\":\"22\"}");
    peer.send("{\"t\":\"zz\"}");
    await(() -> events.contains("message:zz"), "the last message");

    assertThat(events)
        .containsExactly(
            "connect",
            "message:tk",
            "touchline:tk",
            "message:tf",
            "touchline:tf",
            "message:dk",
            "depth:dk",
            "message:df",
            "depth:df",
            "message:om",
            "order:om",
            "message:pk",
            "position:pk",
            "message:pm",
            "position:pm",
            "message:zz");
    assertThat(threads).containsOnly("tradesmart-callbacks");
  }

  @Test
  void theCallbackThreadIsADaemon() throws Exception {
    AtomicReference<Boolean> daemon = new AtomicReference<>();
    started(
        config().build(),
        new StreamListener() {
          @Override
          public void onConnect() {
            daemon.set(Thread.currentThread().isDaemon());
          }
        });
    await(() -> daemon.get() != null, "onConnect");
    assertThat(daemon.get()).isTrue();
  }

  // --- stop (§9.8) -------------------------------------------------------------------------------

  @Test
  void afterStopNothingMoreIsDispatchedAndTheSkippedCountIsLoggedAtDebug() throws Exception {
    AtomicReference<@Nullable TradeSmartStream> self = new AtomicReference<>();
    TradeSmartStream stream =
        started(
            config().build(),
            new Recorder() {
              @Override
              public void onMessage(StreamMessage message) {
                super.onMessage(message);
                if (message.t().equals("tf") && events.size() == 2) {
                  // Hold the first message until stop() has closed the stream.
                  TradeSmartStream s = self.get();
                  while (s != null && s.state() != StreamState.CLOSED) {
                    Thread.onSpinWait();
                  }
                }
              }
            });
    self.set(stream);
    Peer peer = server.peer(0);
    peer.send(tf("21", "1"));
    await(() -> events.contains("message:tf"), "the first message");
    peer.send("{\"t\":\"om\",\"norenordno\":\"1\"}");
    peer.send(tf("22", "2"));
    peer.send(tf("23", "3"));
    await(() -> stream.snapshot("NSE|23") != null, "the last message to be read");

    stream.stop(Duration.ofSeconds(5));

    // The running message finishes its callbacks (as Python); the waiting ones are skipped.
    assertThat(events).containsExactly("connect", "message:tf", "touchline:tf", "disconnect");
    assertThat(log.messages("DEBUG"))
        .contains(
            "stream stopped: 3 received messages were not delivered to the callbacks"
                + " (1 order/position updates)");
    assertThat(stream.state()).isEqualTo(StreamState.CLOSED);
  }

  /**
   * On fake time: stop() from a callback must not wait at all; a wait on the stop timeout could not
   * end without the test moving the clock, so a {@code stop()} that waited would never return.
   */
  @Test
  void stopIsIdempotentAndReturnsAtOnceFromACallback() throws Exception {
    FakeScheduler fake = fakeTime();
    AtomicReference<@Nullable TradeSmartStream> self = new AtomicReference<>();
    AtomicReference<Long> took = new AtomicReference<>();
    TradeSmartStream stream =
        started(
            config().build(),
            new StreamListener() {
              @Override
              public void onMessage(StreamMessage message) {
                TradeSmartStream s = self.get();
                if (s != null) {
                  long start = fake.nanoTime();
                  s.stop();
                  took.set(fake.nanoTime() - start);
                }
              }
            });
    self.set(stream);
    server.peer(0).send(tf("22", "1"));
    await(() -> took.get() != null, "stop() from the callback");
    assertThat(Duration.ofNanos(took.get())).isLessThan(Duration.ofMillis(1500));
    await(() -> stream.state() == StreamState.CLOSED, "CLOSED");
    stream.stop();
    stream.close();
    assertThat(stream.state()).isEqualTo(StreamState.CLOSED);
  }

  // --- connect / disconnect pairing --------------------------------------------------------------

  @Test
  void onDisconnectPairsWithOnConnectAcrossAReconnect() throws Exception {
    TradeSmartStream stream = started(config().build(), new Recorder());
    await(() -> events.contains("connect"), "onConnect");
    server.peer(0).sendClose(1001);
    await(() -> events.contains("reconnect"), "onReconnect");
    assertThat(stream.reconnectCount()).isEqualTo(1);

    stream.stop();

    assertThat(events)
        .containsExactly("connect", "disconnect", "connect", "reconnect", "disconnect");
  }

  /**
   * A connection dropped right after it went CONNECTED (the stream already RECONNECTING when
   * start() looks) is not a failed start: start() never says "stopped before it connected", and the
   * stream reconnects. The drop races start()'s check, so it is repeated with the close sent 0 to
   * 1.5 ms after the {@code ak}; a drop that lands before the stream went CONNECTED fails the first
   * connect as it should ({@code NetworkException}) and is skipped.
   */
  @Test
  void aDropRightAfterTheStreamWentConnectedDoesNotFailStart() throws Exception {
    AtomicInteger connections = new AtomicInteger();
    AtomicInteger delayMicros = new AtomicInteger();
    server.onText(
        (peer, text) -> {
          if ("a".equals(TestWebSocketServer.typeOf(text))) {
            peer.send("{\"t\":\"ak\",\"uid\":\"TEST1\",\"s\":\"Ok\"}");
            if (connections.getAndIncrement() % 2 == 0) {
              java.util.concurrent.locks.LockSupport.parkNanos(delayMicros.get() * 1000L);
              peer.sendClose(1001); // the first connection of each stream drops
            }
          }
        });
    int reconnected = 0;
    for (int i = 0; i < 40; i++) {
      delayMicros.set((i % 4) * 500);
      connections.set(0);
      TradeSmartStream stream = stream(config().build(), new Recorder());
      try {
        stream.start();
      } catch (NetworkException e) {
        assertThat(e).hasMessage("WebSocket closed while restoring subscriptions");
        continue; // dropped before CONNECTED: a failed first connect
      }
      await(
          () -> stream.state() == StreamState.CONNECTED && stream.reconnectCount() == 1,
          "the reconnect after the drop");
      reconnected++;
      stream.stop();
    }
    assertThat(reconnected).as("drops that landed after CONNECTED").isPositive();
  }

  @Test
  void aNullSnapshotKeyIsARequestValidationError() {
    TradeSmartStream stream = stream(config().build(), new Recorder());
    assertThatThrownBy(() -> stream.snapshot((String) null))
        .isInstanceOf(RequestValidationException.class);
    assertThatThrownBy(() -> stream.snapshot((ScripKey) null))
        .isInstanceOf(RequestValidationException.class);
  }

  @Test
  void aFailedFirstConnectFiresNoConnectionCallbacks() throws Exception {
    server.refuseHandshakes(403);
    TradeSmartStream stream = stream(config().build(), new Recorder());

    assertThatThrownBy(stream::start).isInstanceOf(NetworkException.class);

    // start() stopped the stream and joined its callback thread (no "still running" warning), so
    // every callback that was going to run has run: none did. No fixed sleep needed.
    assertThat(log.anyContains("still running")).isFalse();
    assertThat(events).isEmpty();
    assertThat(stream.state()).isEqualTo(StreamState.CLOSED);
    assertThatThrownBy(stream::start)
        .isInstanceOf(TradeSmartException.class)
        .hasMessage("stream already stopped; create a new TradeSmartStream");
  }

  /** A JVM failure while connecting reaches {@code start()} as itself, the stream CLOSED. */
  @Test
  void aVirtualMachineErrorWhileConnectingIsThrownByStartUnchanged() {
    InternalError jvm = new InternalError("synthetic JVM failure");
    TradeSmartStream stream =
        TestStreams.sync(
            CLIENT,
            TOKEN,
            config().build(),
            new Recorder(),
            log.log(),
            () -> {
              throw jvm;
            });
    streams.add(stream);

    assertThatThrownBy(stream::start).isSameAs(jvm);
    assertThat(stream.state()).isEqualTo(StreamState.CLOSED);
  }

  @Test
  void startTimesOutWithRequestTimeoutException() {
    server.onText((peer, text) -> {}); // never acknowledges
    TradeSmartStream stream = stream(config().build(), new Recorder());

    assertThatThrownBy(() -> stream.start(Duration.ofMillis(300)))
        .isInstanceOf(RequestTimeoutException.class)
        .hasMessage("Stream did not connect within 0.3s");
    assertThat(stream.state()).isEqualTo(StreamState.CLOSED);
  }

  @Test
  void aTerminalErrorReachesOnErrorAfterTheEarlierMessages() throws Exception {
    started(config().reconnectMaxAttempts(0).build(), new Recorder());
    Peer peer = server.peer(0);
    peer.send(tf("22", "1"));
    peer.send(tf("22", "2"));
    peer.sendClose(1001);
    await(() -> events.contains("error:NetworkException"), "onError");

    assertThat(events)
        .containsExactly(
            "connect",
            "message:tf",
            "touchline:tf",
            "message:tf",
            "touchline:tf",
            "disconnect",
            "error:NetworkException");
  }

  // --- callbacks that throw or block
  // --------------------------------------------------------------

  @Test
  void aCallbackThatInterruptsItsOwnThreadDoesNotEndDelivery() throws Exception {
    TradeSmartStream stream =
        started(
            config().build(),
            new Recorder() {
              @Override
              public void onMessage(StreamMessage message) {
                super.onMessage(message);
                Thread.currentThread().interrupt(); // e.g. a restored flag after a caught wait
              }
            });
    Peer peer = server.peer(0);
    peer.send(tf("22", "1"));
    peer.send(tf("22", "2"));
    peer.send(tf("22", "3"));
    await(() -> events.stream().filter("touchline:tf"::equals).count() == 3, "all 3 messages");

    assertThat(stream.state()).isEqualTo(StreamState.CONNECTED);
    assertThat(log.messages("WARN"))
        .containsOnlyOnce(
            "a stream callback left its thread interrupted; the interrupt flag was cleared");
    stream.stop();
    assertThat(events).endsWith("disconnect");
  }

  @Test
  void aCallbackThatThrowsGoesToOnErrorAndTheStreamContinues() throws Exception {
    started(
        config().build(),
        new Recorder() {
          @Override
          public void onTouchline(StreamMessage message) {
            super.onTouchline(message);
            throw new IllegalStateException("user bug");
          }

          @Override
          public void onError(Throwable error) {
            super.onError(error);
            throw new IllegalArgumentException("onError bug");
          }
        });
    Peer peer = server.peer(0);
    peer.send(tf("22", "1"));
    peer.send(tf("22", "2"));
    await(() -> events.size() >= 7, "both messages");

    assertThat(events)
        .containsExactly(
            "connect",
            "message:tf",
            "touchline:tf",
            "error:IllegalStateException",
            "message:tf",
            "touchline:tf",
            "error:IllegalStateException");
    assertThat(log.messages("ERROR"))
        .contains(
            "onTouchline callback raised: IllegalStateException",
            "onError callback raised: IllegalArgumentException");
  }

  @Test
  void anErrorThrownByACallbackStopsTheStream() throws Exception {
    TradeSmartStream stream =
        started(
            config().build(),
            new Recorder() {
              @Override
              public void onTouchline(StreamMessage message) {
                throw new AssertionError("fatal");
              }
            });
    server.peer(0).send(tf("22", "1"));
    await(() -> stream.state() == StreamState.CLOSED, "CLOSED");
    await(() -> events.contains("error:AssertionError"), "onError");
    assertThat(log.anyContains("stream callback thread stopped by AssertionError")).isTrue();
  }

  /**
   * On fake time: three 0.1 s heartbeats (each answered before the next), and stop(1 s) waits
   * exactly 1 s of the clock for the blocked callback. The real-time version used a real 0.1 s
   * heartbeat (a loaded host could see a false silence and leave CONNECTED) and the wall clock.
   */
  @Test
  void aCallbackThatBlocksForeverDoesNotStopHeartbeatsAndStopReturns() throws Exception {
    FakeScheduler fake = fakeTime();
    server.onText(TestWebSocketServer.autoAck());
    TradeSmartStream stream =
        stream(
            config().heartbeatInterval(0.1).build(),
            new StreamListener() {
              @Override
              public void onMessage(StreamMessage message) {
                try {
                  release.await(); // blocks until the test ends
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              }
            });
    stream.start();
    Peer peer = server.peer(0);
    for (int i = 0; i < 50; i++) {
      peer.send(tf("22", Integer.toString(i)));
    }
    long acks = stream.heartbeatAcks();
    for (int i = 1; i <= 3; i++) {
      long before = stream.heartbeatAcks();
      fake.advance(Duration.ofMillis(100));
      await(() -> stream.heartbeatAcks() > before, "the hk of the heartbeat");
    }
    await(() -> stream.heartbeatAcks() >= acks + 3, "heartbeats answered while blocked");
    await(() -> "49".equals(lp(stream.snapshot("NSE|22"))), "every message read");
    assertThat(stream.state()).isEqualTo(StreamState.CONNECTED);

    long start = fake.nanoTime();
    Thread stopper = new Thread(() -> stream.stop(Duration.ofSeconds(1)), "test-stopper");
    stopper.start();
    fake.awaitWaiter("join", WAIT); // stop() waits for the blocked callback thread
    fake.advance(Duration.ofSeconds(1));
    stopper.join(WAIT.toMillis());
    assertThat(stopper.isAlive()).as("stop() returned").isFalse();
    Duration took = fake.since(start);

    assertThat(took).isLessThan(Duration.ofSeconds(3));
    assertThat(stream.state()).isEqualTo(StreamState.CLOSED);
    assertThat(log.messages("WARN"))
        .contains(
            "a stream callback is still running after 1.0s; remaining callbacks may run after"
                + " stop() returns");
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      if (thread.isAlive() && thread.getName().startsWith("tradesmart")) {
        assertThat(thread.isDaemon()).as(thread.getName()).isTrue();
      }
    }
  }

  private static @Nullable Object lp(@Nullable Map<String, String> snapshot) {
    return snapshot == null ? null : snapshot.get("lp");
  }

  // --- runForever and subscriptions inside callbacks ---------------------------------------------

  @Test
  void runForeverInsideACallbackIsRefused() throws Exception {
    AtomicReference<@Nullable TradeSmartStream> self = new AtomicReference<>();
    AtomicReference<@Nullable Throwable> refused = new AtomicReference<>();
    CountDownLatch done = new CountDownLatch(1);
    TradeSmartStream stream =
        started(
            config().build(),
            new StreamListener() {
              @Override
              public void onMessage(StreamMessage message) {
                try {
                  TradeSmartStream s = self.get();
                  if (s != null) {
                    s.runForever();
                  }
                } catch (RuntimeException e) {
                  refused.set(e);
                } finally {
                  done.countDown();
                }
              }
            });
    self.set(stream);
    server.peer(0).send(tf("22", "1"));
    assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(refused.get())
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("runForever() cannot be called from a stream callback");
  }

  @Test
  void runForeverReturnsOnceTheStreamHasStopped() throws Exception {
    TradeSmartStream stream = started(config().build(), new Recorder());
    Thread runner = Thread.currentThread();
    Thread stopper =
        new Thread(
            () -> {
              // Stops once this thread waits inside runForever() (after 20 s regardless).
              try {
                Poll.until(() -> runner.getState() == Thread.State.WAITING, WAIT, () -> "");
              } catch (AssertionError e) {
                // stop anyway: runForever() must still return
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              stream.stop();
            });
    stopper.start();
    stream.runForever();
    assertThat(stream.state()).isEqualTo(StreamState.CLOSED);
    assertThat(events).endsWith("disconnect");
  }

  @Test
  void subscribingInsideACallbackWorks() throws Exception {
    AtomicReference<@Nullable TradeSmartStream> self = new AtomicReference<>();
    AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    TradeSmartStream stream =
        stream(
            config().build(),
            new StreamListener() {
              @Override
              public void onConnect() {
                try {
                  TradeSmartStream s = self.get();
                  if (s != null) {
                    s.subscribeTouchline("NSE|22");
                    s.subscribeOrders();
                  }
                } catch (RuntimeException e) {
                  failure.set(e);
                }
              }
            });
    self.set(stream);
    server.onText(TestWebSocketServer.autoAck());
    stream.start();
    Peer peer = server.peer(0);
    List<String> texts = peer.awaitTexts(3);
    assertThat(failure.get()).isNull();
    assertThat(texts.subList(1, 3))
        .containsExactly("{\"t\":\"t\",\"k\":\"NSE|22\"}", "{\"t\":\"o\",\"actid\":\"TEST1\"}");
  }

  @Test
  void subscriptionsNeedARunningStream() {
    TradeSmartStream stream = stream(config().build(), new Recorder());
    assertThatThrownBy(() -> stream.subscribeTouchline("NSE|22"))
        .isInstanceOf(TradeSmartException.class)
        .hasMessage("stream is not running; call start() first");
    server.onText(TestWebSocketServer.autoAck());
    stream.start();
    stream.stop();
    assertThatThrownBy(stream::subscribeOrders)
        .isInstanceOf(TradeSmartException.class)
        .hasMessage("stream is closed; create a new stream");
  }

  // --- fromClient / fromEnv ----------------------------------------------------------------------

  private String connectFrameOf(TradeSmartStream stream) {
    streams.add(stream);
    server.onText(TestWebSocketServer.autoAck());
    stream.start();
    return server.peer(0).awaitTexts(1).get(0);
  }

  @Test
  void fromClientUsesTheClientsIdTokenAndConfiguration() {
    try (TradeSmart client =
        new TradeSmart(
            CLIENT,
            TradeSmart.Options.builder().accessToken(TOKEN).config(config().build()).build())) {
      String frame = connectFrameOf(TradeSmartStream.fromClient(client, new Recorder()));
      assertThat(frame).contains("\"uid\":\"TEST1\"", "\"accesstoken\":\"" + TOKEN + "\"");
    }
  }

  @Test
  void fromClientKeepsAHeldAccessTokenAndRefusesAMissingOrExpiredOne() {
    AccessToken fresh = AccessToken.of(TOKEN, OffsetDateTime.now(ZoneOffset.UTC));
    try (AsyncTradeSmart client =
        new AsyncTradeSmart(
            CLIENT,
            TradeSmart.Options.builder().accessToken(fresh).config(config().build()).build())) {
      String frame = connectFrameOf(TradeSmartStream.fromClient(client, new Recorder()));
      assertThat(frame).contains("\"accesstoken\":\"" + TOKEN + "\"");
    }
    try (TradeSmart none = new TradeSmart(CLIENT)) {
      assertThatThrownBy(() -> TradeSmartStream.fromClient(none, new Recorder()))
          .isInstanceOf(AuthenticationException.class);
    }
    AccessToken expired = AccessToken.of(TOKEN, OffsetDateTime.now(ZoneOffset.UTC).minusDays(3));
    try (TradeSmart old =
        new TradeSmart(CLIENT, TradeSmart.Options.builder().accessToken(expired).build())) {
      assertThatThrownBy(() -> TradeSmartStream.fromClient(old, new Recorder()))
          .isInstanceOf(AuthenticationException.class)
          .hasMessageNotContaining(TOKEN);
    }
  }

  @Test
  void fromEnvReadsTheVariablesAndIgnoresTheAppKey() {
    Map<String, String> env =
        Map.of(
            "TRADESMART_CLIENT_ID", CLIENT,
            "TRADESMART_ACCESS_TOKEN", TOKEN,
            "TRADESMART_APP_KEY", "app-key-synthetic");
    ClientConfig config = config().environment(env::get).build();
    String frame = connectFrameOf(TradeSmartStream.fromEnv(config, new Recorder()));
    assertThat(frame).contains("\"uid\":\"TEST1\"", "\"accesstoken\":\"" + TOKEN + "\"");

    ClientConfig appKeyOnly =
        config()
            .environment(
                Map.of("TRADESMART_APP_KEY", "app-key-synthetic", "TRADESMART_CLIENT_ID", CLIENT)
                    ::get)
            .build();
    assertThatThrownBy(() -> TradeSmartStream.fromEnv(appKeyOnly, new Recorder()))
        .isInstanceOf(ConfigurationException.class);
  }
}
