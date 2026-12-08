package in.tradesmartonline.sdk.testing;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.call.ClientFactories;
import in.tradesmartonline.sdk.impl.call.RateLimiter;
import in.tradesmartonline.sdk.impl.call.Sleeper;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.impl.stream.StreamEngine;
import in.tradesmartonline.sdk.impl.stream.StreamFactories;
import in.tradesmartonline.sdk.impl.testing.BrokerCleanup;
import in.tradesmartonline.sdk.impl.testing.BrokerState;
import in.tradesmartonline.sdk.impl.testing.BrokerTransport;
import in.tradesmartonline.sdk.impl.testing.Replies;
import in.tradesmartonline.sdk.impl.testing.RestRoutes;
import in.tradesmartonline.sdk.impl.testing.WsServer;
import in.tradesmartonline.sdk.stream.AsyncTradeSmartStream;
import in.tradesmartonline.sdk.stream.StreamListener;
import in.tradesmartonline.sdk.stream.TradeSmartStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.ref.Cleaner;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.jspecify.annotations.Nullable;

/**
 * An offline TradeSmart server for testing strategy code with the real SDK clients
 * (sdk-behaviour.md §16): no account, keys, network or market hours. REST is answered in memory (no
 * socket) and the streams connect to a WebSocket server on {@code 127.0.0.1} (a free port, started
 * with the first client or stream); the clients and streams it builds are real {@link TradeSmart},
 * {@link AsyncTradeSmart}, {@link TradeSmartStream} and {@link AsyncTradeSmartStream} objects,
 * already logged in. It never fills, prices or rejects by itself: the test drives every order
 * ({@link #accept}, {@link #fill}, {@link #trigger}, {@link #cancel}, {@link #reject}), pushes
 * quotes with {@link #tick}, and arms failures with {@link #failNext} and the stream drills ({@link
 * #dropStream}, {@link #refuseStreamLogin}, {@link #silenceStream}). Every order change reaches the
 * streams subscribed to orders as an {@code om}, and a fill also reaches those subscribed to
 * positions as a {@code pm}.
 *
 * <p>Close it when done ({@code try (OfflineBroker broker = new OfflineBroker()) {...}}): {@link
 * #close()} closes the streams it built, stops the stream server and deletes its private
 * script-master folder. Every client and stream it builds keeps it alive, so a helper that returns
 * only a client still works; a broker never closed is cleaned up the same way once it and
 * everything it built are unreachable. Every thread it starts is a daemon, so it never keeps the
 * JVM running.
 *
 * <p>Reads keep the production retry count with a 1 ms back-off, so a retried drill costs no real
 * time; orders are never retried; the client-side order rate limit (10 a second, 600 a minute,
 * place, modify, cancel and exit counted, waits capped at 1 s) still applies, so a test making more
 * than 600 order calls a minute builds its client with a larger {@code orderRateLimitMaxWait}.
 * Thread-safe.
 *
 * @since 2.1.0
 */
public final class OfflineBroker implements AutoCloseable {

  // Synthetic app credentials, so loginUrl() and generateSession() work against the broker.
  private static final String APP_KEY = "offline-app-key";
  private static final String SECRET_KEY = "offline-secret-key";

  /** How long the synthetic login of {@link #client()} stays valid. */
  private static final Duration LOGIN_LIFETIME = Duration.ofHours(24);

  /** The smallest back-off: retries and reconnects keep their count but never wait. */
  private static final double NO_WAIT = 0.001;

  /** Streams send a heartbeat this often (silence is detected after twice as long). */
  private static final double HEARTBEAT = 0.5;

  private static final SecureRandom RANDOM = new SecureRandom();

  /** How long {@link #close()} waits, in all, for the streams this broker built to close. */
  public static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(5);

  private static final String CLOSED = "OfflineBroker is closed; create a new one";
  private static final SdkLog LOG = SdkLog.of("tradesmart");

  private final BrokerState state;
  private final RestRoutes routes;
  private final WsServer server;
  private final Path instrumentsDir;
  private final Cleaner.Cleanable cleanup;
  private final Object lock = new Object();

  // Guarded by lock. Weak: the broker never keeps a stream alive (a stream keeps the broker).
  private boolean closed;
  private final List<WeakReference<TradeSmartStream>> streams = new ArrayList<>();
  private final List<WeakReference<AsyncTradeSmartStream>> asyncStreams = new ArrayList<>();

  /** A broker for the account {@code OFFLINE01}. */
  public OfflineBroker() {
    this("OFFLINE01");
  }

  /**
   * A broker for the account {@code clientId}.
   *
   * @param clientId the client id of the offline account
   * @throws UncheckedIOException when the private script-master folder cannot be created
   */
  public OfflineBroker(String clientId) {
    if (Objects.requireNonNull(clientId, "clientId").isEmpty()) {
      throw new IllegalArgumentException("clientId must not be empty");
    }
    this.state = new BrokerState(clientId);
    this.routes = new RestRoutes(state);
    this.server = new WsServer(state); // listens from the first client or stream
    try {
      // Offline script masters go here, never into the user's real cache folder.
      this.instrumentsDir = Files.createTempDirectory("tradesmart-offline-");
    } catch (IOException e) {
      throw new UncheckedIOException("could not create the offline script-master folder", e);
    }
    // Stops the server and deletes the folder on close(), or once this broker and every client
    // and stream it built are unreachable.
    this.cleanup = BrokerCleanup.register(this, instrumentsDir, server);
  }

  // ------------------------------------------------------------------ lifecycle

  /**
   * Closes the streams built here (waiting up to {@link #CLOSE_TIMEOUT} in all), stops the stream
   * server and deletes the private script-master folder; no client or stream is built afterwards.
   * Idempotent. A client built here keeps answering REST calls (they never leave the process), but
   * its script-master folder is gone.
   */
  @Override
  public void close() {
    List<TradeSmartStream> syncOpen = new ArrayList<>();
    List<AsyncTradeSmartStream> asyncOpen = new ArrayList<>();
    synchronized (lock) {
      if (closed) {
        return;
      }
      closed = true;
      for (WeakReference<TradeSmartStream> ref : streams) {
        TradeSmartStream stream = ref.get();
        if (stream != null) {
          syncOpen.add(stream);
        }
      }
      for (WeakReference<AsyncTradeSmartStream> ref : asyncStreams) {
        AsyncTradeSmartStream stream = ref.get();
        if (stream != null) {
          asyncOpen.add(stream);
        }
      }
      streams.clear();
      asyncStreams.clear();
    }
    long deadline = System.nanoTime() + CLOSE_TIMEOUT.toNanos();
    try {
      // Every async close starts at once, so the streams end in parallel within one timeout.
      List<CompletableFuture<Void>> closing = new ArrayList<>();
      for (AsyncTradeSmartStream stream : asyncOpen) {
        closing.add(stream.close());
      }
      for (TradeSmartStream stream : syncOpen) {
        stream.stop(left(deadline));
      }
      for (CompletableFuture<Void> future : closing) {
        await(future, deadline);
      }
    } finally {
      cleanup.clean();
    }
  }

  private static Duration left(long deadline) {
    return Duration.ofNanos(Math.max(0, deadline - System.nanoTime()));
  }

  private static void await(CompletableFuture<Void> future, long deadline) {
    try {
      future.get(left(deadline).toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt(); // the server is stopped anyway
    } catch (ExecutionException | TimeoutException e) {
      LOG.debug("OfflineBroker: an async stream did not close within the timeout");
    }
  }

  /**
   * The private script-master folder of the clients and streams built here (deleted by {@link
   * #close()}).
   *
   * @return the folder
   */
  public Path instrumentsDir() {
    return instrumentsDir;
  }

  /** {@return {@code OfflineBroker(clientId=<id>)}} */
  @Override
  public String toString() {
    return "OfflineBroker(clientId=" + clientId() + ")";
  }

  // ------------------------------------------------------------------ clients

  /**
   * A real {@link TradeSmart} wired to the broker and already logged in (a synthetic token valid
   * for 24 hours, so a test never meets the 06:00 IST expiry).
   *
   * @return the client (close it when done)
   * @throws IllegalStateException once the broker is closed
   */
  public TradeSmart client() {
    return client(ClientConfig.defaults());
  }

  /**
   * A real {@link TradeSmart} with client settings, for example {@code maxRetries(0)} to see a read
   * drill's error instead of the SDK's retry. The URLs are the broker's own and cannot be set; a
   * back-off, heartbeat or script-master folder left at its default gets the broker's value.
   *
   * @param config the settings
   * @return the client (close it when done)
   * @throws ConfigurationException when {@code config} sets one of the URLs
   * @throws IllegalStateException once the broker is closed
   */
  public TradeSmart client(ClientConfig config) {
    return client(config, RateLimiter.monotonicClock(), Sleeper.system());
  }

  /**
   * {@link #client(ClientConfig)} with its rate limiter on {@code limiterClock}, and its rate-limit
   * and retry back-off waits through {@code sleeper}: a test, not the machine's speed, decides when
   * a second has passed (tests reach it through {@code OfflineBrokerAccess}). Not API.
   */
  TradeSmart client(ClientConfig config, Clock limiterClock, Sleeper sleeper) {
    return ClientFactories.sync(state.clientId(), options(config), wiring(limiterClock, sleeper));
  }

  /**
   * A real {@link AsyncTradeSmart} wired to the broker and already logged in.
   *
   * @return the client (close it when done)
   * @throws IllegalStateException once the broker is closed
   */
  public AsyncTradeSmart asyncClient() {
    return asyncClient(ClientConfig.defaults());
  }

  /**
   * A real {@link AsyncTradeSmart} with client settings, as {@link #client(ClientConfig)}.
   *
   * @param config the settings
   * @return the client (close it when done)
   * @throws ConfigurationException when {@code config} sets one of the URLs
   * @throws IllegalStateException once the broker is closed
   */
  public AsyncTradeSmart asyncClient(ClientConfig config) {
    return ClientFactories.async(
        state.clientId(), options(config), wiring(RateLimiter.monotonicClock(), Sleeper.system()));
  }

  /**
   * A real {@link TradeSmartStream} connected to the broker's loopback stream server and already
   * logged in (call {@code start()}). {@link #close()} stops it. It keeps the broker alive. Its
   * live option chains ({@code optionChain}) read the broker's script master, so they work against
   * it with no network and no REST call.
   *
   * @param listener the callbacks
   * @return the stream (not started)
   * @throws IllegalStateException once the broker is closed
   */
  public TradeSmartStream stream(StreamListener listener) {
    Objects.requireNonNull(listener, "listener");
    TradeSmartStream stream =
        StreamFactories.sync(
            credentials(),
            config(ClientConfig.defaults()),
            listener,
            this,
            new BrokerTransport(routes, this));
    synchronized (lock) {
      if (closed) {
        throw new IllegalStateException(CLOSED);
      }
      streams.removeIf(ref -> ref.get() == null);
      streams.add(new WeakReference<>(stream));
    }
    return stream;
  }

  /**
   * A real {@link AsyncTradeSmartStream} connected to the broker's loopback stream server and
   * already logged in (call {@code connect()}). A configuration in the options follows the rules of
   * {@link #client(ClientConfig)}. {@link #close()} closes it. It keeps the broker alive. Its live
   * option chains ({@code optionChain}) read the broker's script master, so they work against it
   * with no network and no REST call.
   *
   * @param options the callbacks and, optionally, a configuration
   * @return the stream (not connected)
   * @throws ConfigurationException when the options' configuration sets one of the URLs
   * @throws IllegalStateException once the broker is closed
   */
  public AsyncTradeSmartStream asyncStream(AsyncTradeSmartStream.Options options) {
    Objects.requireNonNull(options, "options");
    ClientConfig given = options.config();
    ClientConfig config = config(given == null ? ClientConfig.defaults() : given);
    AsyncTradeSmartStream stream =
        StreamFactories.async(
            credentials(), options, config, this, new BrokerTransport(routes, this));
    synchronized (lock) {
      if (closed) {
        throw new IllegalStateException(CLOSED);
      }
      asyncStreams.removeIf(ref -> ref.get() == null);
      asyncStreams.add(new WeakReference<>(stream));
    }
    return stream;
  }

  private StreamEngine.Credentials credentials() {
    return StreamEngine.Credentials.of(state.clientId(), token());
  }

  private TradeSmart.Options options(ClientConfig config) {
    return TradeSmart.Options.builder()
        .accessToken(token())
        .appKey(APP_KEY)
        .secretKey(SECRET_KEY)
        .config(config(config))
        .build();
  }

  private ClientCore.Wiring wiring(Clock limiterClock, Sleeper sleeper) {
    return new ClientCore.Wiring(
        new BrokerTransport(routes, this),
        Clock.systemUTC(),
        limiterClock,
        sleeper,
        SdkLog.of("tradesmart.orders"),
        SdkLog.of("tradesmart.transport"),
        SdkLog.of("tradesmart"));
  }

  /**
   * The settings that point a client at the broker: its URLs, a 1 ms back-off and reconnect
   * back-off, a 0.5 s heartbeat and the private script-master folder, each unless the caller set it
   * (the URLs can never be set).
   */
  private ClientConfig config(ClientConfig given) {
    synchronized (lock) {
      if (closed) {
        throw new IllegalStateException(CLOSED);
      }
    }
    ClientConfig defaults = ClientConfig.defaults();
    Map<String, Boolean> urls = new LinkedHashMap<>();
    urls.put("base_url", given.baseUrl().equals(defaults.baseUrl()));
    urls.put("ws_url", given.wsUrl().equals(defaults.wsUrl()));
    urls.put("authorize_url", given.authorizeUrl().equals(defaults.authorizeUrl()));
    urls.put(
        "script_master_base_url",
        given.scriptMasterBaseUrl().equals(defaults.scriptMasterBaseUrl()));
    for (Map.Entry<String, Boolean> url : urls.entrySet()) {
      if (!url.getValue()) {
        throw new ConfigurationException(
            "OfflineBroker sets "
                + url.getKey()
                + " itself (it points the client at itself); remove it from the settings");
      }
    }
    ClientConfig.Builder builder =
        given.toBuilder()
            .baseUrl(RestRoutes.BASE_URL)
            .authorizeUrl(RestRoutes.AUTHORIZE_URL)
            .scriptMasterBaseUrl(RestRoutes.SCRIPT_MASTER_URL)
            .wsUrl(server.start()); // refused once closed (a close() raced this call)
    if (same(given.backoffBase(), defaults.backoffBase())) {
      builder.backoffBase(NO_WAIT);
    }
    if (same(given.backoffCap(), defaults.backoffCap())) {
      builder.backoffCap(NO_WAIT);
    }
    if (same(given.reconnectBackoffBase(), defaults.reconnectBackoffBase())) {
      builder.reconnectBackoffBase(NO_WAIT);
    }
    if (same(given.reconnectBackoffCap(), defaults.reconnectBackoffCap())) {
      builder.reconnectBackoffCap(NO_WAIT);
    }
    if (same(given.heartbeatInterval(), defaults.heartbeatInterval())) {
      builder.heartbeatInterval(HEARTBEAT);
    }
    if (given.instrumentsDir() == null) {
      builder.instrumentsDir(instrumentsDir.toString());
    }
    return builder.build();
  }

  private static boolean same(double a, double b) {
    return Double.compare(a, b) == 0;
  }

  /**
   * A synthetic login valid for 24 hours. Not the real 06:00 IST expiry: the broker cannot move the
   * clock, so that expiry would only make a test that runs across 06:00 IST fail.
   */
  private static AccessToken token() {
    byte[] bytes = new byte[16];
    RANDOM.nextBytes(bytes);
    OffsetDateTime issued = OffsetDateTime.now(Replies.IST);
    return AccessToken.of(
        "offline-token-" + HexFormat.of().formatHex(bytes), issued, issued.plus(LOGIN_LIFETIME));
  }

  // ------------------------------------------------------------------ state set by the test

  /**
   * An instrument for {@link #addInstrument(Instrument)}: the exchange, token and trading symbol,
   * and optional details. Immutable.
   */
  public static final class Instrument {

    private final String exchange;
    private final String token;
    private final String symbol;
    private final long lotSize;
    private final Object tickSize;
    private final String instrument;
    private final @Nullable LocalDate expiry;
    private final @Nullable Object strike;
    private final @Nullable String optionType;
    private final @Nullable String underlying;
    private final Map<String, Object> extra;

    private Instrument(Builder b) {
      this.exchange = b.exchange;
      this.token = b.token;
      this.symbol = b.symbol;
      this.lotSize = b.lotSize;
      this.tickSize = b.tickSize;
      this.instrument = b.instrument;
      this.expiry = b.expiry;
      this.strike = b.strike;
      this.optionType = b.optionType;
      this.underlying = b.underlying;
      this.extra = Collections.unmodifiableMap(new LinkedHashMap<>(b.extra));
    }

    /**
     * A builder for an instrument.
     *
     * @param exchange the exchange code, such as {@code NFO}
     * @param token the instrument token
     * @param symbol the trading symbol
     * @return the builder
     */
    public static Builder builder(String exchange, String token, String symbol) {
      return new Builder(exchange, token, symbol);
    }

    /** {@return the exchange code} */
    public String exchange() {
      return exchange;
    }

    /** {@return the token} */
    public String token() {
      return token;
    }

    /** {@return the trading symbol} */
    public String symbol() {
      return symbol;
    }

    @Override
    public String toString() {
      return "OfflineBroker.Instrument(" + exchange + "|" + token + ")";
    }

    /** Builds an {@link Instrument}. */
    public static final class Builder {

      private final String exchange;
      private final String token;
      private final String symbol;
      private long lotSize = 1;
      private Object tickSize = "0.05";
      private String instrument = "EQ";
      private @Nullable LocalDate expiry;
      private @Nullable Object strike;
      private @Nullable String optionType;
      private @Nullable String underlying;
      private final Map<String, Object> extra = new LinkedHashMap<>();

      private Builder(String exchange, String token, String symbol) {
        this.exchange = Objects.requireNonNull(exchange, "exchange");
        this.token = Objects.requireNonNull(token, "token");
        this.symbol = Objects.requireNonNull(symbol, "symbol");
      }

      /**
       * Sets the lot size (1 by default).
       *
       * @param value the lot size
       * @return this builder
       */
      public Builder lotSize(long value) {
        this.lotSize = value;
        return this;
      }

      /**
       * Sets the tick size ({@code 0.05} by default).
       *
       * @param value a number: text, a {@code BigDecimal}, an integer or a {@code double}
       * @return this builder
       */
      public Builder tickSize(Object value) {
        this.tickSize = Objects.requireNonNull(value, "tickSize");
        return this;
      }

      /**
       * Sets the instrument type ({@code EQ} by default; {@code OPTIDX}, {@code FUTIDX}, ...).
       *
       * @param value the type
       * @return this builder
       */
      public Builder instrument(String value) {
        this.instrument = Objects.requireNonNull(value, "instrument");
        return this;
      }

      /**
       * Sets the expiry day.
       *
       * @param value the day, or {@code null}
       * @return this builder
       */
      public Builder expiry(@Nullable LocalDate value) {
        this.expiry = value;
        return this;
      }

      /**
       * Sets the strike.
       *
       * @param value a number, or {@code null}
       * @return this builder
       */
      public Builder strike(@Nullable Object value) {
        this.strike = value;
        return this;
      }

      /**
       * Sets the option type.
       *
       * @param value {@code CE} or {@code PE}, or {@code null}
       * @return this builder
       */
      public Builder optionType(@Nullable String value) {
        this.optionType = value;
        return this;
      }

      /**
       * Sets the underlying symbol (by default the trading symbol up to its first {@code -}).
       *
       * @param value the underlying, or {@code null}
       * @return this builder
       */
      public Builder underlying(@Nullable String value) {
        this.underlying = value;
        return this;
      }

      /**
       * Sets one more wire key of the instrument, for example {@code frzqty} (the freeze quantity
       * that {@code securityInfo()} replies carry and {@code placeSlicedOrder} slices by).
       *
       * @param key the wire key
       * @param value the value (a number becomes its text)
       * @return this builder
       */
      public Builder extra(String key, Object value) {
        extra.put(Objects.requireNonNull(key, "key"), Objects.requireNonNull(value, "value"));
        return this;
      }

      /**
       * Builds the instrument; nothing is validated here ({@code addInstrument} does).
       *
       * @return the instrument
       */
      public Instrument build() {
        return new Instrument(this);
      }
    }
  }

  /**
   * Adds an instrument, served by search, the option chain, quotes, security info and the script
   * master.
   *
   * @param instrument the instrument
   * @throws IllegalArgumentException when its tick size or strike is not a number
   */
  public void addInstrument(Instrument instrument) {
    Map<String, @Nullable Object> row =
        Replies.instrumentRow(
            instrument.exchange,
            instrument.token,
            instrument.symbol,
            instrument.lotSize,
            instrument.tickSize,
            instrument.instrument,
            instrument.expiry,
            instrument.strike,
            instrument.optionType,
            instrument.underlying,
            instrument.extra);
    state.addInstrument(instrument.exchange, instrument.token, row);
    forgetScriptMaster(instrument.exchange);
  }

  /**
   * Adds an equity instrument (lot size 1, tick size 0.05).
   *
   * @param exchange the exchange code
   * @param token the token
   * @param symbol the trading symbol
   */
  public void addInstrument(String exchange, String token, String symbol) {
    addInstrument(Instrument.builder(exchange, token, symbol).build());
  }

  /**
   * Deletes the exchange's cached script master, so the next read gets the new list (the SDK reuses
   * a file written since the last daily refresh without asking the server).
   */
  private void forgetScriptMaster(String exchange) {
    if (Exchange.values().stream().noneMatch(e -> e.wire().equals(exchange))) {
      return; // no script master is served for an unknown exchange
    }
    Path cached = instrumentsDir.resolve(exchange + "_symbols.txt");
    try {
      Files.deleteIfExists(cached);
      Files.deleteIfExists(cached.resolveSibling(cached.getFileName() + ".checked"));
    } catch (IOException e) {
      throw new UncheckedIOException("could not refresh the offline script master", e);
    }
  }

  /**
   * Sets quote fields: friendly names ({@code lastPrice}, {@code open}, {@code high}, {@code low},
   * {@code close}, {@code volume}, {@code oi}, {@code changePercent}, {@code bid}, {@code ask},
   * {@code bidQty}, {@code askQty}) or the API's wire keys. Unset quote fields are {@code 0}.
   *
   * @param exchange the exchange code
   * @param token the token
   * @param fields the fields
   * @throws IllegalArgumentException at once for an unknown field or a non-numeric value
   */
  public void setQuote(String exchange, String token, Map<String, ?> fields) {
    state.setQuote(exchange, token, fields);
  }

  /**
   * Sets the candles served by {@code historicalData} and {@code dailyHistory}: each a map of
   * friendly names ({@code open}, {@code high}, {@code low}, {@code close}, {@code volume}, {@code
   * oi}, {@code vwap}) or wire keys, and {@code time} (an {@code Instant}, {@code OffsetDateTime}
   * or {@code ZonedDateTime}, a {@code LocalDate} for a daily candle, or text).
   *
   * @param exchange the exchange code
   * @param token the token
   * @param candles the candles
   * @throws IllegalArgumentException at once for an unknown field, a non-numeric value or an
   *     unsupported time
   */
  public void setCandles(String exchange, String token, List<? extends Map<String, ?>> candles) {
    state.setCandles(exchange, token, candles);
  }

  /**
   * Sets {@code Limits} fields (wire keys, for example {@code cash}).
   *
   * @param wire the fields
   */
  public void setFunds(Map<String, ?> wire) {
    state.setFunds(wire);
  }

  /**
   * Sets the {@code Holdings} records (wire keys).
   *
   * @param rows the records
   */
  public void setHoldings(List<? extends Map<String, ?>> rows) {
    state.setHoldings(rows);
  }

  /**
   * Sets the starting positions (wire keys; at least {@code exch}, {@code tsym}, {@code prd}, the
   * product as a code or a name such as {@code MIS}); a row with only {@code netqty} and {@code
   * netavgprc} is carried forward.
   *
   * @param rows the positions
   * @throws IllegalArgumentException for an unknown product or a bad number
   */
  public void setPositions(List<? extends Map<String, ?>> rows) {
    state.setPositions(rows);
  }

  /**
   * Sets {@code UserDetails} fields (wire keys).
   *
   * @param wire the fields
   */
  public void setUser(Map<String, ?> wire) {
    state.setUser(wire);
  }

  /**
   * Answers {@code endpoint} with this body from now on (for endpoints the broker does not model;
   * it also replaces a modelled one).
   *
   * @param endpoint the endpoint, such as {@code GetOrderMargin}
   * @param body a {@code Map} or {@code List} of text, numbers, booleans, maps and lists
   */
  public void setReply(String endpoint, Object body) {
    state.setReply(endpoint, body);
  }

  // ------------------------------------------------------------------ orders, driven by the test

  /**
   * {@code PENDING} to {@code OPEN} ({@code TRIGGER_PENDING} for a stop order).
   *
   * @param orderId the order id
   * @throws IllegalArgumentException for an unknown order
   * @throws IllegalStateException when the order is not {@code PENDING}
   */
  public void accept(String orderId) {
    state.accept(orderId);
    state.drain();
  }

  /**
   * Rejects an open order with {@code message} as the reason.
   *
   * @param orderId the order id
   * @param message the reason
   * @throws IllegalArgumentException for an unknown order
   * @throws IllegalStateException when the order is not open
   */
  public void reject(String orderId, String message) {
    state.reject(orderId, message);
    state.drain();
  }

  /**
   * Fills all that is open at {@code price}.
   *
   * @param orderId the order id
   * @param price the price: text, a {@code BigDecimal}, an integer or a {@code double}
   * @throws IllegalArgumentException for an unknown order or a price that is not a number
   * @throws IllegalStateException when the order is not {@code OPEN} or {@code TRIGGER_PENDING}
   */
  public void fill(String orderId, Object price) {
    state.fill(orderId, price, null);
    state.drain();
  }

  /**
   * Fills {@code quantity} at {@code price}; partial fills accumulate and the order is {@code
   * COMPLETE} once filled. A fill adds a trade-book row and updates the position.
   *
   * @param orderId the order id
   * @param price the price: text, a {@code BigDecimal}, an integer or a {@code double}
   * @param quantity 1 to the open quantity
   * @throws IllegalArgumentException for an unknown order, a bad quantity or a bad price
   * @throws IllegalStateException when the order is not {@code OPEN} or {@code TRIGGER_PENDING}
   */
  public void fill(String orderId, Object price, int quantity) {
    state.fill(orderId, price, (long) quantity);
    state.drain();
  }

  /**
   * Cancels an open order, as the exchange would.
   *
   * @param orderId the order id
   * @throws IllegalArgumentException for an unknown order
   * @throws IllegalStateException when the order is not open
   */
  public void cancel(String orderId) {
    state.cancel(orderId);
    state.drain();
  }

  /**
   * {@code TRIGGER_PENDING} to {@code OPEN}.
   *
   * @param orderId the order id
   * @throws IllegalArgumentException for an unknown order
   * @throws IllegalStateException when the order is not {@code TRIGGER_PENDING}
   */
  public void trigger(String orderId) {
    state.trigger(orderId);
    state.drain();
  }

  /**
   * Fires a pending GTT: its order is placed as {@link #defaultPlace()} says (with {@code
   * add_ord_id} = the alert id) and the GTT moves to {@code triggeredGtts()}. A GTT never fires by
   * itself.
   *
   * @param alertId the alert id
   * @return the new order id
   * @throws IllegalArgumentException when no GTT with that id is pending
   * @throws IllegalStateException for an OCO alert: OCO alerts are never triggered by the offline
   *     broker (no fired OCO has been observed)
   */
  public String triggerGtt(String alertId) {
    String orderId = state.triggerGtt(alertId);
    state.drain();
    return orderId;
  }

  // ------------------------------------------------------------------ the stream

  /**
   * Updates the quote, as {@link #setQuote}, and pushes the change as a touchline ({@code tf}) and
   * a depth ({@code df}) update to the streams subscribed to the instrument.
   *
   * @param exchange the exchange code
   * @param token the token
   * @param fields the changed fields (the names {@link #setQuote} takes)
   * @throws IllegalArgumentException at once for an unknown field or a non-numeric value
   */
  public void tick(String exchange, String token, Map<String, ?> fields) {
    state.tick(exchange, token, fields);
    state.drain();
  }

  /** Cuts every stream connection at once; the real streams reconnect and resubscribe. */
  public void dropStream() {
    server.dropAll();
  }

  /**
   * Answers the next stream login with {@code s="Not_Ok"} (the stream fails with an {@code
   * AuthenticationException}); later logins are accepted.
   */
  public void refuseStreamLogin() {
    server.refuseNextLogin();
  }

  /** Stops answering stream heartbeats, so the streams' silence detection fires. */
  public void silenceStream() {
    server.silence(true);
  }

  /** Answers stream heartbeats again. */
  public void resumeStream() {
    server.silence(false);
  }

  /**
   * Arms {@code drill} for the next call of {@code endpoint}; drills armed for one endpoint fire in
   * the order they were armed.
   *
   * @param endpoint the endpoint, such as {@code PlaceOrder}
   * @param drill the drill, from {@link Drills}
   */
  public void failNext(String endpoint, Drill drill) {
    state.failNext(endpoint, drill);
  }

  // ------------------------------------------------------------------ read access and settings

  /** {@return the orders the strategy sent, oldest first: an unmodifiable list of live orders} */
  public List<OfflineOrder> orders() {
    return state.orders();
  }

  /** {@return every REST call received, oldest first (secrets masked); unmodifiable} */
  public List<OfflineRequest> requests() {
    return state.requests();
  }

  /** {@return the client id of the offline account} */
  public String clientId() {
    return state.clientId();
  }

  /**
   * {@return how a new order is booked: {@code open} (default), {@code pending} or {@code reject}}
   */
  public String defaultPlace() {
    return state.defaultPlace();
  }

  /**
   * Sets how a new order is booked: {@code open} ({@code OPEN}, or {@code TRIGGER_PENDING} for a
   * stop order), {@code pending} ({@code PENDING} until {@link #accept}) or {@code reject} ({@code
   * REJECTED} with {@link #defaultRejectMessage()}).
   *
   * @param mode the mode
   * @throws IllegalArgumentException for another mode
   */
  public void defaultPlace(String mode) {
    state.defaultPlace(mode);
  }

  /** {@return the reason given to orders rejected by the {@code reject} mode} */
  public String defaultRejectMessage() {
    return state.defaultRejectMessage();
  }

  /**
   * Sets the reason given to orders rejected by the {@code reject} mode.
   *
   * @param message the reason
   */
  public void defaultRejectMessage(String message) {
    state.defaultRejectMessage(message);
  }

  /** The state behind this broker (the stream server's seam; tests reach it). */
  BrokerState state() {
    return state;
  }
}
