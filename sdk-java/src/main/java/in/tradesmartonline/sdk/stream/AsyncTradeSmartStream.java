package in.tradesmartonline.sdk.stream;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.errors.ConfigurationException;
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
import in.tradesmartonline.sdk.impl.stream.MessagePublisher;
import in.tradesmartonline.sdk.impl.stream.Protocol;
import in.tradesmartonline.sdk.impl.stream.ScripKeys;
import in.tradesmartonline.sdk.impl.stream.StreamEngine;
import in.tradesmartonline.sdk.impl.stream.StreamEngine.Kind;
import in.tradesmartonline.sdk.impl.stream.StreamEvent;
import in.tradesmartonline.sdk.impl.stream.StreamFactories;
import in.tradesmartonline.sdk.models.OrderUpdate;
import in.tradesmartonline.sdk.models.PositionUpdate;
import in.tradesmartonline.sdk.models.StreamMessage;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * The asynchronous WebSocket stream (sdk-behaviour.md §2.6, §9.6, §9.7): {@link #connect()}, {@link
 * #close()} and the subscription methods return {@link CompletableFuture}s, and the messages reach
 * an {@code onMessage} callback, the {@link #messages()} publisher, or both.
 *
 * <pre>{@code
 * AsyncTradeSmartStream stream = AsyncTradeSmartStream.fromEnv(
 *     AsyncTradeSmartStream.Options.builder().onMessage(m -> handle(m)).build());
 * stream.connect().thenCompose(v -> stream.subscribeTouchline("NSE|22")).join();
 * }</pre>
 *
 * <p><b>Delivery</b> (§9.7): the reader only parses and hands each message to a dispatcher thread
 * ({@code tradesmart-callbacks}), which calls {@code onMessage} (waiting for the stage an {@code
 * onMessageAsync} callback returns) and then passes the message on to {@link #messages()}, one at a
 * time in arrival order. A slow callback or subscriber never delays reading, heartbeats or
 * reconnects; the messages waiting for it are kept in a backlog that merges market-data updates per
 * instrument once {@code stream_backlog_limit} wait. A callback that throws, or whose stage fails,
 * is logged at ERROR and delivery continues.
 *
 * <p><b>State callbacks</b> (§9.6) run one at a time on their own daemon thread, in transition
 * order; an {@code onStateChangeAsync} stage is tracked and its failure logged.
 *
 * <p><b>Futures</b> complete on the SDK's own daemon threads ({@code tradesmart-async}), never on
 * the JDK's WebSocket threads. The subscription methods do not wait for the network: their futures
 * are complete when returned (failed for an invalid instrument, the subscription limit, or a closed
 * stream).
 *
 * <p>{@link #optionChain} watches an option series live ({@link AsyncLiveOptionChain}); the chains
 * are fed as ticks are read, whether or not the messages are consumed. Their automatic recentres
 * run on a daemon thread {@code tradesmart-chains}, started at the first automatic window change,
 * and their {@code onUpdate} callbacks on another, {@code tradesmart-chain-callbacks}, started with
 * the first update.
 *
 * <p>{@link #close()} stops reading the socket, closes the chains (without {@code u}), then gives a
 * running {@code onMessage} stage, the running state-callback stages and the chains' running
 * callbacks up to {@code CLOSE_TIMEOUT} (2 s) each, then gives up on them with one WARNING for each
 * of the three (up to three in all). A stream is single-use.
 *
 * @since 2.1.0
 */
public final class AsyncTradeSmartStream {

  /**
   * The options of an {@link AsyncTradeSmartStream}: the configuration and the callbacks. Each
   * callback has a plain form and an async form with separate names, so a lambda such as {@code m
   * -> list.add(m)} needs no cast; setting both forms of one callback is a {@link
   * ConfigurationException}.
   */
  public static final class Options {
    private final @Nullable ClientConfig config;
    private final @Nullable Consumer<StreamMessage> onMessage;
    private final @Nullable Function<StreamMessage, ? extends @Nullable CompletionStage<?>>
        onMessageAsync;
    private final @Nullable Consumer<StreamState> onStateChange;
    private final @Nullable Function<StreamState, ? extends @Nullable CompletionStage<?>>
        onStateChangeAsync;

    private Options(Builder builder) {
      this.config = builder.config;
      this.onMessage = builder.onMessage;
      this.onMessageAsync = builder.onMessageAsync;
      this.onStateChange = builder.onStateChange;
      this.onStateChangeAsync = builder.onStateChangeAsync;
    }

    /** {@return a new builder: no callbacks, the default configuration} */
    public static Builder builder() {
      return new Builder();
    }

    /** {@return the options with no callbacks and the default configuration} */
    public static Options defaults() {
      return builder().build();
    }

    /** {@return the configuration, or {@code null} for the default (or the client's)} */
    public @Nullable ClientConfig config() {
      return config;
    }

    @Override
    public String toString() {
      return "AsyncTradeSmartStream.Options(onMessage="
          + (onMessage != null || onMessageAsync != null)
          + ", onStateChange="
          + (onStateChange != null || onStateChangeAsync != null)
          + ")";
    }

    /** Builds {@link Options}. */
    public static final class Builder {
      private @Nullable ClientConfig config;
      private @Nullable Consumer<StreamMessage> onMessage;
      private @Nullable Function<StreamMessage, ? extends @Nullable CompletionStage<?>>
          onMessageAsync;
      private @Nullable Consumer<StreamState> onStateChange;
      private @Nullable Function<StreamState, ? extends @Nullable CompletionStage<?>>
          onStateChangeAsync;

      private Builder() {}

      /**
       * The configuration; by default {@code ClientConfig.defaults()} (or the client's, for {@code
       * fromClient}).
       *
       * @param value the configuration
       * @return this builder
       */
      public Builder config(@Nullable ClientConfig value) {
        this.config = value;
        return this;
      }

      /**
       * A plain callback for every delivered message, called on the dispatcher thread.
       *
       * @param value the callback
       * @return this builder
       */
      public Builder onMessage(@Nullable Consumer<StreamMessage> value) {
        this.onMessage = value;
        return this;
      }

      /**
       * An async callback for every delivered message: the next message is delivered once the
       * returned stage completes ({@code null} counts as complete). A failed stage is logged.
       *
       * @param value the callback
       * @return this builder
       */
      public Builder onMessageAsync(
          @Nullable Function<StreamMessage, ? extends @Nullable CompletionStage<?>> value) {
        this.onMessageAsync = value;
        return this;
      }

      /**
       * A plain callback for every state transition (§9.6), each reported once.
       *
       * @param value the callback
       * @return this builder
       */
      public Builder onStateChange(@Nullable Consumer<StreamState> value) {
        this.onStateChange = value;
        return this;
      }

      /**
       * An async callback for every state transition: the returned stage is tracked (its failure is
       * logged at ERROR) and given {@code CLOSE_TIMEOUT} at {@code close()}.
       *
       * @param value the callback
       * @return this builder
       */
      public Builder onStateChangeAsync(
          @Nullable Function<StreamState, ? extends @Nullable CompletionStage<?>> value) {
        this.onStateChangeAsync = value;
        return this;
      }

      /**
       * The options.
       *
       * @return the options
       * @throws ConfigurationException when both forms of one callback are set
       */
      public Options build() {
        if (onMessage != null && onMessageAsync != null) {
          throw new ConfigurationException("set onMessage or onMessageAsync, not both");
        }
        if (onStateChange != null && onStateChangeAsync != null) {
          throw new ConfigurationException("set onStateChange or onStateChangeAsync, not both");
        }
        return new Options(this);
      }
    }
  }

  private static final long CLOSE_TIMEOUT_NANOS = Protocol.CLOSE_TIMEOUT.toNanos();

  /** The thread of the live option chains' automatic moves. */
  private static final String CHAINS_THREAD = "tradesmart-chains";

  /** The thread of the live option chains' {@code onUpdate} callbacks. */
  private static final String CHAIN_CALLBACKS_THREAD = "tradesmart-chain-callbacks";

  static {
    // For the offline broker: a stream it builds keeps it alive.
    StreamFactories.registerAsync(
        (credentials, options, config, owner, scriptMaster) ->
            new AsyncTradeSmartStream(
                credentials,
                withConfig(options, config, true),
                StreamEngine.Seams.defaults().withScriptMaster(scriptMaster),
                owner));
  }

  /** What built this stream and must live as long as it does (the offline broker), or null. */
  @SuppressWarnings("unused") // held, never read
  private final @Nullable Object owner;

  private final StreamEngine engine;
  private final Options options;
  private final SdkLog log;
  private final String clientId;
  private final Backlog<Void> backlog;
  private final Dispatcher<Void> dispatcher;
  private final MessagePublisher publisher;

  private final ClientConfig config;

  /** The seams the engine was built with (the chains' script master). */
  private final StreamEngine.Seams seams;

  /** The live option chains of this stream (§9.9), by their core. */
  private final Map<ChainCore, AsyncLiveOptionChain> chains = new ConcurrentHashMap<>();

  private final Host host = new Host();

  /** Guards the chains' script master and threads (never held while calling the engine). */
  private final ReentrantLock chainSetup = new ReentrantLock();

  // Guarded by chainSetup.
  private @Nullable ScriptMaster scriptMaster;
  private @Nullable ThreadPoolExecutor moves;
  private boolean chainsEnded;

  /** The chains' {@code onUpdate} thread, once a chain was built (written under chainSetup). */
  private volatile @Nullable ThreadPoolExecutor chainCallbacks;

  /** The callbacks still running in the chains the stream closed (for {@code close()} to wait). */
  private final Map<Long, CompletableFuture<Void>> abandonedCallbacks = new ConcurrentHashMap<>();

  /** Completes the public futures and runs the publisher's signals (daemon threads). */
  private final ThreadPoolExecutor async;

  /** Runs the state callbacks one at a time, in order (one daemon thread). */
  private final ThreadPoolExecutor states;

  /** The running state callbacks (each completes when the callback and its stage have). */
  private final Map<Long, CompletableFuture<Void>> stateTasks = new ConcurrentHashMap<>();

  private final AtomicLong stateTaskIds = new AtomicLong();

  private final ThreadLocal<Boolean> inStateCallback = ThreadLocal.withInitial(() -> false);
  private final ReentrantLock delivery = new ReentrantLock();
  private final AtomicReference<@Nullable CompletableFuture<Void>> closing =
      new AtomicReference<>();

  /** {@code close()} was called: {@code onMessage} is not called again. */
  private volatile boolean userClosed;

  // Guarded by delivery.
  private @Nullable StreamMessage inFlight;
  private @Nullable Map<String, @Nullable Object> inFlightWire;
  private boolean abandoned;
  private long undelivered;
  private long undeliveredUpdates;

  /**
   * A stream with a plain token (its expiry is not checked).
   *
   * @param clientId the client id
   * @param accessToken the access token
   * @param options the configuration and callbacks
   */
  public AsyncTradeSmartStream(String clientId, String accessToken, Options options) {
    this(
        StreamEngine.Credentials.of(
            Objects.requireNonNull(clientId, "clientId"),
            Objects.requireNonNull(accessToken, "accessToken")),
        options,
        StreamEngine.Seams.defaults());
  }

  /**
   * A stream with an {@link AccessToken} (its 06:00 IST expiry is checked before connecting and
   * before each reconnect, under {@code check_token_expiry}).
   *
   * @param clientId the client id
   * @param accessToken the access token
   * @param options the configuration and callbacks
   */
  public AsyncTradeSmartStream(String clientId, AccessToken accessToken, Options options) {
    this(
        StreamEngine.Credentials.of(
            Objects.requireNonNull(clientId, "clientId"),
            Objects.requireNonNull(accessToken, "accessToken")),
        options,
        StreamEngine.Seams.defaults());
  }

  /** The common constructor; {@code seams} replace the logger and clocks in tests. */
  AsyncTradeSmartStream(
      StreamEngine.Credentials credentials, Options options, StreamEngine.Seams seams) {
    this(credentials, options, seams, null);
  }

  /** The common constructor, with the {@code owner} the stream keeps alive. */
  private AsyncTradeSmartStream(
      StreamEngine.Credentials credentials,
      Options options,
      StreamEngine.Seams seams,
      @Nullable Object owner) {
    this.owner = owner;
    this.options = Objects.requireNonNull(options, "options");
    ClientConfig config =
        Environments.resolve(
            options.config != null ? options.config : ClientConfig.defaults(), false);
    this.clientId = credentials.clientId();
    this.config = config;
    this.seams = seams;
    this.log = seams.log();
    this.async =
        new ThreadPoolExecutor(
            0,
            Integer.MAX_VALUE,
            5,
            TimeUnit.SECONDS,
            new SynchronousQueue<>(),
            daemon("tradesmart-async"));
    this.states =
        new ThreadPoolExecutor(
            1, 1, 5, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), daemon(Dispatcher.THREAD_NAME));
    states.allowCoreThreadTimeOut(true);
    this.backlog = new Backlog<>(config.streamBacklogLimit(), log);
    this.dispatcher = new Dispatcher<>(backlog, new Delivery(), log);
    this.publisher = new MessagePublisher(config.streamBacklogLimit(), async, log);
    this.engine = new StreamEngine(credentials, config, this::onEvent, seams);
    Environments.announce(config, seams.rootLog());
  }

  /**
   * A stream from the {@code TRADESMART_*} variables or the saved login (sdk-behaviour.md §6.4).
   * {@code TRADESMART_APP_KEY} is ignored: a stream cannot log in.
   *
   * @param options the configuration (its {@code environment()} is read; an unset {@code
   *     apiEnvironment} takes {@code TRADESMART_ENVIRONMENT}, else production) and callbacks
   * @return the stream
   * @throws ConfigurationException without a usable token (the message names the login command)
   * @throws in.tradesmartonline.sdk.errors.AuthenticationException when the saved login has expired
   */
  public static AsyncTradeSmartStream fromEnv(Options options) {
    ClientConfig resolved =
        Environments.resolve(
            options.config != null ? options.config : ClientConfig.defaults(), true);
    return new AsyncTradeSmartStream(
        StreamEngine.Credentials.fromEnv(
            resolved,
            Environments.source(options.config != null ? options.config : ClientConfig.defaults())),
        withConfig(options, resolved, true),
        StreamEngine.Seams.defaults());
  }

  /**
   * A stream with the client id and current token of a REST client; the client's configuration
   * unless the options name one. Nothing is sent. An {@link AccessToken} held by the client keeps
   * its expiry check.
   *
   * @param client the client
   * @param options the callbacks (and optionally a configuration)
   * @return the stream
   * @throws in.tradesmartonline.sdk.errors.AuthenticationException when the client has no token or
   *     its token has expired
   */
  public static AsyncTradeSmartStream fromClient(TradeSmart client, Options options) {
    return new AsyncTradeSmartStream(
        StreamEngine.Credentials.fromClient(ClientCores.of(client)),
        forClient(options, client.config()),
        StreamEngine.Seams.defaults());
  }

  /**
   * As {@link #fromClient(TradeSmart, Options)} for an async client.
   *
   * @param client the client
   * @param options the callbacks (and optionally a configuration)
   * @return the stream
   */
  public static AsyncTradeSmartStream fromClient(AsyncTradeSmart client, Options options) {
    return new AsyncTradeSmartStream(
        StreamEngine.Credentials.fromClient(ClientCores.of(client)),
        forClient(options, client.config()),
        StreamEngine.Seams.defaults());
  }

  /**
   * {@code options} for a stream built from a client: the client's configuration unless the options
   * name one; a configuration whose environment is not set takes the client's, one that names the
   * other environment is refused (§6.8).
   */
  private static Options forClient(Options options, ClientConfig clientConfig) {
    ClientConfig given = options.config;
    if (given == null) {
      return withConfig(options, clientConfig, true);
    }
    ApiEnvironment own = Environments.effective(clientConfig);
    ApiEnvironment chosen = given.apiEnvironment();
    if (chosen == null) {
      return withConfig(options, given.toBuilder().apiEnvironment(own).build(), true);
    }
    if (chosen != own) {
      throw new ConfigurationException(
          "the config's environment '"
              + chosen.wire()
              + "' differs from the client's '"
              + own.wire()
              + "'; leave apiEnvironment unset in the stream's config (or pass no config) and the"
              + " stream takes the client's");
    }
    return options;
  }

  /** {@code options} with {@code config}: always when {@code replace}, else only if it has none. */
  private static Options withConfig(Options options, ClientConfig config, boolean replace) {
    if (options.config != null && !replace) {
      return options;
    }
    Options.Builder builder =
        Options.builder()
            .config(config)
            .onMessage(options.onMessage)
            .onMessageAsync(options.onMessageAsync)
            .onStateChange(options.onStateChange)
            .onStateChangeAsync(options.onStateChangeAsync);
    return builder.build();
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
    return "AsyncTradeSmartStream(client_id="
        + clientId
        + ", environment="
        + Environments.effective(config).wire()
        + ", state="
        + engine.state()
        + ")";
  }

  // --- lifecycle ---------------------------------------------------------------------------------

  /**
   * Opens the socket and authenticates (sdk-behaviour.md §9.1); no reconnect on failure. Once per
   * stream.
   *
   * @return completes once CONNECTED; fails with {@code AuthenticationException} (an expired token
   *     or an {@code ak} rejection), {@code RequestTimeoutException}, {@code NetworkException}, or
   *     {@code TradeSmartException} on a second call. Completes normally when {@link #close()}
   *     interrupts it.
   */
  public CompletableFuture<Void> connect() {
    dispatcher.start();
    return onSdkThread(engine.connect());
  }

  /**
   * Stops the stream (sdk-behaviour.md §9.7): {@code onMessage} is not called again, the socket is
   * closed with a closing handshake of at most {@code CLOSE_TIMEOUT}, and {@link #messages()} ends
   * after the messages already received. Its live option chains are closed first, without {@code
   * u}. A running {@code onMessage} (or its stage), the running state callbacks and the chains'
   * running callbacks get up to {@code CLOSE_TIMEOUT} each to finish; then they are given up on
   * with one WARNING for each of the three (up to three in all). Idempotent; called from a callback
   * it does not wait for that callback.
   *
   * @return completes once the stream is CLOSED and the waits above are over
   */
  public CompletableFuture<Void> close() {
    userClosed = true;
    CompletableFuture<Void> result = new CompletableFuture<>();
    if (!closing.compareAndSet(null, result)) {
      return Objects.requireNonNull(closing.get()).copy();
    }
    boolean fromDispatcher = dispatcher.isCurrentThread();
    boolean fromStateCallback = inStateCallback.get();
    // The socket stops being read first (as on TradeSmartStream.stop), so no tick of a key only a
    // chain held reaches messages(); then the chains, without u (the socket is closing). Their
    // callbacks are waited for below, except the one this call comes from.
    dispatcher.start(); // so the end of delivery runs even for a stream never connected
    CompletableFuture<Void> engineClosed = engine.close();
    dropChains();
    Map<Long, CompletableFuture<Void>> chainWaits = new HashMap<>(abandonedCallbacks);
    AsyncLiveOptionChain.removeCurrent(chainWaits);
    CompletableFuture<?> unused =
        engineClosed.whenCompleteAsync(
            (v, e) -> {
              try {
                afterClose(fromDispatcher, fromStateCallback, chainWaits);
              } finally {
                result.complete(null);
              }
            },
            async);
    return result.copy();
  }

  /** The bounded waits of {@code close()}, once the engine is CLOSED (on an SDK thread). */
  private void afterClose(
      boolean fromDispatcher,
      boolean fromStateCallback,
      Map<Long, CompletableFuture<Void>> chainWaits) {
    // The waits are measured on the engine's scheduler time (System.nanoTime outside tests).
    Scheduler time = engine.scheduler();
    try {
      if (!fromDispatcher && !dispatcher.join(Protocol.CLOSE_TIMEOUT, time)) {
        abandon();
      }
      // The state and chain callbacks get their own CLOSE_TIMEOUT (one for both), started once the
      // dispatcher wait is over.
      long deadline = time.nanoTime() + CLOSE_TIMEOUT_NANOS;
      int chainsLeft = AsyncLiveOptionChain.awaitCallbacks(time, chainWaits.values(), deadline);
      if (chainsLeft > 0) {
        log.warn(
            "{} live option chain onUpdate callback(s) still running 2.0s after close(); abandoned",
            chainsLeft);
      }
      if (!fromStateCallback) {
        int running = 0;
        for (CompletableFuture<Void> task : List.copyOf(stateTasks.values())) {
          // A task that failed was logged where it failed: only one still running counts.
          if (!time.await(task, deadline - time.nanoTime())) {
            running++;
          }
        }
        if (running > 0) {
          log.warn(
              "{} onStateChange callback(s) still running 2.0s after close(); abandoned", running);
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  // --- subscriptions (§9.4) ----------------------------------------------------------------------

  /**
   * Subscribes to touchline updates. Before CONNECTED only the registry changes; the request is
   * sent on (re)connect.
   *
   * @param instruments {@code "EXCH|TOKEN"}, a {@link ScripKey}, or a {@code List} of them
   * @return complete when returned; failed with {@code RequestValidationException}, {@code
   *     SubscriptionLimitException} (nothing sent) or {@code TradeSmartException} (closed)
   */
  public CompletableFuture<Void> subscribeTouchline(Object instruments) {
    return change(Kind.TOUCHLINE, instruments, true);
  }

  /**
   * Unsubscribes from touchline updates.
   *
   * @param instruments as {@link #subscribeTouchline}
   * @return as {@link #subscribeTouchline}
   */
  public CompletableFuture<Void> unsubscribeTouchline(Object instruments) {
    return change(Kind.TOUCHLINE, instruments, false);
  }

  /**
   * Subscribes to depth updates.
   *
   * @param instruments as {@link #subscribeTouchline}
   * @return as {@link #subscribeTouchline}
   */
  public CompletableFuture<Void> subscribeDepth(Object instruments) {
    return change(Kind.DEPTH, instruments, true);
  }

  /**
   * Unsubscribes from depth updates.
   *
   * @param instruments as {@link #subscribeTouchline}
   * @return as {@link #subscribeTouchline}
   */
  public CompletableFuture<Void> unsubscribeDepth(Object instruments) {
    return change(Kind.DEPTH, instruments, false);
  }

  /**
   * Subscribes to order updates.
   *
   * @return as {@link #subscribeTouchline}
   */
  public CompletableFuture<Void> subscribeOrders() {
    return change(Kind.ORDERS, null, true);
  }

  /**
   * Unsubscribes from order updates.
   *
   * @return as {@link #subscribeTouchline}
   */
  public CompletableFuture<Void> unsubscribeOrders() {
    return change(Kind.ORDERS, null, false);
  }

  /**
   * Subscribes to position updates.
   *
   * @return as {@link #subscribeTouchline}
   */
  public CompletableFuture<Void> subscribePositions() {
    return change(Kind.POSITIONS, null, true);
  }

  /**
   * Unsubscribes from position updates.
   *
   * @return as {@link #subscribeTouchline}
   */
  public CompletableFuture<Void> unsubscribePositions() {
    return change(Kind.POSITIONS, null, false);
  }

  private CompletableFuture<Void> change(Kind kind, @Nullable Object instruments, boolean add) {
    try {
      List<ScripKey> keys =
          kind == Kind.TOUCHLINE || kind == Kind.DEPTH ? ScripKeys.parse(instruments) : List.of();
      if (add) {
        engine.subscribe(kind, keys);
      } else {
        engine.unsubscribe(kind, keys);
      }
      return CompletableFuture.completedFuture(null);
    } catch (RuntimeException e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  // --- live option chain (§9.9) ------------------------------------------------------------------

  /**
   * {@link #optionChain(Exchange, String, AsyncLiveOptionChain.Options)} with the default options,
   * which name neither strike nor underlying: always a future failed with {@code
   * IllegalArgumentException}; kept so the required arguments read alone.
   *
   * @param exchange the exchange
   * @param symbol the script master's {@code Symbol}
   * @return a failed future
   */
  public CompletableFuture<AsyncLiveOptionChain> optionChain(Exchange exchange, String symbol) {
    return optionChain(exchange, symbol, AsyncLiveOptionChain.Options.defaults());
  }

  /**
   * A live option chain of one series (sdk-behaviour.md §9.9): its contracts from the script master
   * of {@code exchange} (downloaded or reused like {@code optionGreeks}, from the same instruments
   * folder and cache, on an SDK thread), its values from touchline ticks; no REST request is sent.
   * Before {@link #connect()} only the registry changes (the chain's keys are subscribed on
   * connect), as for {@link #subscribeTouchline}.
   *
   * @param exchange {@code NFO}, {@code BFO}, {@code MCX}, {@code CDS} or {@code BCD}
   * @param symbol the script master's {@code Symbol} ({@code NIFTY}); on BFO the common name,
   *     {@code SENSEX}, or the code in the file, {@code BSXOPT}; compared trimmed and ignoring case
   * @param options the expiry, strike, count, underlying, automatic recentre and {@code onUpdate}
   * @return completes once the contracts are read and the first window is held (with no strike:
   *     only the underlying, unless someone already holds it with a known price, which then makes
   *     the first window first). Already failed with {@code IllegalArgumentException} for an
   *     argument the contract refuses (nothing is downloaded or subscribed) or {@code
   *     TradeSmartException} once the stream is closed; later failed with {@code
   *     IllegalArgumentException} when no contract matches, {@code SubscriptionLimitException}
   *     beyond 1000 subscriptions (nothing is sent), the script-master download's error (nothing is
   *     subscribed; the stream stays usable), or {@code TradeSmartException} when the stream closes
   *     meanwhile
   */
  public CompletableFuture<AsyncLiveOptionChain> optionChain(
      Exchange exchange, String symbol, AsyncLiveOptionChain.Options options) {
    ChainCore.Arguments arguments;
    try {
      Objects.requireNonNull(exchange, "exchange");
      Objects.requireNonNull(symbol, "symbol");
      Objects.requireNonNull(options, "options");
      ensureNotClosed();
      arguments =
          ChainCore.check(
              exchange,
              symbol,
              options.expiry(),
              options.strike(),
              options.count(),
              options.underlying(),
              options.autoRecenter());
    } catch (RuntimeException e) {
      return CompletableFuture.failedFuture(e);
    }
    CompletableFuture<AsyncLiveOptionChain> out = new CompletableFuture<>();
    try {
      async.execute(() -> buildChain(arguments, options, out));
    } catch (RejectedExecutionException e) {
      out.completeExceptionally(new TradeSmartException("stream is closed; create a new stream"));
    }
    return out;
  }

  /** The factory's work on an SDK thread; {@code out} completes on every path. */
  private void buildChain(
      ChainCore.Arguments arguments,
      AsyncLiveOptionChain.Options options,
      CompletableFuture<AsyncLiveOptionChain> out) {
    try {
      ChainWindow.Series series = ChainCore.load(host, arguments);
      chainThreads();
      AsyncLiveOptionChain chain =
          new AsyncLiveOptionChain(
              host, arguments, series, options.onUpdate(), options.onUpdateAsync(), async);
      chains.put(
          chain.core(), chain); // before register: dropChains sees it, or register sees close
      chain.core().start(arguments.strike()); // on failure it is closed and forgotten
      out.complete(chain);
    } catch (Throwable e) { // every path completes the future, an Error included
      out.completeExceptionally(e);
    }
  }

  /** Refuses once {@link #close()} was called or the stream ended. */
  private void ensureNotClosed() {
    if (userClosed || engine.state() == StreamState.CLOSED) {
      throw new TradeSmartException("stream is closed; create a new stream");
    }
  }

  /** The chains' link to this stream (also for tests in this package). */
  ChainHost chainHost() {
    return host;
  }

  /** The chains' {@code onUpdate} thread (also for tests in this package). */
  Executor chainCallbacks() {
    return chainThreads();
  }

  /**
   * The chains' two daemon threads, created with the first chain: {@code tradesmart-chains} (the
   * automatic moves) and {@code tradesmart-chain-callbacks} (the updates); {@return the latter}
   */
  private ThreadPoolExecutor chainThreads() {
    chainSetup.lock();
    try {
      ThreadPoolExecutor callbacks = chainCallbacks;
      if (callbacks == null) {
        callbacks = singleThread(CHAIN_CALLBACKS_THREAD);
        moves = singleThread(CHAINS_THREAD);
        if (chainsEnded) {
          callbacks.shutdown();
          Objects.requireNonNull(moves).shutdown();
        }
        chainCallbacks = callbacks;
      }
      return callbacks;
    } finally {
      chainSetup.unlock();
    }
  }

  private static ThreadPoolExecutor singleThread(String name) {
    return new ThreadPoolExecutor(
        1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), daemon(name));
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
                this::ensureNotClosed);
        scriptMaster = master;
      }
      return master;
    } finally {
      chainSetup.unlock();
    }
  }

  /**
   * The stream is closing (closed, or ended): every chain is stopped and its holdings dropped
   * without {@code u}; their running callbacks join {@link #abandonedCallbacks}; the chain threads
   * end once idle (the moves thread at once). May run under the engine's lock: it never blocks.
   */
  private void dropChains() {
    for (AsyncLiveOptionChain chain : List.copyOf(chains.values())) {
      abandonedCallbacks.putAll(chain.abandon());
    }
    chainSetup.lock();
    try {
      chainsEnded = true;
      ThreadPoolExecutor executor = moves;
      if (executor != null) {
        executor.shutdownNow();
      }
      ThreadPoolExecutor callbacks = chainCallbacks;
      if (callbacks != null) {
        callbacks.shutdown(); // a running onUpdate is not interrupted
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
      engine.chainRegister(chain, feed);
      // close() sets the flag before it drops the chains: either it sees this one or we see it.
      if (userClosed || engine.state() == StreamState.CLOSED) {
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
      // Under the engine's lock: only enqueue (one marker per chain at most).
      AsyncLiveOptionChain owner = chains.get(chain);
      ThreadPoolExecutor callbacks = chainCallbacks;
      if (owner == null || callbacks == null || userClosed) {
        return;
      }
      try {
        callbacks.execute(owner::deliverPending);
      } catch (RejectedExecutionException e) {
        // the stream is closing: the chain is being dropped
      }
    }

    @Override
    public void receivePathError(Throwable error) {
      // No error callback on the async stream: the chain has logged the WARNING.
    }

    @Override
    public Executor moves() {
      chainThreads();
      chainSetup.lock();
      try {
        return Objects.requireNonNull(moves);
      } finally {
        chainSetup.unlock();
      }
    }
  }

  // --- iteration ---------------------------------------------------------------------------------

  /**
   * The delivered messages as a {@link Flow.Publisher} (Python's {@code async for}): one subscriber
   * at a time (a second one gets {@code onError(IllegalStateException)}), buffering from its
   * subscription on, honouring its {@code request(n)} demand; the messages waiting for it follow
   * the backlog limit and merge rule. After the stream ends and every message received before was
   * delivered, it gets {@code onComplete}, or {@code onError} with the terminal error. Signals run
   * on the SDK's daemon threads. Cancelling stops the buffering until the next subscription.
   *
   * @return the publisher (the same one on every call)
   */
  public Flow.Publisher<StreamMessage> messages() {
    return subscriber -> {
      publisher.subscribe(subscriber);
      dispatcher.start();
    };
  }

  /**
   * A blocking {@link Iterator} over {@link #messages()} for simple programs: it subscribes now,
   * requests one message at a time, and ends once the stream has ended and every message received
   * was returned. After a terminal error, {@code hasNext()} throws it. An interrupt while waiting
   * throws {@link CancellationException} (the interrupt flag stays set).
   *
   * @return the iterator
   */
  public Iterator<StreamMessage> blockingIterator() {
    BlockingIterator iterator = new BlockingIterator();
    messages().subscribe(iterator);
    return iterator;
  }

  /** The subscriber behind {@link #blockingIterator()}. */
  private static final class BlockingIterator
      implements Iterator<StreamMessage>, Flow.Subscriber<StreamMessage> {
    private static final Object COMPLETE = new Object();

    private final LinkedBlockingQueue<Object> signals = new LinkedBlockingQueue<>();
    private final AtomicReference<Flow.@Nullable Subscription> subscription =
        new AtomicReference<>();
    private @Nullable StreamMessage next;
    private @Nullable Object last;
    private boolean requested;

    /** A request made before {@code onSubscribe} (which arrives on an SDK thread) is sent then. */
    private final AtomicBoolean pendingRequest = new AtomicBoolean();

    @Override
    public void onSubscribe(Flow.Subscription s) {
      subscription.set(s);
      if (pendingRequest.getAndSet(false)) {
        s.request(1);
      }
    }

    @Override
    public void onNext(StreamMessage item) {
      signals.add(item);
    }

    @Override
    public void onError(Throwable throwable) {
      signals.add(throwable);
    }

    @Override
    public void onComplete() {
      signals.add(COMPLETE);
    }

    @Override
    public boolean hasNext() {
      if (next != null) {
        return true;
      }
      if (last != null) {
        return finished(last);
      }
      if (!requested) {
        requested = true;
        pendingRequest.set(true); // set first: exactly one of here and onSubscribe sends it
        Flow.Subscription s = subscription.get();
        if (s != null && pendingRequest.getAndSet(false)) {
          s.request(1);
        }
      }
      Object signal;
      try {
        signal = signals.take();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new CancellationException("interrupted while waiting for a stream message");
      }
      if (signal instanceof StreamMessage message) {
        requested = false;
        next = message;
        return true;
      }
      last = signal;
      return finished(signal);
    }

    private static boolean finished(Object signal) {
      if (signal instanceof RuntimeException runtime) {
        throw runtime;
      }
      if (signal instanceof Error error) {
        throw error;
      }
      if (signal instanceof Throwable other) {
        throw new CompletionException(other);
      }
      return false;
    }

    @Override
    public StreamMessage next() {
      if (!hasNext()) {
        throw new NoSuchElementException("the stream has ended");
      }
      StreamMessage message = Objects.requireNonNull(next);
      next = null;
      return message;
    }
  }

  // --- the engine's sink (under the engine's lock: only enqueue) ---------------------------------

  private void onEvent(StreamEvent event) {
    if (event instanceof StreamEvent.Message message) {
      if (hasMessageCallback() || publisher.active()) { // else nobody consumes it
        backlog.put(message.message(), message.wire());
      }
    } else if (event instanceof StreamEvent.StateChanged changed) {
      if (options.onStateChange != null || options.onStateChangeAsync != null) {
        runStateCallback(changed.state());
      }
    } else if (event instanceof StreamEvent.Ended) {
      dropChains(); // its chains go with it, no u
      backlog.end();
    }
  }

  private boolean hasMessageCallback() {
    return options.onMessage != null || options.onMessageAsync != null;
  }

  // --- state callbacks (§9.6) --------------------------------------------------------------------

  private void runStateCallback(StreamState state) {
    CompletableFuture<Void> task = new CompletableFuture<>();
    long id = stateTaskIds.incrementAndGet();
    stateTasks.put(id, task);
    CompletableFuture<?> unused = task.whenComplete((v, e) -> stateTasks.remove(id));
    states.execute(
        () -> {
          inStateCallback.set(true);
          try {
            Consumer<StreamState> plain = options.onStateChange;
            Function<StreamState, ? extends @Nullable CompletionStage<?>> staged =
                options.onStateChangeAsync;
            if (plain != null) {
              plain.accept(state);
              task.complete(null);
            } else if (staged != null) {
              CompletionStage<?> stage = staged.apply(state);
              if (stage == null) {
                task.complete(null);
              } else {
                // whenComplete only: a third-party stage may not support toCompletableFuture().
                CompletionStage<?> unusedStage =
                    stage.whenComplete(
                        (v, e) -> {
                          if (e != null) {
                            log.error("onStateChange callback raised: {}", errorName(unwrap(e)));
                          }
                          task.complete(null);
                        });
              }
            } else {
              task.complete(null);
            }
          } catch (Throwable e) { // user code, an Error included: logged (type only)
            log.error("onStateChange callback raised: {}", errorName(e));
            task.complete(null);
          } finally {
            inStateCallback.set(false);
          }
        });
  }

  // --- the dispatcher (§9.7) ---------------------------------------------------------------------

  private final class Delivery implements Dispatcher.Handler<Void> {

    @Override
    public void message(StreamMessage message, @Nullable Map<String, @Nullable Object> wire) {
      if (userClosed) {
        delivery.lock();
        try {
          countUndelivered(message);
        } finally {
          delivery.unlock();
        }
      } else if (hasMessageCallback()) {
        delivery.lock();
        try {
          inFlight = message;
          inFlightWire = wire;
        } finally {
          delivery.unlock();
        }
        callOnMessage(message);
      }
      delivery.lock();
      try {
        if (abandoned) {
          return; // abandon() already passed it on
        }
        inFlight = null;
        inFlightWire = null;
        publisher.offer(message, wire);
      } finally {
        delivery.unlock();
      }
    }

    @Override
    public void control(Void control) {
      // The async stream queues no control entries.
    }

    @Override
    public void finished() {
      endDelivery();
    }
  }

  /** Calls {@code onMessage}, waiting for an async one's stage; errors are logged, never raised. */
  private void callOnMessage(StreamMessage message) {
    try {
      Consumer<StreamMessage> plain = options.onMessage;
      Function<StreamMessage, ? extends @Nullable CompletionStage<?>> staged =
          options.onMessageAsync;
      if (plain != null) {
        plain.accept(message);
      } else if (staged != null) {
        CompletionStage<?> stage = staged.apply(message);
        if (stage != null) {
          // Awaited through whenComplete: a third-party stage may not support
          // toCompletableFuture().
          CompletableFuture<Void> done = new CompletableFuture<>();
          CompletionStage<?> unused =
              stage.whenComplete(
                  (v, e) -> {
                    if (e != null) {
                      done.completeExceptionally(e);
                    } else {
                      done.complete(null);
                    }
                  });
          done.get();
        }
      }
    } catch (ExecutionException e) {
      log.error("onMessage callback raised: {}", errorName(unwrap(e)));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt(); // close() gave up on this call (abandon)
    } catch (Throwable e) { // user code, an Error included: logged (type only), delivery goes on
      log.error("onMessage callback raised: {}", errorName(unwrap(e)));
    }
  }

  /** {@code close()} gave up on a dispatcher stuck in {@code onMessage}: pass the rest on. */
  private void abandon() {
    delivery.lock();
    try {
      if (abandoned) {
        return;
      }
      abandoned = true;
      log.warn("onMessage callback still running 2.0s after close(); abandoned");
      dispatcher.abandon(); // interrupted out of a wait for a stage, so its thread ends
      StreamMessage message = inFlight;
      if (message != null) {
        publisher.offer(message, inFlightWire);
        inFlight = null;
        inFlightWire = null;
      }
      for (Backlog.Item<Void> item : backlog.drain()) {
        if (item instanceof Backlog.Delivery<Void> waiting) {
          countUndelivered(waiting.message());
          publisher.offer(waiting.message(), waiting.wire());
        }
      }
    } finally {
      delivery.unlock();
    }
    endDelivery();
  }

  /** The end of delivery: the publisher ends after what it holds; one WARNING for the discarded. */
  private void endDelivery() {
    long count;
    long updates;
    delivery.lock();
    try {
      count = undelivered;
      updates = undeliveredUpdates;
      undelivered = 0;
      undeliveredUpdates = 0;
    } finally {
      delivery.unlock();
    }
    publisher.end(engine.terminalError());
    if (count > 0) {
      log.warn(
          "Stream closed with {} undelivered messages for onMessage ({} order/position updates);"
              + " they were discarded",
          count,
          updates);
    }
  }

  /** {@code message} will never reach {@code onMessage} (the stream was closed). Under delivery. */
  private void countUndelivered(StreamMessage message) {
    if (!hasMessageCallback()) {
      return;
    }
    undelivered++;
    if (message instanceof OrderUpdate || message instanceof PositionUpdate) {
      undeliveredUpdates++;
    }
  }

  // --- helpers -----------------------------------------------------------------------------------

  /** {@code source}'s outcome, delivered on an SDK thread. */
  private CompletableFuture<Void> onSdkThread(CompletableFuture<Void> source) {
    CompletableFuture<Void> out = new CompletableFuture<>();
    CompletableFuture<?> unused =
        source.whenCompleteAsync(
            (v, e) -> {
              if (e != null) {
                out.completeExceptionally(unwrap(e));
              } else {
                out.complete(null);
              }
            },
            async);
    return out;
  }

  private static Throwable unwrap(Throwable error) {
    Throwable current = error;
    while ((current instanceof CompletionException || current instanceof ExecutionException)
        && current.getCause() != null) {
      current = current.getCause();
    }
    return current;
  }

  private static String errorName(Throwable error) {
    return error.getClass().getSimpleName();
  }

  private static ThreadFactory daemon(String name) {
    return task -> {
      Thread thread = new Thread(task, name);
      thread.setDaemon(true);
      return thread;
    };
  }
}
