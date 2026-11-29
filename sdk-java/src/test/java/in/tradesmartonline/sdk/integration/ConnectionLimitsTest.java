package in.tradesmartonline.sdk.integration;

import static in.tradesmartonline.sdk.stream.StreamState.AUTHENTICATING;
import static in.tradesmartonline.sdk.stream.StreamState.CLOSED;
import static in.tradesmartonline.sdk.stream.StreamState.CONNECTED;
import static in.tradesmartonline.sdk.stream.StreamState.CONNECTING;
import static in.tradesmartonline.sdk.stream.StreamState.RECONNECTING;
import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.impl.stream.StreamEngine;
import in.tradesmartonline.sdk.impl.stream.StreamEngine.Kind;
import in.tradesmartonline.sdk.impl.stream.StreamEvent;
import in.tradesmartonline.sdk.models.StreamMessage;
import in.tradesmartonline.sdk.models.TouchlineAck;
import in.tradesmartonline.sdk.stream.ScripKey;
import in.tradesmartonline.sdk.stream.StreamState;
import in.tradesmartonline.sdk.support.FakeScheduler;
import in.tradesmartonline.sdk.support.MutableClock;
import in.tradesmartonline.sdk.support.Poll;
import in.tradesmartonline.sdk.support.TestWebSocketServer;
import in.tradesmartonline.sdk.support.TestWebSocketServer.Peer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code max_stream_message_bytes} (docs/security.md): a WebSocket message over the limit (its
 * UTF-8 bytes, all fragments together) closes that connection with one WARN naming the limit, never
 * the content, and the stream reconnects and resubscribes as after any other loss. A connection
 * that held for 2 × the heartbeat refills the reconnect budget even when it ends on an oversized
 * message (it is healthy, and restarts the count of oversized drops at 1); {@code
 * reconnect_max_attempts} oversized drops in a row with no healthy connection between them (20 when
 * it is unlimited) end the stream.
 */
@Timeout(120) // a fake-time wait never moved past its deadline fails after 60 s (FakeScheduler)
class ConnectionLimitsTest {

  private static final String CLIENT = "TEST1";
  private static final String TOKEN = "tok-SECRET-0123456789";
  private static final Duration WAIT = Duration.ofSeconds(20);

  /** The back-off cap of {@link #config()}: on fake time, advancing it starts the next attempt. */
  private static final Duration BACK_OFF = Duration.ofMillis(20);

  /** The heartbeat interval of the fake-time tests: a connection holds after 2 × 0.5 s. */
  private static final Duration FAST_HEARTBEAT = Duration.ofMillis(500);

  private final TestWebSocketServer server = TestWebSocketServer.start();
  private final List<StreamEvent> events = new CopyOnWriteArrayList<>();
  private final CapturedLog log = CapturedLog.create("tradesmart.stream");
  private final List<StreamEngine> engines = new ArrayList<>();

  /** The fake time of the engines built after {@link #fakeTime()}, or {@code null} (real time). */
  private @Nullable FakeScheduler time;

  @AfterEach
  void tearDown() throws Exception {
    for (StreamEngine engine : engines) {
      engine.close().get(WAIT.toSeconds(), TimeUnit.SECONDS);
    }
    server.close();
    assertThat(server.protocolErrors()).as("unmasked client frames").isZero();
    FakeScheduler fake = time;
    if (fake != null) {
      fake.close();
    }
  }

  private ClientConfig.Builder config() {
    return ClientConfig.builder()
        .wsUrl(server.url())
        .wsAuthTimeout(15.0)
        .heartbeatInterval(30.0)
        .reconnectBackoffBase(0.01)
        .reconnectBackoffCap(0.02);
  }

  /** The engines built from now on run their timers on fake time, moved only by the test. */
  private FakeScheduler fakeTime() {
    FakeScheduler fake = new FakeScheduler();
    time = fake;
    return fake;
  }

  private StreamEngine connected(ClientConfig config) throws Exception {
    server.onText(TestWebSocketServer.autoAck());
    StreamEngine.Seams seams = new StreamEngine.Seams(log.log(), () -> 1.0, new MutableClock());
    FakeScheduler fake = time;
    if (fake != null) {
      seams = seams.withScheduler(fake.supplier());
    }
    StreamEngine engine =
        new StreamEngine(StreamEngine.Credentials.of(CLIENT, TOKEN), config, events::add, seams);
    engines.add(engine);
    engine.connect().get(WAIT.toSeconds(), TimeUnit.SECONDS);
    assertThat(engine.state()).isEqualTo(CONNECTED);
    return engine;
  }

  private void await(BooleanSupplier condition, String what) throws InterruptedException {
    Poll.until(
        condition,
        WAIT,
        () -> "timed out waiting for " + what + "; states " + states() + ", log " + log.lines());
  }

  private List<StreamState> states() {
    List<StreamState> out = new ArrayList<>();
    for (StreamEvent event : events) {
      if (event instanceof StreamEvent.StateChanged changed) {
        out.add(changed.state());
      }
    }
    return out;
  }

  private List<StreamMessage> messages() {
    List<StreamMessage> out = new ArrayList<>();
    for (StreamEvent event : events) {
      if (event instanceof StreamEvent.Message message) {
        out.add(message.message());
      }
    }
    return out;
  }

  private boolean ended() {
    return events.stream().anyMatch(StreamEvent.Ended.class::isInstance);
  }

  /** A touchline acknowledgement of exactly {@code bytes} UTF-8 bytes, padded with {@code pad}. */
  private static String messageOf(int bytes, char pad) {
    String head = "{\"t\":\"tk\",\"e\":\"NSE\",\"tk\":\"1\",\"ts\":\"";
    String tail = "\"}";
    int padBytes = String.valueOf(pad).getBytes(StandardCharsets.UTF_8).length;
    int room = bytes - head.length() - tail.length();
    assertThat(room % padBytes).as("padding fits exactly").isZero();
    String text = head + String.valueOf(pad).repeat(room / padBytes) + tail;
    assertThat(text.getBytes(StandardCharsets.UTF_8)).hasSize(bytes);
    return text;
  }

  private static String limitWarning(int limit) {
    return "WebSocket message over max_stream_message_bytes ("
        + limit
        + " bytes); closing the connection";
  }

  private static String endWarning(int drops) {
    return "a message over max_stream_message_bytes closed "
        + drops
        + " connection(s) in a row; ending the stream";
  }

  /** Every WARN is the limit's or the loss's; none holds any of the message's content. */
  private void assertWarnedOnceWithoutContent(int limit) {
    assertThat(log.messages("WARN")).filteredOn(line -> line.contains("max_stream")).hasSize(1);
    assertThat(log.messages("WARN")).contains(limitWarning(limit));
    assertNoContentLogged();
  }

  private void assertNoContentLogged() {
    assertThat(log.lines()).noneMatch(line -> line.message().contains("qqqq"));
    assertThat(log.lines()).noneMatch(line -> line.message().contains("ééé"));
  }

  // --- fake-time steps (the reconnect budget) ----------------------------------------------------

  /** Holds connection {@code n} for 3 heartbeats of fake time (1.5 s > 2 × 0.5 s), hk answered. */
  private void hold(StreamEngine engine, FakeScheduler fake) throws InterruptedException {
    for (int i = 0; i < 3; i++) {
      long acks = engine.heartbeatAcks();
      fake.advance(FAST_HEARTBEAT);
      await(() -> engine.heartbeatAcks() > acks, "the hk of the heartbeat");
    }
  }

  /** Waits for RECONNECTING, then for the back-off's timer, and advances past it. */
  private void reconnectAfterLoss(StreamEngine engine, FakeScheduler fake, int reconnects)
      throws InterruptedException {
    await(() -> engine.state() == RECONNECTING, "RECONNECTING");
    await(() -> fake.hasTimerWithin(BACK_OFF), "the reconnect timer");
    fake.advance(BACK_OFF);
    await(
        () -> engine.reconnectCount() == reconnects && engine.state() == CONNECTED,
        "reconnect " + reconnects);
  }

  private static void oversized(Peer peer) {
    peer.send(messageOf(1001, 'q'));
  }

  private static void serverCloses(Peer peer) {
    peer.sendClose(1001);
  }

  // --- the limit ---------------------------------------------------------------------------------

  @Test
  void oversizedFrameClosesAndReconnects() throws Exception {
    StreamEngine engine = connected(config().build());
    engine.subscribe(Kind.TOUCHLINE, List.of(ScripKey.parse("NSE|1")));
    Peer first = server.peer(0);
    first.awaitTexts(2);

    first.send(messageOf(1_048_576 + 1, 'q'));

    await(() -> engine.reconnectCount() == 1 && engine.state() == CONNECTED, "the reconnect");
    Peer second = server.peer(1);
    second.awaitTexts(2);
    Thread.sleep(200); // anything sent twice would arrive by now
    assertThat(second.texts().subList(1, second.texts().size()))
        .containsExactly("{\"t\":\"t\",\"k\":\"NSE|1\"}");
    assertThat(states())
        .containsExactly(CONNECTING, AUTHENTICATING, CONNECTED, RECONNECTING, CONNECTED);
    assertThat(messages()).noneMatch(TouchlineAck.class::isInstance);
    assertWarnedOnceWithoutContent(1_048_576);
    assertThat(server.handshakeCount()).isEqualTo(2);
  }

  @Test
  void aMessageOfExactlyTheLimitIsDeliveredAndOneByteMoreIsNot() throws Exception {
    StreamEngine engine = connected(config().maxStreamMessageBytes(1000).build());
    server.peer(0).send(messageOf(1000, 'q'));
    await(() -> messages().size() == 1, "the message at the limit");
    assertThat(messages().get(0)).isInstanceOf(TouchlineAck.class);
    assertThat(engine.reconnectCount()).isZero();

    server.peer(0).send(messageOf(1001, 'q'));
    await(() -> engine.reconnectCount() == 1 && engine.state() == CONNECTED, "the reconnect");
    assertThat(messages()).hasSize(1);
    assertWarnedOnceWithoutContent(1000);
  }

  @Test
  void theLimitCountsUtf8BytesNotCharacters() throws Exception {
    StreamEngine engine = connected(config().maxStreamMessageBytes(1000).build());
    // 'é' is two bytes: fewer than 1000 characters, more than 1000 bytes.
    String text = messageOf(1003, 'é');
    assertThat(text.length()).isLessThan(1000);
    server.peer(0).send(text);
    await(() -> engine.reconnectCount() == 1 && engine.state() == CONNECTED, "the reconnect");
    assertThat(messages()).isEmpty();
    assertWarnedOnceWithoutContent(1000);
  }

  @Test
  void fragmentsCountTogether() throws Exception {
    StreamEngine engine = connected(config().maxStreamMessageBytes(1000).build());
    String text = messageOf(1200, 'q');
    server.peer(0).sendFragmented(text.substring(0, 600), text.substring(600)); // 600 + 600
    await(() -> engine.reconnectCount() == 1 && engine.state() == CONNECTED, "the reconnect");
    assertThat(messages()).isEmpty();
    assertWarnedOnceWithoutContent(1000);
  }

  @Test
  void anOversizedBinaryMessageClosesToo() throws Exception {
    StreamEngine engine = connected(config().maxStreamMessageBytes(1000).build());
    server.peer(0).sendBinary(messageOf(1001, 'q'));
    await(() -> engine.reconnectCount() == 1 && engine.state() == CONNECTED, "the reconnect");
    assertThat(messages()).isEmpty();
    assertWarnedOnceWithoutContent(1000);
  }

  // --- the reconnect budget, on fake time --------------------------------------------------------

  /**
   * Budget 2: a quick loss spends one attempt; the next connection holds and then ends on an
   * oversized message, which refills the budget; so one more quick loss still reconnects.
   */
  @Test
  void aConnectionThatHeldRefillsTheBudgetEvenWhenItEndsOnAnOversizedMessage() throws Exception {
    FakeScheduler fake = fakeTime();
    StreamEngine engine =
        connected(
            config()
                .reconnectMaxAttempts(2)
                .heartbeatInterval(0.5)
                .maxStreamMessageBytes(1000)
                .build());
    serverCloses(server.peer(0)); // at once: does not hold
    reconnectAfterLoss(engine, fake, 1);

    hold(engine, fake);
    oversized(server.peer(1));
    reconnectAfterLoss(engine, fake, 2);

    serverCloses(server.peer(2)); // at once again: the refilled budget still has an attempt
    reconnectAfterLoss(engine, fake, 3);
    assertThat(ended()).isFalse();
    assertNoContentLogged();
  }

  /**
   * Budget 2: every connection holds (it is healthy) and then ends on an oversized message, five
   * times in a row. A healthy connection restarts the count, so these never end the stream.
   */
  @Test
  void sporadicOversizedDropsWithHealthyConnectionsBetweenDoNotEndTheStream() throws Exception {
    FakeScheduler fake = fakeTime();
    StreamEngine engine =
        connected(
            config()
                .reconnectMaxAttempts(2)
                .heartbeatInterval(0.5)
                .maxStreamMessageBytes(1000)
                .build());
    for (int peer = 0; peer < 5; peer++) {
      hold(engine, fake);
      oversized(server.peer(peer));
      reconnectAfterLoss(engine, fake, peer + 1);
    }
    assertThat(ended()).isFalse();
    assertThat(engine.state()).isEqualTo(CONNECTED);
    assertThat(log.messages("WARN")).noneMatch(line -> line.contains("in a row"));
  }

  /**
   * Budget 3: three connections in a row that end on an oversized message before they hold end the
   * stream as an exhausted budget does, with one WARN naming the limit.
   */
  @Test
  void reconnectMaxAttemptsImmediateOversizedDropsInARowEndTheStream() throws Exception {
    FakeScheduler fake = fakeTime();
    StreamEngine engine =
        connected(
            config()
                .reconnectMaxAttempts(3)
                .heartbeatInterval(0.5)
                .maxStreamMessageBytes(1000)
                .build());
    for (int peer = 0; peer < 2; peer++) {
      oversized(server.peer(peer));
      reconnectAfterLoss(engine, fake, peer + 1);
    }
    oversized(server.peer(2));

    await(this::ended, "the end of the stream");
    assertThat(engine.state()).isEqualTo(CLOSED);
    assertThat(engine.terminalError()).hasMessage("reconnect attempts exhausted");
    assertThat(server.handshakeCount()).isEqualTo(3);
    assertThat(log.messages("WARN")).containsOnlyOnce(endWarning(3));
    assertNoContentLogged();
  }

  /**
   * Budget 3: a healthy connection that ends on an oversized message counts as the first of a row;
   * two immediate oversized drops after it end the stream.
   */
  @Test
  void aHealthyConnectionEndingOversizedStartsTheRowAtOne() throws Exception {
    FakeScheduler fake = fakeTime();
    StreamEngine engine =
        connected(
            config()
                .reconnectMaxAttempts(3)
                .heartbeatInterval(0.5)
                .maxStreamMessageBytes(1000)
                .build());
    oversized(server.peer(0)); // immediate: 1
    reconnectAfterLoss(engine, fake, 1);
    oversized(server.peer(1)); // immediate: 2
    reconnectAfterLoss(engine, fake, 2);
    hold(engine, fake);
    oversized(server.peer(2)); // healthy: the row restarts at 1
    reconnectAfterLoss(engine, fake, 3);
    oversized(server.peer(3)); // 2
    reconnectAfterLoss(engine, fake, 4);
    oversized(server.peer(4)); // 3: the end

    await(this::ended, "the end of the stream");
    assertThat(engine.terminalError()).hasMessage("reconnect attempts exhausted");
    assertThat(server.handshakeCount()).isEqualTo(5);
    assertThat(log.messages("WARN")).containsOnlyOnce(endWarning(3));
  }

  /** An unlimited budget ({@code null}): 20 oversized drops in a row end the stream. */
  @Test
  void withAnUnlimitedBudgetTwentyOversizedDropsInARowEndTheStream() throws Exception {
    FakeScheduler fake = fakeTime();
    StreamEngine engine =
        connected(
            config()
                .reconnectMaxAttempts(null)
                .heartbeatInterval(0.5)
                .maxStreamMessageBytes(1000)
                .build());
    for (int peer = 0; peer < 19; peer++) {
      oversized(server.peer(peer));
      reconnectAfterLoss(engine, fake, peer + 1);
    }
    oversized(server.peer(19));

    await(this::ended, "the end of the stream");
    assertThat(engine.terminalError()).hasMessage("reconnect attempts exhausted");
    assertThat(server.handshakeCount()).isEqualTo(20);
    assertThat(log.messages("WARN")).containsOnlyOnce(endWarning(20));
  }
}
