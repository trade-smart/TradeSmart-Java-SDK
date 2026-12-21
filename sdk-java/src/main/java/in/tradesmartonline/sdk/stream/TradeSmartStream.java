package in.tradesmartonline.sdk.stream;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.analytics.ChainRow;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.errors.RequestTimeoutException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.auth.Environments;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.impl.call.ClientCores;
import in.tradesmartonline.sdk.impl.call.Scheduler;
import in.tradesmartonline.sdk.impl.instruments.RowCache;
import in.tradesmartonline.sdk.impl.instruments.ScriptMaster;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.impl.options.ChainWindow;
import in.tradesmartonline.sdk.impl.stream.Backlog;
import in.tradesmartonline.sdk.impl.stream.ChainFeed;
import in.tradesmartonline.sdk.impl.stream.Dispatcher;
import in.tradesmartonline.sdk.impl.stream.ScripKeys;
import in.tradesmartonline.sdk.impl.stream.SnapshotStore;
import in.tradesmartonline.sdk.impl.stream.StreamEngine;
import in.tradesmartonline.sdk.impl.stream.StreamEngine.Kind;
import in.tradesmartonline.sdk.impl.stream.StreamEvent;
import in.tradesmartonline.sdk.impl.stream.StreamFactories;
import in.tradesmartonline.sdk.impl.types.DoubleText;
import in.tradesmartonline.sdk.models.DepthAck;
import in.tradesmartonline.sdk.models.DepthFeed;
import in.tradesmartonline.sdk.models.OrderUpdate;
import in.tradesmartonline.sdk.models.PositionAck;
import in.tradesmartonline.sdk.models.PositionUpdate;
import in.tradesmartonline.sdk.models.StreamMessage;
import in.tradesmartonline.sdk.models.TouchlineAck;
import in.tradesmartonline.sdk.models.TouchlineFeed;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import org.jspecify.annotations.Nullable;

/**
 * The blocking WebSocket stream (sdk-behaviour.md §2.6, §9): market data, order and position
 * updates delivered to a {@link StreamListener}.
 *
 * <p>{@link #start()} connects and returns once CONNECTED. The stream reads, answers heartbeats and
 * reconnects on its own daemon threads ({@code tradesmart-stream}, {@code tradesmart-scheduler});
 * every callback runs on a third daemon thread, {@code tradesmart-callbacks}, one at a time and in
 * arrival order (see {@link StreamListener}). A slow callback never delays reading, heartbeats or
 * reconnects. {@link #stop()} closes it; a stream is single-use.
 *
 * <p>{@link #optionChain} watches an option series live ({@link LiveOptionChain}); the chains'
 * automatic recentres run on one more daemon thread, {@code tradesmart-chains}, started at the
 * first automatic window change.
 *
 * <pre>{@code
 * try (TradeSmartStream stream = TradeSmartStream.fromEnv(new StreamListener() {
 *       @Override public void onTouchline(StreamMessage m) { handle(m); }
 *     })) {
 *   stream.start();
 *   stream.subscribeTouchline("NSE|22");
 *   stream.runForever();
 * }
 * }</pre>
 *
 * <p>Thread-safe: every method may be called from any thread, the subscription methods also from
 * inside a callback.
 *
 * @since 2.1.0
 */
public final class TradeSmartStream implements AutoCloseable {

  /** How long {@link #stop()} waits by default. */
  private static final Duration STOP_TIMEOUT = Duration.ofSeconds(5);

  /** The name of the thread of the live option chains' automatic moves. */
  private static final String CHAINS_THREAD = "tradesmart-chains";

  /**
   * A connection event for the callback thread, in order with the messages; {@code CHAIN}: a live
   * option chain has chain-only updates waiting.
   */
  private record Event(Type type, @Nullable Throwable error, @Nullable ChainCore chain) {
    enum Type {
      CONNECT,
      RECONNECT,
      DISCONNECT,
      ERROR,
      CHAIN
    }

    Event(Type type, @Nullable Throwable error) {
      this(type, error, null);
    }
  }

  static {
    // For the offline broker: a stream it builds keeps it alive.
    StreamFactories.registerSync(
        (credentials, config, listener, owner, scriptMaster) ->
            new TradeSmartStream(
                credentials,
                config,
                listener,
                StreamEngine.Seams.defaults().withScriptMaster(scriptMaster),
                owner));
  }

  private final StreamEngine engine;
  private final ClientConfig config;
  private final StreamListener listener;
  private final SdkLog log;

  /** What built this stream and must live as long as it does (the offline broker), or null. */
  @SuppressWarnings("unused") // held, never read
  private final @Nullable Object owner;

  private final Backlog<Event> backlog;
  private final Dispatcher<Event> dispatcher;
  private final ReentrantLock lifecycle = new ReentrantLock();
  private final String clientId;

  // Guarded by lifecycle.
  private boolean started;

  /** {@code stop()} was requested (or a callback failed fatally): no message is dispatched now. */
  private volatile boolean stopRequested;

  /** A callback threw an {@link Error}: the callback thread has stopped. */
  private volatile boolean callbacksDead;

  // The engine's sink is called under the engine's lock, one event at a time.
  private boolean wasConnected;
  private boolean connectedBefore;

  // Touched only on the callback thread.
  private long skipped;
  private long skippedUpdates;

  /** The seams the engine was built with (the chains' script master). */
  private final StreamEngine.Seams seams;

  /** The live option chains of this stream (§9.9). */
  private final Set<ChainCore> chains = ConcurrentHashMap.newKeySet();

  private final Host host = new Host();

  /** Guards the chains' script master and moves thread (never held while calling the engine). */
  private final ReentrantLock chainSetup = new ReentrantLock();

  // Guarded by chainSetup.
  private @Nullable ScriptMaster scriptMaster;
  private @Nullable ThreadPoolExecutor moves;
  private boolean chainsEnded;

  /**
   * A stream with a plain token (its expiry is not checked) and the default configuration.
   *
   * @param clientId the client id
   * @param accessToken the access token
   * @param listener the callbacks
   */
  public TradeSmartStream(String clientId, String accessToken, StreamListener listener) {
    this(clientId, accessToken, ClientConfig.defaults(), listener);
  }

  /**
   * A stream with an {@link AccessToken} (its 06:00 IST expiry is checked before connecting and
   * before each reconnect) and the default configuration.
   *
   * @param clientId the client id
   * @param accessToken the access token
   * @param listener the callbacks
   */
  public TradeSmartStream(String clientId, AccessToken accessToken, StreamListener listener) {
    this(clientId, accessToken, ClientConfig.defaults(), listener);
  }

  /**
   * A stream with a plain token (its expiry is not checked).
   *
   * @param clientId the client id
   * @param accessToken the access token
   * @param config the configuration
   * @param listener the callbacks
   */
  public TradeSmartStream(
      String clientId, String accessToken, ClientConfig config, StreamListener listener) {
    this(
        StreamEngine.Credentials.of(
            Objects.requireNonNull(clientId, "clientId"),
            Objects.requireNonNull(accessToken, "accessToken")),
        config,
        listener,
        StreamEngine.Seams.defaults());
  }

  /**
   * A stream with an {@link AccessToken} (its expiry is checked before connecting and before each
   * reconnect, under {@code check_token_expiry}).
   *
   * @param clientId the client id
   * @param accessToken the access token
   * @param config the configuration
   * @param listener the callbacks
   */
  public TradeSmartStream(
      String clientId, AccessToken accessToken, ClientConfig config, StreamListener listener) {
    this(
        StreamEngine.Credentials.of(
            Objects.requireNonNull(clientId, "clientId"),
            Objects.requireNonNull(accessToken, "accessToken")),
        config,
        listener,
        StreamEngine.Seams.defaults());
  }

  /** The common constructor; {@code seams} replace the logger and clocks in tests. */
  TradeSmartStream(
      StreamEngine.Credentials credentials,
      ClientConfig config,
      StreamListener listener,
      StreamEngine.Seams seams) {
    this(credentials, config, listener, seams, null);
  }

  /** The common constructor, with the {@code owner} the stream keeps alive. */
  private TradeSmartStream(
      StreamEngine.Credentials credentials,
      ClientConfig config,
      StreamListener listener,
      StreamEngine.Seams seams,
      @Nullable Object owner) {
    this.owner = owner;
    this.clientId = credentials.clientId();
    this.config = Environments.resolve(Objects.requireNonNull(config, "config"), false);
    this.listener = Objects.requireNonNull(listener, "listener");
    this.log = seams.log();
    this.seams = seams;
    this.backlog = new Backlog<>(this.config.streamBacklogLimit(), log);
    this.dispatcher = new Dispatcher<>(backlog, new Callbacks(), log);
    this.engine = new StreamEngine(credentials, this.config, this::onEvent, seams);
    Environments.announce(this.config, seams.rootLog());
  }

  /**
   * A stream from the {@code TRADESMART_*} variables or the saved login (sdk-behaviour.md §6.4),
   * with the default configuration. {@code TRADESMART_APP_KEY} is ignored: a stream cannot log in.
   * The environment is {@code TRADESMART_ENVIRONMENT}, else production; in the sandbox the {@code
   * TRADESMART_SANDBOX_*} variables and {@code sandbox-token.json} are read instead. It never
   * follows a client: for a stream in a client's environment use {@link #fromClient}.
   *
   * @param listener the callbacks
   * @return the stream
   * @throws in.tradesmartonline.sdk.errors.ConfigurationException without a usable token (the
   *     message names the login command)
   * @throws in.tradesmartonline.sdk.errors.AuthenticationException when the saved login has expired
   */
  public static TradeSmartStream fromEnv(StreamListener listener) {
    return fromEnv(ClientConfig.defaults(), listener);
  }

  /**
   * As {@link #fromEnv(StreamListener)}, with a configuration (whose {@code environment()} is
   * read).
   *
   * @param config the configuration; an unset {@code apiEnvironment} takes {@code
   *     TRADESMART_ENVIRONMENT} (else production), and the sandbox reads its own variables and
   *     saved login
   * @param listener the callbacks
   * @return the stream
   */
  public static TradeSmartStream fromEnv(ClientConfig config, StreamListener listener) {
    return fromEnv(config, listener, StreamEngine.Seams.defaults());
  }

  /** {@link #fromEnv(ClientConfig, StreamListener)} with the given seams (tests). */
  static TradeSmartStream fromEnv(
      ClientConfig config, StreamListener listener, StreamEngine.Seams seams) {
    ClientConfig resolved = Environments.resolve(config, true);
    return new TradeSmartStream(
        StreamEngine.Credentials.fromEnv(resolved, Environments.source(config)),
        resolved,
        listener,
        seams);
  }

  /**
   * A stream with the client id, current token and configuration of a REST client. Nothing is sent.
   * An {@link AccessToken} held by the client keeps its expiry check.
   *
   * @param client the client
   * @param listener the callbacks
   * @return the stream
   * @throws in.tradesmartonline.sdk.errors.AuthenticationException when the client has no token or
   *     its token has expired
   */
  public static TradeSmartStream fromClient(TradeSmart client, StreamListener listener) {
    return new TradeSmartStream(
        StreamEngine.Credentials.fromClient(ClientCores.of(client)),
        client.config(),
        listener,
        StreamEngine.Seams.defaults());
  }

  /**
   * As {@link #fromClient(TradeSmart, StreamListener)} for an async client.
   *
   * @param client the client
   * @param listener the callbacks
   * @return the stream
   */
  public static TradeSmartStream fromClient(AsyncTradeSmart client, StreamListener listener) {
    return new TradeSmartStream(
        StreamEngine.Credentials.fromClient(ClientCores.of(client)),
        client.config(),
        listener,
        StreamEngine.Seams.defaults());
  }

  // --- state -------------------------------------------------------------------------------------

  /**
   * The environment this stream talks to (§6.8).
   *
   * @return {@link ApiEnvironment#PRODUCTION} or {@link ApiEnvironment#SANDBOX}, never {@code null}
   * @since 2.3.0
   */
  public ApiEnvironment apiEnvironment() {
    return Environments.effective(config);
  }

  /** The resolved configuration (tests). */
  ClientConfig config() {
    return config;
  }

  /** The engine, for the tests. */
  StreamEngine engine() {
    return engine;
  }

  /** {@return the connection state (sdk-behaviour.md §9.6)} */
  public StreamState state() {
    return engine.state();
  }

  /** {@return the successful reconnects so far} */
  public int reconnectCount() {
    return engine.reconnectCount();
  }

  /** {@return the heartbeat replies ({@code hk}) received over all connections} */
  public long heartbeatAcks() {
    return engine.heartbeatAcks();
  }

  /**
   * The latest merged fields of one instrument (sdk-behaviour.md §9.3).
   *
   * @param key one instrument, {@code "EXCH|TOKEN"} (normalised like a subscription)
   * @return an unmodifiable map of wire key to exact wire text, or {@code null} when not seen yet
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException for an invalid key
   */
  public @Nullable Map<String, String> snapshot(String key) {
    return engine.snapshot(key);
  }

  /**
   * As {@link #snapshot(String)} for a {@link ScripKey}.
   *
   * @param key the instrument
   * @return the fields, or {@code null} when not seen yet
   */
  public @Nullable Map<String, String> snapshot(ScripKey key) {
    return engine.snapshot(key);
  }

  @Override
  public String toString() {
    return "TradeSmartStream(client_id="
        + clientId
        + ", environment="
        + Environments.effective(config).wire()
        + ", state="
        + engine.state()
        + ")";
  }

  // --- lifecycle ---------------------------------------------------------------------------------

  /**
   * {@link #start(Duration)} with the default timeout, {@code 2 × ws_auth_timeout + 5} seconds
   * (socket open plus connect acknowledgement).
   */
  public void start() {
    start(Duration.ofNanos((long) ((2 * config.wsAuthTimeout() + 5) * 1e9)));
  }

  /**
   * Connects and returns once CONNECTED (sdk-behaviour.md §9.1, §9.8). A no-op while the stream is
   * already running.
   *
   * @param timeout the longest wait
   * @throws RequestTimeoutException when not CONNECTED within {@code timeout} (the stream is then
   *     stopped)
   * @throws in.tradesmartonline.sdk.errors.AuthenticationException an expired token or an {@code
   *     ak} rejection
   * @throws in.tradesmartonline.sdk.errors.NetworkException when the socket cannot be opened
   * @throws TradeSmartException when the stream was already stopped (create a new one)
   * @throws CancellationException when the calling thread is interrupted (the stream is stopped and
   *     the interrupt flag stays set)
   */
  public void start(Duration timeout) {
    Objects.requireNonNull(timeout, "timeout");
    CompletableFuture<Void> connected;
    lifecycle.lock();
    try {
      if (started) {
        if (!stopRequested && engine.state() != StreamState.CLOSED) {
          return;
        }
        throw new TradeSmartException("stream already stopped; create a new TradeSmartStream");
      }
      started = true;
      dispatcher.start();
      connected = engine.connect();
    } finally {
      lifecycle.unlock();
    }
    try {
      connected.get(Math.max(0, timeout.toNanos()), TimeUnit.NANOSECONDS);
    } catch (TimeoutException e) {
      stop();
      throw new RequestTimeoutException(
          "Stream did not connect within " + seconds(timeout.toNanos() / 1e9) + "s");
    } catch (ExecutionException e) {
      stop();
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException runtime) {
        throw runtime;
      }
      if (cause instanceof Error error) {
        throw error; // a JVM failure passes through unchanged
      }
      throw new TradeSmartException("stream failed to connect");
    } catch (InterruptedException e) {
      stop();
      Thread.currentThread().interrupt();
      throw new CancellationException("interrupted while the stream was connecting");
    }
    // A drop right after the ak (already RECONNECTING) is no failure: the stream reconnects.
    if (stopRequested || engine.state() == StreamState.CLOSED) {
      stop(); // stop() raced the handshake
      throw new TradeSmartException("stream stopped before it connected");
    }
  }

  /** {@link #stop(Duration)} with a 5 s timeout. */
  public void stop() {
    stop(STOP_TIMEOUT);
  }

  /**
   * Closes the stream and waits up to {@code timeout} for it and its callback thread. Idempotent.
   *
   * <p>From the moment {@code stop()} is called no further message reaches the callbacks: messages
   * still waiting are discarded (their count is logged at DEBUG). A message whose callbacks are
   * running finishes them, and {@code onDisconnect} still fires. A callback still running when
   * {@code timeout} expires (one that blocks) is not interrupted and may complete after {@code
   * stop()} returns; its thread is a daemon. Called from a callback, it only requests the shutdown
   * and returns at once. The closing handshake takes at most {@code CLOSE_TIMEOUT} (2 s).
   *
   * @param timeout the longest wait
   */
  public void stop(Duration timeout) {
    Objects.requireNonNull(timeout, "timeout");
    lifecycle.lock();
    try {
      if (!started) {
        return;
      }
      stopRequested = true;
    } finally {
      lifecycle.unlock();
    }
    CompletableFuture<Void> closed = engine.close();
    dropChains(); // the socket is closing: no u
    if (dispatcher.isCurrentThread()) {
      return; // waiting for ourselves would deadlock; the shutdown completes on its own
    }
    // The waits are measured on the engine's scheduler time (System.nanoTime outside tests).
    Scheduler time = engine.scheduler();
    long deadline = time.nanoTime() + Math.max(0, timeout.toNanos());
    try {
      // The engine's close never fails: only a timeout matters.
      if (!time.await(closed, Math.max(0, timeout.toNanos()))) {
        log.warn("stream thread did not stop within {}s", oneDecimal(timeout));
        return;
      }
      Duration left = Duration.ofNanos(Math.max(0, deadline - time.nanoTime()));
      if (!dispatcher.join(left, time)) {
        log.warn(
            "a stream callback is still running after {}s; remaining callbacks may run after"
                + " stop() returns",
            oneDecimal(timeout));
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt(); // the shutdown completes on its own
    }
  }

  /** {@link #stop()}: closes the stream (for try-with-resources). */
  @Override
  public void close() {
    stop();
  }

  /**
   * Starts the stream if needed and blocks until it is CLOSED and every queued callback (including
   * {@code onError} for a terminal error) has run. An interrupt stops the stream and returns (the
   * interrupt flag stays set).
   *
   * @throws IllegalStateException when called from a stream callback
   */
  public void runForever() {
    if (dispatcher.isCurrentThread()) {
      throw new IllegalStateException("runForever() cannot be called from a stream callback");
    }
    start();
    try {
      dispatcher.join();
    } catch (InterruptedException e) {
      stop();
      Thread.currentThread().interrupt();
    }
  }

  // --- subscriptions (§9.4) ----------------------------------------------------------------------

  /**
   * Subscribes to touchline updates.
   *
   * @param instruments {@code "EXCH|TOKEN"}, a {@link ScripKey}, or a {@code List} of them
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException for an invalid instrument
   * @throws in.tradesmartonline.sdk.errors.SubscriptionLimitException beyond 1000 subscriptions;
   *     nothing is sent
   * @throws TradeSmartException when the stream is not running or was stopped
   */
  public void subscribeTouchline(Object instruments) {
    submit(Kind.TOUCHLINE, ScripKeys.parse(instruments), true);
  }

  /**
   * Unsubscribes from touchline updates.
   *
   * @param instruments as {@link #subscribeTouchline}
   */
  public void unsubscribeTouchline(Object instruments) {
    submit(Kind.TOUCHLINE, ScripKeys.parse(instruments), false);
  }

  /**
   * Subscribes to depth updates.
   *
   * @param instruments as {@link #subscribeTouchline}
   */
  public void subscribeDepth(Object instruments) {
    submit(Kind.DEPTH, ScripKeys.parse(instruments), true);
  }

  /**
   * Unsubscribes from depth updates.
   *
   * @param instruments as {@link #subscribeTouchline}
   */
  public void unsubscribeDepth(Object instruments) {
    submit(Kind.DEPTH, ScripKeys.parse(instruments), false);
  }

  /** Subscribes to order updates. */
  public void subscribeOrders() {
    submit(Kind.ORDERS, List.of(), true);
  }

  /** Unsubscribes from order updates. */
  public void unsubscribeOrders() {
    submit(Kind.ORDERS, List.of(), false);
  }

  /** Subscribes to position updates. */
  public void subscribePositions() {
    submit(Kind.POSITIONS, List.of(), true);
  }

  /** Unsubscribes from position updates. */
  public void unsubscribePositions() {
    submit(Kind.POSITIONS, List.of(), false);
  }

  /**
   * Hands the change to the engine. It never waits for the network: the registry is updated and the
   * request queued under the engine's send lock, which is held only briefly, so this returns well
   * within the contract's 10 s limit, also inside a callback.
   */
  private void submit(Kind kind, List<ScripKey> keys, boolean add) {
    ensureRunning();
    if (add) {
      engine.subscribe(kind, keys);
    } else {
      engine.unsubscribe(kind, keys);
    }
  }

  /** Refuses unless {@link #start()} was called and the stream was not stopped. */
  private void ensureRunning() {
    ensureNotStopped();
    lifecycle.lock();
    try {
      if (!started) {
        throw new TradeSmartException("stream is not running; call start() first");
      }
    } finally {
      lifecycle.unlock();
    }
  }

  private void ensureNotStopped() {
    if (stopRequested || engine.state() == StreamState.CLOSED) {
      throw new TradeSmartException("stream is closed; create a new stream");
    }
  }

  // --- live option chain (§9.9) ------------------------------------------------------------------

  /**
   * {@link #optionChain(Exchange, String, LiveOptionChain.Options)} with the default options, which
   * name neither strike nor underlying: always {@code IllegalArgumentException}; kept so the
   * required arguments read alone.
   *
   * @param exchange the exchange
   * @param symbol the script master's {@code Symbol}
   * @return never
   */
  public LiveOptionChain optionChain(Exchange exchange, String symbol) {
    return optionChain(exchange, symbol, LiveOptionChain.Options.defaults());
  }

  /**
   * A live option chain of one series (sdk-behaviour.md §9.9): its contracts from the script master
   * of {@code exchange} (downloaded or reused like {@code optionGreeks}, from the same instruments
   * folder and cache), its values from touchline ticks; no REST request is sent. Blocks until the
   * contracts are read and the first window is subscribed (with no strike: only the underlying,
   * unless someone already holds it with a known price, which then makes the first window first).
   *
   * @param exchange {@code NFO}, {@code BFO}, {@code MCX}, {@code CDS} or {@code BCD}
   * @param symbol the script master's {@code Symbol} ({@code NIFTY}); on BFO the common name,
   *     {@code SENSEX}, or the code in the file, {@code BSXOPT}; compared trimmed and ignoring case
   * @param options the expiry, strike, count, underlying, automatic recentre and {@code onUpdate}
   * @return the chain
   * @throws IllegalArgumentException for an argument the contract refuses (checked before anything
   *     is downloaded or subscribed), or when no contract matches (before anything is subscribed)
   * @throws in.tradesmartonline.sdk.errors.SubscriptionLimitException beyond 1000 subscriptions;
   *     nothing is sent
   * @throws TradeSmartException when the stream is not running or was stopped, or the script-master
   *     download's error (nothing is subscribed; the stream stays usable)
   */
  public LiveOptionChain optionChain(
      Exchange exchange, String symbol, LiveOptionChain.Options options) {
    Objects.requireNonNull(exchange, "exchange");
    Objects.requireNonNull(symbol, "symbol");
    Objects.requireNonNull(options, "options");
    ensureRunning();
    ChainCore.Arguments arguments =
        ChainCore.check(
            exchange,
            symbol,
            options.expiry(),
            options.strike(),
            options.count(),
            options.underlying(),
            options.autoRecenter());
    ChainWindow.Series series = ChainCore.load(host, arguments);
    LiveOptionChain chain = new LiveOptionChain(host, arguments, series, options.onUpdate());
    chain.core().start(arguments.strike());
    return chain;
  }

  /** The chains' link to this stream (also for tests in this package). */
  ChainHost chainHost() {
    return host;
  }

  /** The stream's own script master (no REST client), built on the first chain. */
  private ScriptMaster scriptMaster() {
    chainSetup.lock();
    try {
      ScriptMaster master = scriptMaster;
      if (master == null) {
        master =
            new ScriptMaster(
                config,
                ScriptMaster.transports(seams.scriptMaster(), config, null),
                seams.clock(),
                SdkLog.of("tradesmart.instruments"),
                config.environment(),
                Platform.current(),
                this::ensureNotStopped);
        scriptMaster = master;
      }
      return master;
    } finally {
      chainSetup.unlock();
    }
  }

  /** The single daemon thread of the chains' automatic moves, created on first use. */
  private Executor movesExecutor() {
    chainSetup.lock();
    try {
      ThreadPoolExecutor executor = moves;
      if (executor == null) {
        executor =
            new ThreadPoolExecutor(
                1,
                1,
                0,
                TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(),
                task -> {
                  Thread thread = new Thread(task, CHAINS_THREAD);
                  thread.setDaemon(true);
                  return thread;
                });
        if (chainsEnded) {
          executor.shutdown();
        }
        moves = executor;
      }
      return executor;
    } finally {
      chainSetup.unlock();
    }
  }

  /**
   * The stream is closing (stopped, or ended): every chain is closed and its holdings dropped
   * without {@code u}; the moves thread ends. May run under the engine's lock: it never blocks.
   */
  private void dropChains() {
    for (ChainCore chain : List.copyOf(chains)) {
      chain.abandon();
    }
    chainSetup.lock();
    try {
      chainsEnded = true;
      ThreadPoolExecutor executor = moves;
      if (executor != null) {
        executor.shutdownNow();
      }
    } finally {
      chainSetup.unlock();
    }
  }

  /** What the chains reach of this stream. */
  private final class Host implements ChainHost {

    @Override
    public SdkLog log() {
      return log;
    }

    @Override
    public void acquire(Object chain, Collection<String> keys) {
      engine.chainAcquire(chain, keys);
    }

    @Override
    public void release(Object chain, Collection<String> keys) {
      engine.chainRelease(chain, keys);
    }

    @Override
    public boolean isHeld(String key) {
      return engine.isHeld(key);
    }

    @Override
    public Set<String> heldBy(Object chain) {
      return engine.heldBy(chain);
    }

    @Override
    public @Nullable Map<String, String> snapshot(String key) {
      return engine.snapshot(key);
    }

    @Override
    public RowCache.Index index(String exchange) {
      return scriptMaster().index(exchange);
    }

    @Override
    public Instant now() {
      return engine.now();
    }

    @Override
    public long ticks() {
      return engine.ticks();
    }

    @Override
    public Scheduler scheduler() {
      return engine.scheduler();
    }

    @Override
    public void register(ChainCore chain, ChainFeed feed) {
      chains.add(chain);
      engine.chainRegister(chain, feed);
      // stop() sets the flag before it drops the chains: either it sees this one or we see it.
      if (stopRequested || engine.state() == StreamState.CLOSED) {
        chain.abandon();
        throw new TradeSmartException("stream is closed; create a new stream");
      }
    }

    @Override
    public void unregister(ChainCore chain) {
      engine.chainUnregister(chain);
      chains.remove(chain);
    }

    @Override
    public void drop(ChainCore chain) {
      engine.chainDrop(chain);
      chains.remove(chain);
    }

    @Override
    public void pending(ChainCore chain) {
      if (!callbacksDead && !stopRequested) {
        backlog.putSignal(new Event(Event.Type.CHAIN, null, chain)); // not a merge barrier
      }
    }

    @Override
    public void receivePathError(Throwable error) {
      if (!callbacksDead && !stopRequested) {
        backlog.putControl(new Event(Event.Type.ERROR, error));
      }
    }

    @Override
    public Executor moves() {
      return movesExecutor();
    }
  }

  // --- the engine's sink (under the engine's lock: only enqueue) ---------------------------------

  private void onEvent(StreamEvent event) {
    if (event instanceof StreamEvent.Message message) {
      if (!callbacksDead) {
        backlog.put(message.message(), message.wire());
      }
    } else if (event instanceof StreamEvent.StateChanged changed) {
      StreamState state = changed.state();
      if (state == StreamState.CONNECTED) {
        wasConnected = true;
        backlog.putControl(new Event(Event.Type.CONNECT, null));
        if (connectedBefore) {
          backlog.putControl(new Event(Event.Type.RECONNECT, null));
        }
        connectedBefore = true;
      } else if ((state == StreamState.RECONNECTING || state == StreamState.CLOSED)
          && wasConnected) {
        wasConnected = false; // one onDisconnect per disconnection
        backlog.putControl(new Event(Event.Type.DISCONNECT, null));
      }
    } else if (event instanceof StreamEvent.Ended ended) {
      dropChains(); // the stream has ended: its chains go with it, no u
      TradeSmartException error = ended.error();
      if (error != null) {
        backlog.putControl(new Event(Event.Type.ERROR, error));
      }
      backlog.end(); // the callback thread runs what waits, then ends
    }
  }

  // --- the callback thread -----------------------------------------------------------------------

  private final class Callbacks implements Dispatcher.Handler<Event> {

    @Override
    public void message(StreamMessage message, @Nullable Map<String, @Nullable Object> wire) {
      if (stopRequested) {
        skipped++;
        if (message instanceof OrderUpdate || message instanceof PositionUpdate) {
          skippedUpdates++;
        }
        return;
      }
      if (!call("onMessage", () -> listener.onMessage(message))) {
        return;
      }
      if (message instanceof TouchlineAck || message instanceof TouchlineFeed) {
        call("onTouchline", () -> listener.onTouchline(message));
        if (wire != null && !chains.isEmpty()) {
          delivered(SnapshotStore.keyOf(wire));
        }
      } else if (message instanceof DepthAck || message instanceof DepthFeed) {
        call("onDepth", () -> listener.onDepth(message));
      } else if (message instanceof OrderUpdate update) {
        call("onOrderUpdate", () -> listener.onOrderUpdate(update));
      } else if (message instanceof PositionAck || message instanceof PositionUpdate) {
        call("onPosition", () -> listener.onPosition(message));
      }
    }

    @Override
    public void control(Event event) {
      switch (event.type()) {
        case CONNECT -> call("onConnect", listener::onConnect);
        case RECONNECT -> call("onReconnect", listener::onReconnect);
        case DISCONNECT -> call("onDisconnect", listener::onDisconnect);
        case ERROR -> reportError(Objects.requireNonNull(event.error()));
        case CHAIN -> chainOnly(Objects.requireNonNull(event.chain()));
      }
    }

    /** A message of {@code key} reached the client's handlers: the chains holding it follow. */
    private void delivered(@Nullable String key) {
      if (key == null) {
        return;
      }
      for (ChainCore chain : chains) {
        if (stopRequested || !call("onUpdate", () -> chain.notifyDelivered(key))) {
          return;
        }
      }
    }

    /** The chain-only updates of {@code chain} that wait: the latest row of each contract. */
    private void chainOnly(ChainCore chain) {
      if (stopRequested) {
        return;
      }
      for (ChainRow row : chain.takePending()) {
        if (stopRequested || !call("onUpdate", () -> chain.deliver(row))) {
          return;
        }
      }
    }

    @Override
    public void finished() {
      if (skipped > 0) {
        log.debug(
            "stream stopped: {} received messages were not delivered to the callbacks ({}"
                + " order/position updates)",
            skipped,
            skippedUpdates);
      }
    }

    /**
     * Runs one callback. An exception is logged and passed to {@code onError}; an {@link Error}
     * stops the stream. Returns whether the callback thread carries on.
     */
    private boolean call(String name, Runnable callback) {
      try {
        callback.run();
        return true;
      } catch (Throwable e) { // user code: an Error is fatal, anything else is reported
        if (e instanceof Error) {
          fatal(e);
          return false;
        }
        log.error("{} callback raised: {}", name, e.getClass().getSimpleName());
        reportError(e);
        return !callbacksDead;
      }
    }

    private void reportError(Throwable error) {
      try {
        listener.onError(error);
      } catch (Throwable e) { // user code
        log.error("onError callback raised: {}", e.getClass().getSimpleName());
        if (e instanceof Error && !callbacksDead) {
          fatal(e);
        }
      }
    }

    /** A callback threw an {@link Error}: no more callbacks run; the stream is closed. */
    private void fatal(Throwable error) {
      log.error("stream callback thread stopped by {}; closing", error.getClass().getSimpleName());
      callbacksDead = true;
      stopRequested = true;
      dispatcher.halt();
      CompletableFuture<Void> unused = engine.close();
      reportError(error);
    }
  }

  // --- helpers -----------------------------------------------------------------------------------

  /** Seconds as Python prints a float ({@code 25.0}, {@code 0.3}). */
  private static String seconds(double value) {
    String text = DoubleText.plain(value);
    return text.contains(".") ? text : text + ".0";
  }

  private static String oneDecimal(Duration timeout) {
    return String.format(Locale.ROOT, "%.1f", timeout.toNanos() / 1e9);
  }
}
