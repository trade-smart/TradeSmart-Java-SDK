package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

class ClientConfigTest {

  private static final String PER_SECOND_NEEDS_ALGO_ID =
      "order_rate_limit_per_second above 10 needs algo_id (TradeSmart requires an algo ID for"
          + " more than 10 orders per second)";

  @Test
  void builderRejectsZeroMaxConnections() {
    assertThatThrownBy(() -> ClientConfig.builder().maxConnections(0).build())
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage("max_connections must be an integer >= 1");
  }

  @Test
  void builderRejectsMoreThanTenOrdersPerSecondWithoutAlgoId() {
    assertThatThrownBy(() -> ClientConfig.builder().orderRateLimitPerSecond(11).build())
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage(PER_SECOND_NEEDS_ALGO_ID);
    ClientConfig withAlgoId =
        ClientConfig.builder().orderRateLimitPerSecond(11).algoId("A1").build();
    assertThat(withAlgoId.orderRateLimitPerSecond()).isEqualTo(11);
  }

  @Test
  void builderStripsTheTrailingSlashesOfBaseUrl() {
    assertThat(ClientConfig.builder().baseUrl("https://x/").build().baseUrl())
        .isEqualTo("https://x");
    assertThat(ClientConfig.builder().baseUrl("https://x/api//").build().baseUrl())
        .isEqualTo("https://x/api");
  }

  @Test
  void toStringNeverShowsTheAlgoId() {
    ClientConfig config = ClientConfig.builder().algoId("SECRETALGO77").build();
    assertThat(config.toString()).doesNotContain("SECRETALGO77").contains("algo_id=***");
    assertThat(ClientConfig.defaults().toString()).contains("algo_id=null");
  }

  @Test
  void defaultsAreTheContractsAndTheUserAgentIsJavas() {
    ClientConfig config = ClientConfig.defaults();
    assertThat(config.baseUrl()).isEqualTo("https://v2api.tradesmartonline.in/NorenWClientAPIv2");
    assertThat(config.userAgent()).isEqualTo("tradesmart-java/2.1.1");
    assertThat(config.reconnectMaxAttempts()).isEqualTo(20);
    assertThat(config.algoId()).isNull();
    assertThat(config.instrumentsDir()).isNull();
    assertThat(ClientConfig.builder().build()).isEqualTo(config);
  }

  @Test
  void builderUsesJavasWordsForBooleanAndNull() {
    assertThatThrownBy(() -> ClientConfig.builder().algoId(" ").build())
        .hasMessage("algo_id must be a non-blank string or null");
    assertThatThrownBy(() -> ClientConfig.fromMap(Map.of("log_payloads", "yes")))
        .hasMessage("log_payloads must be true or false");
    assertThatThrownBy(() -> ClientConfig.builder().reconnectMaxAttempts(-1).build())
        .hasMessage("reconnect_max_attempts must be an integer >= 0 or null");
  }

  @Test
  void blankUsesPythonsWhitespace() {
    // U+00A0 is whitespace for Python's str.strip() but not for Java's String.isBlank().
    assertThatThrownBy(() -> ClientConfig.builder().algoId(" ").build())
        .hasMessage("algo_id must be a non-blank string or null");
    assertThatThrownBy(() -> ClientConfig.builder().instrumentsDir(" ").build())
        .hasMessage("instruments_dir must be a non-empty path or null");
  }

  @Test
  void builderNullForATextSettingIsNotAString() {
    assertThatThrownBy(() -> ClientConfig.builder().baseUrl(nullString()).build())
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage("base_url must be a string");
  }

  @Test
  void builderRejectsNonFiniteSeconds() {
    assertThatThrownBy(() -> ClientConfig.builder().heartbeatInterval(Double.NaN).build())
        .hasMessage("heartbeat_interval must be a finite positive number");
  }

  @Test
  void messagesNeverEchoTheValue() {
    assertThatThrownBy(() -> ClientConfig.builder().userAgent("app/1\r\nX-Token: zz9").build())
        .message()
        .doesNotContain("zz9");
    assertThatThrownBy(() -> ClientConfig.builder().baseUrl("ftp://host-zz9").build())
        .message()
        .doesNotContain("zz9");
  }

  @Test
  void toBuilderKeepsEverySetting() {
    ClientConfig config =
        ClientConfig.builder()
            .connectTimeout(3)
            .maxRetries(0)
            .rateLimitMode("raise")
            .algoId("A1")
            .orderRateLimitPerSecond(30)
            .reconnectMaxAttempts(null)
            .instrumentsDir("cache")
            .logPayloads(true)
            .build();
    assertThat(config.toBuilder().build()).isEqualTo(config);
    ClientConfig changed = config.toBuilder().maxRetries(5).build();
    assertThat(changed.maxRetries()).isEqualTo(5);
    assertThat(changed.algoId()).isEqualTo("A1");
    assertThat(config.maxRetries()).isEqualTo(0);
  }

  @Test
  void maxStreamMessageBytesDefaultsToOneMebibyteAndRefusesZeroOrLess() {
    assertThat(ClientConfig.defaults().maxStreamMessageBytes()).isEqualTo(1_048_576);
    assertThat(ClientConfig.defaults().toString()).contains("max_stream_message_bytes=1048576");
    ClientConfig small = ClientConfig.builder().maxStreamMessageBytes(4096).build();
    assertThat(small.maxStreamMessageBytes()).isEqualTo(4096);
    assertThat(small.toBuilder().build()).isEqualTo(small);
    assertThat(small).isNotEqualTo(ClientConfig.defaults());
    assertThat(ClientConfig.fromMap(Map.of("max_stream_message_bytes", 1)).maxStreamMessageBytes())
        .isEqualTo(1);
    for (int bad : new int[] {0, -1, Integer.MIN_VALUE}) {
      assertThatThrownBy(() -> ClientConfig.builder().maxStreamMessageBytes(bad).build())
          .isExactlyInstanceOf(ConfigurationException.class)
          .hasMessage("max_stream_message_bytes must be an integer >= 1");
    }
    assertThatThrownBy(() -> ClientConfig.fromMap(Map.of("max_stream_message_bytes", 2.0)))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage("max_stream_message_bytes must be an integer >= 1");
  }

  @Test
  void fromMapRefusesAnUnknownSetting() {
    assertThatThrownBy(() -> ClientConfig.fromMap(Map.of("baseUrl", "https://x")))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage("unknown setting baseUrl");
  }

  @Test
  void fromMapAcceptsJavasOtherIntegerAndFloatTypes() {
    Map<String, Object> values = new HashMap<>();
    values.put("max_retries", 3L);
    values.put("stream_backlog_limit", BigInteger.valueOf(50));
    values.put("max_connections", (short) 6);
    values.put("connect_timeout", 2.5f);
    values.put("read_timeout", 7L);
    values.put("instruments_dir", Path.of("cache", "instruments"));
    ClientConfig config = ClientConfig.fromMap(values);
    assertThat(config.maxRetries()).isEqualTo(3);
    assertThat(config.streamBacklogLimit()).isEqualTo(50);
    assertThat(config.maxConnections()).isEqualTo(6);
    assertThat(config.connectTimeout()).isEqualTo(2.5);
    assertThat(config.readTimeout()).isEqualTo(7.0);
    assertThat(config.instrumentsDir()).isEqualTo(Path.of("cache", "instruments").toString());
  }

  @Test
  void fromMapRefusesADecimalLikePython() {
    // Python's ClientConfig refuses a Decimal for a number setting (int or float only).
    assertThatThrownBy(() -> ClientConfig.fromMap(Map.of("connect_timeout", BigDecimal.ONE)))
        .hasMessage("connect_timeout must be a finite positive number");
    assertThatThrownBy(() -> ClientConfig.fromMap(Map.of("max_retries", BigDecimal.ONE)))
        .hasMessage("max_retries must be an integer >= 0");
  }

  @Test
  void fromMapRefusesAnIntegerTooLargeForJava() {
    assertThatThrownBy(() -> ClientConfig.fromMap(Map.of("max_retries", 1L << 40)))
        .hasMessage("max_retries must be an integer >= 0");
  }

  @Test
  void environmentDefaultsToTheProcessEnvironmentAndCanBeInjected() {
    assertThat(ClientConfig.defaults().environment().apply("PATH"))
        .isEqualTo(System.getenv("PATH"));
    Function<String, @Nullable String> env = Map.of("TRADESMART_CLIENT_ID", "C1")::get;
    ClientConfig config = ClientConfig.builder().environment(env).build();
    assertThat(config.environment()).isSameAs(env);
    assertThat(config.toBuilder().build().environment()).isSameAs(env);
  }

  /** A null the compiler cannot see, as a caller without null checking could pass. */
  @SuppressWarnings("NullAway")
  private static String nullString() {
    return null;
  }
}
