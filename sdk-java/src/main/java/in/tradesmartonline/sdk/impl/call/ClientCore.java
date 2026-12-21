package in.tradesmartonline.sdk.impl.call;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.Secret;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.errors.APIException;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.impl.auth.AuthorizeUrl;
import in.tradesmartonline.sdk.impl.auth.Checksum;
import in.tradesmartonline.sdk.impl.auth.EnvResolver;
import in.tradesmartonline.sdk.impl.auth.Environments;
import in.tradesmartonline.sdk.impl.auth.Expiry;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.impl.auth.ResolvedCredentials;
import in.tradesmartonline.sdk.impl.auth.TokenFile;
import in.tradesmartonline.sdk.impl.auth.TokenText;
import in.tradesmartonline.sdk.impl.instruments.ScriptMaster;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.impl.log.ServerText;
import in.tradesmartonline.sdk.impl.models.ParseContext;
import in.tradesmartonline.sdk.impl.transport.JdkTransport;
import in.tradesmartonline.sdk.impl.transport.Transport;
import in.tradesmartonline.sdk.impl.types.UnknownShapes;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import in.tradesmartonline.sdk.impl.wire.PriceText;
import in.tradesmartonline.sdk.impl.wire.RequestNames;
import in.tradesmartonline.sdk.params.RequestParams;
import in.tradesmartonline.sdk.stream.StreamState;
import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;

/**
 * The state and rules shared by {@code TradeSmart} and {@code AsyncTradeSmart} (sdk-behaviour.md
 * §2.2, §2.5, §6.1-6.4): the client id, configuration and credentials, the token rules, the closed
 * flag, the {@code request()} and {@code GenAcsTok} call specs, and the {@link CallEngine}. Not
 * API.
 *
 * <p>An async core owns a pool of daemon threads {@code tradesmart-async-N} on which its futures
 * complete, and a timer (one daemon thread {@code tradesmart-timer-N}, from its first wait) on
 * which its calls wait without holding a thread; {@link #close()} shuts both down (and waits for
 * the pool, unless called from one of its threads). Nothing here holds a lock across network I/O.
 */
public final class ClientCore implements AutoCloseable {

  /**
   * What a core is wired to; tests replace the transport, the clocks, the sleeper and the loggers.
   *
   * @param transport the transport, or {@code null} for a {@link JdkTransport} over the client's
   *     own (or the injected) {@code HttpClient}
   * @param wallClock the clock token expiry is checked against
   * @param limiterClock the rate limiter's clock
   * @param sleeper how the blocking client's rate-limit wait and retry back-off wait
   * @param ordersLog {@code tradesmart.orders}
   * @param transportLog {@code tradesmart.transport}
   * @param rootLog {@code tradesmart}
   * @param instrumentsLog {@code tradesmart.instruments}
   * @param timer the async client's timers (its rate-limit waits and retry back-offs; its time must
   *     agree with {@code limiterClock}), owned by the caller; {@code null} for the core's own real
   *     one ({@link Scheduler#system}, one daemon thread {@code tradesmart-timer-N}, started at the
   *     first wait and shut down by {@link ClientCore#close()})
   */
  public record Wiring(
      @Nullable Transport transport,
      Clock wallClock,
      Clock limiterClock,
      Sleeper sleeper,
      SdkLog ordersLog,
      SdkLog transportLog,
      SdkLog rootLog,
      SdkLog instrumentsLog,
      @Nullable Scheduler timer) {

    /**
     * A wiring with the core's own real timer.
     *
     * @param transport the transport, or {@code null} for the JDK transport
     * @param wallClock the clock token expiry is checked against
     * @param limiterClock the rate limiter's clock
     * @param sleeper how the blocking client's rate-limit wait and retry back-off wait
     * @param ordersLog {@code tradesmart.orders}
     * @param transportLog {@code tradesmart.transport}
     * @param rootLog {@code tradesmart}
     * @param instrumentsLog {@code tradesmart.instruments}
     */
    public Wiring(
        @Nullable Transport transport,
        Clock wallClock,
        Clock limiterClock,
        Sleeper sleeper,
        SdkLog ordersLog,
        SdkLog transportLog,
        SdkLog rootLog,
        SdkLog instrumentsLog) {
      this(
          transport,
          wallClock,
          limiterClock,
          sleeper,
          ordersLog,
          transportLog,
          rootLog,
          instrumentsLog,
          null);
    }

    /**
     * This wiring with another async timer.
     *
     * @param value the timer, or {@code null} for the core's own real one
     * @return the wiring
     */
    public Wiring withTimer(@Nullable Scheduler value) {
      return new Wiring(
          transport,
          wallClock,
          limiterClock,
          sleeper,
          ordersLog,
          transportLog,
          rootLog,
          instrumentsLog,
          value);
    }

    /**
     * A wiring with the SDK's own {@code tradesmart.instruments} logger.
     *
     * @param transport the transport, or {@code null} for the JDK transport
     * @param wallClock the clock token expiry is checked against
     * @param limiterClock the rate limiter's clock
     * @param sleeper how the blocking client's rate-limit wait and retry back-off wait
     * @param ordersLog {@code tradesmart.orders}
     * @param transportLog {@code tradesmart.transport}
     * @param rootLog {@code tradesmart}
     */
    public Wiring(
        @Nullable Transport transport,
        Clock wallClock,
        Clock limiterClock,
        Sleeper sleeper,
        SdkLog ordersLog,
        SdkLog transportLog,
        SdkLog rootLog) {
      this(
          transport,
          wallClock,
          limiterClock,
          sleeper,
          ordersLog,
          transportLog,
          rootLog,
          SdkLog.of("tradesmart.instruments"));
    }

    /**
     * The production wiring: the JDK transport, the system clock, a monotonic limiter clock, real
     * sleeping and the SDK's loggers.
     *
     * @return the wiring
     */
    public static Wiring defaults() {
      return new Wiring(
          null,
          Clock.systemUTC(),
          RateLimiter.monotonicClock(),
          Sleeper.system(),
          SdkLog.of("tradesmart.orders"),
          SdkLog.of("tradesmart.transport"),
          SdkLog.of("tradesmart"));
    }
  }

  private static final String GEN_ACS_TOK = "GenAcsTok";

  /** The deepest nesting of maps and lists in a {@code request()} value (as Python's). */
  private static final int MAX_WIRE_DEPTH = 100;

  /** The package of the generated wire enums. */
  private static final String ENUMS_PACKAGE = Exchange.class.getPackageName();

  /** How long {@link #close()} waits for the async threads to end. */
  private static final long CLOSE_WAIT_MILLIS = 5_000;

  private static final AtomicInteger ASYNC_THREADS = new AtomicInteger();

  private static final AtomicInteger TIMER_THREADS = new AtomicInteger();

  private final String clientId;
  private final ClientConfig config;
  private final @Nullable String appKey;
  private final @Nullable String secretKey;
  private final Clock wallClock;
  private final SdkLog rootLog;
  private final Transport transport;
  private final @Nullable ExecutorService asyncPool;

  /** The async client's timer (its waits), or {@code null} for a blocking client. */
  private final @Nullable Scheduler timer;

  /** Whether {@link #close()} shuts {@link #timer} down (the core made it). */
  private final boolean ownsTimer;

  private final CallEngine engine;
  private final ScriptMaster scriptMaster;
  private final AtomicBoolean closed = new AtomicBoolean();

  /** A {@code String} (stripped, sendable, not blank) or an {@link AccessToken}; or none. */
  private volatile @Nullable Object token;

  /**
   * The error the first authenticated call of a token-less {@code fromEnv} core raises (never
   * secret).
   */
  private volatile @Nullable String missingTokenError;

  /**
   * Creates a core: checks the client id and the token (sdk-behaviour.md §2.2, §6.3), then builds
   * the transport and, for an async client, the thread pool.
   *
   * @param clientId the client id (non-empty)
   * @param accessToken a {@code String} or an {@link AccessToken}, or {@code null} for none
   * @param appKey the App Key, or {@code null}
   * @param secretKey the Secret Key, or {@code null}
   * @param config the configuration, or {@code null} for the defaults
   * @param httpClient a caller-built HTTP client (used as is, never closed), or {@code null}
   * @param async whether this is an async client's core
   * @param wiring what the core is wired to
   * @throws ConfigurationException for an empty client id, a token that cannot be sent, or an
   *     injected HTTP client that follows redirects
   */
  public ClientCore(
      @Nullable String clientId,
      @Nullable Object accessToken,
      @Nullable String appKey,
      @Nullable String secretKey,
      @Nullable ClientConfig config,
      @Nullable HttpClient httpClient,
      boolean async,
      Wiring wiring) {
    if (clientId == null || clientId.isEmpty()) {
      throw new ConfigurationException("client_id must not be empty");
    }
    this.clientId = clientId;
    this.config = Environments.resolve(config != null ? config : ClientConfig.defaults(), false);
    this.token = cleanToken(accessToken);
    this.appKey = appKey;
    this.secretKey = secretKey;
    this.wallClock = wiring.wallClock();
    this.rootLog = wiring.rootLog();
    Transport given = wiring.transport();
    this.transport = given != null ? given : new JdkTransport(this.config, httpClient);
    this.asyncPool = async ? Executors.newCachedThreadPool(this::newAsyncThread) : null;
    Scheduler givenTimer = wiring.timer();
    this.ownsTimer = async && givenTimer == null;
    this.timer =
        !async
            ? null
            : givenTimer != null
                ? givenTimer
                : Scheduler.system("tradesmart-timer-" + TIMER_THREADS.incrementAndGet());
    this.engine =
        new CallEngine(
            this,
            transport,
            new RateLimiter(this.config, wiring.limiterClock(), wiring.sleeper()),
            new RetryPolicy(this.config),
            wiring.sleeper(),
            timer,
            new OutcomeLog(wiring.ordersLog()),
            wiring.transportLog());
    this.scriptMaster =
        new ScriptMaster(
            this.config,
            ScriptMaster.transports(given, this.config, httpClient),
            wiring.wallClock(),
            wiring.instrumentsLog(),
            this.config.environment(),
            Platform.current(),
            this::ensureOpen);
    Environments.announce(this.config, wiring.rootLog());
  }

  /**
   * A core built from the environment and the saved login (sdk-behaviour.md §6.4). Without a usable
   * token but with an App Key the core is built, and its first authenticated call names the reason.
   *
   * @param config the configuration ({@code environment()} is read)
   * @param async whether this is an async client's core
   * @param wiring what the core is wired to
   * @return the core
   * @throws ConfigurationException without a usable token and without an App Key (and the other
   *     cases of {@link EnvResolver#resolve})
   */
  public static ClientCore fromEnv(ClientConfig config, boolean async, Wiring wiring) {
    ClientConfig resolvedConfig = Environments.resolve(config, true);
    ResolvedCredentials resolved =
        EnvResolver.resolve(
            resolvedConfig.environment(),
            Platform.current(),
            Path.of("").toAbsolutePath(),
            wiring.wallClock(),
            EnvResolver.Kind.CLIENT,
            Environments.effective(resolvedConfig),
            Environments.source(config),
            resolvedConfig.checkTokenExpiry());
    Secret envToken = resolved.envToken();
    Secret appKey = resolved.appKey();
    Secret secretKey = resolved.secretKey();
    ClientCore core =
        new ClientCore(
            resolved.clientId(),
            envToken != null ? envToken.reveal() : resolved.savedToken(),
            appKey == null ? null : appKey.reveal(),
            secretKey == null ? null : secretKey.reveal(),
            resolvedConfig,
            null,
            async,
            wiring);
    core.missingTokenError = resolved.missingTokenError();
    return core;
  }

  // ------------------------------------------------------------------ state

  /** {@return the client id} */
  public String clientId() {
    return clientId;
  }

  /** {@return the configuration} */
  public ClientConfig config() {
    return config;
  }

  /** {@return the effective environment (§6.8); never {@code null}} */
  public ApiEnvironment apiEnvironment() {
    return Environments.effective(config);
  }

  /** {@return the {@code tradesmart} logger} */
  public SdkLog rootLog() {
    return rootLog;
  }

  /** {@return the call engine every client method uses} */
  public CallEngine engine() {
    return engine;
  }

  /** {@return the wall clock: token expiry, and "now" of the derived reads (§10.7, §11.3-11.4)} */
  public Clock wallClock() {
    return wallClock;
  }

  /** {@return the script master (§8): downloads, parsing and the row cache of §8.4} */
  public ScriptMaster scriptMaster() {
    return scriptMaster;
  }

  /**
   * Whether calls are refused as closed (§2.2): {@link #close()} was called, or the transport is
   * closed (the caller closed its injected HTTP client, as Python's {@code is_closed} check).
   *
   * @return true once closed
   */
  public boolean isClosed() {
    return closed.get() || transport.isClosed();
  }

  /**
   * Refuses every call once closed (§2.2); nothing is sent.
   *
   * @throws ConfigurationException {@code "client is closed; create a new client"}
   */
  public void ensureOpen() {
    if (isClosed()) {
      throw new ConfigurationException(JdkTransport.CLOSED_MESSAGE);
    }
  }

  /** {@return the token set as an {@link AccessToken}, or {@code null} (none, or set as text)} */
  public @Nullable AccessToken accessToken() {
    return token instanceof AccessToken t ? t : null;
  }

  /**
   * Replaces the token, with the constructor's checks (§6.3); on failure the old token stays.
   *
   * @param newToken a {@code String} (stripped; blank means none) or an {@link AccessToken}, or
   *     {@code null} for none
   * @throws ConfigurationException for a token that cannot be sent
   */
  public void setAccessToken(@Nullable Object newToken) {
    this.token = cleanToken(newToken);
  }

  /**
   * A token as set (§6.3): text is stripped (Python's {@code str.strip()}) and a blank one is no
   * token; the text must then be visible ASCII. The value is never shown.
   */
  private static @Nullable Object cleanToken(@Nullable Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof AccessToken accessToken) {
      TokenText.requireSendable(accessToken.accessToken().reveal());
      return accessToken;
    }
    if (value instanceof String text) {
      String stripped = Whitespace.strip(text);
      if (stripped.isEmpty()) {
        return null;
      }
      TokenText.requireSendable(stripped);
      return stripped;
    }
    throw new ConfigurationException("access_token must be a String or an AccessToken");
  }

  /**
   * The bearer token text for an authenticated call (§6.3).
   *
   * @return the token text
   * @throws AuthenticationException with no token (with {@code fromEnv}'s reason when known), or an
   *     expired {@link AccessToken} while {@code check_token_expiry} is on; nothing is sent
   */
  public String bearer() {
    Object current = token;
    if (current == null) {
      String delayed = missingTokenError;
      throw authentication(
          delayed != null
              ? delayed
              : "No access token set; call generateSession() or setAccessToken(), or "
                  + Environments.loginHint(apiEnvironment())
                  + " and build the client with "
                  + (apiEnvironment() == ApiEnvironment.SANDBOX
                      ? "fromEnv() and apiEnvironment(SANDBOX) (or TRADESMART_ENVIRONMENT=sandbox)"
                      : "fromEnv()"));
    }
    if (current instanceof AccessToken accessToken) {
      if (config.checkTokenExpiry() && accessToken.isExpired(wallClock)) {
        throw authentication(
            "Access token expired at "
                + TokenFile.formatTimestamp(accessToken.expiresAt())
                + " (tokens are valid until 06:00 IST); log in again: "
                + Environments.loginHint(apiEnvironment()));
      }
      return accessToken.accessToken().reveal();
    }
    return (String) current;
  }

  private static AuthenticationException authentication(String message) {
    return new AuthenticationException(message, "", null, null, null, null);
  }

  // ------------------------------------------------------------------ login (§6.1-6.3)

  /**
   * The authorize URL to open in a browser (§6.1).
   *
   * @return the URL
   * @throws ConfigurationException without an App Key
   */
  public String loginUrl() {
    if (appKey == null || appKey.isEmpty()) {
      throw new ConfigurationException("app_key is required to build the authorize URL");
    }
    return AuthorizeUrl.build(config, appKey);
  }

  /**
   * Exchanges a single-use authorisation code for a token on the blocking path ({@code
   * TradeSmart.generateSession} and the login command): {@code GenAcsTok} sent at most once, never
   * retried; a failure mapped by {@link #sessionFailure(Throwable)}. The token is stored on this
   * core.
   *
   * @param code the single-use authorisation code
   * @return the token
   * @throws ConfigurationException without both keys or with an empty code (nothing is sent)
   * @throws in.tradesmartonline.sdk.errors.AuthenticationException when the server refused the
   *     code, or the outcome is unknown or the reply unreadable (the code is spent)
   */
  public AccessToken generateSession(@Nullable String code) {
    CallSpec<AccessToken> spec = sessionSpec(code);
    try {
      return engine.call(spec);
    } catch (RuntimeException e) {
      Throwable mapped = sessionFailure(e);
      throw mapped instanceof RuntimeException r ? r : e;
    }
  }

  /**
   * {@link #sessionError(Throwable, String)} with this core's environment note (§4.2): a refusal
   * the server sent names the client's environment and REST host.
   *
   * @param error what the call failed with
   * @return the exception to throw (or the async future's failure)
   */
  public Throwable sessionFailure(Throwable error) {
    return sessionError(error, Environments.authNote(config, false));
  }

  /**
   * The {@code GenAcsTok} call exchanging {@code code} (§6.1, §6.3): {@code code} and {@code
   * checksum}, no {@code Authorization} header, never retried. Its success stores the token on this
   * core.
   *
   * @param code the single-use authorisation code
   * @return the call
   * @throws ConfigurationException without both keys, or for an empty code; nothing is sent
   */
  public CallSpec<AccessToken> sessionSpec(@Nullable String code) {
    if (appKey == null || appKey.isEmpty() || secretKey == null || secretKey.isEmpty()) {
      throw new ConfigurationException(
          "app_key and secret_key are required to generate an access token");
    }
    String checksum = Checksum.compute(appKey, secretKey, code); // refuses an empty code
    Map<String, String> payload = new LinkedHashMap<>();
    payload.put("code", Objects.requireNonNull(code));
    payload.put("checksum", checksum);
    return CallSpec.builder(GEN_ACS_TOK, payload, this::storeSession)
        .stateChanging(true)
        .authenticated(false)
        .build();
  }

  private AccessToken storeSession(Classifier.Classified result) {
    if (!(result instanceof Classifier.Ok ok) || !(ok.body() instanceof Map<?, ?> body)) {
      throw new ResponseParseException(
          "Could not parse " + GEN_ACS_TOK + " response (expected a JSON object)",
          GEN_ACS_TOK,
          null,
          "");
    }
    AccessToken accessToken =
        AccessToken.fromResponse(body, OffsetDateTime.ofInstant(wallClock.instant(), Expiry.IST));
    setAccessToken(accessToken);
    return accessToken;
  }

  /**
   * A failed {@code GenAcsTok} as §6.3 says. An {@link AuthenticationException} stays (a refusal
   * the server sent already ends with the environment note); any other {@link APIException} becomes
   * {@code AuthenticationException("GenAcsTok failed: <emsg><note>")}; an unknown outcome or an
   * unparseable success means the single-use code is spent; provably-unsent failures (connect
   * errors) and everything else keep their types. Nothing is chained.
   *
   * @param error what the call failed with
   * @param note the client's environment note (§4.2), with its leading space
   * @return the exception to throw (or the async future's failure)
   */
  public static Throwable sessionError(Throwable error, String note) {
    if (error instanceof AuthenticationException) {
      return error;
    }
    if (error instanceof APIException api) {
      String emsg = api.emsg();
      return new AuthenticationException(
          (emsg != null && !Whitespace.isBlank(emsg)
                  ? GEN_ACS_TOK
                      + " failed: "
                      + ServerText.redactAndClean(emsg, ServerText.MESSAGE_LIMIT)
                  : GEN_ACS_TOK + " failed (no error message from the server)")
              + note,
          api.endpoint(),
          api.httpStatus(),
          emsg,
          api.requestTime(),
          api.raw());
    }
    if (error instanceof OrderStatusUnknownException unknown) {
      return new AuthenticationException(
          GEN_ACS_TOK + " outcome unknown: the authorisation code is single-use; restart the login",
          GEN_ACS_TOK,
          unknown.httpStatus(),
          null,
          null,
          null);
    }
    if (error instanceof ResponseParseException) {
      return new AuthenticationException(
          GEN_ACS_TOK
              + " response could not be parsed; the authorisation code is single-use; restart"
              + " the login",
          GEN_ACS_TOK,
          null,
          null,
          null,
          null);
    }
    return error;
  }

  // ------------------------------------------------------------------ request() (§2.5)

  /**
   * The {@code request()} call (§2.5): the name trimmed and canonicalised, {@code uid} appended
   * when absent, the values as wire text, always authenticated, never the empty signal, the parsed
   * body returned (JSON numbers as exact {@code BigDecimal}s, unmodifiable maps and lists).
   *
   * @param endpoint the endpoint name
   * @param payload wire keys to values: {@code String}, {@code BigDecimal}, {@code Long}, {@code
   *     Integer}, {@code Boolean}, or a {@code Map}/{@code List} of them at any depth
   * @param params the options; {@code stateChanging} is required
   * @return the call
   * @throws IllegalArgumentException for a missing argument or {@code stateChanging}, a {@code
   *     null} key, a {@code null} value at any depth, or a value of another type (a programming
   *     error; nothing is sent)
   * @throws ConfigurationException for a name that is not ASCII letters only
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException for a {@code BigDecimal}
   *     whose exponent is beyond ±1000 (it is never expanded)
   */
  public CallSpec<Object> requestSpec(
      @Nullable String endpoint, @Nullable Map<String, ?> payload, @Nullable RequestParams params) {
    if (params == null) {
      throw new IllegalArgumentException(
          "params must not be null; use RequestParams.builder().stateChanging(...).build()");
    }
    Boolean stateChanging = params.stateChanging();
    if (stateChanging == null) {
      throw new IllegalArgumentException(
          "RequestParams.stateChanging is required: set it to true or false");
    }
    if (endpoint == null) {
      throw new IllegalArgumentException("endpoint must not be null");
    }
    if (payload == null) {
      throw new IllegalArgumentException("payload must not be null");
    }
    RequestNames.CanonicalName name = RequestNames.canonical(endpoint);
    Map<String, Object> wire = new LinkedHashMap<>();
    for (Map.Entry<String, ?> entry : payload.entrySet()) {
      String key = entry.getKey();
      if (key == null) {
        throw new IllegalArgumentException("request() payload keys must not be null");
      }
      wire.put(key, wireValue(key, entry.getValue(), 0));
    }
    wire.putIfAbsent("uid", clientId);
    String canonical = name.endpoint();
    return CallSpec.builder(canonical, wire, ClientCore::requestBody)
        .stateChanging(stateChanging)
        .expect(params.expect())
        .rateGroup(name.rateGroup())
        .ackId(result -> requestAckId(canonical, result))
        .build();
  }

  /**
   * A {@code request()} value in its wire form (§2.5, §3.2, §7.3): a {@code String} as it is, a
   * {@code Boolean} as {@code Yes}/{@code No}, a {@code Long}/{@code Integer} as its digits, a
   * {@code BigDecimal} as plain text (an exponent beyond ±1000 is a {@code
   * RequestValidationException} on {@code key}, never expanded), and a {@code Map} (string keys) or
   * {@code List} of such values, at any depth, as an unmodifiable copy in its own order (the OCO
   * bodies, §2.9). A {@code null} at any depth, a {@code double}/{@code float} (no exact wire
   * form), another type, or nesting deeper than {@value #MAX_WIRE_DEPTH} (a cycle) is a programming
   * error: {@code IllegalArgumentException} naming only the top-level {@code key} (a nested path or
   * value could carry a secret), and nothing is sent.
   */
  private static Object wireValue(String key, @Nullable Object value, int depth) {
    if (value instanceof String text) {
      return text;
    }
    if (value instanceof Boolean flag) {
      return flag ? "Yes" : "No";
    }
    if (value instanceof Long || value instanceof Integer) {
      return value.toString();
    }
    if (value instanceof BigDecimal decimal) {
      return PriceText.of(decimal, key);
    }
    if (value != null && isSdkEnum(value)) {
      return value.toString(); // its wire code (§7.3: enums print as their wire value)
    }
    if ((value instanceof Map<?, ?> || value instanceof List<?>) && depth > MAX_WIRE_DEPTH) {
      throw refusedValue(key, "nested too deeply (or cyclic)");
    }
    if (value instanceof Map<?, ?> map) {
      Map<String, Object> out = new LinkedHashMap<>();
      for (Map.Entry<?, ?> entry : map.entrySet()) {
        if (!(entry.getKey() instanceof String name)) {
          throw refusedValue(key, "a nested map has a key that is not a String");
        }
        out.put(name, wireValue(key, entry.getValue(), depth + 1));
      }
      return Collections.unmodifiableMap(out);
    }
    if (value instanceof List<?> list) {
      List<Object> out = new ArrayList<>(list.size());
      for (Object item : list) {
        out.add(wireValue(key, item, depth + 1));
      }
      return Collections.unmodifiableList(out);
    }
    throw refusedValue(
        key,
        value == null
            ? "null is not allowed, at any depth"
            : "must be a String, BigDecimal, Long, Integer, Boolean, an SDK enum, or a Map or"
                + " List of them"
                + " (not "
                + value.getClass().getSimpleName()
                + ")");
  }

  /**
   * Whether {@code value} is one of the SDK's enums (§2.5 → §7.3, as Python and JavaScript): a
   * generated open enum or value enum of {@code in.tradesmartonline.sdk.enums} (any class of that
   * package, so a newly generated one is covered too) or {@link StreamState}. Each prints as its
   * wire code.
   */
  private static boolean isSdkEnum(Object value) {
    return value.getClass().getPackageName().equals(ENUMS_PACKAGE) || value instanceof StreamState;
  }

  private static IllegalArgumentException refusedValue(String key, String reason) {
    return new IllegalArgumentException("request() payload value for '" + key + "': " + reason);
  }

  /** The parsed body of a {@code request()} success, with no SDK-internal type in it. */
  private static Object requestBody(Classifier.Classified result) {
    if (result instanceof Classifier.Ok ok) {
      Object body = publicJson(ok.body());
      return body != null ? body : List.of();
    }
    return List.of();
  }

  /**
   * {@code value} with no SDK-internal type: a JSON number is its {@link JsonNumber#exactValue()}
   * (a {@code BigDecimal}, or its text when the exponent or scale is out of the safe range), maps
   * and lists become unmodifiable copies in their own order.
   */
  private static @Nullable Object publicJson(@Nullable Object value) {
    if (value instanceof JsonNumber number) {
      return number.exactValue();
    }
    if (value instanceof Map<?, ?> map) {
      Map<String, @Nullable Object> out = new LinkedHashMap<>();
      for (Map.Entry<?, ?> entry : map.entrySet()) {
        out.put(String.valueOf(entry.getKey()), publicJson(entry.getValue()));
      }
      return Collections.unmodifiableMap(out);
    }
    if (value instanceof List<?> list) {
      List<@Nullable Object> out = new ArrayList<>(list.size());
      for (Object item : list) {
        out.add(publicJson(item));
      }
      return Collections.unmodifiableList(out);
    }
    return value;
  }

  /**
   * The acknowledged id of a {@code request()} body: the field the endpoint's success must carry
   * ({@code al_id} for the GTT and OCO writes), else its {@code norenordno}.
   */
  private static @Nullable Object requestAckId(String endpoint, Object result) {
    if (!(result instanceof Map<?, ?> body)) {
      return null;
    }
    String ackField = SuccessWords.ackField(endpoint);
    return body.get(ackField != null ? ackField : "norenordno");
  }

  // ------------------------------------------------------------------ models (§7.1, §7.2)

  /**
   * The parse context of a response from {@code endpoint}: an unrecognised date-time shape and a
   * lenient field set to null are each reported once as a WARNING on the {@code tradesmart} logger,
   * by name only (never a value).
   *
   * @param endpoint the endpoint the response came from
   * @return the context
   */
  public ParseContext parseContext(String endpoint) {
    return ParseContext.defaults()
        .withEndpoint(endpoint)
        .withShapes(
            UnknownShapes.DEFAULT,
            shape -> rootLog.warn("Unrecognised timestamp format '{}'; value left as null", shape))
        .withLenientFields(
            (name, keys) ->
                rootLog.warn(
                    "Could not parse field(s) {} of a {} record; set to null (original value"
                        + " kept in raw())",
                    String.join(", ", keys),
                    name));
  }

  // ------------------------------------------------------------------ async, closing

  /**
   * Runs {@code task} on an SDK async thread; on the calling thread for a blocking client or once
   * the pool is shut down.
   *
   * @param task the task
   */
  public void dispatch(Runnable task) {
    ExecutorService pool = asyncPool;
    if (pool == null) {
      task.run();
      return;
    }
    try {
      pool.execute(task);
    } catch (RejectedExecutionException e) {
      task.run();
    }
  }

  /**
   * A future that fails with {@code error}, completed on an SDK async thread: a method that refuses
   * its arguments never throws.
   *
   * @param error the exception
   * @param <T> the result type
   * @return the failed future
   */
  public <T> CompletableFuture<T> failed(Throwable error) {
    CompletableFuture<T> future = new CompletableFuture<>();
    dispatch(() -> future.completeExceptionally(error));
    return future;
  }

  /**
   * Closes on an SDK async thread.
   *
   * @return a future completed once closed
   */
  public CompletableFuture<Void> closeAsync() {
    CompletableFuture<Void> done = new CompletableFuture<>();
    dispatch(
        () -> {
          try {
            close();
            done.complete(null);
          } catch (RuntimeException | Error e) {
            done.completeExceptionally(e);
          }
        });
    return done;
  }

  /**
   * Refuses new calls, wakes the async calls that wait (they fail as closed), closes the transport
   * (in-flight calls run to their own deadlines; an injected HTTP client is never closed), stops
   * the core's own timer and shuts the async threads down. Idempotent; never throws.
   */
  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    engine.wakeWaiters();
    transport.close();
    Scheduler own = timer;
    if (ownsTimer && own != null) {
      own.shutdown(); // every waiting call was woken: no timer is left to fire
    }
    ExecutorService pool = asyncPool;
    if (pool == null) {
      return;
    }
    pool.shutdown();
    if (Thread.currentThread() instanceof AsyncThread t && t.owner == this) {
      return; // a stage on one of this core's threads: never wait for itself
    }
    try {
      pool.awaitTermination(CLOSE_WAIT_MILLIS, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private Thread newAsyncThread(Runnable task) {
    Thread t = new AsyncThread(this, task, "tradesmart-async-" + ASYNC_THREADS.incrementAndGet());
    t.setDaemon(true);
    return t;
  }

  /**
   * Whether the calling thread is one of an async core's pool threads ({@code tradesmart-async-N}),
   * whose interrupt flag the SDK may clear when its work ends; any other thread's flag belongs to
   * the caller (work run inline after {@link #close()}).
   *
   * @return true on an SDK async thread
   */
  public static boolean onAsyncThread() {
    return Thread.currentThread() instanceof AsyncThread;
  }

  /** A thread of a core's async pool. */
  private static final class AsyncThread extends Thread {
    private final ClientCore owner;

    AsyncThread(ClientCore owner, Runnable task, String name) {
      super(task, name);
      this.owner = owner;
    }
  }

  @Override
  public String toString() {
    return "ClientCore(client_id=" + clientId + ")";
  }
}
