package in.tradesmartonline.sdk.integration;

import static in.tradesmartonline.sdk.stream.StreamState.AUTHENTICATING;
import static in.tradesmartonline.sdk.stream.StreamState.CLOSED;
import static in.tradesmartonline.sdk.stream.StreamState.CONNECTED;
import static in.tradesmartonline.sdk.stream.StreamState.CONNECTING;
import static in.tradesmartonline.sdk.stream.StreamState.RECONNECTING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.errors.APIException;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.NetworkException;
import in.tradesmartonline.sdk.errors.RequestTimeoutException;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.errors.SubscriptionLimitException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.auth.Environments;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.impl.stream.StreamEngine;
import in.tradesmartonline.sdk.impl.stream.StreamEngine.Kind;
import in.tradesmartonline.sdk.impl.stream.StreamEvent;
import in.tradesmartonline.sdk.models.OrderUpdate;
import in.tradesmartonline.sdk.models.StreamMessage;
import in.tradesmartonline.sdk.models.TouchlineAck;
import in.tradesmartonline.sdk.models.TouchlineFeed;
import in.tradesmartonline.sdk.models.UnknownMessage;
import in.tradesmartonline.sdk.stream.ScripKey;
import in.tradesmartonline.sdk.stream.StreamState;
import in.tradesmartonline.sdk.support.FakeScheduler;
import in.tradesmartonline.sdk.support.MutableClock;
import in.tradesmartonline.sdk.support.Poll;
import in.tradesmartonline.sdk.support.TestWebSocketServer;
import in.tradesmartonline.sdk.support.TestWebSocketServer.Peer;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The stream engine against the loopback test WebSocket server (sdk-behaviour.md §9.1–9.6, §13):
 * connect and the connect acknowledgement, the auth timeout, messages and snapshots, subscriptions
 * and the 1000 limit, heartbeat and liveness, reconnect with back-off and resubscription, close.
 */
@Timeout(120) // a fake-time wait never moved past its deadline fails after 60 s (FakeScheduler)
class StreamConnectionTest {

  private static final String CLIENT = "TEST1";
  private static final String TOKEN = "tok-SECRET-0123456789";

  /**
   * How long a test waits for something that should happen at once. Generous, because a loaded host
   * (the parallel full build) can stall these threads for seconds; a test that passes never waits
   * this long.
   */
  private static final Duration WAIT = Duration.ofSeconds(20);

  /** The back-off cap of {@link #config()}: on fake time, advancing it starts the next attempt. */
  private static final Duration BACK_OFF = Duration.ofMillis(20);

  /** The heartbeat interval of {@link #config()}. */
  private static final Duration HEARTBEAT = Duration.ofSeconds(30);

  private final TestWebSocketServer server = TestWebSocketServer.start();
  private final List<StreamEvent> events = new CopyOnWriteArrayList<>();
  private final long startNanos = System.nanoTime();
  private final List<String> clientTimeline = new CopyOnWriteArrayList<>();
  private final CapturedLog log = CapturedLog.create("tradesmart.stream");
  private final List<StreamEngine> engines = new ArrayList<>();

  /**
   * The fake time of the engines built after {@link #fakeTime()} (their heartbeat, liveness watch,
   * back-off, auth and close timers), or {@code null} for the real scheduler.
   */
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

  // --- helpers -----------------------------------------------------------------------------------

  /** The environment note of a rejected stream (§4.2): production, the test server's host. */
  private String streamNote() {
    URI url = URI.create(server.url());
    return " (this stream: production, " + url.getHost() + ":" + url.getPort() + ")";
  }

  /**
   * The test configuration. The auth timeout is long (a test of the timeout sets its own): under
   * load the loopback {@code ak} was once later than 5 s, which failed a connect that was not about
   * the timeout. It stays below {@link #WAIT}, so a missing {@code ak} still shows as the SDK's
   * timeout error rather than the test's.
   */
  private ClientConfig.Builder config() {
    return ClientConfig.builder()
        .wsUrl(server.url())
        .wsAuthTimeout(15.0)
        .heartbeatInterval(30.0)
        .reconnectBackoffBase(0.01)
        .reconnectBackoffCap(0.02);
  }

  private StreamEngine engine(ClientConfig config) {
    return engine(StreamEngine.Credentials.of(CLIENT, TOKEN), config, new MutableClock());
  }

  private StreamEngine engine(
      StreamEngine.Credentials credentials, ClientConfig config, MutableClock clock) {
    return engine(credentials, config, clock, this::recordEvent);
  }

  private StreamEngine engine(
      StreamEngine.Credentials credentials,
      ClientConfig config,
      MutableClock clock,
      Consumer<StreamEvent> sink) {
    StreamEngine.Seams seams = new StreamEngine.Seams(log.log(), () -> 1.0, clock);
    FakeScheduler fake = time;
    if (fake != null) {
      seams = seams.withScheduler(fake.supplier());
    }
    StreamEngine engine = new StreamEngine(credentials, config, sink, seams);
    engines.add(engine);
    return engine;
  }

  /** The engines built from now on run their timers on fake time, moved only by the test. */
  private FakeScheduler fakeTime() {
    FakeScheduler fake = new FakeScheduler();
    time = fake;
    return fake;
  }

  /**
   * The reconnect back-off on fake time: waits (real time) until the attempt's timer is armed, then
   * advances {@code delay}. A loss reported by the socket's thread turns RECONNECTING just before
   * it arms the timer; advancing in between would leave the timer behind (seen once in a full
   * build).
   */
  private void backOff(FakeScheduler fake, Duration delay) throws InterruptedException {
    await(() -> fake.hasTimerWithin(delay), "the reconnect timer");
    fake.advance(delay);
  }

  /**
   * One heartbeat interval of fake time: the tick sends {@code h}; waits (real time) for its {@code
   * hk}, so the next step's liveness check sees the frame.
   */
  private void heartbeat(StreamEngine engine, FakeScheduler fake, Duration interval)
      throws InterruptedException {
    long acks = engine.heartbeatAcks();
    fake.advance(interval);
    await(() -> engine.heartbeatAcks() > acks, "the hk of the heartbeat");
  }

  private StreamEngine connected(ClientConfig config) throws Exception {
    server.onText(TestWebSocketServer.autoAck());
    StreamEngine engine = engine(config);
    try {
      engine.connect().get(WAIT.toSeconds(), TimeUnit.SECONDS);
    } catch (ExecutionException | java.util.concurrent.TimeoutException e) {
      throw new AssertionError("the connect failed: " + e.getCause() + "; " + diagnostics(), e);
    }
    assertThat(engine.state()).isEqualTo(CONNECTED);
    return engine;
  }

  /** What both sides saw, with timings: for the message of a failed wait. */
  private String diagnostics() {
    return "states "
        + states()
        + ", client events "
        + clientTimeline
        + ", handshakes "
        + server.handshakeCount()
        + ", server peers "
        + server.peers().stream().map(Peer::describe).toList()
        + ", log "
        + log.lines()
        + "\nthreads:\n"
        + TestWebSocketServer.threadDump();
  }

  /** Each event the engine handed to the sink, with the milliseconds since the test started. */
  private void recordEvent(StreamEvent event) {
    String what =
        event instanceof StreamEvent.StateChanged changed
            ? changed.state().toString()
            : event instanceof StreamEvent.Message message
                ? message.message().getClass().getSimpleName()
                : event.getClass().getSimpleName();
    clientTimeline.add(
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos) + "ms " + what);
    events.add(event);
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

  private List<StreamEvent.Ended> ends() {
    List<StreamEvent.Ended> out = new ArrayList<>();
    for (StreamEvent event : events) {
      if (event instanceof StreamEvent.Ended ended) {
        out.add(ended);
      }
    }
    return out;
  }

  /** Waits up to {@link #WAIT}; a timeout shows what both sides saw ({@link #diagnostics()}). */
  private void await(BooleanSupplier condition, String what) throws InterruptedException {
    Poll.until(condition, WAIT, () -> "timed out waiting for " + what + "; " + diagnostics());
  }

  /**
   * On fake time, once the stream has ended: its scheduler is shut down with no timer left, so
   * nothing can open another socket, not even a minute (of fake time) later. Replaces "sleep, then
   * count the handshakes": a retry can only come from a timer.
   */
  private void assertNoTimerLeft(FakeScheduler fake) throws InterruptedException {
    await(fake::allShutDown, "the engine's scheduler to shut down");
    assertThat(fake.pendingTimers()).as("timers left").isZero();
    fake.advance(Duration.ofMinutes(1));
  }

  /**
   * A marker for "nothing else was sent": one heartbeat interval of fake time queues {@code
   * {"t":"h"}} behind every frame already queued (one send chain per socket, in order), so the
   * frame at {@code index} must be that {@code h}.
   */
  private void assertNextFrameIsTheHeartbeat(FakeScheduler fake, Peer peer, int index)
      throws InterruptedException {
    fake.advance(HEARTBEAT);
    assertThat(peer.awaitTexts(index + 1).get(index)).isEqualTo("{\"t\":\"h\"}");
  }

  /**
   * Waits for {@link StreamEvent.Ended}, the last event: the state turns CLOSED (a volatile read)
   * just before the CLOSED and Ended events are handed to the sink, so waiting for the state alone
   * could look at the events too early.
   */
  private void awaitEnd(StreamEngine engine) throws InterruptedException {
    await(() -> !ends().isEmpty(), "the end of the stream");
    assertThat(engine.state()).isEqualTo(CLOSED);
  }

  private static Throwable failure(CompletableFuture<?> future) throws InterruptedException {
    try {
      future.get(WAIT.toSeconds() + 5, TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      return e.getCause();
    } catch (java.util.concurrent.TimeoutException e) {
      throw new AssertionError("the future did not complete", e);
    }
    throw new AssertionError("the future completed normally");
  }

  private static List<ScripKey> keys(String... keys) {
    List<ScripKey> out = new ArrayList<>();
    for (String key : keys) {
      out.add(ScripKey.parse(key));
    }
    return out;
  }

  // --- connect (§9.1) ----------------------------------------------------------------------------

  @Test
  void connectsAuthenticatesAndReportsEachStateOnce() throws Exception {
    StreamEngine engine = connected(config().build());

    assertThat(states()).containsExactly(CONNECTING, AUTHENTICATING, CONNECTED);
    Peer peer = server.peer(0);
    assertThat(peer.requestLine()).isEqualTo("GET /NorenWSAPI/ HTTP/1.1");
    assertThat(peer.headers("User-Agent")).containsExactly("tradesmart-java/2.3.0");
    assertThat(peer.awaitTexts(1).get(0))
        .isEqualTo(
            "{\"t\":\"a\",\"uid\":\"TEST1\",\"actid\":\"TEST1\",\"source\":\"API\","
                + "\"accesstoken\":\""
                + TOKEN
                + "\"}");
    assertThat(engine.reconnectCount()).isZero();
    assertThat(messages()).isEmpty(); // the ak is consumed, never delivered
  }

  @Test
  void aConfiguredUserAgentGetsTheSdkTokenAppended() throws Exception {
    connected(config().userAgent("my-app/1.0").build());
    assertThat(server.peer(0).header("User-Agent")).isEqualTo("my-app/1.0 tradesmart-java/2.3.0");
  }

  @Test
  void acceptsTheLiveServersUpperCaseOk() throws Exception {
    server.onText(TestWebSocketServer.ackWith(" OK "));
    StreamEngine engine = engine(config().build());
    engine.connect().get(WAIT.toSeconds(), TimeUnit.SECONDS);
    assertThat(engine.state()).isEqualTo(CONNECTED);
  }

  @Test
  void anAckRejectionIsAuthenticationExceptionAndClosedNeverRetried() throws Exception {
    FakeScheduler fake = fakeTime();
    server.onText(TestWebSocketServer.ackWith("Not_Ok"));
    StreamEngine engine = engine(config().build());

    Throwable error = failure(engine.connect());

    assertThat(error)
        .isInstanceOf(AuthenticationException.class)
        .hasMessage("WebSocket authentication rejected (s=Not_Ok)" + streamNote());
    assertThat(((APIException) error).endpoint()).isEqualTo("WebSocket");
    assertThat(engine.state()).isEqualTo(CLOSED);
    assertThat(states()).containsExactly(CONNECTING, AUTHENTICATING, CLOSED);
    assertThat(ends()).containsExactly(new StreamEvent.Ended(null));
    assertNoTimerLeft(fake);
    assertThat(server.handshakeCount()).isEqualTo(1);
  }

  @Test
  void aControlCharacterInTheRejectedStatusIsCleanedInTheMessage() throws Exception {
    fakeTime();
    // The frame carries the JSON escape of ESC; the SDK reads the control character itself.
    server.onText(TestWebSocketServer.ackWith("bad\\u001bX"));
    StreamEngine engine = engine(config().build());

    Throwable error = failure(engine.connect());

    assertThat(error)
        .isInstanceOf(AuthenticationException.class)
        .hasMessage("WebSocket authentication rejected (s=bad X)" + streamNote());
  }

  @Test
  void aLongRejectedStatusIsCutAt500CodePointsInTheMessage() throws Exception {
    fakeTime();
    server.onText(TestWebSocketServer.ackWith("s".repeat(600)));
    StreamEngine engine = engine(config().build());

    Throwable error = failure(engine.connect());

    assertThat(error)
        .isInstanceOf(AuthenticationException.class)
        .hasMessage(
            "WebSocket authentication rejected (s="
                + "s".repeat(500)
                + Character.toString(0x2026)
                + ")"
                + streamNote());
  }

  @Test
  void aBearerTokenSplitByAnEscapeInTheRejectedStatusIsMasked() throws Exception {
    fakeTime();
    server.onText(TestWebSocketServer.ackWith("Bearer\\u001btok123"));
    StreamEngine engine = engine(config().build());

    Throwable error = failure(engine.connect());

    assertThat(error)
        .isInstanceOf(AuthenticationException.class)
        .satisfies(e -> assertThat(e.getMessage()).doesNotContain("tok123"));
  }

  /**
   * On fake time: the timeout fires when 10 s pass after the connect frame, never earlier. The
   * setting also is the JDK's own (real) connect timeout, so it is 10 s, not the former 0.3 s: a
   * stress run once saw no connection at all, most likely the socket open cut off after 0.3 s.
   */
  @Test
  void noAckWithinTheAuthTimeoutIsRequestTimeoutException() throws Exception {
    FakeScheduler fake = fakeTime();
    StreamEngine engine = engine(config().wsAuthTimeout(10.0).build());

    long start = fake.nanoTime();
    CompletableFuture<Void> connecting = engine.connect();
    server.peer(0).awaitTexts(1); // the connect frame: now waiting for the ak
    // The ak timeout is armed just after the connect frame is sent (the second timer: the open's
    // is the first); moving the clock before it is armed would push it out by that much.
    await(() -> fake.timersArmed() >= 2, "the ak timeout to be armed");
    fake.advance(Duration.ofMillis(9999));
    assertThat(connecting).isNotDone();
    fake.advance(Duration.ofMillis(1));
    Throwable error = failure(connecting);

    assertThat(error)
        .isInstanceOf(RequestTimeoutException.class)
        .hasMessage("No connect acknowledgement within 10.0s");
    assertThat(fake.since(start)).isEqualTo(Duration.ofSeconds(10));
    assertThat(engine.state()).isEqualTo(CLOSED);
    assertThat(server.peer(0).texts()).hasSize(1); // the connect frame, never resent
  }

  @Test
  void aRefusedHandshakeIsNetworkExceptionAndNeverRetried() throws Exception {
    FakeScheduler fake = fakeTime();
    server.refuseHandshakes(403);
    StreamEngine engine = engine(config().build());

    Throwable error = failure(engine.connect());

    assertThat(error)
        .isInstanceOf(NetworkException.class)
        .hasMessageStartingWith("WebSocket connection failed: ");
    assertThat(engine.state()).isEqualTo(CLOSED);
    assertThat(states()).containsExactly(CONNECTING, CLOSED);
    assertNoTimerLeft(fake);
    assertThat(server.handshakeCount()).isEqualTo(1);
  }

  /**
   * An {@code HttpClient} that cannot be built (a broken TLS trust store gives an {@code
   * UncheckedIOException}) fails the returned future with {@code NetworkException}: {@code
   * connect()} itself never throws, and the stream does not stay CONNECTING.
   */
  @Test
  void anHttpClientThatCannotBeBuiltFailsTheConnectAsNetworkException() throws Exception {
    StreamEngine engine =
        new StreamEngine(
            StreamEngine.Credentials.of(CLIENT, TOKEN),
            config().build(),
            this::recordEvent,
            new StreamEngine.Seams(
                log.log(),
                () -> 1.0,
                new MutableClock(),
                () -> {
                  throw new java.io.UncheckedIOException(
                      new java.io.IOException("trust store unreadable"));
                }));
    engines.add(engine);

    CompletableFuture<Void> connecting = engine.connect();

    assertThat(failure(connecting))
        .isInstanceOf(NetworkException.class)
        .hasMessage("WebSocket connection failed: UncheckedIOException");
    assertThat(engine.state()).isEqualTo(CLOSED);
    assertThat(states()).containsExactly(CONNECTING, CLOSED);
    assertThat(server.handshakeCount()).isZero();
  }

  /**
   * An {@code Error} while building the {@code HttpClient} (a broken provider configuration gives a
   * {@code ServiceConfigurationError}) fails the connect the same way: {@code NetworkException},
   * never the raw {@code Error} escaping {@code connect()}.
   */
  @Test
  void anErrorWhileBuildingTheHttpClientFailsTheConnectAsNetworkException() throws Exception {
    StreamEngine engine =
        new StreamEngine(
            StreamEngine.Credentials.of(CLIENT, TOKEN),
            config().build(),
            this::recordEvent,
            new StreamEngine.Seams(
                log.log(),
                () -> 1.0,
                new MutableClock(),
                () -> {
                  throw new java.util.ServiceConfigurationError("provider not found");
                }));
    engines.add(engine);

    CompletableFuture<Void> connecting = engine.connect();

    assertThat(failure(connecting))
        .isInstanceOf(NetworkException.class)
        .hasMessage("WebSocket connection failed: ServiceConfigurationError");
    assertThat(engine.state()).isEqualTo(CLOSED);
    assertThat(states()).containsExactly(CONNECTING, CLOSED);
    assertThat(server.handshakeCount()).isZero();
  }

  /**
   * A {@code VirtualMachineError} while building the {@code HttpClient} is a JVM failure, not a
   * network error: the stream still ends CLOSED, then the connect future fails with that very
   * {@code Error} (an {@code Error} passes through unchanged, sdk-behaviour.md §5.2).
   */
  @Test
  void aVirtualMachineErrorWhileBuildingTheHttpClientPassesThroughAfterClosing() throws Exception {
    InternalError jvm = new InternalError("synthetic JVM failure");
    StreamEngine engine =
        new StreamEngine(
            StreamEngine.Credentials.of(CLIENT, TOKEN),
            config().build(),
            this::recordEvent,
            new StreamEngine.Seams(
                log.log(),
                () -> 1.0,
                new MutableClock(),
                () -> {
                  throw jvm;
                }));
    engines.add(engine);

    CompletableFuture<Void> connecting = engine.connect();

    assertThat(failure(connecting)).isSameAs(jvm);
    assertThat(engine.state()).isEqualTo(CLOSED);
    assertThat(states()).containsExactly(CONNECTING, CLOSED);
    assertThat(server.handshakeCount()).isZero();
  }

  /**
   * An {@code Error} thrown while the socket is being opened is handled as one from the {@code
   * HttpClient} build: a JVM failure passes through unchanged and a broken provider configuration
   * is {@code NetworkException}; either way the stream ends CLOSED and the connect future fails
   * (never left CONNECTING with the future pending).
   */
  @Test
  void anErrorWhileOpeningTheSocketFailsTheConnectAndEndsClosed() throws Exception {
    InternalError jvm = new InternalError("synthetic JVM failure");
    StreamEngine passing = engineWhoseSocketOpenThrows(jvm);
    assertThat(failure(passing.connect())).isSameAs(jvm);
    assertThat(passing.state()).isEqualTo(CLOSED);
    assertThat(states()).containsExactly(CONNECTING, CLOSED);

    events.clear();
    StreamEngine reported =
        engineWhoseSocketOpenThrows(new java.util.ServiceConfigurationError("provider not found"));
    assertThat(failure(reported.connect()))
        .isInstanceOf(NetworkException.class)
        .hasMessage("WebSocket connection failed: ServiceConfigurationError");
    assertThat(reported.state()).isEqualTo(CLOSED);
    assertThat(states()).containsExactly(CONNECTING, CLOSED);
    assertThat(server.handshakeCount()).isZero();
  }

  /**
   * An {@code Error} while going CONNECTED (here from the event sink as the state changes) fails
   * the connect future with that {@code Error} and ends the stream CLOSED, the socket closed.
   */
  @Test
  void anErrorWhileGoingConnectedFailsTheConnectAndEndsClosed() throws Exception {
    server.onText(TestWebSocketServer.autoAck());
    InternalError jvm = new InternalError("synthetic JVM failure");
    StreamEngine engine =
        engine(
            StreamEngine.Credentials.of(CLIENT, TOKEN),
            config().build(),
            new MutableClock(),
            event -> {
              recordEvent(event);
              if (event instanceof StreamEvent.StateChanged changed
                  && changed.state() == CONNECTED) {
                throw jvm;
              }
            });

    assertThat(failure(engine.connect())).isSameAs(jvm);
    assertThat(engine.state()).isEqualTo(CLOSED);
    awaitEnd(engine);
    assertThat(states()).containsExactly(CONNECTING, AUTHENTICATING, CONNECTED, CLOSED);
    assertThat(ends()).hasSize(1);
    await(() -> server.peers().size() == 1 && server.peers().get(0).ended(), "the socket to close");
  }

  /** An engine whose {@code HttpClient} throws {@code error} from {@code newWebSocketBuilder()}. */
  private StreamEngine engineWhoseSocketOpenThrows(Error error) {
    StreamEngine engine =
        new StreamEngine(
            StreamEngine.Credentials.of(CLIENT, TOKEN),
            config().build(),
            this::recordEvent,
            new StreamEngine.Seams(
                log.log(),
                () -> 1.0,
                new MutableClock(),
                () -> new ThrowingSocketClient.Builder(error)));
    engines.add(engine);
    return engine;
  }

  /**
   * An {@code HttpClient} whose {@code newWebSocketBuilder()} throws an {@code Error}; nothing else
   * is called by the engine, so the rest refuses.
   */
  private static final class ThrowingSocketClient extends java.net.http.HttpClient {
    private final Error error;

    ThrowingSocketClient(Error error) {
      this.error = error;
    }

    @Override
    public java.net.http.WebSocket.Builder newWebSocketBuilder() {
      throw error;
    }

    @Override
    public java.util.Optional<java.net.CookieHandler> cookieHandler() {
      return java.util.Optional.empty();
    }

    @Override
    public java.util.Optional<Duration> connectTimeout() {
      return java.util.Optional.empty();
    }

    @Override
    public Redirect followRedirects() {
      return Redirect.NEVER;
    }

    @Override
    public java.util.Optional<java.net.ProxySelector> proxy() {
      return java.util.Optional.empty();
    }

    @Override
    public javax.net.ssl.SSLContext sslContext() {
      throw new UnsupportedOperationException();
    }

    @Override
    public javax.net.ssl.SSLParameters sslParameters() {
      return new javax.net.ssl.SSLParameters();
    }

    @Override
    public java.util.Optional<java.net.Authenticator> authenticator() {
      return java.util.Optional.empty();
    }

    @Override
    public Version version() {
      return Version.HTTP_1_1;
    }

    @Override
    public java.util.Optional<java.util.concurrent.Executor> executor() {
      return java.util.Optional.empty();
    }

    @Override
    public <T> java.net.http.HttpResponse<T> send(
        java.net.http.HttpRequest request, java.net.http.HttpResponse.BodyHandler<T> handler) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <T> CompletableFuture<java.net.http.HttpResponse<T>> sendAsync(
        java.net.http.HttpRequest request, java.net.http.HttpResponse.BodyHandler<T> handler) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <T> CompletableFuture<java.net.http.HttpResponse<T>> sendAsync(
        java.net.http.HttpRequest request,
        java.net.http.HttpResponse.BodyHandler<T> handler,
        java.net.http.HttpResponse.@Nullable PushPromiseHandler<T> push) {
      throw new UnsupportedOperationException();
    }

    /** Ignores every setting and builds the throwing client. */
    private static final class Builder implements java.net.http.HttpClient.Builder {
      private final Error error;

      Builder(Error error) {
        this.error = error;
      }

      @Override
      public Builder cookieHandler(java.net.CookieHandler handler) {
        return this;
      }

      @Override
      public Builder connectTimeout(Duration duration) {
        return this;
      }

      @Override
      public Builder sslContext(javax.net.ssl.SSLContext context) {
        return this;
      }

      @Override
      public Builder sslParameters(javax.net.ssl.SSLParameters parameters) {
        return this;
      }

      @Override
      public Builder executor(java.util.concurrent.Executor executor) {
        return this;
      }

      @Override
      public Builder followRedirects(Redirect policy) {
        return this;
      }

      @Override
      public Builder version(Version version) {
        return this;
      }

      @Override
      public Builder priority(int priority) {
        return this;
      }

      @Override
      public Builder proxy(java.net.ProxySelector selector) {
        return this;
      }

      @Override
      public Builder authenticator(java.net.Authenticator authenticator) {
        return this;
      }

      @Override
      public java.net.http.HttpClient build() {
        return new ThrowingSocketClient(error);
      }
    }
  }

  /** {@code snapshot(null)} is refused like {@code subscribeTouchline(null)}. */
  @Test
  void aNullSnapshotKeyIsARequestValidationError() {
    StreamEngine engine = engine(config().build());
    assertThatThrownBy(() -> engine.snapshot((String) null))
        .isInstanceOf(RequestValidationException.class);
    assertThatThrownBy(() -> engine.snapshot((ScripKey) null))
        .isInstanceOf(RequestValidationException.class);
  }

  @Test
  void anUnreachableServerIsNetworkException() throws Exception {
    int port;
    try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      port = probe.getLocalPort();
    }
    String url = "ws://127.0.0.1:" + port + "/NorenWSAPI/";
    StreamEngine engine = engine(config().wsUrl(url).build());

    assertThat(failure(engine.connect()))
        .isInstanceOf(NetworkException.class)
        .hasMessageStartingWith("WebSocket connection failed: ");
    assertThat(engine.state()).isEqualTo(CLOSED);
  }

  @Test
  void messagesArrivingBeforeTheAckAreDelivered() throws Exception {
    server.onText(
        (peer, text) -> {
          if ("a".equals(TestWebSocketServer.typeOf(text))) {
            peer.send("{\"t\":\"tk\",\"e\":\"NSE\",\"tk\":\"22\",\"lp\":\"1.00\"}");
            peer.send("{\"t\":\"ak\",\"s\":\"Ok\"}");
          }
        });
    StreamEngine engine = engine(config().build());
    engine.connect().get(WAIT.toSeconds(), TimeUnit.SECONDS);

    int message = -1;
    int connected = -1;
    for (int i = 0; i < events.size(); i++) {
      StreamEvent event = events.get(i);
      if (event instanceof StreamEvent.Message m && m.message() instanceof TouchlineAck) {
        message = i;
      }
      if (event instanceof StreamEvent.StateChanged s && s.state() == CONNECTED) {
        connected = i;
      }
    }
    assertThat(message).isNotNegative().isLessThan(connected);
  }

  @Test
  void anExpiredAccessTokenIsRefusedBeforeAnythingIsOpened() throws Exception {
    anExpiredAccessTokenIsRefusedBeforeAnythingIsOpened(ApiEnvironment.PRODUCTION);
  }

  /** In the sandbox the expiry error names the sandbox login (§6.8), not the production one. */
  @Test
  void aSandboxStreamsExpiredAccessTokenNamesTheSandboxLogin() throws Exception {
    anExpiredAccessTokenIsRefusedBeforeAnythingIsOpened(ApiEnvironment.SANDBOX);
  }

  /** The expiry error's ending in {@code environment}: the same lead-in as the client's. */
  private static String expiryEnding(ApiEnvironment environment) {
    return " (tokens are valid until 06:00 IST); log in again: "
        + Environments.loginHint(environment);
  }

  /** Checks the expiry error's login hint against {@code environment}. */
  private static void assertExpiryHint(Throwable error, ApiEnvironment environment) {
    assertThat(error.getMessage()).endsWith(expiryEnding(environment));
    if (environment == ApiEnvironment.SANDBOX) {
      assertThat(error.getMessage()).contains("login --sandbox");
    } else {
      assertThat(error.getMessage()).doesNotContain("--sandbox");
    }
  }

  private void anExpiredAccessTokenIsRefusedBeforeAnythingIsOpened(ApiEnvironment environment)
      throws Exception {
    FakeScheduler fake = fakeTime();
    AccessToken expired = AccessToken.of(TOKEN, OffsetDateTime.parse("2020-01-01T00:00:00Z"));
    StreamEngine engine =
        engine(
            StreamEngine.Credentials.of(CLIENT, expired),
            config().apiEnvironment(environment).build(),
            new MutableClock());

    Throwable error = failure(engine.connect());

    assertThat(error)
        .isInstanceOf(AuthenticationException.class)
        .hasMessageStartingWith("Access token expired at 2020-01-01T06:00:00+05:30");
    assertExpiryHint(error, environment);
    assertThat(error.getMessage()).doesNotContain(TOKEN);
    assertThat(engine.state()).isEqualTo(CLOSED);
    assertThat(states()).containsExactly(CLOSED);
    assertNoTimerLeft(fake);
    assertThat(server.handshakeCount()).isZero();
  }

  @Test
  void checkTokenExpiryFalseLetsAnExpiredAccessTokenConnect() throws Exception {
    server.onText(TestWebSocketServer.autoAck());
    AccessToken expired = AccessToken.of(TOKEN, OffsetDateTime.parse("2020-01-01T00:00:00Z"));
    StreamEngine engine =
        engine(
            StreamEngine.Credentials.of(CLIENT, expired),
            config().checkTokenExpiry(false).build(),
            new MutableClock());
    engine.connect().get(WAIT.toSeconds(), TimeUnit.SECONDS);
    assertThat(engine.state()).isEqualTo(CONNECTED);
  }

  @Test
  void connectMayBeCalledOnce() throws Exception {
    StreamEngine engine = connected(config().build());
    assertThat(failure(engine.connect()))
        .isInstanceOf(TradeSmartException.class)
        .hasMessage("connect() can only be called once per stream");
    assertThat(engine.state()).isEqualTo(CONNECTED);
  }

  @Test
  void closeDuringConnectEndsItQuietlyInClosed() throws Exception {
    StreamEngine engine = engine(config().build()); // the server never acknowledges
    CompletableFuture<Void> connecting = engine.connect();
    server.peer(0).awaitTexts(1);

    engine.close().get(WAIT.toSeconds(), TimeUnit.SECONDS);

    connecting.get(WAIT.toSeconds(), TimeUnit.SECONDS); // completes normally
    assertThat(engine.state()).isEqualTo(CLOSED);
    assertThat(states()).containsExactly(CONNECTING, AUTHENTICATING, CLOSED);
  }

  // --- messages and snapshots (§9.2, §9.3) -------------------------------------------------------

  @Test
  void deliversParsedMessagesConsumesHeartbeatAcksAndKeepsUnknownFrames() throws Exception {
    StreamEngine engine = connected(config().build());
    Peer peer = server.peer(0);
    peer.send("{\"t\":\"tk\",\"e\":\"NSE\",\"tk\":\"22\",\"lp\":\"1.00\",\"v\":\"10\"}");
    peer.send("{\"t\":\"hk\",\"ft\":\"1730966400\"}");
    peer.sendFragmented("{\"t\":\"tf\",\"e\":\"NSE\",", "\"tk\":\"22\",\"lp\":\"2.50\"}");
    peer.send("not json");
    peer.send("{\"t\":\"om\",\"norenordno\":\"24110700000001\",\"status\":\"Complete\"}");

    await(() -> messages().size() == 4, "4 messages");

    assertThat(messages())
        .map(m -> (Object) m.getClass())
        .containsExactly(
            TouchlineAck.class, TouchlineFeed.class, UnknownMessage.class, OrderUpdate.class);
    assertThat(messages().get(2).raw()).containsEntry("text", "not json");
    assertThat(engine.heartbeatAcks()).isEqualTo(1);
    assertThat(engine.snapshot("NSE|22"))
        .containsEntry("lp", "2.50")
        .containsEntry("v", "10")
        .doesNotContainKey("t");
    assertThat(engine.snapshot("nse|22")).isEqualTo(engine.snapshot("NSE|22"));
    assertThat(engine.snapshot(ScripKey.parse("NSE|22"))).isEqualTo(engine.snapshot("NSE|22"));
    assertThat(engine.snapshot("NSE|99")).isNull();
    assertThatThrownBy(() -> engine.snapshot("XYZ|1"))
        .isInstanceOf(RequestValidationException.class);
  }

  @Test
  void aSinkThatThrowsNeverStopsTheReader() throws Exception {
    server.onText(TestWebSocketServer.autoAck());
    StreamEngine engine =
        engine(
            StreamEngine.Credentials.of(CLIENT, TOKEN),
            config().build(),
            new MutableClock(),
            event -> {
              events.add(event);
              if (event instanceof StreamEvent.Message) {
                throw new IllegalStateException("sink broke");
              }
            });
    engine.connect().get(WAIT.toSeconds(), TimeUnit.SECONDS);
    Peer peer = server.peer(0);
    peer.send("{\"t\":\"tk\",\"e\":\"NSE\",\"tk\":\"22\",\"lp\":\"1.00\"}");
    peer.send("{\"t\":\"tf\",\"e\":\"NSE\",\"tk\":\"22\",\"lp\":\"2.00\"}");
    peer.send("{\"t\":\"hk\"}");

    await(() -> engine.heartbeatAcks() == 1, "the hk after two failing deliveries");
    assertThat(messages()).hasSize(2);
    assertThat(engine.snapshot("NSE|22")).containsEntry("lp", "2.00");
    assertThat(log.messages("ERROR")).contains("stream sink raised: IllegalStateException");
    assertThat(engine.state()).isEqualTo(CONNECTED);
  }

  @Test
  void aServerPingIsAnsweredWithAPong() throws Exception {
    connected(config().build());
    Peer peer = server.peer(0);
    peer.ping();
    server.await(() -> peer.pongs() == 1, WAIT, "a pong");
  }

  // --- subscriptions (§9.4) ----------------------------------------------------------------------

  @Test
  void sendsSubscribeAndUnsubscribeRequestsWhileConnected() throws Exception {
    FakeScheduler fake = fakeTime();
    StreamEngine engine = connected(config().build());
    engine.subscribe(Kind.TOUCHLINE, keys("NSE|22", "BSE|500325"));
    engine.unsubscribe(Kind.TOUCHLINE, keys("NSE|22"));
    engine.subscribe(Kind.DEPTH, keys("NSE|22"));
    engine.unsubscribe(Kind.DEPTH, keys("NSE|22"));
    engine.subscribe(Kind.ORDERS, List.of());
    engine.unsubscribe(Kind.ORDERS, List.of());
    engine.subscribe(Kind.POSITIONS, List.of());
    engine.unsubscribe(Kind.POSITIONS, List.of());
    engine.subscribe(Kind.TOUCHLINE, List.of()); // nothing to send

    List<String> texts = server.peer(0).awaitTexts(9);
    assertThat(texts.subList(1, 9))
        .containsExactly(
            "{\"t\":\"t\",\"k\":\"NSE|22#BSE|500325\"}",
            "{\"t\":\"u\",\"k\":\"NSE|22\"}",
            "{\"t\":\"d\",\"k\":\"NSE|22\"}",
            "{\"t\":\"ud\",\"k\":\"NSE|22\"}",
            "{\"t\":\"o\",\"actid\":\"TEST1\"}",
            "{\"t\":\"uo\"}",
            "{\"t\":\"p\",\"uid\":\"TEST1\"}",
            "{\"t\":\"up\"}");
    assertNextFrameIsTheHeartbeat(fake, server.peer(0), 9); // and nothing else was sent
  }

  @Test
  void subscribingBeforeConnectOnlyRegistersAndTheReplayIsSortedOnConnect() throws Exception {
    server.onText(TestWebSocketServer.autoAck());
    StreamEngine engine = engine(config().build());
    engine.subscribe(Kind.POSITIONS, List.of());
    engine.subscribe(Kind.TOUCHLINE, keys("NSE|3", "NSE|1"));
    engine.subscribe(Kind.DEPTH, keys("NSE|9", "BSE|2"));
    engine.subscribe(Kind.ORDERS, List.of());

    engine.connect().get(WAIT.toSeconds(), TimeUnit.SECONDS);

    assertThat(server.peer(0).awaitTexts(5).subList(1, 5))
        .containsExactly(
            "{\"t\":\"t\",\"k\":\"NSE|1#NSE|3\"}",
            "{\"t\":\"d\",\"k\":\"BSE|2#NSE|9\"}",
            "{\"t\":\"o\",\"actid\":\"TEST1\"}",
            "{\"t\":\"p\",\"uid\":\"TEST1\"}");
  }

  @Test
  void the1001stSubscriptionIsRefusedAndNothingIsSent() throws Exception {
    FakeScheduler fake = fakeTime();
    StreamEngine engine = connected(config().build());
    List<ScripKey> thousand =
        IntStream.rangeClosed(1, 1000).mapToObj(i -> new ScripKey("NSE", "" + i)).toList();
    engine.subscribe(Kind.TOUCHLINE, thousand);

    assertThatThrownBy(() -> engine.subscribe(Kind.DEPTH, keys("NSE|1")))
        .isInstanceOf(SubscriptionLimitException.class)
        .hasMessage("Subscription limit exceeded: 1001 > 1000 per connection");
    engine.subscribe(Kind.TOUCHLINE, keys("NSE|1000")); // already counted: still 1000
    engine.subscribe(Kind.ORDERS, List.of()); // a marker: the next frame after the refusal

    List<String> texts = server.peer(0).awaitTexts(4);
    assertThat(texts.get(1).split("#")).hasSize(1000);
    assertThat(texts.get(2)).isEqualTo("{\"t\":\"t\",\"k\":\"NSE|1000\"}");
    assertThat(texts.get(3)).isEqualTo("{\"t\":\"o\",\"actid\":\"TEST1\"}");
    assertNextFrameIsTheHeartbeat(fake, server.peer(0), 4); // and nothing else was sent
  }

  @Test
  void theLimitAlsoAppliesBeforeConnect() {
    StreamEngine engine = engine(config().build());
    List<ScripKey> thousand =
        IntStream.rangeClosed(1, 1000).mapToObj(i -> new ScripKey("NSE", "" + i)).toList();
    engine.subscribe(Kind.DEPTH, thousand);
    assertThatThrownBy(() -> engine.subscribe(Kind.TOUCHLINE, keys("NSE|1")))
        .isInstanceOf(SubscriptionLimitException.class);
  }

  @Test
  void afterClosedEverySubscribeAndUnsubscribeRaises() throws Exception {
    StreamEngine engine = connected(config().build());
    engine.close().get(WAIT.toSeconds(), TimeUnit.SECONDS);
    for (Kind kind : Kind.values()) {
      List<ScripKey> args =
          kind == Kind.TOUCHLINE || kind == Kind.DEPTH ? keys("NSE|1") : List.of();
      assertThatThrownBy(() -> engine.subscribe(kind, args))
          .isExactlyInstanceOf(TradeSmartException.class)
          .hasMessage("stream is closed; create a new stream");
      assertThatThrownBy(() -> engine.unsubscribe(kind, args))
          .isExactlyInstanceOf(TradeSmartException.class);
    }
  }

  // --- reconnect (§9.5, §9.6) --------------------------------------------------------------------

  @Test
  void aNormalCloseByTheServerNamesTheLikelySecondStream() throws Exception {
    StreamEngine engine = connected(config().build());

    server.peer(0).sendClose(1000);

    await(() -> engine.reconnectCount() == 1, "the reconnect");
    assertThat(log.messages("WARN"))
        .containsExactly(
            "WebSocket connection closed by the server (code 1000); reconnecting. "
                + "If this repeats, another stream is probably using this login: "
                + "TradeSmart keeps only the newest stream connection of a login");
  }

  @Test
  void aServerCloseReconnectsAndReplaysTheSubscriptions() throws Exception {
    StreamEngine engine = connected(config().build());
    engine.subscribe(Kind.TOUCHLINE, keys("NSE|22", "NSE|1"));
    engine.subscribe(Kind.DEPTH, keys("NSE|5"));
    engine.subscribe(Kind.ORDERS, List.of());
    server.peer(0).awaitTexts(4);

    server.peer(0).sendClose(1001);

    Peer second = server.peer(1);
    // The state is readable just before its event reaches the sink: wait for the events.
    await(() -> states().size() == 5, "the reconnect");
    assertThat(engine.reconnectCount()).isEqualTo(1);
    assertThat(second.awaitTexts(4))
        .containsExactly(
            "{\"t\":\"a\",\"uid\":\"TEST1\",\"actid\":\"TEST1\",\"source\":\"API\","
                + "\"accesstoken\":\""
                + TOKEN
                + "\"}",
            "{\"t\":\"t\",\"k\":\"NSE|1#NSE|22\"}",
            "{\"t\":\"d\",\"k\":\"NSE|5\"}",
            "{\"t\":\"o\",\"actid\":\"TEST1\"}");
    assertThat(states())
        .containsExactly(CONNECTING, AUTHENTICATING, CONNECTED, RECONNECTING, CONNECTED);
    assertThat(log.messages("WARN")).contains("WebSocket connection lost; reconnecting");
    assertThat(second.header("User-Agent")).isEqualTo("tradesmart-java/2.3.0");
  }

  /**
   * Ends the connection from the server side with a close frame, a loss the client always sees at
   * once. A bare TCP close ({@link Peer#drop()}) is not always noticed by the JDK WebSocket (seen
   * about once in 200 drops on a loaded host, also without the SDK): then only the §9.5 liveness
   * check finds it, after 2 × {@code heartbeat_interval}.
   */
  private static void serverCloses(Peer peer) {
    peer.sendClose(1001);
  }

  /**
   * On fake time. The JDK usually sees the TCP close at once; when it misses one (see {@link
   * #serverCloses}), 1 s of fake silence (2 × 0.5 s) lets the liveness check find it. On real time
   * a loaded host could also declare the new connection silent and reconnect twice.
   */
  @Test
  void anAbruptDisconnectAlsoReconnects() throws Exception {
    FakeScheduler fake = fakeTime();
    StreamEngine engine = connected(config().heartbeatInterval(0.5).build());
    server.peer(0).drop();
    if (!eventually(() -> engine.state() == RECONNECTING, Duration.ofSeconds(5))) {
      fake.advance(Duration.ofSeconds(1)); // the drop was missed: the liveness check finds it
    }
    await(() -> engine.state() == RECONNECTING, "RECONNECTING");
    backOff(fake, BACK_OFF);
    server.peer(1);
    await(() -> engine.reconnectCount() == 1 && engine.state() == CONNECTED, "the reconnect");
  }

  /** Whether {@code condition} holds within {@code limit} of real time. */
  private static boolean eventually(BooleanSupplier condition, Duration limit)
      throws InterruptedException {
    try {
      Poll.until(condition, limit, () -> "");
      return true;
    } catch (AssertionError e) {
      return false;
    }
  }

  /**
   * On fake time the 1 s back-off has not begun when the second subscription is made, and a
   * heartbeat after the reconnect marks the end of what the replay sent.
   */
  @Test
  void aSubscriptionMadeWhileReconnectingIsSentExactlyOnce() throws Exception {
    FakeScheduler fake = fakeTime();
    StreamEngine engine =
        connected(config().reconnectBackoffBase(1.0).reconnectBackoffCap(1.0).build());
    engine.subscribe(Kind.TOUCHLINE, keys("NSE|1"));
    server.peer(0).awaitTexts(2);

    serverCloses(server.peer(0));
    await(() -> engine.state() == RECONNECTING, "RECONNECTING");
    engine.subscribe(Kind.TOUCHLINE, keys("NSE|2")); // the attempt is still 1 s away
    backOff(fake, Duration.ofSeconds(1));

    await(() -> engine.state() == CONNECTED, "the reconnect");
    assertNextFrameIsTheHeartbeat(fake, server.peer(1), 2);
    assertThat(server.peer(1).texts().subList(1, 2))
        .containsExactly("{\"t\":\"t\",\"k\":\"NSE|1#NSE|2\"}");
  }

  @Test
  void afterReconnectMaxAttemptsFailuresTheStreamEndsWithTheTerminalError() throws Exception {
    StreamEngine engine = connected(config().reconnectMaxAttempts(2).build());
    server.refuseHandshakes(403);
    serverCloses(server.peer(0));

    awaitEnd(engine);

    assertThat(ends()).hasSize(1);
    TradeSmartException error = ends().get(0).error();
    assertThat(error)
        .isExactlyInstanceOf(NetworkException.class)
        .hasMessage("reconnect attempts exhausted");
    assertThat(engine.terminalError()).isSameAs(error);
    assertThat(server.handshakeCount()).isEqualTo(3);
    assertThat(states())
        .containsExactly(CONNECTING, AUTHENTICATING, CONNECTED, RECONNECTING, CLOSED);
    assertThat(log.messages("WARN"))
        .filteredOn(line -> line.startsWith("Reconnect attempt "))
        .hasSize(2);
    assertThat(log.messages("ERROR")).contains("Stream stopped: reconnect attempts exhausted");
  }

  @Test
  void reconnectMaxAttemptsZeroEndsAtTheFirstLoss() throws Exception {
    StreamEngine engine = connected(config().reconnectMaxAttempts(0).build());
    serverCloses(server.peer(0));
    awaitEnd(engine);
    assertThat(states())
        .containsExactly(CONNECTING, AUTHENTICATING, CONNECTED, RECONNECTING, CLOSED);
    assertThat(engine.terminalError()).hasMessage("reconnect attempts exhausted");
    assertThat(server.handshakeCount()).isEqualTo(1);
  }

  /**
   * An {@code Error} while going CONNECTED again after a reconnect ends the stream (CLOSED, the
   * terminal error names its type) instead of leaving it CONNECTED without a liveness watch.
   */
  @Test
  void anErrorWhileGoingConnectedAfterAReconnectEndsTheStream() throws Exception {
    server.onText(TestWebSocketServer.autoAck());
    java.util.concurrent.atomic.AtomicInteger connects =
        new java.util.concurrent.atomic.AtomicInteger();
    StreamEngine engine =
        engine(
            StreamEngine.Credentials.of(CLIENT, TOKEN),
            config().build(),
            new MutableClock(),
            event -> {
              recordEvent(event);
              if (event instanceof StreamEvent.StateChanged changed
                  && changed.state() == CONNECTED
                  && connects.incrementAndGet() == 2) {
                throw new InternalError("synthetic JVM failure");
              }
            });
    engine.connect().get(WAIT.toSeconds(), TimeUnit.SECONDS);
    serverCloses(server.peer(0));

    awaitEnd(engine);

    assertThat(engine.terminalError())
        .isExactlyInstanceOf(NetworkException.class)
        .hasMessage("Stream failed: InternalError");
    assertThat(states())
        .containsExactly(CONNECTING, AUTHENTICATING, CONNECTED, RECONNECTING, CONNECTED, CLOSED);
    await(() -> server.peer(1).ended(), "the second socket to close");
  }

  @Test
  void anAckRejectionOnReconnectIsTerminal() throws Exception {
    FakeScheduler fake = fakeTime();
    StreamEngine engine = connected(config().build());
    server.onText(TestWebSocketServer.ackWith("Not_Ok"));
    serverCloses(server.peer(0));
    await(() -> engine.state() == RECONNECTING, "RECONNECTING");
    backOff(fake, BACK_OFF);

    awaitEnd(engine);

    assertThat(engine.terminalError()).isInstanceOf(AuthenticationException.class);
    assertNoTimerLeft(fake);
    assertThat(server.handshakeCount()).isEqualTo(2);
  }

  @Test
  void aTokenExpiredByTheTimeOfAReconnectEndsTheStreamWithoutOpeningASocket() throws Exception {
    aTokenExpiredByTheTimeOfAReconnectEndsTheStream(ApiEnvironment.PRODUCTION);
  }

  @Test
  void aSandboxStreamsTokenExpiredAtAReconnectNamesTheSandboxLogin() throws Exception {
    aTokenExpiredByTheTimeOfAReconnectEndsTheStream(ApiEnvironment.SANDBOX);
  }

  private void aTokenExpiredByTheTimeOfAReconnectEndsTheStream(ApiEnvironment environment)
      throws Exception {
    FakeScheduler fake = fakeTime();
    server.onText(TestWebSocketServer.autoAck());
    MutableClock clock = new MutableClock();
    AccessToken token = AccessToken.of(TOKEN, clock.instant().atOffset(java.time.ZoneOffset.UTC));
    StreamEngine engine =
        engine(
            StreamEngine.Credentials.of(CLIENT, token),
            config().apiEnvironment(environment).build(),
            clock);
    engine.connect().get(WAIT.toSeconds(), TimeUnit.SECONDS);

    clock.advance(Duration.ofDays(1));
    serverCloses(server.peer(0));
    await(() -> engine.state() == RECONNECTING, "RECONNECTING");
    backOff(fake, BACK_OFF);
    awaitEnd(engine);

    assertThat(engine.terminalError())
        .isInstanceOf(AuthenticationException.class)
        .hasMessageStartingWith("Access token expired at ");
    assertExpiryHint(java.util.Objects.requireNonNull(engine.terminalError()), environment);
    assertNoTimerLeft(fake);
    assertThat(server.handshakeCount()).isEqualTo(1);
  }

  // --- heartbeat and liveness (§9.5) -------------------------------------------------------------

  @Test
  void aHeartbeatIsSentEveryIntervalAndItsAckCounted() throws Exception {
    FakeScheduler fake = fakeTime();
    StreamEngine engine = connected(config().heartbeatInterval(0.25).build());
    Peer peer = server.peer(0);

    heartbeat(engine, fake, Duration.ofMillis(250));
    heartbeat(engine, fake, Duration.ofMillis(250));
    await(() -> engine.heartbeatAcks() >= 2, "two hk");

    assertThat(peer.textsOfType("h"))
        .hasSizeGreaterThanOrEqualTo(2)
        .allMatch("{\"t\":\"h\"}"::equals);
    assertThat(messages()).isEmpty(); // hk is consumed, never delivered
  }

  @Test
  void noFrameForTwoHeartbeatsIsADeadConnectionAndReconnects() throws Exception {
    // The server acknowledges the connect frame but never answers a heartbeat.
    server.onText(
        (peer, text) -> {
          if ("a".equals(TestWebSocketServer.typeOf(text))) {
            peer.send("{\"t\":\"ak\",\"s\":\"Ok\"}");
          }
        });
    FakeScheduler fake = fakeTime();
    StreamEngine engine = engine(config().heartbeatInterval(0.2).build());
    engine.connect().get(WAIT.toSeconds(), TimeUnit.SECONDS);
    fake.advance(Duration.ofMillis(399));
    assertThat(engine.state()).isEqualTo(CONNECTED); // not yet silent for 2 x 0.2 s
    fake.advance(Duration.ofMillis(1));
    assertThat(engine.state()).isEqualTo(RECONNECTING);
    backOff(fake, BACK_OFF);

    server.peer(1);
    assertThat(log.messages("WARN")).contains("No WebSocket message for 0.4s; reconnecting");
    await(() -> engine.reconnectCount() >= 1, "the reconnect");
  }

  // --- close (§9.6, §9.7) ------------------------------------------------------------------------

  @Test
  void closeIsIdempotentClosesTheSocketAndReportsClosedOnce() throws Exception {
    StreamEngine engine = connected(config().build());
    engine.close().get(WAIT.toSeconds(), TimeUnit.SECONDS);
    engine.close().get(WAIT.toSeconds(), TimeUnit.SECONDS);

    Peer peer = server.peer(0);
    assertThat(peer.closeReceived()).isTrue();
    assertThat(peer.closeCode()).isEqualTo(1000);
    assertThat(states()).containsExactly(CONNECTING, AUTHENTICATING, CONNECTED, CLOSED);
    assertThat(ends()).containsExactly(new StreamEvent.Ended(null));
    assertThat(engine.terminalError()).isNull();
  }

  @Test
  void closingANeverConnectedStreamReportsClosed() throws Exception {
    StreamEngine engine = engine(config().build());
    engine.close().get(WAIT.toSeconds(), TimeUnit.SECONDS);
    assertThat(states()).containsExactly(CLOSED);
    assertThat(failure(engine.connect()))
        .hasMessage("connect() can only be called once per stream");
  }

  @Test
  void aServerThatIgnoresTheCloseFrameIsDisconnectedAfterTheHandshakeTimeout() throws Exception {
    FakeScheduler fake = fakeTime();
    StreamEngine engine = connected(config().build());
    server.answerCloseFrames(false);

    long start = fake.nanoTime();
    CompletableFuture<Void> closing = engine.close(Duration.ofMillis(300));
    fake.advance(Duration.ofMillis(250));
    assertThat(closing).isNotDone(); // only the handshake timeout ends it
    fake.advance(Duration.ofMillis(50));
    closing.get(WAIT.toSeconds(), TimeUnit.SECONDS);

    assertThat(fake.since(start))
        .isGreaterThanOrEqualTo(Duration.ofMillis(250))
        .isLessThan(Duration.ofSeconds(10));
    server.peer(0).awaitEnded();
    assertThat(engine.state()).isEqualTo(CLOSED);
  }

  @Test
  void theEngineThreadsAreNamedDaemons() throws Exception {
    connected(config().heartbeatInterval(0.25).build());
    await(() -> !engineThreads().isEmpty(), "engine threads");
    assertThat(engineThreads()).allMatch(Thread::isDaemon);
    assertThat(engineThreads())
        .map(Thread::getName)
        .contains("tradesmart-scheduler", "tradesmart-stream");
  }

  private static List<Thread> engineThreads() {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(
            t ->
                t.getName().equals("tradesmart-scheduler")
                    || t.getName().equals("tradesmart-stream"))
        .toList();
  }

  // --- requests queued before close, reconnect timing
  // ---------------------------------------------------------------------------------

  @Test
  void requestsQueuedBeforeCloseAreSentBeforeTheCloseFrame() throws Exception {
    StreamEngine engine = connected(config().build());
    for (int i = 1; i <= 20; i++) {
      engine.subscribe(Kind.TOUCHLINE, keys("NSE|" + i));
    }
    engine.unsubscribe(Kind.TOUCHLINE, keys("NSE|1"));
    engine.close().get(WAIT.toSeconds(), TimeUnit.SECONDS);

    Peer peer = server.peer(0);
    assertThat(peer.closeReceived()).isTrue();
    assertThat(peer.texts()).hasSize(22).endsWith("{\"t\":\"u\",\"k\":\"NSE|1\"}");
  }

  @Test
  void aServerCloseIsAnsweredWithACloseFrame() throws Exception {
    StreamEngine engine = connected(config().build());
    Peer peer = server.peer(0);

    peer.sendClose(1001);

    server.await(peer::closeReceived, WAIT, "the client's close reply");
    peer.awaitEnded();
    server.peer(1);
    await(() -> engine.reconnectCount() == 1, "the reconnect");
  }

  @Test
  void theSchedulerThreadEndsOnClose() throws Exception {
    StreamEngine engine = connected(config().build()); // 30 s heartbeat: a 60 s liveness watch
    assertThat(schedulerThreads()).isNotEmpty();

    engine.close().get(WAIT.toSeconds(), TimeUnit.SECONDS);

    await(() -> schedulerThreads().isEmpty(), "no tradesmart-scheduler thread");
  }

  @Test
  void closeWhileTheReconnectBackOffIsPendingEndsWithoutAnotherHandshake() throws Exception {
    FakeScheduler fake = fakeTime();
    StreamEngine engine =
        connected(config().reconnectBackoffBase(1.0).reconnectBackoffCap(1.0).build());
    // A close frame, not a bare TCP drop: with the 30 s heartbeat a drop the JDK misses (see
    // serverCloses) would leave the stream CONNECTED for 60 s; it did once under load.
    serverCloses(server.peer(0));
    await(() -> states().contains(RECONNECTING), "RECONNECTING");

    engine.close().get(WAIT.toSeconds(), TimeUnit.SECONDS);
    assertNoTimerLeft(fake); // a minute of fake time: past the 1 s back-off

    assertThat(server.handshakeCount()).isEqualTo(1);
    assertThat(states())
        .containsExactly(CONNECTING, AUTHENTICATING, CONNECTED, RECONNECTING, CLOSED);
    assertThat(ends()).containsExactly(new StreamEvent.Ended(null));
  }

  /**
   * On fake time: the connection is held for 1.5 s (more than 2 × 0.5 s, the heartbeats keep it
   * alive) however slow the machine is; the real-time version slept 1.5 s, and a stall over 1 s
   * made the watchdog reconnect during the sleep and spend the budget.
   */
  @Test
  void aConnectionThatHeldForTwoHeartbeatsResetsTheReconnectBudget() throws Exception {
    FakeScheduler fake = fakeTime();
    StreamEngine engine =
        connected(config().reconnectMaxAttempts(1).heartbeatInterval(0.5).build());
    serverCloses(server.peer(0));
    await(() -> states().size() == 4, "RECONNECTING");
    backOff(fake, BACK_OFF);
    await(() -> states().size() == 5, "the first reconnect"); // the budget of 1 is now spent

    for (int i = 0; i < 3; i++) {
      heartbeat(engine, fake, Duration.ofMillis(500)); // held for 1.5 s > 2 × 0.5 s
    }
    serverCloses(server.peer(1));
    await(() -> states().size() == 6, "RECONNECTING again");
    backOff(fake, BACK_OFF);

    await(() -> engine.reconnectCount() == 2 && states().size() == 7, "the second reconnect");
    assertThat(ends()).isEmpty();
  }

  @Test
  void aConnectionThatDidNotHoldKeepsTheReconnectBudgetSpent() throws Exception {
    StreamEngine engine = connected(config().reconnectMaxAttempts(1).build());
    serverCloses(server.peer(0));
    await(() -> states().size() == 5, "the first reconnect");

    serverCloses(server.peer(1)); // at once: far less than 2 × 30 s

    awaitEnd(engine);
    assertThat(engine.terminalError()).hasMessage("reconnect attempts exhausted");
    assertThat(server.handshakeCount()).isEqualTo(2);
  }

  /**
   * On fake time: the second connection's {@code ak} is held back until the test sends it, so the
   * attempt stays RECONNECTING through three heartbeat intervals of fake time, whatever the load
   * (the real-time version had the server answer 2 s late and slept 0.7 s).
   */
  @Test
  void noHeartbeatIsSentWhileReconnecting() throws Exception {
    FakeScheduler fake = fakeTime();
    java.util.concurrent.atomic.AtomicReference<@Nullable Peer> waiting =
        new java.util.concurrent.atomic.AtomicReference<>();
    server.onText(
        (peer, text) -> {
          String t = TestWebSocketServer.typeOf(text);
          if ("h".equals(t)) {
            peer.send("{\"t\":\"hk\"}");
          } else if ("a".equals(t) && server.peers().indexOf(peer) == 0) {
            peer.send("{\"t\":\"ak\",\"s\":\"Ok\"}");
          } else if ("a".equals(t)) {
            waiting.set(peer); // the test sends this ak
          }
        });
    StreamEngine engine = engine(config().heartbeatInterval(0.2).build());
    engine.connect().get(WAIT.toSeconds(), TimeUnit.SECONDS);
    heartbeat(engine, fake, Duration.ofMillis(200));
    assertThat(server.peer(0).textsOfType("h")).isNotEmpty(); // a heartbeat while CONNECTED

    serverCloses(server.peer(0));
    await(() -> engine.state() == RECONNECTING, "RECONNECTING");
    backOff(fake, BACK_OFF);
    Peer second = server.peer(1);
    second.awaitTexts(1);
    await(() -> waiting.get() != null, "the second connect frame");
    fake.advance(Duration.ofMillis(600)); // three heartbeat intervals, still before the ak
    assertThat(engine.state()).isEqualTo(RECONNECTING);
    assertThat(second.texts()).hasSize(1); // the connect frame only, no {"t":"h"}

    java.util.Objects.requireNonNull(waiting.get()).send("{\"t\":\"ak\",\"s\":\"Ok\"}");
    await(() -> engine.state() == CONNECTED, "CONNECTED again");
    fake.advance(Duration.ofMillis(200));
    await(() -> !second.textsOfType("h").isEmpty(), "heartbeats again once CONNECTED");
    // The first heartbeat on the second socket came after CONNECTED: none was queued before it.
    assertThat(second.texts()).hasSize(2);
    assertThat(states().get(states().size() - 1)).isEqualTo(CONNECTED);
  }

  @Test
  void aBinaryFrameIsReadAsUtf8Text() throws Exception {
    connected(config().build());
    server.peer(0).sendBinary("{\"t\":\"tk\",\"e\":\"NSE\",\"tk\":\"22\",\"ts\":\"ÄBC-EQ\"}");
    await(() -> messages().size() == 1, "the message");
    assertThat(messages().get(0)).isInstanceOf(TouchlineAck.class);
    assertThat(((TouchlineAck) messages().get(0)).tradingsymbol()).isEqualTo("ÄBC-EQ");
  }

  private static List<Thread> schedulerThreads() {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(t -> t.getName().equals("tradesmart-scheduler") && t.isAlive())
        .toList();
  }

  // --- secrets (§13) -----------------------------------------------------------------------------

  @Test
  void theTokenNeverAppearsInALogLineOrAnError() throws Exception {
    StreamEngine engine = connected(config().build());
    engine.subscribe(Kind.TOUCHLINE, keys("NSE|22"));
    server.onText(TestWebSocketServer.ackWith("Not_Ok"));
    serverCloses(server.peer(0));
    awaitEnd(engine);

    assertThat(log.lines()).isNotEmpty();
    assertThat(log.anyContains(TOKEN)).isFalse();
    assertThat(log.anyContains("accesstoken")).isFalse();
    @Nullable TradeSmartException error = engine.terminalError();
    assertThat(error).isNotNull();
    assertThat(String.valueOf(error)).doesNotContain(TOKEN);
    assertThat(String.valueOf(((APIException) error).raw())).doesNotContain(TOKEN);
    assertThat(engine.toString()).doesNotContain(TOKEN);
  }

  @Test
  void aRejectedInitialConnectLogsAndThrowsNothingWithTheToken() throws Exception {
    server.onText(TestWebSocketServer.ackWith("Not_Ok"));
    StreamEngine engine = engine(config().build());
    Throwable error =
        catchThrowable(() -> engine.connect().get(WAIT.toSeconds(), TimeUnit.SECONDS));
    assertThat(String.valueOf(error)).doesNotContain(TOKEN);
    assertThat(String.valueOf(error.getCause())).doesNotContain(TOKEN);
    assertThat(log.anyContains(TOKEN)).isFalse();
  }
}
