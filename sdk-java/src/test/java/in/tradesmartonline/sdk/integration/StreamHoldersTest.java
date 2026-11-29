package in.tradesmartonline.sdk.integration;

import static in.tradesmartonline.sdk.stream.StreamState.CONNECTED;
import static in.tradesmartonline.sdk.stream.StreamState.RECONNECTING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.errors.SubscriptionLimitException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.impl.stream.ChainFeed;
import in.tradesmartonline.sdk.impl.stream.StreamEngine;
import in.tradesmartonline.sdk.impl.stream.StreamEngine.Kind;
import in.tradesmartonline.sdk.impl.stream.StreamEvent;
import in.tradesmartonline.sdk.models.StreamMessage;
import in.tradesmartonline.sdk.models.TouchlineAck;
import in.tradesmartonline.sdk.models.TouchlineFeed;
import in.tradesmartonline.sdk.models.UnsubscribeAck;
import in.tradesmartonline.sdk.stream.ScripKey;
import in.tradesmartonline.sdk.support.MutableClock;
import in.tradesmartonline.sdk.support.Poll;
import in.tradesmartonline.sdk.support.TestWebSocketServer;
import in.tradesmartonline.sdk.support.TestWebSocketServer.Peer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Touchline key holders and the tick filter of the real stream engine against the loopback server
 * (sdk-behaviour.md §9.4): the client and live chains hold keys, {@code t} / {@code u} go out only
 * as the holder rules say, ticks of chain-only keys feed the chains and never reach the sink, and
 * holder changes stay atomic with the reconnect replay.
 */
class StreamHoldersTest {

  private static final String CLIENT = "TEST1";
  private static final String TOKEN = "tok-SECRET-0123456789";
  private static final Duration WAIT = Duration.ofSeconds(20);

  private final TestWebSocketServer server = TestWebSocketServer.start();
  private final List<StreamEvent> events = new CopyOnWriteArrayList<>();
  private final CapturedLog log = CapturedLog.create("tradesmart.stream");
  private final MutableClock clock = new MutableClock();
  private final List<StreamEngine> engines = new ArrayList<>();
  private final AtomicInteger markers = new AtomicInteger();

  /** What one chain's feed was given. */
  private record Tick(
      String key, Map<String, String> values, Instant receivedAt, boolean deliveredToClient) {}

  @AfterEach
  void tearDown() throws Exception {
    for (StreamEngine engine : engines) {
      engine.close().get(WAIT.toSeconds(), TimeUnit.SECONDS);
    }
    server.close();
    assertThat(server.protocolErrors()).as("unmasked client frames").isZero();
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

  /**
   * The connect and heartbeat answers, plus a {@code tk} per key of each {@code t} and a {@code uk}
   * for each {@code u}.
   */
  private static BiConsumer<Peer, String> answering() {
    BiConsumer<Peer, String> acks = TestWebSocketServer.autoAck();
    return (peer, text) -> {
      acks.accept(peer, text);
      String type = TestWebSocketServer.typeOf(text);
      if ("t".equals(type)) {
        for (String key : keysOf(text)) {
          peer.send(tick("tk", key, "1.00"));
        }
      } else if ("u".equals(type)) {
        peer.send("{\"t\":\"uk\",\"k\":\"" + String.join("#", keysOf(text)) + "\"}");
      }
    };
  }

  private static List<String> keysOf(String frame) {
    Map<?, ?> map = (Map<?, ?>) JsonReader.parse(frame);
    return Arrays.asList(((String) map.get("k")).split("#"));
  }

  private static String tick(String type, String key, String lastPrice) {
    String[] parts = key.split("\\|");
    return "{\"t\":\""
        + type
        + "\",\"e\":\""
        + parts[0]
        + "\",\"tk\":\""
        + parts[1]
        + "\",\"lp\":\""
        + lastPrice
        + "\"}";
  }

  private StreamEngine engine(ClientConfig config, StreamEngine.Seams seams) {
    StreamEngine engine =
        new StreamEngine(StreamEngine.Credentials.of(CLIENT, TOKEN), config, events::add, seams);
    engines.add(engine);
    return engine;
  }

  private StreamEngine connected(ClientConfig config) throws Exception {
    return connected(config, new StreamEngine.Seams(log.log(), () -> 1.0, clock));
  }

  private StreamEngine connected(ClientConfig config, StreamEngine.Seams seams) throws Exception {
    server.onText(answering());
    StreamEngine engine = engine(config, seams);
    try {
      engine.connect().get(WAIT.toSeconds(), TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      throw new AssertionError("the connect failed: " + e.getCause(), e);
    }
    assertThat(engine.state()).isEqualTo(CONNECTED);
    return engine;
  }

  private static ChainFeed recording(List<Tick> into) {
    return (key, values, receivedAt, delivered) ->
        into.add(new Tick(key, values, receivedAt, delivered));
  }

  /** As {@link #recording(List)}; the merged values a depth message gives go to {@code merges}. */
  private static ChainFeed recording(List<Tick> into, List<Map<String, String>> merges) {
    return new ChainFeed() {
      @Override
      public void touchline(
          String key, Map<String, String> values, Instant receivedAt, boolean delivered) {
        into.add(new Tick(key, values, receivedAt, delivered));
      }

      @Override
      public void merged(String key, Map<String, String> values) {
        merges.add(values);
      }
    };
  }

  private void await(BooleanSupplier condition, String what) throws InterruptedException {
    Poll.until(
        condition,
        WAIT,
        () -> "timed out waiting for " + what + "; events " + events + ", log " + log.lines());
  }

  /** The touchline messages the sink got, as {@code "tk NFO|1"} / {@code "tf NFO|1"}. */
  private List<String> touchlines() {
    List<String> out = new ArrayList<>();
    for (StreamEvent event : events) {
      if (event instanceof StreamEvent.Message m) {
        StreamMessage message = m.message();
        if (message instanceof TouchlineAck ack) {
          out.add("tk " + ack.exchange() + "|" + ack.token());
        } else if (message instanceof TouchlineFeed feed) {
          out.add("tf " + feed.exchange() + "|" + feed.token());
        }
      }
    }
    return out;
  }

  private List<StreamMessage> messages() {
    List<StreamMessage> out = new ArrayList<>();
    for (StreamEvent event : events) {
      if (event instanceof StreamEvent.Message m) {
        out.add(m.message());
      }
    }
    return out;
  }

  /**
   * Subscribes to the depth of a new key and waits for the server to get that {@code d}: every
   * frame the engine queued before it has reached the server.
   */
  private void marker(StreamEngine engine, Peer peer) throws InterruptedException {
    String key = "NSE|" + (90000 + markers.incrementAndGet());
    String frame = "{\"t\":\"d\",\"k\":\"" + key + "\"}";
    engine.subscribe(Kind.DEPTH, keys(key));
    Poll.until(
        () -> peer.textsOfType("d").contains(frame),
        WAIT,
        () -> "the marker never reached the server: " + peer.texts());
  }

  /** Sends a tick of an instrument no one holds and waits until the sink got it. */
  private void readerMarker(Peer peer) throws InterruptedException {
    int before = touchlines().size();
    peer.send(tick("tf", "NFO|9999", "9.00"));
    await(() -> touchlines().size() > before, "the reader marker");
  }

  private static List<ScripKey> keys(String... keys) {
    return Arrays.stream(keys).map(ScripKey::parse).toList();
  }

  // --- tests -------------------------------------------------------------------------------------

  /**
   * The client lets go of a key a chain holds: no u, the chain keeps getting it, the client not.
   */
  @Test
  void clientUnsubscribeKeepsChainKey() throws Exception {
    StreamEngine engine = connected(config().build());
    Peer peer = server.peer(0);
    List<Tick> ticks = new CopyOnWriteArrayList<>();
    Object chain = new Object();
    engine.subscribe(Kind.TOUCHLINE, keys("NFO|1001"));
    await(() -> touchlines().contains("tk NFO|1001"), "the client's tk");
    engine.chainRegister(chain, recording(ticks));
    engine.chainAcquire(chain, List.of("NFO|1001", "NFO|1002"));
    await(() -> ticks.size() == 1, "the chain's tk");
    assertThat(ticks.get(0).key()).isEqualTo("NFO|1002");
    assertThat(ticks.get(0).deliveredToClient()).isFalse();

    engine.unsubscribe(Kind.TOUCHLINE, keys("NFO|1001"));
    marker(engine, peer);
    assertThat(peer.textsOfType("u")).isEmpty();
    assertThat(peer.textsOfType("t"))
        .containsExactly("{\"t\":\"t\",\"k\":\"NFO|1001\"}", "{\"t\":\"t\",\"k\":\"NFO|1002\"}");

    peer.send(tick("tf", "NFO|1001", "2.00"));
    readerMarker(peer);
    assertThat(ticks).hasSize(2);
    assertThat(ticks.get(1).key()).isEqualTo("NFO|1001");
    assertThat(ticks.get(1).deliveredToClient()).isFalse();
    assertThat(touchlines()).containsExactly("tk NFO|1001", "tf NFO|9999");
    assertThat(engine.snapshot("NFO|1001")).containsEntry("lp", "2.00"); // kept for every key
    assertThat(engine.isHeld("NFO|1001")).isTrue();
  }

  /**
   * The feed gets each touchline message with the key's merged snapshot (so a chain keeps values
   * and receive instant together), and a depth message of a held key gives the chain the new merged
   * values without a new instant; a depth message of a key no chain holds gives it nothing.
   */
  @Test
  void theFeedCarriesTheMergedValuesAndADepthMessageMergesIntoThem() throws Exception {
    StreamEngine engine = connected(config().build());
    Peer peer = server.peer(0);
    List<Tick> ticks = new CopyOnWriteArrayList<>();
    List<Map<String, String>> merges = new CopyOnWriteArrayList<>();
    Object chain = new Object();
    engine.chainRegister(chain, recording(ticks, merges));
    engine.chainAcquire(chain, List.of("NFO|3001"));
    await(() -> ticks.size() == 1, "the chain's tk");
    assertThat(ticks.get(0).values()).isEqualTo(engine.snapshot("NFO|3001"));

    peer.send(tick("tf", "NFO|3001", "2.00"));
    peer.send("{\"t\":\"df\",\"e\":\"NFO\",\"tk\":\"3001\",\"bp1\":\"1.95\"}");
    peer.send("{\"t\":\"df\",\"e\":\"NFO\",\"tk\":\"4001\",\"bp1\":\"5.00\"}");
    readerMarker(peer);

    assertThat(ticks).hasSize(2);
    assertThat(ticks.get(1).values()).containsEntry("lp", "2.00");
    assertThat(merges).hasSize(1);
    assertThat(merges.get(0)).containsEntry("lp", "2.00").containsEntry("bp1", "1.95");
    assertThat(merges.get(0)).isEqualTo(engine.snapshot("NFO|3001"));
  }

  /**
   * A key the stream already has values for (the client held it) gives a chain that acquires it
   * those values at once, with no touchline: no new acknowledgement comes for it.
   */
  @Test
  void acquiringAKeyTheStreamAlreadyHasGivesTheChainItsValues() throws Exception {
    StreamEngine engine = connected(config().build());
    List<Tick> ticks = new CopyOnWriteArrayList<>();
    List<Map<String, String>> merges = new CopyOnWriteArrayList<>();
    Object chain = new Object();
    engine.subscribe(Kind.TOUCHLINE, keys("NFO|5001"));
    await(() -> touchlines().contains("tk NFO|5001"), "the client's tk");
    engine.chainRegister(chain, recording(ticks, merges));

    engine.chainAcquire(chain, List.of("NFO|5001"));

    assertThat(merges).containsExactly(engine.snapshot("NFO|5001"));
    assertThat(ticks).isEmpty();
  }

  @Test
  void chainOnlyTicksNeverReachTheSink() throws Exception {
    StreamEngine engine = connected(config().build());
    Peer peer = server.peer(0);
    List<Tick> ticks = new CopyOnWriteArrayList<>();
    Object chain = new Object();
    engine.chainRegister(chain, recording(ticks));
    engine.chainAcquire(chain, List.of("NFO|2001"));
    await(() -> ticks.size() == 1, "the chain's tk");
    peer.send(tick("tf", "NFO|2001", "3.00"));
    peer.send(tick("tf", "NFO|2001", "4.00"));
    readerMarker(peer);

    assertThat(ticks).extracting(Tick::key).containsExactly("NFO|2001", "NFO|2001", "NFO|2001");
    assertThat(ticks).extracting(Tick::deliveredToClient).containsOnly(false);
    assertThat(touchlines()).containsExactly("tf NFO|9999");
    assertThat(engine.snapshot("NFO|2001")).containsEntry("lp", "4.00");
  }

  @Test
  void lateTickWithNoHolderStillReachesTheClient() throws Exception {
    StreamEngine engine = connected(config().build());
    Peer peer = server.peer(0);
    List<Tick> ticks = new CopyOnWriteArrayList<>();
    Object chain = new Object();
    engine.chainRegister(chain, recording(ticks));
    engine.chainAcquire(chain, List.of("NFO|3001"));
    await(() -> ticks.size() == 1, "the chain's tk");
    engine.chainRelease(chain, List.of("NFO|3001"));
    marker(engine, peer);
    assertThat(peer.textsOfType("u")).containsExactly("{\"t\":\"u\",\"k\":\"NFO|3001\"}");

    peer.send(tick("tf", "NFO|3001", "5.00")); // a late tick after the u
    await(() -> touchlines().contains("tf NFO|3001"), "the late tick");
    assertThat(ticks).hasSize(1);
    assertThat(engine.isHeld("NFO|3001")).isFalse();
  }

  @Test
  void clientResubscribeStillSendsT() throws Exception {
    StreamEngine engine = connected(config().build());
    Peer peer = server.peer(0);
    Object chain = new Object();
    engine.chainAcquire(chain, List.of("NFO|1"));
    engine.subscribe(Kind.TOUCHLINE, keys("NFO|1"));
    engine.unsubscribe(Kind.TOUCHLINE, keys("NFO|1"));
    engine.subscribe(Kind.TOUCHLINE, keys("NFO|1"));
    engine.subscribe(Kind.TOUCHLINE, keys("NFO|1"));
    engine.chainRelease(chain, List.of("NFO|1"));
    marker(engine, peer);
    assertThat(peer.textsOfType("t")).hasSize(4).containsOnly("{\"t\":\"t\",\"k\":\"NFO|1\"}");
    assertThat(peer.textsOfType("u")).isEmpty();

    engine.unsubscribe(Kind.TOUCHLINE, keys("NFO|1"));
    marker(engine, peer);
    assertThat(peer.textsOfType("u")).containsExactly("{\"t\":\"u\",\"k\":\"NFO|1\"}");
  }

  @Test
  void unsubscribeAckOfAChainReleaseReachesTheClient() throws Exception {
    StreamEngine engine = connected(config().build());
    Object chain = new Object();
    engine.chainAcquire(chain, List.of("NFO|4001"));
    engine.chainRelease(chain, List.of("NFO|4001"));
    await(
        () -> messages().stream().anyMatch(m -> m instanceof UnsubscribeAck),
        "the uk of the chain's u");
    UnsubscribeAck uk =
        (UnsubscribeAck)
            messages().stream().filter(m -> m instanceof UnsubscribeAck).findFirst().orElseThrow();
    assertThat(uk.k()).isEqualTo("NFO|4001");
  }

  /**
   * Holder changes made while a reconnect is waiting for its {@code ak} (so before the replay) are
   * sent exactly once, by the replay; released keys are not replayed.
   */
  @Test
  void holderChangeDuringReplaySentOnce() throws Exception {
    AtomicInteger connects = new AtomicInteger();
    List<Peer> held = new CopyOnWriteArrayList<>();
    BiConsumer<Peer, String> answers = answering();
    server.onText(
        (peer, text) -> {
          if ("a".equals(TestWebSocketServer.typeOf(text)) && connects.incrementAndGet() > 1) {
            held.add(peer); // the reconnect's ak waits for the test
            return;
          }
          answers.accept(peer, text);
        });
    StreamEngine engine =
        engine(config().build(), new StreamEngine.Seams(log.log(), () -> 1.0, clock));
    engine.connect().get(WAIT.toSeconds(), TimeUnit.SECONDS);
    Object chainA = new Object();
    Object chainB = new Object();
    engine.subscribe(Kind.TOUCHLINE, keys("NFO|1"));
    engine.chainAcquire(chainA, List.of("NFO|1", "NFO|2", "NFO|3"));
    marker(engine, server.peer(0));

    server.peer(0).sendClose(1001);
    await(() -> held.size() == 1, "the reconnect's connect frame");
    assertThat(engine.state()).isEqualTo(RECONNECTING);
    engine.chainAcquire(chainA, List.of("NFO|4"));
    engine.chainRelease(chainA, List.of("NFO|2"));
    engine.chainAcquire(chainB, List.of("NFO|3", "NFO|5", "NFO|6"));
    engine.chainRelease(chainA, List.of("NFO|3"));
    engine.chainRelease(chainB, List.of("NFO|6"));
    assertThat(engine.state()).isEqualTo(RECONNECTING);

    Peer second = held.get(0);
    second.send("{\"t\":\"ak\",\"uid\":\"TEST1\",\"s\":\"Ok\"}");
    await(() -> engine.state() == CONNECTED, "the reconnect");
    engine.chainRelease(chainB, List.of("NFO|5"));
    engine.chainAcquire(chainB, List.of("NFO|1"));
    marker(engine, second);

    Map<String, Integer> sent = new HashMap<>();
    for (String frame : second.textsOfType("t")) {
      for (String key : keysOf(frame)) {
        sent.merge(key, 1, Integer::sum);
      }
    }
    assertThat(sent)
        .containsOnly(
            Map.entry("NFO|1", 1),
            Map.entry("NFO|3", 1),
            Map.entry("NFO|4", 1),
            Map.entry("NFO|5", 1));
    assertThat(second.textsOfType("u")).containsExactly("{\"t\":\"u\",\"k\":\"NFO|5\"}");
    assertThat(engine.heldBy(chainA)).containsExactlyInAnyOrder("NFO|1", "NFO|4");
    assertThat(engine.heldBy(chainB)).containsExactlyInAnyOrder("NFO|1", "NFO|3");
  }

  @Test
  void acquireOverLimitSendsNothing() throws Exception {
    StreamEngine engine = connected(config().build());
    Peer peer = server.peer(0);
    Object chain = new Object();
    List<ScripKey> client =
        IntStream.range(0, 600).mapToObj(i -> new ScripKey("NFO", "" + i)).toList();
    engine.subscribe(Kind.TOUCHLINE, client);
    List<String> chainKeys = IntStream.range(300, 901).mapToObj(i -> "NFO|" + i).toList();
    engine.chainAcquire(chain, chainKeys.subList(0, 600)); // 300 shared: 900 distinct

    // 900 held: 101 new keys are one too many
    List<String> tooMany = IntStream.range(900, 1001).mapToObj(i -> "NFO|" + i).toList();
    Object other = new Object();
    assertThatThrownBy(() -> engine.chainAcquire(other, tooMany))
        .isInstanceOf(SubscriptionLimitException.class)
        .hasMessage("Subscription limit exceeded: 1001 > 1000 per connection");
    assertThat(engine.heldBy(other)).isEmpty();
    assertThat(engine.isHeld("NFO|1000")).isFalse();
    marker(engine, peer);
    assertThat(peer.textsOfType("t")).hasSize(2);
  }

  @Test
  void releaseAfterCloseDoesNothing() throws Exception {
    StreamEngine engine = connected(config().build());
    Peer peer = server.peer(0);
    Object chain = new Object();
    engine.chainAcquire(chain, List.of("NFO|1"));
    marker(engine, peer);
    engine.close().get(WAIT.toSeconds(), TimeUnit.SECONDS);

    assertThatCode(() -> engine.chainRelease(chain, List.of("NFO|1"))).doesNotThrowAnyException();
    assertThatCode(() -> engine.chainDrop(chain)).doesNotThrowAnyException();
    assertThat(peer.textsOfType("u")).isEmpty();
  }

  @Test
  void acquireAfterCloseThrows() throws Exception {
    StreamEngine engine = connected(config().build());
    engine.close().get(WAIT.toSeconds(), TimeUnit.SECONDS);
    assertThatThrownBy(() -> engine.chainAcquire(new Object(), List.of("NFO|1")))
        .isExactlyInstanceOf(TradeSmartException.class)
        .hasMessage("stream is closed; create a new stream");
  }

  @Test
  void dropForgetsTheHolderAndFeedWithoutSending() throws Exception {
    StreamEngine engine = connected(config().build());
    Peer peer = server.peer(0);
    List<Tick> ticks = new CopyOnWriteArrayList<>();
    Object chain = new Object();
    engine.chainRegister(chain, recording(ticks));
    engine.chainAcquire(chain, List.of("NFO|7001"));
    await(() -> ticks.size() == 1, "the chain's tk");

    engine.chainDrop(chain);
    marker(engine, peer);
    assertThat(peer.textsOfType("u")).isEmpty();
    assertThat(engine.heldBy(chain)).isEmpty();
    peer.send(tick("tf", "NFO|7001", "6.00")); // no holder now: the client gets it
    await(() -> touchlines().contains("tf NFO|7001"), "the tick after the drop");
    assertThat(ticks).hasSize(1);
  }

  @Test
  void unregisteredFeedIsNoLongerCalled() throws Exception {
    StreamEngine engine = connected(config().build());
    Peer peer = server.peer(0);
    List<Tick> ticks = new CopyOnWriteArrayList<>();
    Object chain = new Object();
    engine.chainRegister(chain, recording(ticks));
    engine.chainAcquire(chain, List.of("NFO|8001"));
    await(() -> ticks.size() == 1, "the chain's tk");
    engine.chainUnregister(chain);
    peer.send(tick("tf", "NFO|8001", "7.00"));
    readerMarker(peer);
    assertThat(ticks).hasSize(1);
    assertThat(touchlines()).containsExactly("tf NFO|9999"); // still withheld: the chain holds it
  }

  @Test
  void aFeedThatThrowsIsLoggedAndTheReaderGoesOn() throws Exception {
    StreamEngine engine = connected(config().build());
    Peer peer = server.peer(0);
    Object chain = new Object();
    engine.chainRegister(
        chain,
        (key, values, at, delivered) -> {
          throw new IllegalStateException("boom");
        });
    engine.chainAcquire(chain, List.of("NFO|8101"));
    marker(engine, peer); // the server has answered the t with its tk
    readerMarker(peer);
    assertThat(log.messages("ERROR"))
        .contains("live option chain feed raised: IllegalStateException");
  }

  @Test
  void feedGetsTheReceiveInstantOfTheSeamsClock() throws Exception {
    StreamEngine engine =
        connected(
            config().build(),
            new StreamEngine.Seams(log.log(), () -> 1.0, clock).withTicker(() -> 42L));
    Peer peer = server.peer(0);
    List<Tick> ticks = new CopyOnWriteArrayList<>();
    Object chain = new Object();
    engine.chainRegister(chain, recording(ticks));
    Instant first = clock.instant();
    engine.chainAcquire(chain, List.of("NFO|9001"));
    await(() -> ticks.size() == 1, "the chain's tk");
    clock.advance(Duration.ofSeconds(7));
    peer.send(tick("tf", "NFO|9001", "8.00"));
    await(() -> ticks.size() == 2, "the chain's tf");

    assertThat(ticks.get(0).receivedAt()).isEqualTo(first);
    assertThat(ticks.get(1).receivedAt()).isEqualTo(first.plusSeconds(7));
    assertThat(engine.now()).isEqualTo(first.plusSeconds(7));
    assertThat(engine.ticks()).isEqualTo(42L);
    assertThat(engine.seams().ticker().getAsLong()).isEqualTo(42L);
    assertThat(engine.seams().scriptMaster()).isNull();
  }
}
