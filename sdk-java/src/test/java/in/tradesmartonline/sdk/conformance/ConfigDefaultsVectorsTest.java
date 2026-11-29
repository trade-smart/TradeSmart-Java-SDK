package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.Version;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code config_defaults.json}: every case through {@link ClientConfig#fromMap}, so the untyped
 * cases ({@code 2.0} or {@code true} for an integer setting, a string for a number) run as in
 * Python and nothing is skipped (docs/deviations.md).
 */
class ConfigDefaultsVectorsTest {

  private static final VectorFiles.VectorFile FILE = VectorFiles.load("config_defaults.json");

  /** The contract's setting names and the accessor that reads each one. */
  private static final Map<String, Function<ClientConfig, @Nullable Object>> FIELDS = fields();

  private static Map<String, Function<ClientConfig, @Nullable Object>> fields() {
    Map<String, Function<ClientConfig, @Nullable Object>> f = new LinkedHashMap<>();
    f.put("base_url", ClientConfig::baseUrl);
    f.put("ws_url", ClientConfig::wsUrl);
    f.put("authorize_url", ClientConfig::authorizeUrl);
    f.put("script_master_base_url", ClientConfig::scriptMasterBaseUrl);
    f.put("connect_timeout", ClientConfig::connectTimeout);
    f.put("read_timeout", ClientConfig::readTimeout);
    f.put("max_retries", ClientConfig::maxRetries);
    f.put("backoff_base", ClientConfig::backoffBase);
    f.put("backoff_cap", ClientConfig::backoffCap);
    f.put("rate_limit_mode", ClientConfig::rateLimitMode);
    f.put("order_rate_limit_max_wait", ClientConfig::orderRateLimitMaxWait);
    f.put("order_rate_limit_per_second", ClientConfig::orderRateLimitPerSecond);
    f.put("order_rate_limit_per_minute", ClientConfig::orderRateLimitPerMinute);
    f.put("algo_id", ClientConfig::algoId);
    f.put("user_agent", ClientConfig::userAgent);
    f.put("log_payloads", ClientConfig::logPayloads);
    f.put("check_token_expiry", ClientConfig::checkTokenExpiry);
    f.put("heartbeat_interval", ClientConfig::heartbeatInterval);
    f.put("ws_auth_timeout", ClientConfig::wsAuthTimeout);
    f.put("reconnect_max_attempts", ClientConfig::reconnectMaxAttempts);
    f.put("reconnect_backoff_base", ClientConfig::reconnectBackoffBase);
    f.put("reconnect_backoff_cap", ClientConfig::reconnectBackoffCap);
    f.put("keepalive_expiry", ClientConfig::keepaliveExpiry);
    f.put("max_connections", ClientConfig::maxConnections);
    f.put("max_keepalive_connections", ClientConfig::maxKeepaliveConnections);
    f.put("stream_backlog_limit", ClientConfig::streamBacklogLimit);
    f.put("script_master_refresh_time", ClientConfig::scriptMasterRefreshTime);
    f.put("script_master_recheck_minutes", ClientConfig::scriptMasterRecheckMinutes);
    f.put("instruments_dir", ClientConfig::instrumentsDir);
    return f;
  }

  static Stream<Arguments> cases() {
    return FILE.cases().stream().map(c -> Arguments.of(c.name(), c));
  }

  @Test
  void theDefaultsCaseListsEverySettingTheTestReads() {
    VectorFiles.VectorCase defaults =
        FILE.cases().stream().filter(c -> c.name().equals("defaults")).findFirst().orElseThrow();
    assertThat(new ArrayList<Object>(((Map<?, ?>) defaults.expected()).keySet()))
        .containsExactlyInAnyOrderElementsOf(FIELDS.keySet());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    Map<String, @Nullable Object> overrides = new LinkedHashMap<>();
    ((Map<?, ?>) input.get("overrides"))
        .forEach((key, value) -> overrides.put((String) key, javaValue(value)));

    if (expected.containsKey("error")) {
      assertThat(expected.get("error")).isEqualTo("ConfigurationError");
      assertThatThrownBy(() -> ClientConfig.fromMap(overrides))
          .isExactlyInstanceOf(ConfigurationException.class)
          .hasMessage(javaWords((String) expected.get("message")));
      return;
    }
    ClientConfig config = ClientConfig.fromMap(overrides);
    List<?> fields = (List<?>) input.get("fields");
    if (fields != null) {
      assertThat(new ArrayList<Object>(expected.keySet()))
          .containsExactlyInAnyOrderElementsOf(new ArrayList<Object>(fields));
    }
    for (Map.Entry<?, ?> entry : expected.entrySet()) {
      String key = (String) entry.getKey();
      Function<ClientConfig, @Nullable Object> accessor = FIELDS.get(key);
      assertThat(accessor).as("accessor for %s", key).isNotNull();
      assertSetting(key, accessor.apply(config), entry.getValue());
    }
  }

  private static void assertSetting(String key, @Nullable Object actual, @Nullable Object want) {
    if (want instanceof JsonNumber number) {
      String text = number.text();
      if (actual instanceof Double d) {
        double tolerance = FILE.tolerance() == null ? 0 : FILE.tolerance().abs().doubleValue();
        assertThat(d).as(key).isCloseTo(Double.parseDouble(text), within(tolerance));
      } else {
        assertThat(actual).as(key).isEqualTo(Integer.valueOf(text));
      }
    } else if ("user_agent".equals(key)) {
      // README: compare as "<your-sdk-name>/<your-version>".
      assertThat(actual)
          .as(key)
          .isEqualTo(
              ((String) want)
                  .replace("tradesmart-python/<version>", "tradesmart-java/" + Version.VERSION));
    } else {
      assertThat(actual).as(key).isEqualTo(want);
    }
  }

  /**
   * A vector value as a Java caller would pass it: an integral JSON number as {@code Integer}, any
   * other number (also {@code 2.0}) as {@code Double}, and the strings {@code NaN}, {@code
   * Infinity} and {@code -Infinity} as those doubles (README "File shape").
   */
  private static @Nullable Object javaValue(@Nullable Object value) {
    if (value instanceof JsonNumber number) {
      String text = number.text();
      return text.matches("-?\\d+") ? (Object) Integer.valueOf(text) : Double.valueOf(text);
    }
    if (value instanceof String text) {
      switch (text) {
        case "NaN":
          return Double.NaN;
        case "Infinity":
          return Double.POSITIVE_INFINITY;
        case "-Infinity":
          return Double.NEGATIVE_INFINITY;
        default:
          return text;
      }
    }
    return value;
  }

  /** README: Python's {@code True} / {@code False} / {@code None} in a message are Java's words. */
  private static String javaWords(String message) {
    return message.replace("True or False", "true or false").replace("or None", "or null");
  }
}
