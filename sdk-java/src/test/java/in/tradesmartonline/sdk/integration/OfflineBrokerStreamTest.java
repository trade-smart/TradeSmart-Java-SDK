package in.tradesmartonline.sdk.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.OrderStatus;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.models.DepthAck;
import in.tradesmartonline.sdk.models.DepthFeed;
import in.tradesmartonline.sdk.models.OrderUpdate;
import in.tradesmartonline.sdk.models.PositionAck;
import in.tradesmartonline.sdk.models.PositionUpdate;
import in.tradesmartonline.sdk.models.StreamMessage;
import in.tradesmartonline.sdk.models.TouchlineAck;
import in.tradesmartonline.sdk.models.TouchlineFeed;
import in.tradesmartonline.sdk.params.ModifyOrderParams;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import in.tradesmartonline.sdk.stream.AsyncTradeSmartStream;
import in.tradesmartonline.sdk.stream.StreamListener;
import in.tradesmartonline.sdk.stream.StreamState;
import in.tradesmartonline.sdk.stream.TradeSmartStream;
import in.tradesmartonline.sdk.testing.OfflineBroker;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The offline broker's stream half and lifecycle (sdk-behaviour.md §16 "Stream drills", "Stream
 * acks", "Lifecycle", "Isolation"): real streams talk to the broker's loopback WebSocket server.
 * The tests that wait for a pushed message or a reply use {@link #steady} streams.
 */
@Timeout(120)
class OfflineBrokerStreamTest {

  private static final Duration WAIT = Duration.ofSeconds(15);
  private static final String SBIN = "NSE|3045";

  /**
   * The settings of a {@link #steady} stream: a 60 s heartbeat, so silence is detected only after
   * 120 s (this class's timeout). A stream from {@code broker.stream} sends a heartbeat every 0.5 s
   * and reconnects after 1 s without a frame; a loaded machine (a starved container, a GC pause)
   * can stall the heartbeat round trip that long, and that reconnect drops every {@code om}, {@code
   * pm}, {@code tf}, {@code df} or reply sent while it happens (nothing is replayed, as on the real
   * stream): a test waiting for one then timed out. 60 s, not 30: the broker replaces the default.
   */
  private static final ClientConfig STEADY = ClientConfig.builder().heartbeatInterval(60).build();

  private final List<AutoCloseable> open = new ArrayList<>();

  @AfterEach
  void closeAll() throws Exception {
    for (int i = open.size() - 1; i >= 0; i--) {
      open.get(i).close();
    }
  }

  // ------------------------------------------------------------------ helpers

  private OfflineBroker broker() {
    OfflineBroker broker = new OfflineBroker();
    open.add(broker);
    broker.addInstrument("NSE", "3045", "SBIN-EQ");
    return broker;
  }

  private TradeSmart client(OfflineBroker broker) {
    TradeSmart client = broker.client();
    open.add(client);
    return client;
  }

  private TradeSmartStream started(OfflineBroker broker, Recorder recorder) {
    return started(broker.stream(recorder));
  }

  /**
   * A started stream on the broker with the {@link #STEADY} heartbeat, built from a broker client
   * ({@code broker.stream} always has the broker's 0.5 s heartbeat): for the tests that wait for a
   * pushed message or a reply and so need one unbroken connection. The drills and lifecycle tests
   * use {@link #started(OfflineBroker, Recorder)}. A {@code fromClient} stream is not registered
   * with the broker, so {@code broker.close()} does not stop it: the teardown closes it.
   */
  private TradeSmartStream steady(OfflineBroker broker, Recorder recorder) {
    TradeSmart client = broker.client(STEADY);
    open.add(client);
    return started(TradeSmartStream.fromClient(client, recorder));
  }

  private TradeSmartStream started(TradeSmartStream stream) {
    open.add(stream);
    stream.start();
    assertThat(stream.state()).isEqualTo(StreamState.CONNECTED);
    return stream;
  }

  private static PlaceOrderParams buy() {
    return PlaceOrderParams.builder()
        .exchange("NSE")
        .tradingsymbol("SBIN-EQ")
        .quantity(2)
        .transactionType("B")
        .product("C")
        .orderType("LMT")
        .price("800")
        .build();
  }

  private static void await(BooleanSupplier condition, String what) {
    long deadline = System.nanoTime() + WAIT.toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for " + what);
      }
      pause(10);
    }
  }

  private static void pause(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  /** Runs the GC until {@code done} holds, for up to 10 s. */
  private static void awaitGc(BooleanSupplier done, String what) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!done.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for " + what + " after GC");
      }
      System.gc();
      pause(50);
    }
  }

  private static void collectGarbage() {
    for (int i = 0; i < 5; i++) {
      System.gc();
      pause(20);
    }
  }

  /** Records every message and lifecycle callback. */
  static final class Recorder implements StreamListener {
    final List<StreamMessage> messages = new CopyOnWriteArrayList<>();
    final List<String> events = new CopyOnWriteArrayList<>();

    @Override
    public void onMessage(StreamMessage message) {
      messages.add(message);
    }

    @Override
    public void onConnect() {
      events.add("connect");
    }

    @Override
    public void onDisconnect() {
      events.add("disconnect");
    }

    @Override
    public void onReconnect() {
      events.add("reconnect");
    }

    @Override
    public void onError(Throwable error) {
      events.add("error:" + error.getClass().getSimpleName());
    }

    <T extends StreamMessage> List<T> of(Class<T> type) {
      List<T> out = new ArrayList<>();
      for (StreamMessage message : messages) {
        if (type.isInstance(message)) {
          out.add(type.cast(message));
        }
      }
      return out;
    }

    long count(String event) {
      return events.stream().filter(event::equals).count();
    }
  }

  // ------------------------------------------------------------------ order and position updates

  @Nested
  class Updates {

    @Test
    void everyOrderChangePushesAnOmAndAFillAlsoPushesAPm() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      Recorder recorder = new Recorder();
      TradeSmartStream stream = steady(broker, recorder);
      stream.subscribeOrders();
      stream.subscribePositions();
      await(() -> !recorder.of(PositionAck.class).isEmpty(), "pk");

      String id = client.placeOrder(buy());
      await(() -> !recorder.of(OrderUpdate.class).isEmpty(), "om after place");
      assertThat(recorder.of(OrderUpdate.class).get(0).orderId()).isEqualTo(id);
      int placed = recorder.of(OrderUpdate.class).size();

      client.modifyOrder(
          id,
          ModifyOrderParams.builder()
              .exchange("NSE")
              .tradingsymbol("SBIN-EQ")
              .quantity(2)
              .price("801")
              .orderType("LMT")
              .product("C")
              .build());
      await(() -> recorder.of(OrderUpdate.class).size() > placed, "om after modify");
      int modified = recorder.of(OrderUpdate.class).size();
      assertThat(recorder.of(PositionUpdate.class)).isEmpty();

      broker.fill(id, "801", 1);
      await(() -> recorder.of(OrderUpdate.class).size() > modified, "om after a partial fill");
      await(() -> recorder.of(PositionUpdate.class).size() == 1, "pm after a partial fill");
      broker.fill(id, "801");
      await(
          () ->
              recorder.of(OrderUpdate.class).stream()
                  .anyMatch(u -> OrderStatus.COMPLETE.equals(u.status())),
          "om COMPLETE");
      await(() -> recorder.of(PositionUpdate.class).size() == 2, "pm after the last fill");

      String second = client.placeOrder(buy());
      int before = recorder.of(OrderUpdate.class).size();
      broker.cancel(second);
      await(
          () ->
              recorder.of(OrderUpdate.class).stream()
                  .skip(before)
                  .anyMatch(
                      u -> second.equals(u.orderId()) && OrderStatus.CANCELED.equals(u.status())),
          "om CANCELED");
      assertThat(recorder.events).doesNotContain("disconnect");
    }

    @Test
    void anOrderSubscriptionHasNoAcknowledgement() {
      OfflineBroker broker = broker();
      Recorder recorder = new Recorder();
      TradeSmartStream stream = steady(broker, recorder);
      stream.subscribeOrders();
      // The server answers in order: an ack for the order subscription would come before the pk.
      stream.subscribePositions();
      await(() -> !recorder.messages.isEmpty(), "pk");
      pause(200);
      assertThat(recorder.messages).hasSize(1);
      assertThat(recorder.messages.get(0)).isInstanceOf(PositionAck.class);
    }

    @Test
    void aStreamThatDidNotSubscribeGetsNoUpdates() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      Recorder quiet = new Recorder();
      steady(broker, quiet);
      Recorder loud = new Recorder();
      TradeSmartStream subscribed = steady(broker, loud);
      subscribed.subscribeOrders();
      subscribed.subscribePositions();
      await(() -> !loud.of(PositionAck.class).isEmpty(), "pk");
      String id = client.placeOrder(buy());
      broker.fill(id, "800");
      await(() -> !loud.of(PositionUpdate.class).isEmpty(), "pm");
      pause(200);
      assertThat(quiet.messages).isEmpty();
    }

    @Test
    void anAsyncStreamGetsTheUpdatesToo() throws Exception {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      List<StreamMessage> messages = new CopyOnWriteArrayList<>();
      AsyncTradeSmartStream stream =
          broker.asyncStream(
              AsyncTradeSmartStream.Options.builder()
                  .onMessage(messages::add)
                  .config(STEADY)
                  .build());
      open.add(() -> stream.close().get(10, TimeUnit.SECONDS));
      stream.connect().get(10, TimeUnit.SECONDS);
      assertThat(stream.state()).isEqualTo(StreamState.CONNECTED);
      stream.subscribeOrders().get(10, TimeUnit.SECONDS);
      stream.subscribePositions().get(10, TimeUnit.SECONDS);
      await(() -> messages.stream().anyMatch(PositionAck.class::isInstance), "pk");
      String id = client.placeOrder(buy());
      await(
          () ->
              messages.stream().anyMatch(m -> m instanceof OrderUpdate u && id.equals(u.orderId())),
          "om");
    }
  }

  // ------------------------------------------------------------------ ticks

  @Nested
  class Ticks {

    @Test
    void aSubscriptionIsAcknowledgedWithTheQuoteAndATickReachesSubscribedStreams() {
      OfflineBroker broker = broker();
      broker.setQuote("NSE", "3045", Map.of("lastPrice", "800.10"));
      Recorder recorder = new Recorder();
      TradeSmartStream stream = steady(broker, recorder);
      stream.subscribeTouchline(SBIN);
      stream.subscribeDepth(SBIN);
      await(() -> !recorder.of(DepthAck.class).isEmpty(), "dk");
      TouchlineAck tk = recorder.of(TouchlineAck.class).get(0);
      assertThat(tk.exchange()).isEqualTo("NSE");
      assertThat(tk.token()).isEqualTo("3045");
      assertThat(tk.tradingsymbol()).isEqualTo("SBIN-EQ");
      assertThat(tk.lastPrice()).isEqualByComparingTo("800.10");

      broker.tick("NSE", "3045", Map.of("lastPrice", "801.25", "volume", 1200));
      await(() -> !recorder.of(DepthFeed.class).isEmpty(), "df");
      TouchlineFeed tf = recorder.of(TouchlineFeed.class).get(0);
      assertThat(tf.token()).isEqualTo("3045");
      assertThat(tf.lastPrice()).isEqualByComparingTo("801.25");
      assertThat(tf.volume()).isEqualByComparingTo("1200");
      assertThat(recorder.of(DepthFeed.class).get(0).lastPrice()).isEqualByComparingTo("801.25");

      // A later subscription sees the ticked quote.
      Recorder late = new Recorder();
      TradeSmartStream second = steady(broker, late);
      second.subscribeTouchline(SBIN);
      await(() -> !late.of(TouchlineAck.class).isEmpty(), "tk");
      assertThat(late.of(TouchlineAck.class).get(0).lastPrice()).isEqualByComparingTo("801.25");
    }

    @Test
    void aTickForAnotherInstrumentOrAfterUnsubscribingIsNotSent() {
      OfflineBroker broker = broker();
      broker.addInstrument("NSE", "22", "ACC-EQ");
      Recorder recorder = new Recorder();
      TradeSmartStream stream = steady(broker, recorder);
      stream.subscribeTouchline(SBIN);
      await(() -> !recorder.of(TouchlineAck.class).isEmpty(), "tk");
      broker.tick("NSE", "22", Map.of("lastPrice", 2100));
      stream.unsubscribeTouchline(SBIN);
      await(() -> recorder.messages.stream().anyMatch(m -> "uk".equals(m.t())), "uk");
      broker.tick("NSE", "3045", Map.of("lastPrice", 805));
      pause(200);
      assertThat(recorder.of(TouchlineFeed.class)).isEmpty();
    }

    @Test
    void aTickRefusesAnUnknownFieldOrANonNumericValueAtOnce() {
      OfflineBroker broker = broker();
      assertThatThrownBy(() -> broker.tick("NSE", "3045", Map.of("lastPrise", 1)))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("lastPrise");
      assertThatThrownBy(() -> broker.tick("NSE", "3045", Map.of("lastPrice", "abc")))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  // ------------------------------------------------------------------ stream drills

  @Nested
  class StreamDrills {

    @Test
    void aDropMakesTheClientReconnectAndResubscribe() {
      OfflineBroker broker = broker();
      Recorder recorder = new Recorder();
      TradeSmartStream stream = steady(broker, recorder);
      stream.subscribeTouchline(SBIN);
      stream.subscribeOrders();
      stream.subscribePositions();
      await(() -> !recorder.of(PositionAck.class).isEmpty(), "pk");
      broker.dropStream();
      await(() -> recorder.count("reconnect") >= 1, "the reconnect");
      await(() -> recorder.of(TouchlineAck.class).size() >= 2, "the touchline resubscription");
      await(() -> recorder.of(PositionAck.class).size() >= 2, "the positions resubscription");
      assertThat(stream.reconnectCount()).isGreaterThanOrEqualTo(1);
      broker.tick("NSE", "3045", Map.of("lastPrice", 790));
      await(() -> !recorder.of(TouchlineFeed.class).isEmpty(), "tf after the reconnect");
      // The order subscription was replayed too.
      TradeSmart client = client(broker);
      String id = client.placeOrder(buy());
      await(
          () -> recorder.of(OrderUpdate.class).stream().anyMatch(u -> id.equals(u.orderId())),
          "om after the reconnect");
    }

    @Test
    void aRefusedLoginIsAnAuthenticationErrorAndOnlyTheNextLoginIsRefused() {
      OfflineBroker broker = broker();
      broker.refuseStreamLogin();
      TradeSmartStream refused = broker.stream(new Recorder());
      open.add(refused);
      assertThatThrownBy(refused::start).isInstanceOf(AuthenticationException.class);
      assertThat(refused.state()).isEqualTo(StreamState.CLOSED);
      started(broker, new Recorder());
    }

    @Test
    void silenceIsDetectedAtTheHalfSecondHeartbeatAndResumeAnswersAgain() {
      OfflineBroker broker = broker();
      Recorder recorder = new Recorder();
      TradeSmartStream stream = started(broker, recorder);
      await(() -> stream.heartbeatAcks() >= 1, "a heartbeat ack");
      broker.silenceStream();
      long silenced = System.nanoTime();
      await(() -> recorder.count("disconnect") >= 1, "the silence detection");
      // 2 x 0.5 s of silence, plus at most one heartbeat interval and scheduling slack.
      assertThat(Duration.ofNanos(System.nanoTime() - silenced)).isLessThan(Duration.ofSeconds(5));
      broker.resumeStream();
      await(() -> stream.state() == StreamState.CONNECTED, "the reconnect");
      long acks = stream.heartbeatAcks();
      await(() -> stream.heartbeatAcks() >= acks + 2, "heartbeat acks again");
      assertThat(stream.reconnectCount()).isGreaterThanOrEqualTo(1);
    }
  }

  // ------------------------------------------------------------------ lifecycle

  /** A stream and the private folder of its broker, which nothing else refers to. */
  private record Orphan(TradeSmartStream stream, Path folder) {}

  private static TradeSmart clientOfAnUnreferencedBroker() {
    return new OfflineBroker().client();
  }

  private static Orphan streamOfAnUnreferencedBroker(Recorder recorder) {
    OfflineBroker broker = new OfflineBroker();
    return new Orphan(broker.stream(recorder), broker.instrumentsDir());
  }

  private static Path folderOfADroppedBroker() {
    OfflineBroker broker = new OfflineBroker();
    try (TradeSmart client = broker.client()) {
      client.orders();
    }
    Path folder = broker.instrumentsDir();
    assertThat(folder).isDirectory();
    return folder;
  }

  private static List<Thread> sdkThreads() {
    List<Thread> out = new ArrayList<>();
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      String name = thread.getName();
      if (thread.isAlive() && (name.startsWith("tradesmart") || name.startsWith("HttpClient"))) {
        out.add(thread);
      }
    }
    return out;
  }

  @Nested
  class Lifecycle {

    @Test
    void closeWithConnectedStreamsEndsThemWithinItsTimeoutAndRemovesTheFolder() throws Exception {
      OfflineBroker broker = new OfflineBroker();
      Path folder = broker.instrumentsDir();
      assertThat(folder).isDirectory();
      Recorder recorder = new Recorder();
      TradeSmartStream stream = broker.stream(recorder);
      stream.start();
      stream.subscribeOrders();
      AsyncTradeSmartStream async =
          broker.asyncStream(AsyncTradeSmartStream.Options.builder().config(STEADY).build());
      async.connect().get(10, TimeUnit.SECONDS);
      // The sync stream is the broker's own, with its 0.5 s heartbeat: a load-induced reconnect
      // before close() is not close()'s doing, so only the events from close() on are checked.
      int before = recorder.events.size();
      long start = System.nanoTime();
      broker.close();
      Duration took = Duration.ofNanos(System.nanoTime() - start);
      assertThat(took).isLessThan(OfflineBroker.CLOSE_TIMEOUT.plusSeconds(1));
      assertThat(stream.state()).isEqualTo(StreamState.CLOSED);
      assertThat(async.state()).isEqualTo(StreamState.CLOSED);
      assertThat(Files.exists(folder)).isFalse();
      List<String> events = List.copyOf(recorder.events);
      assertThat(events).containsSubsequence("connect", "disconnect");
      assertThat(events.subList(before, events.size())).doesNotContain("reconnect");
      broker.close(); // idempotent
      assertThatThrownBy(() -> broker.stream(new Recorder()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("closed");
    }

    @Test
    void afterCloseEverySdkThreadStillAliveIsADaemon() throws Exception {
      OfflineBroker broker = new OfflineBroker();
      TradeSmart client = broker.client();
      Recorder recorder = new Recorder();
      TradeSmartStream stream = broker.stream(recorder);
      stream.start();
      AsyncTradeSmartStream async = broker.asyncStream(AsyncTradeSmartStream.Options.defaults());
      async.connect().get(10, TimeUnit.SECONDS);
      client.placeOrder(buy());
      List<Thread> running = sdkThreads();
      assertThat(running)
          .extracting(Thread::getName)
          .anyMatch(name -> name.startsWith("tradesmart-offline-stream"));
      assertThat(running).allMatch(Thread::isDaemon, "every SDK thread is a daemon");
      broker.close();
      client.close();
      assertThat(sdkThreads())
          .filteredOn(thread -> !thread.isDaemon())
          .extracting(Thread::getName)
          .isEmpty();
    }

    @Test
    void aBrokerKeptOnlyByItsClientStillWorksAndIsCleanedUpOnceTheClientIsGone() {
      TradeSmart client = clientOfAnUnreferencedBroker();
      Path folder = Path.of(Objects.requireNonNull(client.config().instrumentsDir()));
      collectGarbage();
      assertThat(folder).isDirectory();
      assertThat(client.orders()).isEmpty();
      assertThat(client.instruments("NSE")).isEmpty();
      assertThat(folder).isDirectory();
      client.close();
      client = null;
      awaitGc(() -> !Files.exists(folder), "the folder of a broker whose client is gone");
    }

    @Test
    void aBrokerKeptOnlyByItsStreamStillWorksAndIsCleanedUpOnceTheStreamIsGone() {
      Recorder recorder = new Recorder();
      Orphan orphan = streamOfAnUnreferencedBroker(recorder);
      Path folder = orphan.folder();
      TradeSmartStream stream = orphan.stream();
      orphan = null;
      collectGarbage();
      assertThat(folder).isDirectory();
      stream.start();
      stream.subscribePositions();
      await(() -> !recorder.of(PositionAck.class).isEmpty(), "pk");
      stream.stop();
      stream = null;
      awaitGc(() -> !Files.exists(folder), "the folder of a broker whose stream is gone");
    }

    @Test
    void aBrokerDroppedWithoutCloseHasItsFolderRemovedAfterGc() {
      Path folder = folderOfADroppedBroker();
      awaitGc(() -> !Files.exists(folder), "the folder of an unclosed broker");
    }
  }
}
