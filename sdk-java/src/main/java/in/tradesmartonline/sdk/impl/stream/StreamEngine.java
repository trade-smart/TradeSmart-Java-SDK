package in.tradesmartonline.sdk.impl.stream;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.Secret;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.NetworkException;
import in.tradesmartonline.sdk.errors.RequestTimeoutException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.errors.TransportException;
import in.tradesmartonline.sdk.impl.auth.EnvResolver;
import in.tradesmartonline.sdk.impl.auth.Environments;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.impl.auth.ResolvedCredentials;
import in.tradesmartonline.sdk.impl.auth.TokenFile;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.call.Scheduler;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.impl.log.ServerText;
import in.tradesmartonline.sdk.impl.transport.Transport;
import in.tradesmartonline.sdk.impl.transport.TransportWarnings;
import in.tradesmartonline.sdk.impl.types.DoubleText;
import in.tradesmartonline.sdk.impl.wire.UserAgent;
import in.tradesmartonline.sdk.models.ConnectAck;
import in.tradesmartonline.sdk.models.DepthAck;
import in.tradesmartonline.sdk.models.DepthFeed;
import in.tradesmartonline.sdk.models.HeartbeatAck;
import in.tradesmartonline.sdk.models.StreamMessage;
import in.tradesmartonline.sdk.models.TouchlineAck;
import in.tradesmartonline.sdk.models.TouchlineFeed;
import in.tradesmartonline.sdk.stream.ScripKey;
import in.tradesmartonline.sdk.stream.StreamState;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceConfigurationError;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * The stream engine behind {@code TradeSmartStream} and {@code AsyncTradeSmartStream}, one per
 * stream object (sdk-behaviour.md §9.1–9.6), on {@code java.net.http.WebSocket}: connect and the
 * connect acknowledgement, the auth timeout, heartbeat and liveness, reconnect with back-off and
 * resubscription, snapshots, the 1000-subscription limit and the state machine. Touchline keys have
 * holders (§9.4): the client and each live option chain ({@link #chainAcquire}); a {@code tk} /
 * {@code tf} of a key only chains hold goes to their {@link ChainFeed}s, not to the sink.
 *
 * <p>Everything the stream reports goes to one sink, as {@link StreamEvent}s in one total order:
 * messages in arrival order, each state change once, and {@link StreamEvent.Ended} last. The sink
 * is called while the engine's lock is held, from the WebSocket's reader thread for messages and
 * from whichever thread changes the state; it must only enqueue and return (the reader is never
 * blocked by user code), and must not call back into the engine and wait for another thread that
 * does. A sink that throws is logged at ERROR and ignored.
 *
 * <p>Threads: the WebSocket's executor ({@code tradesmart-stream}, daemon threads that end 5 s
 * after their last task) and one scheduler ({@code tradesmart-scheduler}, a daemon that ends on
 * close) for the heartbeat, liveness checks, timeouts and reconnects. No lock is held across
 * network I/O: sends are queued and made on the executor. Futures returned here complete on those
 * threads.
 *
 * <p>Single-use: {@link #connect()} once; after CLOSED every subscription change throws. Never logs
 * a frame or the token (§13).
 */
public final class StreamEngine implements Connection.Events {

  /**
   * The log line of a normal close (1000) by the server: what it does to an older stream of a login
   * (§9.5).
   */
  private static final String CLOSED_BY_SERVER =
      "WebSocket connection closed by the server (code 1000); reconnecting. "
          + "If this repeats, another stream is probably using this login: "
          + "TradeSmart keeps only the newest stream connection of a login";

  /** What a subscription is for. */
  public enum Kind {
    /** Touchline ({@code t} / {@code u}); takes instrument keys. */
    TOUCHLINE,
    /** Depth ({@code d} / {@code ud}); takes instrument keys. */
    DEPTH,
    /** Order updates ({@code o} / {@code uo}); takes no keys. */
    ORDERS,
    /** Position updates ({@code p} / {@code up}); takes no keys. */
    POSITIONS
  }

  /**
   * Who connects.
   *
   * @param clientId the client id (the {@code uid} and {@code actid} of the connect frame)
   * @param token the access token sent in the connect frame
   * @param accessToken the {@code AccessToken} whose expiry is checked before connecting and before
   *     each reconnect (§9.1, §9.5), or {@code null} for a plain token (never checked)
   */
  public record Credentials(String clientId, Secret token, @Nullable AccessToken accessToken) {

    /** A plain token: its expiry is never checked. */
    public static Credentials of(String clientId, String token) {
      return new Credentials(clientId, Secret.of(token), null);
    }

    /** An {@code AccessToken}: its expiry is checked (under {@code check_token_expiry}). */
    public static Credentials of(String clientId, AccessToken token) {
      return new Credentials(clientId, token.accessToken(), token);
    }

    /**
     * The client id and token for a stream's {@code fromEnv} (sdk-behaviour.md §6.4): as a client
     * resolves them, but the App Key is ignored (a stream cannot log in). The saved login stays an
     * {@code AccessToken}, so its expiry is checked again before each (re)connect.
     *
     * @param config the resolved configuration (its {@code environment()} is read)
     * @param source what decided its environment (the notes of a {@code fromEnv} error, §6.8)
     * @return the credentials
     * @throws in.tradesmartonline.sdk.errors.ConfigurationException without a usable token (the
     *     message names the login command)
     * @throws AuthenticationException when the saved login has expired
     */
    public static Credentials fromEnv(ClientConfig config, Environments.Source source) {
      ClientConfig resolvedConfig = Environments.resolve(config, true);
      ApiEnvironment environment = Environments.effective(resolvedConfig);
      ResolvedCredentials resolved =
          EnvResolver.resolve(
              resolvedConfig.environment(),
              Platform.current(),
              Path.of("").toAbsolutePath(),
              Clock.systemUTC(),
              EnvResolver.Kind.STREAM,
              environment,
              source,
              resolvedConfig.checkTokenExpiry());
      Secret envToken = resolved.envToken();
      if (envToken != null) {
        return new Credentials(resolved.clientId(), envToken, null);
      }
      AccessToken saved = resolved.savedToken();
      if (saved != null) {
        return of(resolved.clientId(), saved);
      }
      // Defensive: without an App Key the resolver never returns without a token.
      throw new ConfigurationException("No access token; " + Environments.loginHint(environment));
    }

    /**
     * The client id and current token of a REST client (sync or async): the token object it holds,
     * so an {@code AccessToken} keeps its expiry check (§2.6). Nothing is sent.
     *
     * @param core the client's core
     * @return the credentials
     * @throws AuthenticationException when the client has no token, or its {@code AccessToken} has
     *     expired (under {@code check_token_expiry})
     */
    public static Credentials fromClient(ClientCore core) {
      String bearer = core.bearer(); // the client's own check: no token, or expired
      AccessToken held = core.accessToken();
      if (held != null) {
        return of(core.clientId(), held);
      }
      return of(core.clientId(), bearer);
    }
  }

  /**
   * What tests replace.
   *
   * @param log the {@code tradesmart.stream} logger
   * @param random the back-off jitter {@code U} in {@code [0, 1)}
   * @param clock the wall clock of the token expiry check
   * @param httpBuilder where the socket's {@code HttpClient.Builder} comes from
   * @param ticker the monotonic time in nanoseconds of the live option chains' waits (§9.9)
   * @param scriptMaster where the stream's script-master downloads go, or {@code null} for a fresh
   *     {@code JdkTransport.forSingleDownload} per download
   * @param scheduler makes the engine's scheduler (its monotonic time, its timers and the bounded
   *     waits of close): {@link Scheduler#system} on a {@code tradesmart-scheduler} thread, or a
   *     test's fake time
   * @param rootLog the {@code tradesmart} logger (the one INFO line of a sandbox stream, §6.8)
   */
  public record Seams(
      SdkLog log,
      DoubleSupplier random,
      Clock clock,
      Supplier<HttpClient.Builder> httpBuilder,
      LongSupplier ticker,
      @Nullable Transport scriptMaster,
      Supplier<Scheduler> scheduler,
      SdkLog rootLog) {

    /** These seams with the real scheduler and the real root logger. */
    public Seams(
        SdkLog log,
        DoubleSupplier random,
        Clock clock,
        Supplier<HttpClient.Builder> httpBuilder,
        LongSupplier ticker,
        @Nullable Transport scriptMaster) {
      this(
          log,
          random,
          clock,
          httpBuilder,
          ticker,
          scriptMaster,
          () -> Scheduler.system("tradesmart-scheduler"));
    }

    /** These seams with the real root logger. */
    public Seams(
        SdkLog log,
        DoubleSupplier random,
        Clock clock,
        Supplier<HttpClient.Builder> httpBuilder,
        LongSupplier ticker,
        @Nullable Transport scriptMaster,
        Supplier<Scheduler> scheduler) {
      this(
          log,
          random,
          clock,
          httpBuilder,
          ticker,
          scriptMaster,
          scheduler,
          SdkLog.of("tradesmart"));
    }

    /** The given logger, jitter and clock with the real {@code HttpClient.newBuilder()}. */
    public Seams(SdkLog log, DoubleSupplier random, Clock clock) {
      this(log, random, clock, HttpClient::newBuilder);
    }

    /** The given seams with {@code System.nanoTime} and the real script-master download. */
    public Seams(
        SdkLog log, DoubleSupplier random, Clock clock, Supplier<HttpClient.Builder> httpBuilder) {
      this(log, random, clock, httpBuilder, System::nanoTime, null);
    }

    /** These seams with another monotonic ticker (nanoseconds). */
    public Seams withTicker(LongSupplier ticker) {
      return new Seams(log, random, clock, httpBuilder, ticker, scriptMaster, scheduler, rootLog);
    }

    /** These seams with another script-master transport ({@code null}: a real download). */
    public Seams withScriptMaster(@Nullable Transport scriptMaster) {
      return new Seams(log, random, clock, httpBuilder, ticker, scriptMaster, scheduler, rootLog);
    }

    /** These seams with another scheduler factory (one scheduler per engine). */
    public Seams withScheduler(Supplier<Scheduler> scheduler) {
      return new Seams(log, random, clock, httpBuilder, ticker, scriptMaster, scheduler, rootLog);
    }

    /** These seams with another root logger (the {@code tradesmart} logger). */
    public Seams withRootLog(SdkLog rootLog) {
      return new Seams(log, random, clock, httpBuilder, ticker, scriptMaster, scheduler, rootLog);
    }

    /** The real logger, {@code ThreadLocalRandom} and the system clock. */
    public static Seams defaults() {
      return new Seams(
          SdkLog.of("tradesmart.stream"),
          () -> ThreadLocalRandom.current().nextDouble(),
          Clock.systemUTC());
    }
  }

  private static final long IO_KEEP_ALIVE_SECONDS = 5;

  /** Oversized drops in a row that end the stream when {@code reconnect_max_attempts} is unset. */
  static final int OVERSIZED_DROPS_UNLIMITED_BUDGET = 20;

  /** {@code HttpClient.shutdownNow()} (JDK 21+), or {@code null} on JDK 17-20. */
  private static final @Nullable MethodHandle SHUTDOWN_NOW = shutdownNowHandle();

  private final String clientId;
  private final Secret token;
  private final @Nullable AccessToken accessToken;
  private final ClientConfig config;
  private final Consumer<StreamEvent> sink;
  private final SdkLog log;
  private final Clock clock;
  private final Supplier<HttpClient.Builder> httpBuilder;
  private final String userAgent;
  private final long authNanos;
  private final ReentrantLock lock = new ReentrantLock();
  private final StateMachine machine;
  private final Seams seams;
  private final LongSupplier ticker;
  private final Subscriptions registry = new Subscriptions();

  /** The live option chains' feeds, by holder (identity). Guarded by lock. */
  private final IdentityHashMap<Object, ChainFeed> feeds = new IdentityHashMap<>();

  private final SnapshotStore snapshots = new SnapshotStore();
  private final ReconnectPolicy reconnect;
  private final ThreadPoolExecutor io;
  private final Scheduler scheduler;
  private final Heartbeat heartbeat;
  private final AtomicLong heartbeatAcks = new AtomicLong();
  private final AtomicInteger reconnects = new AtomicInteger();
  private final CompletableFuture<Void> done = new CompletableFuture<>();

  /** The pending waits of {@link #within}, by id; {@link #close} fails them. */
  private final Map<Long, CompletableFuture<?>> waits = new ConcurrentHashMap<>();

  private final AtomicLong waitIds = new AtomicLong();

  /** The sockets not yet gone (the current one, and any still closing); dropped at the end. */
  private final Set<Connection> links = ConcurrentHashMap.newKeySet();

  // Guarded by lock.
  private @Nullable HttpClient http;
  private @Nullable Connection current;
  private @Nullable CompletableFuture<Void> pendingConnect;
  private @Nullable Future<?> reconnectTimer;
  private boolean connectCalled;
  private boolean ended;
  private long connectedAtNanos;

  /**
   * Oversized drops in a row with no healthy connection between them: a connection that held for 2
   * × the heartbeat sets it to 0, or to 1 when it ended on an oversized message itself.
   */
  private int oversizedDrops;

  // Written under lock, read anywhere.
  private volatile boolean closing;
  private volatile @Nullable TradeSmartException terminalError;

  /**
   * An engine in {@code DISCONNECTED}; nothing is opened and no thread is started until {@link
   * #connect()}.
   */
  public StreamEngine(Credentials credentials, ClientConfig config, Consumer<StreamEvent> sink) {
    this(credentials, config, sink, Seams.defaults());
  }

  /** As {@link #StreamEngine(Credentials, ClientConfig, Consumer)}, with test seams. */
  public StreamEngine(
      Credentials credentials, ClientConfig config, Consumer<StreamEvent> sink, Seams seams) {
    TransportWarnings.checkJvmDiagnostics();
    this.clientId = credentials.clientId();
    this.token = credentials.token();
    this.accessToken = credentials.accessToken();
    this.config = config;
    this.sink = sink;
    this.seams = seams;
    this.log = seams.log();
    this.clock = seams.clock();
    this.ticker = seams.ticker();
    this.httpBuilder = seams.httpBuilder();
    this.userAgent = UserAgent.of(config);
    this.authNanos = Heartbeat.nanos(config.wsAuthTimeout());
    this.machine = new StateMachine(this::reportState);
    this.reconnect =
        new ReconnectPolicy(
            config.reconnectMaxAttempts(),
            config.reconnectBackoffBase(),
            config.reconnectBackoffCap(),
            seams.random());
    this.io =
        new ThreadPoolExecutor(
            0,
            Integer.MAX_VALUE,
            IO_KEEP_ALIVE_SECONDS,
            TimeUnit.SECONDS,
            new SynchronousQueue<>(),
            daemon("tradesmart-stream"));
    this.scheduler = seams.scheduler().get();
    this.heartbeat = new Heartbeat(scheduler, config.heartbeatInterval(), this::heartbeatTick, log);
  }

  /** The client id the connect frame names (tests). */
  public String clientId() {
    return clientId;
  }

  /** The access token the connect frame carries (tests; masked until revealed). */
  public Secret token() {
    return token;
  }

  // --- state

  /** The current state (§9.6). */
  public StreamState state() {
    return machine.state();
  }

  /** Successful reconnects; incremented before the CONNECTED that follows is reported. */
  public int reconnectCount() {
    return reconnects.get();
  }

  /** The {@code hk} replies received over all connections of the stream. */
  public long heartbeatAcks() {
    return heartbeatAcks.get();
  }

  /** The terminal error once the stream ended with one, else {@code null}. */
  public @Nullable TradeSmartException terminalError() {
    return terminalError;
  }

  /**
   * The latest merged fields of one instrument (§9.3): an {@code EXCH|TOKEN} key as the server
   * reports it, or else normalised like a subscription ({@code "nse|22"} finds {@code NSE|22}).
   *
   * @return an unmodifiable map of wire key to exact wire text, or {@code null} when never seen
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException for an invalid key
   */
  public @Nullable Map<String, String> snapshot(@Nullable String key) {
    if (key != null) {
      Map<String, String> exact = snapshots.get(key);
      if (exact != null) {
        return exact;
      }
    }
    // A null key is refused here as for a subscription (RequestValidationException).
    return snapshots.get(ScripKeys.one(key).toString());
  }

  /** As {@link #snapshot(String)} for a {@link ScripKey}; {@code null} is refused the same way. */
  public @Nullable Map<String, String> snapshot(@Nullable ScripKey key) {
    return snapshots.get(ScripKeys.one(key).toString());
  }

  @Override
  public String toString() {
    return "StreamEngine[client_id=" + clientId + ", state=" + machine.state() + "]";
  }

  // --- lifecycle

  /**
   * Opens the socket, authenticates and replays the subscriptions (§9.1); then the heartbeat runs.
   * The initial connect is never retried: on failure the stream is CLOSED and the future fails with
   * {@code AuthenticationException} (an expired token, or an {@code ak} rejection, {@code endpoint}
   * {@code WebSocket}), {@code RequestTimeoutException} (no {@code ak} within {@code
   * ws_auth_timeout}) or {@code NetworkException}. When {@link #close()} interrupts it, the future
   * completes normally. A second call fails with {@code TradeSmartException}.
   */
  public CompletableFuture<Void> connect() {
    CompletableFuture<Void> result = new CompletableFuture<>();
    lock.lock();
    try {
      if (connectCalled || machine.state() != StreamState.DISCONNECTED) {
        result.completeExceptionally(
            new TradeSmartException("connect() can only be called once per stream"));
        return result;
      }
      connectCalled = true;
      pendingConnect = result;
    } finally {
      lock.unlock();
    }
    try {
      checkExpiry();
    } catch (AuthenticationException e) {
      failInitial(e, result);
      return result;
    }
    CompletableFuture<?> unused =
        openAndAuthenticate(true)
            .whenComplete((link, error) -> async(() -> afterInitialAttempt(result, link, error)));
    return result;
  }

  /** {@link #close(Duration)} with the contract's {@code CLOSE_TIMEOUT} (2 s). */
  public CompletableFuture<Void> close() {
    return close(Protocol.CLOSE_TIMEOUT);
  }

  /**
   * Stops the stream: ends every wait and timer, closes the socket with a closing handshake (a peer
   * that does not answer within {@code handshakeTimeout} is disconnected), then reports CLOSED and
   * {@link StreamEvent.Ended} with no error. Idempotent: later calls (and a call while a terminal
   * error is ending the stream) return a future of the same end.
   *
   * @return completes once the stream has ended
   */
  public CompletableFuture<Void> close(Duration handshakeTimeout) {
    Connection link;
    lock.lock();
    try {
      if (closing) {
        return done.copy();
      }
      closing = true;
      link = current;
      current = null;
      stopTimers();
    } finally {
      lock.unlock();
    }
    failWaits();
    if (link == null) {
      finish(null);
    } else {
      CompletableFuture<?> unused =
          link.closeGracefully(handshakeTimeout, scheduler).whenComplete((v, e) -> finish(null));
    }
    return done.copy();
  }

  // --- subscriptions (§9.4)

  /**
   * Subscribes: the registry is updated and, when CONNECTED, the request is queued, in one step
   * under the send lock that the (re)connect replay also holds, so it is sent exactly once. While
   * not CONNECTED only the registry changes; the replay sends it. An empty key list does nothing.
   *
   * @param kind what to subscribe to
   * @param keys the instruments for {@code TOUCHLINE} and {@code DEPTH} (ignored otherwise)
   * @throws in.tradesmartonline.sdk.errors.SubscriptionLimitException when the distinct touchline
   *     keys plus the distinct depth keys would exceed 1000; nothing is sent or registered
   * @throws TradeSmartException after CLOSED
   */
  public void subscribe(Kind kind, List<ScripKey> keys) {
    change(kind, keys, true);
  }

  /**
   * Unsubscribes, as {@link #subscribe} does (the registry, then the request when CONNECTED).
   *
   * @throws TradeSmartException after CLOSED
   */
  public void unsubscribe(Kind kind, List<ScripKey> keys) {
    change(kind, keys, false);
  }

  private void change(Kind kind, List<ScripKey> keys, boolean add) {
    List<String> wire = distinct(keys);
    lock.lock();
    try {
      ensureNotClosed();
      sendIfConnected(applyChange(kind, wire, add));
    } finally {
      lock.unlock();
    }
  }

  /** After CLOSED a stream is single-use (the lock is held). */
  private void ensureNotClosed() {
    if (ended || machine.state() == StreamState.CLOSED) {
      throw new TradeSmartException("stream is closed; create a new stream");
    }
  }

  /** Queues {@code frame} on the current socket when CONNECTED (the lock is held). */
  private void sendIfConnected(@Nullable String frame) {
    if (frame != null) {
      Connection link = current;
      if (link != null && machine.state() == StreamState.CONNECTED) {
        link.send(frame);
      }
    }
  }

  /** Updates the registry (under the lock); the request to send, or {@code null} for none. */
  private @Nullable String applyChange(Kind kind, List<String> keys, boolean add) {
    return switch (kind) {
      case TOUCHLINE -> {
        if (keys.isEmpty()) {
          yield null;
        }
        if (add) {
          registry.ensureCapacity(keys, List.of());
          registry.addClientTouchline(keys);
          yield Protocol.touchline(keys); // every key, held or not: a fresh acknowledgement
        }
        List<String> unheld = registry.removeClientTouchline(keys);
        yield unheld.isEmpty() ? null : Protocol.unsubscribeTouchline(unheld);
      }
      case DEPTH -> {
        if (keys.isEmpty()) {
          yield null;
        }
        if (add) {
          registry.ensureCapacity(List.of(), keys);
          registry.addDepth(keys);
          yield Protocol.depth(keys);
        }
        registry.removeDepth(keys);
        yield Protocol.unsubscribeDepth(keys);
      }
      case ORDERS -> {
        registry.orders(add);
        yield add ? Protocol.orders(clientId) : Protocol.unsubscribeOrders();
      }
      case POSITIONS -> {
        registry.positions(add);
        yield add ? Protocol.positions(clientId) : Protocol.unsubscribePositions();
      }
    };
  }

  private static List<String> distinct(List<ScripKey> keys) {
    Set<String> out = new LinkedHashSet<>();
    for (ScripKey key : keys) {
      out.add(key.toString());
    }
    return List.copyOf(out);
  }

  // --- live option chain holders (§9.4, §9.9)
  //
  // Each holder change takes the send lock, as the subscriptions above and the (re)connect replay
  // do: a change made while a reconnect is replaying is sent exactly once (by the replay or by the
  // call), and a released key is never replayed.

  /**
   * {@code holder} (a live chain) holds {@code keys} ({@code EXCH|TOKEN}); a {@code t} goes out,
   * when CONNECTED, only for the keys that had no holder. Otherwise as {@link #subscribe}.
   *
   * @throws in.tradesmartonline.sdk.errors.SubscriptionLimitException when the union of every
   *     holder's touchline keys plus the depth keys would exceed 1000; nothing is sent or
   *     registered
   * @throws TradeSmartException after CLOSED
   */
  public void chainAcquire(Object holder, Collection<String> keys) {
    Objects.requireNonNull(holder, "holder");
    List<String> wire = List.copyOf(new LinkedHashSet<>(keys));
    lock.lock();
    try {
      ensureNotClosed();
      if (wire.isEmpty()) {
        return;
      }
      registry.ensureCapacity(wire, List.of());
      List<String> first = registry.acquire(holder, wire);
      seedChain(holder, wire);
      sendIfConnected(first.isEmpty() ? null : Protocol.touchline(first));
    } finally {
      lock.unlock();
    }
  }

  /**
   * {@code holder} lets go of {@code keys}; a {@code u} goes out, when CONNECTED, only for the keys
   * left without a holder. After CLOSED it does nothing (never throws).
   */
  public void chainRelease(Object holder, Collection<String> keys) {
    Objects.requireNonNull(holder, "holder");
    lock.lock();
    try {
      if (ended || machine.state() == StreamState.CLOSED) {
        return;
      }
      List<String> last = registry.release(holder, keys);
      sendIfConnected(last.isEmpty() ? null : Protocol.unsubscribeTouchline(last));
    } finally {
      lock.unlock();
    }
  }

  /**
   * The stream is closing: {@code holder}'s keys and feed are forgotten and nothing is sent (the
   * socket goes with the stream). Never throws.
   */
  public void chainDrop(Object holder) {
    Objects.requireNonNull(holder, "holder");
    lock.lock();
    try {
      feeds.remove(holder);
      registry.drop(holder);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Sends {@code holder}'s touchline messages to {@code feed} from now on: each {@code tk} / {@code
   * tf} of a key it holds (replacing an earlier feed of the same holder).
   */
  public void chainRegister(Object holder, ChainFeed feed) {
    Objects.requireNonNull(holder, "holder");
    Objects.requireNonNull(feed, "feed");
    lock.lock();
    try {
      feeds.put(holder, feed);
    } finally {
      lock.unlock();
    }
  }

  /** {@code holder}'s feed gets nothing more; the keys it holds stay held. */
  public void chainUnregister(Object holder) {
    lock.lock();
    try {
      feeds.remove(holder);
    } finally {
      lock.unlock();
    }
  }

  /** Whether some holder (the client or a live chain) holds the touchline key {@code key}. */
  public boolean isHeld(String key) {
    lock.lock();
    try {
      return registry.isHeld(key);
    } finally {
      lock.unlock();
    }
  }

  /** The touchline keys {@code holder} holds (a copy). */
  public Set<String> heldBy(Object holder) {
    lock.lock();
    try {
      return registry.heldBy(holder);
    } finally {
      lock.unlock();
    }
  }

  /** The wall clock of the seams, now (also the receive instant a {@link ChainFeed} is given). */
  public Instant now() {
    return clock.instant();
  }

  /** The monotonic ticker of the seams, now (nanoseconds). */
  public long ticks() {
    return ticker.getAsLong();
  }

  /** The seams this engine was built with (for the stream's script master). */
  public Seams seams() {
    return seams;
  }

  /**
   * The engine's scheduler: its time is the one the streams' bounded close waits are measured on
   * (those waits still work once the engine has ended and the scheduler is shut down).
   */
  public Scheduler scheduler() {
    return scheduler;
  }

  // --- connection

  /**
   * Opens a socket and authenticates (§9.1 steps 2-5): {@code NetworkException} when it does not
   * open within {@code ws_auth_timeout}, then the connect frame and up to {@code ws_auth_timeout}
   * for the {@code ak} ({@code RequestTimeoutException}; a socket closed meanwhile is {@code
   * NetworkException}). Frames arriving before the {@code ak} are delivered normally. On failure
   * the socket is closed (gracefully when it is open) before the returned future fails.
   */
  private CompletableFuture<Connection> openAndAuthenticate(boolean initial) {
    Connection link =
        new Connection(this, log, io, config.maxStreamMessageBytes(), scheduler::nanoTime);
    @Nullable HttpClient client = null;
    @Nullable Throwable clientFailure = null;
    lock.lock();
    try {
      if (closing) {
        return CompletableFuture.failedFuture(new StreamClosed());
      }
      current = link;
      links.add(link);
      link.whenLost(() -> links.remove(link));
      if (initial) {
        machine.transition(StreamState.CONNECTING);
      }
      try {
        client = httpClient();
      } catch (RuntimeException | Error e) {
        // Never escapes connect() with the stream left CONNECTING: the connect fails below and
        // the stream ends CLOSED. A broken TLS trust store (UncheckedIOException) or provider
        // configuration (ServiceConfigurationError) is a NetworkException; a JVM failure
        // (VirtualMachineError) passes through unchanged (passesThrough).
        clientFailure = e;
      }
    } finally {
      lock.unlock();
    }
    CompletableFuture<WebSocket> opening;
    if (client == null) {
      opening = CompletableFuture.failedFuture(Objects.requireNonNull(clientFailure));
    } else {
      try {
        opening =
            link.open(client, URI.create(config.wsUrl()), userAgent, Duration.ofNanos(authNanos));
      } catch (RuntimeException | Error e) {
        // As the HttpClient build above: the connect fails and the stream ends CLOSED; a JVM
        // failure passes through unchanged (passesThrough), anything else is NetworkException.
        opening = CompletableFuture.failedFuture(e);
      }
    }
    CompletableFuture<WebSocket> opened =
        within(
            opening.handle(
                (ws, error) -> {
                  if (error != null) {
                    Throwable cause = unwrap(error);
                    if (passesThrough(cause)) {
                      throw (Error) cause;
                    }
                    throw new NetworkException("WebSocket connection failed: " + kind(error));
                  }
                  return ws;
                }),
            () -> new NetworkException("WebSocket connection failed: HttpTimeoutException"));
    return opened
        .thenCompose(
            ws -> {
              link.attach(ws);
              return authenticate(link, initial);
            })
        .handle((ok, error) -> error)
        .thenCompose(
            error -> {
              if (error == null) {
                return CompletableFuture.completedFuture(link);
              }
              Throwable cause = unwrap(error);
              CompletableFuture<Connection> failed = new CompletableFuture<>();
              CompletableFuture<?> unused =
                  discard(link, cause).whenComplete((v, e) -> failed.completeExceptionally(cause));
              return failed;
            });
  }

  private CompletableFuture<Connection> authenticate(Connection link, boolean initial) {
    lock.lock();
    try {
      if (closing) {
        return CompletableFuture.failedFuture(new StreamClosed());
      }
      if (initial) {
        machine.transition(StreamState.AUTHENTICATING);
      }
    } finally {
      lock.unlock();
    }
    link.send(Protocol.connect(clientId, token.reveal()));
    return within(
            link.ackOrLost(),
            () ->
                new RequestTimeoutException(
                    "No connect acknowledgement within " + seconds(config.wsAuthTimeout()) + "s"))
        .thenApply(
            ack -> {
              if (!Protocol.ackAccepted(ack.status())) {
                throw new AuthenticationException(
                    "WebSocket authentication rejected (s="
                        + ServerText.redactAndClean(
                            String.valueOf(ack.status()), ServerText.VALUE_LIMIT)
                        + ")"
                        + Environments.authNote(config, true),
                    "WebSocket",
                    null,
                    null,
                    null,
                    ack.raw());
              }
              return link;
            });
  }

  /**
   * Forgets a failed link and closes it: gracefully when it is open (an {@code ak} rejection or
   * timeout), at once otherwise; nothing for a link the closing stream already took.
   */
  private CompletableFuture<Void> discard(Connection link, Throwable cause) {
    lock.lock();
    try {
      if (current == link) {
        current = null;
      }
    } finally {
      lock.unlock();
    }
    if (cause instanceof StreamClosed) {
      return CompletableFuture.completedFuture(null);
    }
    if (cause instanceof AuthenticationException || cause instanceof RequestTimeoutException) {
      return link.closeGracefully(Protocol.CLOSE_TIMEOUT, scheduler);
    }
    link.abort();
    return CompletableFuture.completedFuture(null);
  }

  /**
   * Replays the registry and goes CONNECTED, in one step under the send lock (§9.1 step 6, §9.4).
   *
   * @throws StreamClosed when the stream is closing
   * @throws NetworkException when the socket was lost before the replay (a failed attempt)
   */
  private void activate(Connection link, boolean reconnected) {
    lock.lock();
    try {
      if (closing) {
        throw new StreamClosed();
      }
      if (link != current || link.isLost()) {
        if (current == link) {
          current = null;
        }
        throw new NetworkException("WebSocket closed while restoring subscriptions");
      }
      for (String frame : registry.replay(clientId)) {
        link.send(frame);
      }
      long now = scheduler.nanoTime();
      connectedAtNanos = now;
      link.markFrame(now);
      if (reconnected) {
        reconnects.incrementAndGet();
      }
      machine.transition(StreamState.CONNECTED);
      heartbeat.watch(link, this::onSilent);
      // Every connect: ticks that ended (an error passed through them) begin again.
      heartbeat.start();
    } finally {
      lock.unlock();
    }
  }

  private void afterInitialAttempt(
      CompletableFuture<Void> result, @Nullable Connection link, @Nullable Throwable error) {
    Throwable cause = error == null ? null : unwrap(error);
    if (cause == null && link != null) {
      try {
        activate(link, false);
        lock.lock();
        try {
          pendingConnect = null; // the one connect future: completed below
        } finally {
          lock.unlock();
        }
        result.complete(null);
        return;
      } catch (RuntimeException | Error e) {
        // An Error too: the stream never stays CONNECTING with the connect future pending.
        if (!(e instanceof StreamClosed)) {
          link.abort();
        }
        cause = e;
      }
    }
    if (cause instanceof StreamClosed) {
      result.complete(null); // close() interrupted the connect: quietly
      return;
    }
    failInitial(cause != null && passesThrough(cause) ? cause : sdkError(cause), result);
  }

  /** A failed initial connect: CLOSED, then the connect future fails with {@code error}. */
  private void failInitial(Throwable error, CompletableFuture<Void> result) {
    Connection link;
    lock.lock();
    try {
      pendingConnect = null; // the one connect future: failed below
      closing = true;
      link = current;
      current = null;
      stopTimers();
    } finally {
      lock.unlock();
    }
    if (link != null) {
      link.abort();
    }
    failWaits();
    finish(null);
    result.completeExceptionally(error);
  }

  // --- reader (the WebSocket's thread)

  @Override
  public void onFrame(Connection link, String text) {
    Protocol.Inbound inbound = Protocol.parse(text, log);
    StreamMessage message = inbound.message();
    ConnectAck ack = null;
    lock.lock();
    try {
      if (link != current || ended) {
        return;
      }
      if (message instanceof HeartbeatAck) {
        heartbeatAcks.incrementAndGet();
        return;
      }
      if (message instanceof ConnectAck connectAck) {
        ack = connectAck;
      } else {
        Map<String, @Nullable Object> wire = inbound.wire();
        if (wire != null && isSnapshotMessage(message)) {
          snapshots.update(wire); // every key, whoever holds it
        }
        boolean delivered = true;
        if (wire != null && (message instanceof TouchlineAck || message instanceof TouchlineFeed)) {
          delivered = routeToChains(wire);
        } else if (wire != null && isSnapshotMessage(message)) {
          mergedToChains(wire); // depth: the chains keep the merged values of their keys
        }
        if (delivered) {
          emit(new StreamEvent.Message(message, wire));
        }
      }
    } finally {
      lock.unlock();
    }
    if (ack != null) {
      link.acknowledge(ack);
    }
  }

  @Override
  public void onLost(Connection link) {
    handleLoss(link, false);
  }

  private void onSilent(Connection link) {
    handleLoss(link, true);
  }

  /**
   * Feeds a touchline message to the chains holding its key (the lock is held); whether the client
   * gets it too (§9.4: withheld only when a chain holds the key and the client does not). A feed
   * that throws is logged and the reader goes on.
   */
  private boolean routeToChains(Map<String, @Nullable Object> wire) {
    String key = SnapshotStore.keyOf(wire);
    if (key == null || !registry.chainHolds(key)) {
      return true;
    }
    boolean delivered = registry.delivers(key);
    Map<String, String> values = snapshots.get(key);
    if (feeds.isEmpty() || values == null) {
      return delivered;
    }
    Instant receivedAt = clock.instant();
    for (Map.Entry<Object, ChainFeed> entry : new ArrayList<>(feeds.entrySet())) {
      if (!registry.holds(entry.getKey(), key)) {
        continue;
      }
      try {
        entry.getValue().touchline(key, values, receivedAt, delivered);
      } catch (RuntimeException e) {
        log.error("live option chain feed raised: {}", e.getClass().getSimpleName());
      }
    }
    return delivered;
  }

  /**
   * {@code holder} just acquired {@code keys}: its feed gets the merged values the stream already
   * has for them (a key the client or another chain held before has no new acknowledgement to
   * come), so the chain reads only what its feed gave it (the lock is held).
   */
  private void seedChain(Object holder, List<String> keys) {
    ChainFeed feed = feeds.get(holder);
    if (feed == null) {
      return;
    }
    for (String key : keys) {
      Map<String, String> values = snapshots.get(key);
      if (values == null) {
        continue;
      }
      try {
        feed.merged(key, values);
      } catch (RuntimeException e) {
        log.error("live option chain feed raised: {}", e.getClass().getSimpleName());
      }
    }
  }

  /**
   * A depth message changed the merged snapshot of a key: the chains holding it get the new values
   * (their rows read them, §9.9), not a new receive instant (the lock is held). A feed that throws
   * is logged and the reader goes on.
   */
  private void mergedToChains(Map<String, @Nullable Object> wire) {
    String key = SnapshotStore.keyOf(wire);
    if (key == null || feeds.isEmpty() || !registry.chainHolds(key)) {
      return;
    }
    Map<String, String> values = snapshots.get(key);
    if (values == null) {
      return;
    }
    for (Map.Entry<Object, ChainFeed> entry : new ArrayList<>(feeds.entrySet())) {
      if (!registry.holds(entry.getKey(), key)) {
        continue;
      }
      try {
        entry.getValue().merged(key, values);
      } catch (RuntimeException e) {
        log.error("live option chain feed raised: {}", e.getClass().getSimpleName());
      }
    }
  }

  private static boolean isSnapshotMessage(StreamMessage message) {
    return message instanceof TouchlineAck
        || message instanceof TouchlineFeed
        || message instanceof DepthAck
        || message instanceof DepthFeed;
  }

  // --- liveness and reconnect (§9.5)

  /** The current link was lost (closed, failed, or silent for 2 × heartbeat): reconnect. */
  private void handleLoss(Connection link, boolean silent) {
    int oversizedInARow = 0;
    lock.lock();
    try {
      if (closing || link != current || machine.state() != StreamState.CONNECTED) {
        return;
      }
      if (silent) {
        log.warn(
            "No WebSocket message for {}s; reconnecting",
            String.format(Locale.ROOT, "%.1f", 2 * config.heartbeatInterval()));
      } else {
        log.warn(
            link.closedNormally() ? CLOSED_BY_SERVER : "WebSocket connection lost; reconnecting");
      }
      // Only a connection that held for 2 × heartbeat (a healthy one, however it ended) resets the
      // attempt budget. Oversized drops are counted apart: a healthy connection restarts the count
      // (at 1 when it ended oversized itself), and only drops before holding add to it, so a server
      // that oversizes right away ends the stream after oversizedLimit() of them in a row.
      boolean held = scheduler.nanoTime() - connectedAtNanos >= heartbeat.silenceNanos();
      if (held) {
        reconnect.reset();
      }
      if (link.oversized()) {
        oversizedDrops = held ? 1 : oversizedDrops + 1;
        if (!held && oversizedDrops >= oversizedLimit()) {
          oversizedInARow = oversizedDrops;
        }
      } else if (held) {
        oversizedDrops = 0;
      }
      current = null;
      heartbeat.stopWatch();
      machine.transition(StreamState.RECONNECTING);
    } finally {
      lock.unlock();
    }
    if (link.closedByPeer()) {
      // The JDK answers the server's close frame once onClose returns (this runs inside it):
      // drop the socket only if it is still there after CLOSE_TIMEOUT.
      if (schedule(link::abort, Protocol.CLOSE_TIMEOUT.toNanos()) == null) {
        link.abort();
      }
    } else {
      link.abort();
    }
    if (oversizedInARow > 0) {
      log.warn(
          "a message over max_stream_message_bytes closed {} connection(s) in a row; ending the"
              + " stream",
          oversizedInARow);
      terminate(new NetworkException("reconnect attempts exhausted"));
      return;
    }
    scheduleReconnect();
  }

  /**
   * The oversized drops in a row that end the stream: {@code reconnect_max_attempts}, or {@value
   * #OVERSIZED_DROPS_UNLIMITED_BUDGET} when it is unlimited.
   */
  private int oversizedLimit() {
    Integer limit = config.reconnectMaxAttempts();
    return limit == null ? OVERSIZED_DROPS_UNLIMITED_BUDGET : limit;
  }

  /** Sleeps the back-off before the next attempt, or ends the stream when the budget is spent. */
  private void scheduleReconnect() {
    boolean exhausted = false;
    lock.lock();
    try {
      if (closing) {
        return;
      }
      if (reconnect.hasAttemptsLeft()) {
        reconnectTimer = schedule(this::attemptReconnect, reconnect.nextDelayNanos());
      } else {
        exhausted = true;
      }
    } finally {
      lock.unlock();
    }
    if (exhausted) {
      terminate(new NetworkException("reconnect attempts exhausted"));
    }
  }

  /** One attempt, after its delay: the token check, then open, authenticate and replay. */
  private void attemptReconnect() {
    if (closing) {
      return;
    }
    try {
      checkExpiry();
    } catch (AuthenticationException e) {
      terminate(e); // terminal, without opening a socket
      return;
    }
    int attempt;
    lock.lock();
    try {
      reconnectTimer = null;
      if (closing) {
        return;
      }
      attempt = reconnect.recordAttempt();
    } finally {
      lock.unlock();
    }
    CompletableFuture<?> unused =
        openAndAuthenticate(false)
            .whenComplete(
                (link, error) -> async(() -> afterReconnectAttempt(link, error, attempt)));
  }

  private void afterReconnectAttempt(
      @Nullable Connection link, @Nullable Throwable error, int attempt) {
    Throwable cause = error == null ? null : unwrap(error);
    if (cause == null && link != null) {
      try {
        activate(link, true);
        return;
      } catch (RuntimeException | Error e) {
        // An Error too: it ends the stream below instead of leaving it CONNECTED unwatched.
        if (!(e instanceof StreamClosed)) {
          link.abort();
        }
        cause = e;
      }
    }
    if (cause instanceof StreamClosed) {
      return;
    }
    if (cause instanceof TransportException failure) {
      // Transport errors and ack timeouts are failed attempts; an ack rejection is terminal.
      log.warn("Reconnect attempt {} failed: {}", attempt, failure.getMessage());
      scheduleReconnect();
      return;
    }
    terminate(sdkError(cause));
  }

  /**
   * Sends {@code {"t":"h"}} while CONNECTED; a {@code RuntimeException} ends the stream with
   * NetworkException. An {@code Error} goes to the heartbeat, which keeps ticking (one WARNING) or,
   * for a {@code VirtualMachineError} other than {@code StackOverflowError}, lets it pass through.
   */
  private void heartbeatTick() {
    try {
      lock.lock();
      try {
        Connection link = current;
        if (!closing && link != null && machine.state() == StreamState.CONNECTED) {
          link.send(Protocol.heartbeat());
        }
      } finally {
        lock.unlock();
      }
    } catch (RuntimeException e) {
      log.error("stream heartbeat failed: {}", e.getClass().getSimpleName());
      terminate(new NetworkException("Stream heartbeat failed: " + e.getClass().getSimpleName()));
    }
  }

  /** An expired {@code AccessToken} (under {@code check_token_expiry}): §9.1, §9.5. */
  private void checkExpiry() {
    AccessToken held = accessToken;
    if (held != null && config.checkTokenExpiry() && held.isExpired(clock)) {
      throw new AuthenticationException(
          "Access token expired at "
              + TokenFile.formatTimestamp(held.expiresAt())
              + " (tokens are valid until 06:00 IST); log in again: "
              + Environments.loginHint(Environments.effective(config)),
          "",
          null,
          null,
          null,
          null);
    }
  }

  // --- ending

  /** Ends a running stream with a terminal error (once): close the socket, then finish. */
  private void terminate(TradeSmartException error) {
    Connection link;
    lock.lock();
    try {
      if (closing) {
        return;
      }
      closing = true;
      link = current;
      current = null;
      stopTimers();
    } finally {
      lock.unlock();
    }
    log.error("Stream stopped: {}", error.getMessage());
    failWaits();
    if (link == null) {
      finish(error);
    } else {
      CompletableFuture<?> unused =
          link.closeGracefully(Protocol.CLOSE_TIMEOUT, scheduler)
              .whenComplete((v, e) -> finish(error));
    }
  }

  /** CLOSED (terminal): report it, then {@link StreamEvent.Ended}, once; release the threads. */
  private void finish(@Nullable TradeSmartException error) {
    CompletableFuture<Void> pending;
    lock.lock();
    try {
      if (ended) {
        return;
      }
      ended = true;
      closing = true;
      terminalError = error;
      stopTimers();
      machine.transition(StreamState.CLOSED);
      emit(new StreamEvent.Ended(error));
      pending = pendingConnect;
      pendingConnect = null;
    } finally {
      lock.unlock();
    }
    failWaits();
    if (pending != null) {
      pending.complete(null); // close() interrupted the initial connect: quietly
    }
    for (Connection link : List.copyOf(links)) {
      link.abort(); // a socket still closing (a failed attempt, a server close): drop it now
    }
    shutdownHttp();
    scheduler.shutdown(); // queued delayed tasks are cancelled: the thread ends now
    done.complete(null);
  }

  private void stopTimers() {
    heartbeat.stop();
    Future<?> timer = reconnectTimer;
    if (timer != null) {
      timer.cancel(false);
      reconnectTimer = null;
    }
  }

  // --- helpers

  private void reportState(StreamState state) {
    log.debug("stream state -> {}", state);
    emit(new StreamEvent.StateChanged(state));
  }

  /** Hands one event to the sink (the lock is held); a sink that throws is logged and ignored. */
  private void emit(StreamEvent event) {
    try {
      sink.accept(event);
    } catch (RuntimeException e) {
      log.error("stream sink raised: {}", e.getClass().getSimpleName());
    }
  }

  /**
   * {@code source}, or else {@code onTimeout} after {@code ws_auth_timeout}, or else {@link
   * StreamClosed} when the stream starts closing.
   */
  private <T> CompletableFuture<T> within(
      CompletableFuture<T> source, Supplier<? extends RuntimeException> onTimeout) {
    CompletableFuture<T> out = new CompletableFuture<>();
    long id = waitIds.incrementAndGet();
    waits.put(id, out); // registered before closing is read: close() fails it, or we see closing
    if (closing) {
      out.completeExceptionally(new StreamClosed());
    }
    Future<?> timer = schedule(() -> out.completeExceptionally(onTimeout.get()), authNanos);
    CompletableFuture<?> unusedSource =
        source.whenComplete(
            (value, error) -> {
              if (error != null) {
                out.completeExceptionally(unwrap(error));
              } else {
                out.complete(value);
              }
            });
    CompletableFuture<?> unusedOut =
        out.whenComplete(
            (value, error) -> {
              waits.remove(id);
              if (timer != null) {
                timer.cancel(false);
              }
            });
    return out;
  }

  /** Fails every pending wait with {@link StreamClosed} (the stream is closing). */
  private void failWaits() {
    for (CompletableFuture<?> wait : List.copyOf(waits.values())) {
      wait.completeExceptionally(new StreamClosed());
    }
  }

  private @Nullable Future<?> schedule(Runnable task, long delayNanos) {
    try {
      return scheduler.schedule(task, delayNanos);
    } catch (RejectedExecutionException e) {
      return null; // the stream has ended
    }
  }

  /** Runs {@code task} on the scheduler, or here once the scheduler has stopped. */
  private void async(Runnable task) {
    try {
      scheduler.execute(task);
    } catch (RejectedExecutionException e) {
      task.run();
    }
  }

  private HttpClient httpClient() {
    HttpClient client = http;
    if (client == null) {
      HttpClient.Builder builder =
          httpBuilder
              .get()
              .executor(io)
              .connectTimeout(Duration.ofNanos(authNanos))
              .followRedirects(HttpClient.Redirect.NEVER)
              .version(HttpClient.Version.HTTP_1_1);
      ProxySelector proxy = ProxySelector.getDefault();
      if (proxy != null) {
        builder.proxy(proxy);
      }
      client = builder.build();
      http = client;
    }
    return client;
  }

  /** On JDK 21+ the client's own threads end now; on 17-20 when it is garbage-collected. */
  private void shutdownHttp() {
    HttpClient client;
    lock.lock();
    try {
      client = http;
    } finally {
      lock.unlock();
    }
    MethodHandle shutdownNow = SHUTDOWN_NOW;
    if (client == null || shutdownNow == null) {
      return;
    }
    try {
      shutdownNow.invokeExact(client);
    } catch (Error e) {
      throw e;
    } catch (Throwable e) {
      log.debug("HttpClient shutdown failed: {}", e.getClass().getSimpleName());
    }
  }

  private static @Nullable MethodHandle shutdownNowHandle() {
    try {
      return MethodHandles.publicLookup()
          .findVirtual(HttpClient.class, "shutdownNow", MethodType.methodType(void.class));
    } catch (NoSuchMethodException | IllegalAccessException e) {
      return null;
    }
  }

  private static ThreadFactory daemon(String name) {
    return runnable -> {
      Thread thread = new Thread(runnable, name);
      thread.setDaemon(true);
      return thread;
    };
  }

  private static Throwable unwrap(Throwable error) {
    Throwable cause = error;
    while ((cause instanceof CompletionException || cause instanceof ExecutionException)
        && cause.getCause() != null) {
      cause = cause.getCause();
    }
    return cause;
  }

  /**
   * Whether {@code cause} is an {@code Error} the SDK must not report as a network error
   * (sdk-behaviour.md §5.2: an {@code Error} passes through unchanged), such as a {@code
   * VirtualMachineError}. A broken provider configuration ({@code ServiceConfigurationError}) or
   * class linkage ({@code LinkageError}) is reported as {@code NetworkException}, like a runtime
   * failure.
   */
  private static boolean passesThrough(@Nullable Throwable cause) {
    return cause instanceof Error
        && !(cause instanceof ServiceConfigurationError)
        && !(cause instanceof LinkageError);
  }

  /** The SDK error for {@code cause}: itself, or {@code NetworkException} naming its type only. */
  private static TradeSmartException sdkError(@Nullable Throwable cause) {
    if (cause instanceof TradeSmartException error) {
      return error;
    }
    return new NetworkException("Stream failed: " + (cause == null ? "unknown" : kind(cause)));
  }

  /** What a failure was, by type only (its message may hold an address or a response). */
  private static String kind(Throwable error) {
    return unwrap(error).getClass().getSimpleName();
  }

  /** Seconds as Python prints a float ({@code 10.0}, {@code 0.3}). */
  private static String seconds(double value) {
    String text = DoubleText.plain(value);
    return text.contains(".") ? text : text + ".0";
  }

  /** The stream started closing while a wait was pending; never leaves the engine. */
  private static final class StreamClosed extends RuntimeException {
    private static final long serialVersionUID = 1L;

    StreamClosed() {
      super("stream closed", null, false, false);
    }
  }
}
