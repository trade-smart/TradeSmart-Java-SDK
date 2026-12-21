package in.tradesmartonline.sdk;

import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.transport.TransportWarnings;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Immutable settings shared by every client and stream (TradeSmart SDK behaviour §12).
 *
 * <p>Build one with {@link #builder()} (typed setters, durations in seconds as {@code double}) or
 * {@link #fromMap(Map)} (the contract's snake_case names with untyped values). Invalid values throw
 * {@link ConfigurationException} when the configuration is built; the message names the setting and
 * never echoes the value.
 *
 * @since 2.1.0
 */
public final class ClientConfig {

  /** The sandbox (UAT) REST address, used in place of the production default (§6.8). */
  public static final String SANDBOX_BASE_URL =
      "https://kambala-uat.tradesmartonline.in/NorenWClientAPIV2";

  /** The sandbox WebSocket address. */
  public static final String SANDBOX_WS_URL =
      "wss://kambala-uat.tradesmartonline.in/NorenWSAPIExtra/";

  /** The sandbox OAuth authorize address. */
  public static final String SANDBOX_AUTHORIZE_URL =
      "https://kambala-uat.tradesmartonline.in/OAuthlogin/authorize/oauth";

  /** The sandbox script-master address: the production one (the instrument lists are shared). */
  public static final String SANDBOX_SCRIPT_MASTER_BASE_URL = "https://v2api.tradesmartonline.in";

  /** The process environment, the default of {@link Builder#environment(Function)}. */
  private static final Function<String, @Nullable String> PROCESS_ENVIRONMENT = System::getenv;

  private static final Pattern HH_MM = Pattern.compile("(?:[01][0-9]|2[0-3]):[0-5][0-9]");

  /**
   * The settings in the order of §12, with their defaults; then the Java SDK's own ({@code
   * max_stream_message_bytes} and {@code max_response_bytes}, docs/security.md).
   */
  private static final Map<String, @Nullable Object> DEFAULTS = defaultValues();

  private static final ClientConfig DEFAULT_CONFIG = new Builder().build();

  private final String baseUrl;
  private final String wsUrl;
  private final String authorizeUrl;
  private final String scriptMasterBaseUrl;
  private final double connectTimeout;
  private final double readTimeout;
  private final int maxRetries;
  private final double backoffBase;
  private final double backoffCap;
  private final String rateLimitMode;
  private final double orderRateLimitMaxWait;
  private final int orderRateLimitPerSecond;
  private final int orderRateLimitPerMinute;
  private final @Nullable String algoId;
  private final String userAgent;
  private final boolean logPayloads;
  private final boolean checkTokenExpiry;
  private final double heartbeatInterval;
  private final double wsAuthTimeout;
  private final @Nullable Integer reconnectMaxAttempts;
  private final double reconnectBackoffBase;
  private final double reconnectBackoffCap;
  private final double keepaliveExpiry;
  private final int maxConnections;
  private final int maxKeepaliveConnections;
  private final int streamBacklogLimit;
  private final String scriptMasterRefreshTime;
  private final int scriptMasterRecheckMinutes;
  private final @Nullable String instrumentsDir;
  private final int maxStreamMessageBytes;
  private final int maxResponseBytes;
  private final @Nullable ApiEnvironment apiEnvironment;
  private final Function<String, @Nullable String> environment;

  private static Map<String, @Nullable Object> defaultValues() {
    Map<String, @Nullable Object> d = new LinkedHashMap<>();
    d.put("base_url", "https://v2api.tradesmartonline.in/NorenWClientAPIv2");
    d.put("ws_url", "wss://v2api.tradesmartonline.in/NorenWSAPI/");
    d.put("authorize_url", "https://v2api.tradesmartonline.in/OAuthlogin/authorize/oauth");
    d.put("script_master_base_url", "https://v2api.tradesmartonline.in");
    d.put("connect_timeout", 5.0);
    d.put("read_timeout", 10.0);
    d.put("max_retries", 2);
    d.put("backoff_base", 0.5);
    d.put("backoff_cap", 8.0);
    d.put("rate_limit_mode", "wait");
    d.put("order_rate_limit_max_wait", 1.0);
    d.put("order_rate_limit_per_second", 10);
    d.put("order_rate_limit_per_minute", 600);
    d.put("algo_id", null);
    d.put("user_agent", "tradesmart-java/" + Version.VERSION);
    d.put("log_payloads", false);
    d.put("check_token_expiry", true);
    d.put("heartbeat_interval", 30.0);
    d.put("ws_auth_timeout", 10.0);
    d.put("reconnect_max_attempts", 20);
    d.put("reconnect_backoff_base", 1.0);
    d.put("reconnect_backoff_cap", 60.0);
    d.put("keepalive_expiry", 50.0);
    d.put("max_connections", 10);
    d.put("max_keepalive_connections", 5);
    d.put("stream_backlog_limit", 1000);
    d.put("script_master_refresh_time", "07:00");
    d.put("script_master_recheck_minutes", 15);
    d.put("instruments_dir", null);
    d.put("max_stream_message_bytes", 1_048_576);
    d.put("max_response_bytes", 64 * 1024 * 1024);
    d.put("environment", null);
    return Collections.unmodifiableMap(d);
  }

  /** Validates {@code v} (§12, in the Python reference's order) and keeps the typed values. */
  private ClientConfig(Map<String, @Nullable Object> v, Function<String, @Nullable String> env) {
    for (String name :
        new String[] {
          "base_url",
          "ws_url",
          "authorize_url",
          "script_master_base_url",
          "user_agent",
          "script_master_refresh_time"
        }) {
      if (!(v.get(name) instanceof String)) {
        throw fail(name + " must be a string");
      }
    }
    for (String name : new String[] {"log_payloads", "check_token_expiry"}) {
      if (!(v.get(name) instanceof Boolean)) {
        throw fail(name + " must be true or false");
      }
    }
    for (String name : new String[] {"base_url", "authorize_url", "script_master_base_url"}) {
      String url = text(v, name);
      if (!url.startsWith("http://") && !url.startsWith("https://")) {
        throw fail(name + " must start with http:// or https://");
      }
    }
    String ws = text(v, "ws_url");
    if (!ws.startsWith("ws://") && !ws.startsWith("wss://")) {
      throw fail("ws_url must start with ws:// or wss://");
    }
    this.connectTimeout = positiveSeconds(v, "connect_timeout");
    this.readTimeout = positiveSeconds(v, "read_timeout");
    this.backoffBase = positiveSeconds(v, "backoff_base");
    this.backoffCap = positiveSeconds(v, "backoff_cap");
    this.heartbeatInterval = positiveSeconds(v, "heartbeat_interval");
    this.wsAuthTimeout = positiveSeconds(v, "ws_auth_timeout");
    this.reconnectBackoffBase = positiveSeconds(v, "reconnect_backoff_base");
    this.reconnectBackoffCap = positiveSeconds(v, "reconnect_backoff_cap");
    this.keepaliveExpiry = positiveSeconds(v, "keepalive_expiry");
    this.maxConnections = atLeast(v, "max_connections", 1);
    this.maxKeepaliveConnections = atLeast(v, "max_keepalive_connections", 1);
    this.streamBacklogLimit = atLeast(v, "stream_backlog_limit", 1);
    this.maxStreamMessageBytes = atLeast(v, "max_stream_message_bytes", 1);
    this.scriptMasterRecheckMinutes = atLeast(v, "script_master_recheck_minutes", 1);
    this.maxRetries = atLeast(v, "max_retries", 0);
    this.maxResponseBytes = atLeast(v, "max_response_bytes", 1);
    Object attempts = v.get("reconnect_max_attempts");
    if (attempts == null) {
      this.reconnectMaxAttempts = null;
    } else {
      Integer value = intValue(attempts);
      if (value == null || value < 0) {
        throw fail("reconnect_max_attempts must be an integer >= 0 or null");
      }
      this.reconnectMaxAttempts = value;
    }
    if (maxKeepaliveConnections > maxConnections) {
      throw fail("max_keepalive_connections must be <= max_connections");
    }
    this.userAgent = text(v, "user_agent");
    if (!printableAscii(userAgent)) {
      // Never echo the value: it may be an attempted header injection.
      throw fail("user_agent must contain only printable ASCII characters (no control characters)");
    }
    this.scriptMasterRefreshTime = text(v, "script_master_refresh_time");
    if (!HH_MM.matcher(scriptMasterRefreshTime).matches()) {
      throw fail("script_master_refresh_time must be HH:MM (24-hour, IST)");
    }
    Double maxWait = finiteNumber(v.get("order_rate_limit_max_wait"));
    if (maxWait == null || maxWait < 0) {
      throw fail("order_rate_limit_max_wait must be a finite number >= 0");
    }
    this.orderRateLimitMaxWait = maxWait;
    Integer perSecond = intValue(v.get("order_rate_limit_per_second"));
    if (perSecond == null || perSecond < 1 || perSecond > 30) {
      throw fail("order_rate_limit_per_second must be an integer from 1 to 30");
    }
    this.orderRateLimitPerSecond = perSecond;
    Integer perMinute = intValue(v.get("order_rate_limit_per_minute"));
    if (perMinute == null || perMinute < 1 || perMinute > 600) {
      throw fail("order_rate_limit_per_minute must be an integer from 1 to 600");
    }
    this.orderRateLimitPerMinute = perMinute;
    if (perMinute < perSecond) {
      throw fail("order_rate_limit_per_minute must be at least order_rate_limit_per_second");
    }
    Object algo = v.get("algo_id");
    if (algo != null && (!(algo instanceof String s) || Whitespace.isBlank(s))) {
      throw fail("algo_id must be a non-blank string or null");
    }
    this.algoId = (String) algo;
    if (perSecond > 10 && algoId == null) {
      throw fail(
          "order_rate_limit_per_second above 10 needs algo_id (TradeSmart requires an algo ID"
              + " for more than 10 orders per second)");
    }
    Object mode = v.get("rate_limit_mode");
    if (!"wait".equals(mode) && !"raise".equals(mode)) {
      throw fail("rate_limit_mode must be 'wait' or 'raise'");
    }
    this.rateLimitMode = "wait".equals(mode) ? "wait" : "raise";
    Object folder = v.get("instruments_dir");
    String folderText =
        folder instanceof Path path ? path.toString() : folder instanceof String s ? s : null;
    if (folder != null && (folderText == null || Whitespace.isBlank(folderText))) {
      throw fail("instruments_dir must be a non-empty path or null");
    }
    this.instrumentsDir = folderText;
    Object chosen = v.get("environment");
    if (chosen == null || chosen instanceof ApiEnvironment) {
      this.apiEnvironment = (ApiEnvironment) chosen;
    } else if (chosen instanceof String s && ApiEnvironment.ofWire(s) != null) {
      this.apiEnvironment = ApiEnvironment.ofWire(s);
    } else {
      throw fail("environment must be 'production' or 'sandbox'");
    }
    this.baseUrl = stripTrailingSlashes(text(v, "base_url"));
    this.wsUrl = ws;
    this.authorizeUrl = text(v, "authorize_url");
    this.scriptMasterBaseUrl = text(v, "script_master_base_url");
    this.logPayloads = (Boolean) Objects.requireNonNull(v.get("log_payloads"));
    this.checkTokenExpiry = (Boolean) Objects.requireNonNull(v.get("check_token_expiry"));
    this.environment = env;
    // Plaintext stays accepted (§12); one WARN when it goes to a host that is not loopback. Last,
    // so a configuration that fails validation logs nothing.
    for (String name :
        new String[] {"base_url", "ws_url", "authorize_url", "script_master_base_url"}) {
      TransportWarnings.checkPlaintextUrl(name, text(v, name));
    }
  }

  /** {@return the default configuration} */
  public static ClientConfig defaults() {
    return DEFAULT_CONFIG;
  }

  /** {@return a builder that starts from the defaults} */
  public static Builder builder() {
    return new Builder();
  }

  /**
   * Builds a configuration from the contract's setting names (snake_case, as in §12) and untyped
   * values, validated exactly as the Python reference does: a number setting takes an integer or
   * floating-point value ({@code Byte}, {@code Short}, {@code Integer}, {@code Long}, {@code
   * BigInteger}, {@code Float}, {@code Double}), never a {@code Boolean}, a {@code String}, a
   * {@code BigDecimal} or {@code null}; an integer setting takes only the integer types (so {@code
   * 2.0} and {@code true} are refused; a value outside {@code int} is refused too); a text setting
   * takes a {@code String}; the two flags take a {@code Boolean}; {@code instruments_dir} takes a
   * {@code String} or a {@code Path}. A setting not in the map keeps its default; a key that is
   * present with a {@code null} value is the value {@code null}.
   *
   * @param settings the settings to change
   * @return the validated configuration
   * @throws ConfigurationException for an unknown name or an invalid value
   */
  public static ClientConfig fromMap(Map<String, ?> settings) {
    Builder builder = new Builder();
    for (Map.Entry<String, ?> entry : settings.entrySet()) {
      String name = entry.getKey();
      if (name == null || !DEFAULTS.containsKey(name)) {
        throw fail("unknown setting " + name);
      }
      builder.values.put(name, entry.getValue());
    }
    return builder.build();
  }

  /** {@return a builder that starts from this configuration} */
  public Builder toBuilder() {
    Builder builder = new Builder();
    builder.values.putAll(values());
    builder.environment = environment;
    return builder;
  }

  /** {@return the REST base URL, without trailing {@code /}} */
  public String baseUrl() {
    return baseUrl;
  }

  /** {@return the WebSocket URL} */
  public String wsUrl() {
    return wsUrl;
  }

  /** {@return the OAuth authorize URL of the login page} */
  public String authorizeUrl() {
    return authorizeUrl;
  }

  /** {@return the base URL of the script-master downloads} */
  public String scriptMasterBaseUrl() {
    return scriptMasterBaseUrl;
  }

  /** {@return the connect timeout, in seconds} */
  public double connectTimeout() {
    return connectTimeout;
  }

  /** {@return the read timeout, in seconds} */
  public double readTimeout() {
    return readTimeout;
  }

  /** {@return how many times a read is retried} */
  public int maxRetries() {
    return maxRetries;
  }

  /** {@return the first retry back-off, in seconds} */
  public double backoffBase() {
    return backoffBase;
  }

  /** {@return the longest retry back-off, in seconds} */
  public double backoffCap() {
    return backoffCap;
  }

  /** {@return {@code "wait"} or {@code "raise"}: what the client-side rate limit does when full} */
  public String rateLimitMode() {
    return rateLimitMode;
  }

  /**
   * {@return the longest an order waits for the client-side rate limit in {@code wait} mode,
   * seconds}
   */
  public double orderRateLimitMaxWait() {
    return orderRateLimitMaxWait;
  }

  /**
   * {@return order calls per second (1 to 30; above 10 only with an algo ID; default 10); counts
   * place, modify, cancel and exit}
   */
  public int orderRateLimitPerSecond() {
    return orderRateLimitPerSecond;
  }

  /**
   * {@return order calls per rolling 60 seconds (1 to 600, at least the per-second limit; default
   * 600, the TradeSmart per-user limit); counts place, modify, cancel and exit, not GTT, OCO or
   * iceberg calls}
   */
  public int orderRateLimitPerMinute() {
    return orderRateLimitPerMinute;
  }

  /**
   * {@return the exchange-approved algo ID sent on every PlaceOrder and ModifyOrder, or {@code
   * null}}
   */
  public @Nullable String algoId() {
    return algoId;
  }

  /** {@return the configured {@code User-Agent} text} */
  public String userAgent() {
    return userAgent;
  }

  /** {@return whether request and response payloads are logged (redacted) at DEBUG} */
  public boolean logPayloads() {
    return logPayloads;
  }

  /** {@return whether an expired access token is refused before sending} */
  public boolean checkTokenExpiry() {
    return checkTokenExpiry;
  }

  /** {@return the stream heartbeat interval, in seconds} */
  public double heartbeatInterval() {
    return heartbeatInterval;
  }

  /** {@return how long the stream waits for its connect acknowledgement, in seconds} */
  public double wsAuthTimeout() {
    return wsAuthTimeout;
  }

  /** {@return the stream's reconnect budget, or {@code null} for unlimited} */
  public @Nullable Integer reconnectMaxAttempts() {
    return reconnectMaxAttempts;
  }

  /** {@return the first reconnect back-off, in seconds} */
  public double reconnectBackoffBase() {
    return reconnectBackoffBase;
  }

  /** {@return the longest reconnect back-off, in seconds} */
  public double reconnectBackoffCap() {
    return reconnectBackoffCap;
  }

  /** {@return how long an idle connection is kept, in seconds} */
  public double keepaliveExpiry() {
    return keepaliveExpiry;
  }

  /** {@return the most connections open at once} */
  public int maxConnections() {
    return maxConnections;
  }

  /** {@return the most idle connections kept} */
  public int maxKeepaliveConnections() {
    return maxKeepaliveConnections;
  }

  /**
   * {@return the most stream messages queued per consumer before the backlog merge rule applies}
   */
  public int streamBacklogLimit() {
    return streamBacklogLimit;
  }

  /** {@return the daily script-master refresh time, {@code HH:MM} in IST} */
  public String scriptMasterRefreshTime() {
    return scriptMasterRefreshTime;
  }

  /** {@return how often an unchanged cached script master is re-checked, in minutes} */
  public int scriptMasterRecheckMinutes() {
    return scriptMasterRecheckMinutes;
  }

  /** {@return the script-master folder, or {@code null} for the user cache folder} */
  public @Nullable String instrumentsDir() {
    return instrumentsDir;
  }

  /**
   * {@return the largest stream message accepted, in UTF-8 bytes (all fragments together); a larger
   * one closes that connection, which then reconnects}
   */
  public int maxStreamMessageBytes() {
    return maxStreamMessageBytes;
  }

  /**
   * {@return the most bytes a REST response body (also a script-master download) may have; a longer
   * body is abandoned while it is read}
   */
  public int maxResponseBytes() {
    return maxResponseBytes;
  }

  /**
   * The environment this configuration is for (§6.8).
   *
   * @return {@code null} when not set (production, or what {@code fromEnv} takes from {@code
   *     TRADESMART_ENVIRONMENT}); a client's or stream's own configuration always has it set
   * @since 2.3.0
   */
  public @Nullable ApiEnvironment apiEnvironment() {
    return apiEnvironment;
  }

  /**
   * The environment {@code fromEnv} reads instead of the process environment.
   *
   * @return a variable name to its value or {@code null}; by default {@code System::getenv}
   */
  public Function<String, @Nullable String> environment() {
    return environment;
  }

  /** The settings by their contract names, in the order of §12. */
  private Map<String, @Nullable Object> values() {
    Map<String, @Nullable Object> v = new LinkedHashMap<>();
    v.put("base_url", baseUrl);
    v.put("ws_url", wsUrl);
    v.put("authorize_url", authorizeUrl);
    v.put("script_master_base_url", scriptMasterBaseUrl);
    v.put("connect_timeout", connectTimeout);
    v.put("read_timeout", readTimeout);
    v.put("max_retries", maxRetries);
    v.put("backoff_base", backoffBase);
    v.put("backoff_cap", backoffCap);
    v.put("rate_limit_mode", rateLimitMode);
    v.put("order_rate_limit_max_wait", orderRateLimitMaxWait);
    v.put("order_rate_limit_per_second", orderRateLimitPerSecond);
    v.put("order_rate_limit_per_minute", orderRateLimitPerMinute);
    v.put("algo_id", algoId);
    v.put("user_agent", userAgent);
    v.put("log_payloads", logPayloads);
    v.put("check_token_expiry", checkTokenExpiry);
    v.put("heartbeat_interval", heartbeatInterval);
    v.put("ws_auth_timeout", wsAuthTimeout);
    v.put("reconnect_max_attempts", reconnectMaxAttempts);
    v.put("reconnect_backoff_base", reconnectBackoffBase);
    v.put("reconnect_backoff_cap", reconnectBackoffCap);
    v.put("keepalive_expiry", keepaliveExpiry);
    v.put("max_connections", maxConnections);
    v.put("max_keepalive_connections", maxKeepaliveConnections);
    v.put("stream_backlog_limit", streamBacklogLimit);
    v.put("script_master_refresh_time", scriptMasterRefreshTime);
    v.put("script_master_recheck_minutes", scriptMasterRecheckMinutes);
    v.put("instruments_dir", instrumentsDir);
    v.put("max_stream_message_bytes", maxStreamMessageBytes);
    v.put("max_response_bytes", maxResponseBytes);
    v.put("environment", apiEnvironment == null ? null : apiEnvironment.wire());
    return v;
  }

  /**
   * Equal when every setting is equal and the environment is the same function.
   *
   * @param other the object to compare with
   * @return whether {@code other} is an equal configuration
   */
  @Override
  public boolean equals(@Nullable Object other) {
    return other instanceof ClientConfig that
        && values().equals(that.values())
        && environment.equals(that.environment);
  }

  @Override
  public int hashCode() {
    return Objects.hash(values(), environment);
  }

  /**
   * Every setting by its contract name.
   *
   * @return the settings, with the algo ID shown as {@code ***} when set
   */
  @Override
  public String toString() {
    StringBuilder out = new StringBuilder("ClientConfig{");
    String separator = "";
    for (Map.Entry<String, @Nullable Object> e : values().entrySet()) {
      Object value = e.getKey().equals("algo_id") && e.getValue() != null ? "***" : e.getValue();
      out.append(separator).append(e.getKey()).append('=').append(value);
      separator = ", ";
    }
    return out.append('}').toString();
  }

  private static ConfigurationException fail(String message) {
    return new ConfigurationException(message);
  }

  private static String text(Map<String, @Nullable Object> v, String name) {
    return (String) Objects.requireNonNull(v.get(name));
  }

  private static double positiveSeconds(Map<String, @Nullable Object> v, String name) {
    Double value = finiteNumber(v.get(name));
    if (value == null || value <= 0) {
      throw fail(name + " must be a finite positive number");
    }
    return value;
  }

  private static int atLeast(Map<String, @Nullable Object> v, String name, int minimum) {
    Integer value = intValue(v.get(name));
    if (value == null || value < minimum) {
      throw fail(name + " must be an integer >= " + minimum);
    }
    return value;
  }

  /** An integer-typed value that fits an {@code int}, else {@code null}. */
  private static @Nullable Integer intValue(@Nullable Object value) {
    if (!(value instanceof Number n) || !isIntegerType(n)) {
      return null;
    }
    BigInteger big = n instanceof BigInteger b ? b : BigInteger.valueOf(n.longValue());
    return big.bitLength() < 32 ? big.intValue() : null;
  }

  /** A finite value of an integer or floating-point type, else {@code null}. */
  private static @Nullable Double finiteNumber(@Nullable Object value) {
    if (!(value instanceof Number n)
        || !(isIntegerType(n) || n instanceof Double || n instanceof Float)) {
      return null;
    }
    double d = n.doubleValue();
    return Double.isFinite(d) ? d : null;
  }

  /** Python's {@code int}: Java's integer types ({@code Boolean} is not a {@code Number}). */
  private static boolean isIntegerType(Number n) {
    return n instanceof Integer
        || n instanceof Long
        || n instanceof Short
        || n instanceof Byte
        || n instanceof BigInteger;
  }

  private static boolean printableAscii(String text) {
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c < 0x20 || c > 0x7e) {
        return false;
      }
    }
    return true;
  }

  private static String stripTrailingSlashes(String url) {
    int end = url.length();
    while (end > 0 && url.charAt(end - 1) == '/') {
      end--;
    }
    return url.substring(0, end);
  }

  /**
   * Builds a {@link ClientConfig}. Every setter takes the value as the contract does (seconds as
   * {@code double}); nothing is checked until {@link #build()}.
   */
  public static final class Builder {

    private final Map<String, @Nullable Object> values = new LinkedHashMap<>(DEFAULTS);
    private Function<String, @Nullable String> environment = PROCESS_ENVIRONMENT;

    private Builder() {}

    private Builder set(String name, @Nullable Object value) {
      values.put(name, value);
      return this;
    }

    /**
     * The REST base URL ({@code http(s)://}; trailing {@code /} are stripped).
     *
     * @param value the value
     * @return this builder
     */
    public Builder baseUrl(String value) {
      return set("base_url", value);
    }

    /**
     * The WebSocket URL ({@code ws(s)://}).
     *
     * @param value the value
     * @return this builder
     */
    public Builder wsUrl(String value) {
      return set("ws_url", value);
    }

    /**
     * The OAuth authorize URL ({@code http(s)://}).
     *
     * @param value the value
     * @return this builder
     */
    public Builder authorizeUrl(String value) {
      return set("authorize_url", value);
    }

    /**
     * The script-master base URL ({@code http(s)://}).
     *
     * @param value the value
     * @return this builder
     */
    public Builder scriptMasterBaseUrl(String value) {
      return set("script_master_base_url", value);
    }

    /**
     * The connect timeout in seconds (finite, &gt; 0).
     *
     * @param seconds the value in seconds
     * @return this builder
     */
    public Builder connectTimeout(double seconds) {
      return set("connect_timeout", seconds);
    }

    /**
     * The read timeout in seconds (finite, &gt; 0).
     *
     * @param seconds the value in seconds
     * @return this builder
     */
    public Builder readTimeout(double seconds) {
      return set("read_timeout", seconds);
    }

    /**
     * How many times a read is retried (&gt;= 0).
     *
     * @param value the value
     * @return this builder
     */
    public Builder maxRetries(int value) {
      return set("max_retries", value);
    }

    /**
     * The first retry back-off in seconds (finite, &gt; 0).
     *
     * @param seconds the value in seconds
     * @return this builder
     */
    public Builder backoffBase(double seconds) {
      return set("backoff_base", seconds);
    }

    /**
     * The longest retry back-off in seconds (finite, &gt; 0).
     *
     * @param seconds the value in seconds
     * @return this builder
     */
    public Builder backoffCap(double seconds) {
      return set("backoff_cap", seconds);
    }

    /**
     * {@code "wait"} or {@code "raise"}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder rateLimitMode(String value) {
      return set("rate_limit_mode", value);
    }

    /**
     * The longest an order waits for the client-side rate limit, seconds (finite, &gt;= 0).
     *
     * @param seconds the value in seconds
     * @return this builder
     */
    public Builder orderRateLimitMaxWait(double seconds) {
      return set("order_rate_limit_max_wait", seconds);
    }

    /**
     * Order calls per second, 1 to 30 (default 10); above 10 only with {@link #algoId(String)}.
     * Place, modify, cancel and exit share this limit.
     *
     * @param value the value
     * @return this builder
     */
    public Builder orderRateLimitPerSecond(int value) {
      return set("order_rate_limit_per_second", value);
    }

    /**
     * Order calls per rolling 60 seconds, 1 to 600 (default 600, the TradeSmart per-user limit), at
     * least the per-second limit. Place, modify, cancel and exit share this limit; GTT, OCO and
     * iceberg calls do not count.
     *
     * @param value the value
     * @return this builder
     */
    public Builder orderRateLimitPerMinute(int value) {
      return set("order_rate_limit_per_minute", value);
    }

    /**
     * The exchange-approved algo ID (non-blank), or {@code null}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder algoId(@Nullable String value) {
      return set("algo_id", value);
    }

    /**
     * The {@code User-Agent} text (printable ASCII only).
     *
     * @param value the value
     * @return this builder
     */
    public Builder userAgent(String value) {
      return set("user_agent", value);
    }

    /**
     * Whether payloads are logged (redacted) at DEBUG.
     *
     * @param value the value
     * @return this builder
     */
    public Builder logPayloads(boolean value) {
      return set("log_payloads", value);
    }

    /**
     * Whether an expired access token is refused before sending.
     *
     * @param value the value
     * @return this builder
     */
    public Builder checkTokenExpiry(boolean value) {
      return set("check_token_expiry", value);
    }

    /**
     * The stream heartbeat interval in seconds (finite, &gt; 0).
     *
     * @param seconds the value in seconds
     * @return this builder
     */
    public Builder heartbeatInterval(double seconds) {
      return set("heartbeat_interval", seconds);
    }

    /**
     * The stream connect-acknowledgement timeout in seconds (finite, &gt; 0).
     *
     * @param seconds the value in seconds
     * @return this builder
     */
    public Builder wsAuthTimeout(double seconds) {
      return set("ws_auth_timeout", seconds);
    }

    /**
     * The stream's reconnect budget (&gt;= 0), or {@code null} for unlimited.
     *
     * @param value the value
     * @return this builder
     */
    public Builder reconnectMaxAttempts(@Nullable Integer value) {
      return set("reconnect_max_attempts", value);
    }

    /**
     * The first reconnect back-off in seconds (finite, &gt; 0).
     *
     * @param seconds the value in seconds
     * @return this builder
     */
    public Builder reconnectBackoffBase(double seconds) {
      return set("reconnect_backoff_base", seconds);
    }

    /**
     * The longest reconnect back-off in seconds (finite, &gt; 0).
     *
     * @param seconds the value in seconds
     * @return this builder
     */
    public Builder reconnectBackoffCap(double seconds) {
      return set("reconnect_backoff_cap", seconds);
    }

    /**
     * How long an idle connection is kept, in seconds (finite, &gt; 0).
     *
     * @param seconds the value in seconds
     * @return this builder
     */
    public Builder keepaliveExpiry(double seconds) {
      return set("keepalive_expiry", seconds);
    }

    /**
     * The most connections open at once (&gt;= 1).
     *
     * @param value the value
     * @return this builder
     */
    public Builder maxConnections(int value) {
      return set("max_connections", value);
    }

    /**
     * The most idle connections kept (&gt;= 1, at most {@code maxConnections}).
     *
     * @param value the value
     * @return this builder
     */
    public Builder maxKeepaliveConnections(int value) {
      return set("max_keepalive_connections", value);
    }

    /**
     * The stream backlog limit per consumer (&gt;= 1).
     *
     * @param value the value
     * @return this builder
     */
    public Builder streamBacklogLimit(int value) {
      return set("stream_backlog_limit", value);
    }

    /**
     * The daily script-master refresh time, {@code HH:MM} (24-hour, IST).
     *
     * @param value the value
     * @return this builder
     */
    public Builder scriptMasterRefreshTime(String value) {
      return set("script_master_refresh_time", value);
    }

    /**
     * How often an unchanged cached script master is re-checked, in minutes (&gt;= 1).
     *
     * @param value the value
     * @return this builder
     */
    public Builder scriptMasterRecheckMinutes(int value) {
      return set("script_master_recheck_minutes", value);
    }

    /**
     * The script-master folder (a non-empty path; a leading {@code ~} is expanded where it is
     * used), or {@code null} for the user cache folder.
     *
     * @param value the value
     * @return this builder
     */
    public Builder instrumentsDir(@Nullable String value) {
      return set("instruments_dir", value);
    }

    /**
     * The largest stream message accepted, in UTF-8 bytes (&gt;= 1; default 1 MiB, 1 048 576). A
     * larger message closes that connection with one WARN, and the stream reconnects. A Java SDK
     * setting (docs/security.md), not in the shared contract.
     *
     * @param value the value
     * @return this builder
     */
    public Builder maxStreamMessageBytes(int value) {
      return set("max_stream_message_bytes", value);
    }

    /**
     * The most bytes a REST response body (also a script-master download) may have (&gt;= 1;
     * default 64 MiB). A longer body is abandoned while it is read: on a state-changing call the
     * outcome is then unknown ({@code OrderStatusUnknownException}), on a read a {@code
     * NetworkException}. Not a contract setting of sdk-behaviour.md §12 (the other SDKs have no
     * such cap).
     *
     * @param value the value
     * @return this builder
     */
    public Builder maxResponseBytes(int value) {
      return set("max_response_bytes", value);
    }

    /**
     * The environment this configuration is for (§6.8): {@link ApiEnvironment#SANDBOX} replaces
     * every address left at its production default with the sandbox address and refuses the
     * production host in the others. {@code null} (the default) is "not set": production, or, for
     * {@code fromEnv}, the variable {@code TRADESMART_ENVIRONMENT}.
     *
     * @param value the environment, or {@code null} for not set
     * @return this builder
     * @since 2.3.0
     */
    public Builder apiEnvironment(@Nullable ApiEnvironment value) {
      return set("environment", value);
    }

    /**
     * The environment {@code fromEnv} reads instead of the process environment (for tests and
     * embedding). Not a contract setting.
     *
     * @param value a variable name to its value, or {@code null} when unset
     * @return this builder
     */
    public Builder environment(Function<String, @Nullable String> value) {
      this.environment = Objects.requireNonNull(value, "environment");
      return this;
    }

    /**
     * Validates the settings.
     *
     * @return the configuration
     * @throws ConfigurationException when a setting is invalid
     */
    public ClientConfig build() {
      return new ClientConfig(values, environment);
    }
  }
}
