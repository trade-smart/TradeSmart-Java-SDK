package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.within;

import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.errors.SubscriptionLimitException;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.json.JsonWriter;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.impl.stream.Protocol;
import in.tradesmartonline.sdk.impl.stream.ReconnectPolicy;
import in.tradesmartonline.sdk.impl.stream.ScripKeys;
import in.tradesmartonline.sdk.impl.stream.SnapshotStore;
import in.tradesmartonline.sdk.impl.stream.Subscriptions;
import in.tradesmartonline.sdk.models.ConnectAck;
import in.tradesmartonline.sdk.models.DepthAck;
import in.tradesmartonline.sdk.models.DepthFeed;
import in.tradesmartonline.sdk.models.HeartbeatAck;
import in.tradesmartonline.sdk.models.OrderUpdate;
import in.tradesmartonline.sdk.models.PositionAck;
import in.tradesmartonline.sdk.models.PositionUpdate;
import in.tradesmartonline.sdk.models.StreamMessage;
import in.tradesmartonline.sdk.models.TouchlineAck;
import in.tradesmartonline.sdk.models.TouchlineFeed;
import in.tradesmartonline.sdk.models.UnknownMessage;
import in.tradesmartonline.sdk.models.UnsubscribeAck;
import in.tradesmartonline.sdk.stream.ScripKey;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The sans-IO stream protocol (sdk-behaviour.md §9.1–9.5): inbound parsing of every message type of
 * {@code specifications/test-fixtures/ws_messages.json}, the outbound requests, instrument keys,
 * the snapshot merge, the subscription registry and limit, and the reconnect delay.
 */
class StreamProtocolTest {

  private static final Path WS_MESSAGES =
      Path.of("..", "specifications", "test-fixtures", "ws_messages.json");

  /** The model of each wire {@code t} (§9.2). */
  private static final Map<String, Class<? extends StreamMessage>> MODELS =
      Map.ofEntries(
          Map.entry("ak", ConnectAck.class),
          Map.entry("tk", TouchlineAck.class),
          Map.entry("tf", TouchlineFeed.class),
          Map.entry("dk", DepthAck.class),
          Map.entry("df", DepthFeed.class),
          Map.entry("om", OrderUpdate.class),
          Map.entry("pk", PositionAck.class),
          Map.entry("pm", PositionUpdate.class),
          Map.entry("uk", UnsubscribeAck.class),
          Map.entry("udk", UnsubscribeAck.class),
          Map.entry("uok", UnsubscribeAck.class),
          Map.entry("upk", UnsubscribeAck.class),
          Map.entry("hk", HeartbeatAck.class));

  @SuppressWarnings("unchecked")
  private static Map<String, Object> fixtures() throws IOException {
    return (Map<String, Object>)
        JsonReader.parse(Files.readString(WS_MESSAGES, StandardCharsets.UTF_8));
  }

  static Stream<Arguments> fixtureMessages() throws IOException {
    List<Arguments> out = new ArrayList<>();
    for (Map.Entry<String, Object> entry : fixtures().entrySet()) {
      out.add(Arguments.of(entry.getKey(), JsonWriter.write(entry.getValue())));
    }
    return out.stream();
  }

  private static Protocol.Inbound parse(String text) {
    return Protocol.parse(text, CapturedLog.create("tradesmart.stream").log());
  }

  // --- inbound -----------------------------------------------------------------------------------

  @Test
  void theFixtureHasOneMessagePerType() throws IOException {
    List<Object> types = new ArrayList<>();
    for (Object message : fixtures().values()) {
      types.add(((Map<?, ?>) message).get("t"));
    }
    assertThat(types).containsAll(MODELS.keySet());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("fixtureMessages")
  void everyFixtureParsesToTheModelOfItsType(String name, String text) {
    CapturedLog captured = CapturedLog.create("tradesmart.stream");
    Protocol.Inbound inbound = Protocol.parse(text, captured.log());
    StreamMessage message = inbound.message();
    assertThat(message).isInstanceOf(MODELS.get(message.t()));
    assertThat(message).isNotInstanceOf(UnknownMessage.class);
    assertThat(inbound.wire()).isNotNull();
    assertThat(captured.messages("WARN")).isEmpty();
  }

  @Test
  void aDepthAckParsesTheLppBandUeAndLeAndKeepsZero() throws IOException {
    StreamMessage message = parse(JsonWriter.write(fixtures().get("dk"))).message();
    assertThat(message).isInstanceOf(DepthAck.class);
    DepthAck ack = (DepthAck) message;
    assertThat(ack.ue()).isEqualByComparingTo("32.30");
    assertThat(ack.le()).isEqualByComparingTo("0.00");
    assertThat(ack.le()).isNotNull();
  }

  @Test
  void aDepthFeedWithoutTheLppBandLeavesUeAndLeNull() throws IOException {
    StreamMessage message = parse(JsonWriter.write(fixtures().get("df"))).message();
    assertThat(message).isInstanceOf(DepthFeed.class);
    DepthFeed feed = (DepthFeed) message;
    assertThat(feed.ue()).isNull();
    assertThat(feed.le()).isNull();
  }

  @Test
  void pricesStayExact() {
    StreamMessage message =
        parse("{\"t\":\"tf\",\"e\":\"NSE\",\"tk\":\"22\",\"lp\":1156.123456789012345}").message();
    assertThat(message).isInstanceOf(TouchlineFeed.class);
    assertThat(((TouchlineFeed) message).lastPrice()).isNotNull();
    assertThat(((TouchlineFeed) message).lastPrice().toPlainString())
        .isEqualTo("1156.123456789012345");
  }

  @ParameterizedTest
  @ValueSource(strings = {"{\"t\":\"zz\",\"a\":\"1\"}", "{\"a\":\"1\"}", "{\"t\":5}"})
  void anUnknownMissingOrNonTextTypeGivesUnknownMessage(String text) {
    Protocol.Inbound inbound = parse(text);
    assertThat(inbound.message()).isInstanceOf(UnknownMessage.class);
    assertThat(inbound.message().t()).isEqualTo(text.contains("zz") ? "zz" : "");
    assertThat(inbound.message().raw()).containsKey(text.contains("\"a\"") ? "a" : "t");
  }

  @ParameterizedTest
  @ValueSource(strings = {"{not json", "[1,2]", "\"text\"", "null", ""})
  void textThatIsNotAJsonObjectGivesUnknownMessageWithTheTextKept(String text) {
    Protocol.Inbound inbound = parse(text);
    assertThat(inbound.message()).isInstanceOf(UnknownMessage.class);
    assertThat(inbound.message().t()).isEmpty();
    assertThat(inbound.message().raw()).containsExactly(Map.entry("text", text));
    assertThat(inbound.wire()).isNull();
  }

  @Test
  void aModelFailureGivesUnknownMessageAndOneWarningNamingTheFieldsOnly() {
    CapturedLog captured = CapturedLog.create("tradesmart.stream");
    Protocol.Inbound inbound =
        Protocol.parse(
            "{\"t\":\"tf\",\"e\":\"NSE\",\"tk\":\"22\",\"lp\":\"SECRETVALUE\"}", captured.log());
    assertThat(inbound.message()).isInstanceOf(UnknownMessage.class);
    assertThat(inbound.message().t()).isEqualTo("tf");
    assertThat(inbound.message().raw()).containsEntry("lp", "SECRETVALUE");
    assertThat(captured.messages("WARN")).hasSize(1);
    assertThat(captured.messages("WARN").get(0))
        .startsWith("Unparseable \"tf\" stream message delivered as UnknownMessage: ")
        .contains("lp");
    assertThat(captured.anyContains("SECRETVALUE")).isFalse();
  }

  @Test
  void aProtectedKeyFailureGivesUnknownMessageNeverAnException() {
    CapturedLog captured = CapturedLog.create("tradesmart.stream");
    Protocol.Inbound inbound =
        Protocol.parse(
            "{\"t\":\"om\",\"norenordno\":{\"x\":\"1\"},\"status\":\"Complete\"}", captured.log());
    assertThat(inbound.message()).isInstanceOf(UnknownMessage.class);
    assertThat(inbound.message().t()).isEqualTo("om");
    assertThat(captured.messages("WARN")).hasSize(1);
  }

  @Test
  void redactedKeysAreMaskedInRaw() {
    StreamMessage message = parse("{\"t\":\"zz\",\"accesstoken\":\"tok-xyz\"}").message();
    assertThat(message.raw()).containsEntry("accesstoken", "***");
  }

  // --- outbound ----------------------------------------------------------------------------------

  @Test
  void buildsEveryRequestOfSection92() {
    assertThat(Protocol.connect("U1", "tok"))
        .isEqualTo(
            "{\"t\":\"a\",\"uid\":\"U1\",\"actid\":\"U1\",\"source\":\"API\",\"accesstoken\":\"tok\"}");
    List<String> keys = List.of("NSE|22", "BSE|500325");
    assertThat(Protocol.touchline(keys)).isEqualTo("{\"t\":\"t\",\"k\":\"NSE|22#BSE|500325\"}");
    assertThat(Protocol.unsubscribeTouchline(keys))
        .isEqualTo("{\"t\":\"u\",\"k\":\"NSE|22#BSE|500325\"}");
    assertThat(Protocol.depth(keys)).isEqualTo("{\"t\":\"d\",\"k\":\"NSE|22#BSE|500325\"}");
    assertThat(Protocol.unsubscribeDepth(keys))
        .isEqualTo("{\"t\":\"ud\",\"k\":\"NSE|22#BSE|500325\"}");
    assertThat(Protocol.orders("U1")).isEqualTo("{\"t\":\"o\",\"actid\":\"U1\"}");
    assertThat(Protocol.unsubscribeOrders()).isEqualTo("{\"t\":\"uo\"}");
    assertThat(Protocol.positions("U1")).isEqualTo("{\"t\":\"p\",\"uid\":\"U1\"}");
    assertThat(Protocol.unsubscribePositions()).isEqualTo("{\"t\":\"up\"}");
    assertThat(Protocol.heartbeat()).isEqualTo("{\"t\":\"h\"}");
  }

  // --- instrument keys ---------------------------------------------------------------------------

  @Test
  void aScripKeyIsNormalisedAndPrintsAsItsWireKey() {
    ScripKey key = new ScripKey(" nse ", "22");
    assertThat(key.exchange()).isEqualTo("NSE");
    assertThat(key.token()).isEqualTo("22");
    assertThat(key).hasToString("NSE|22");
    assertThat(ScripKey.parse("mcx|432294")).isEqualTo(new ScripKey("MCX", "432294"));
  }

  @Test
  void anInvalidScripKeyIsRefusedWithoutItsValue() {
    assertThatThrownBy(() -> new ScripKey("XYZ", "SECRET1"))
        .isInstanceOf(RequestValidationException.class)
        .hasMessage("Invalid request parameters: instruments.0 (unknown exchange)")
        .hasMessageNotContaining("SECRET1");
    assertThatThrownBy(() -> new ScripKey("NSE", "2 2"))
        .isInstanceOf(RequestValidationException.class);
    assertThatThrownBy(() -> ScripKey.parse("NSE22"))
        .isInstanceOf(RequestValidationException.class);
    RequestValidationException error =
        (RequestValidationException) catchThrowable(() -> ScripKey.parse("NSE|"));
    assertThat(error.errors()).hasSize(1);
    assertThat(error.errors().get(0).loc()).containsExactly("instruments", 0);
    assertThat(error.errors().get(0).type()).isEqualTo("value_error");
    assertThat(error.errors().get(0).msg()).isEqualTo("invalid token");
  }

  @Test
  void anErrorNamesTheIndexOfTheBadItem() {
    RequestValidationException error =
        (RequestValidationException)
            catchThrowable(() -> ScripKeys.parse(List.of("NSE|22", "NSE|23", "XYZ|1")));
    assertThat(error).hasMessage("Invalid request parameters: instruments.2 (unknown exchange)");
    assertThat(error.errors().get(0).loc()).containsExactly("instruments", 2);
    assertThat(error.errors().get(0).msg()).isEqualTo("unknown exchange");
  }

  @Test
  void otherArgumentsAreRefusedAsTheContractSays() {
    for (Object bad : new Object[] {22, null, Map.of("NSE", "22"), new String[] {"NSE|22"}}) {
      RequestValidationException error =
          (RequestValidationException) catchThrowable(() -> ScripKeys.parse(bad));
      assertThat(error).as(String.valueOf(bad)).isNotNull();
      assertThat(error.errors().get(0).loc()).containsExactly("instruments", 0);
      assertThat(error.errors().get(0).msg())
          .isEqualTo("expected 'EXCH|TOKEN', (exchange, token) or a list of them");
      assertThat(error)
          .hasMessage(
              "Invalid request parameters: instruments.0 (expected 'EXCH|TOKEN', (exchange,"
                  + " token) or a list of them)");
    }
    RequestValidationException nested =
        (RequestValidationException)
            catchThrowable(() -> ScripKeys.parse(List.of("NSE|22", List.of("NSE", "23"))));
    assertThat(nested.errors().get(0).loc()).containsExactly("instruments", 1);
    assertThat(nested.errors().get(0).msg())
        .isEqualTo("expected 'EXCH|TOKEN' or (exchange, token)");
  }

  @Test
  void oneTakesExactlyOneInstrument() {
    assertThat(ScripKeys.one("nse|22")).isEqualTo(new ScripKey("NSE", "22"));
    assertThat(ScripKeys.one(new ScripKey("BSE", "1"))).hasToString("BSE|1");
    RequestValidationException error =
        (RequestValidationException) catchThrowable(() -> ScripKeys.one(List.of("NSE|22")));
    assertThat(error.errors().get(0).msg()).isEqualTo("expected one instrument");
    assertThat(error)
        .hasMessage("Invalid request parameters: instruments.0 (expected one instrument)");
    assertThatThrownBy(() -> ScripKeys.one("XYZ|1")).isInstanceOf(RequestValidationException.class);
  }

  @Test
  void aTokenWithPythonWhitespaceOrALoneSurrogateIsRefused() {
    for (String token : new String[] {"2\u001c2", "2 2", "2 2", "2 2", "2\u00852", "2\uD8002"}) {
      assertThatThrownBy(() -> ScripKey.parse("NSE|" + token))
          .as(token)
          .isInstanceOf(RequestValidationException.class);
    }
    assertThat(ScripKey.parse("NSE|2😀2").token()).isEqualTo("2😀2");
  }

  // --- snapshots (§9.3) --------------------------------------------------------------------------

  @SuppressWarnings("unchecked")
  private static Map<String, Object> wire(String json) {
    return (Map<String, Object>) JsonReader.parse(json);
  }

  @Test
  void snapshotsMergeEveryKeyButTPerExchangeAndToken() {
    SnapshotStore store = new SnapshotStore();
    store.update(wire("{\"t\":\"tk\",\"e\":\"NSE\",\"tk\":\"22\",\"lp\":\"1.00\",\"v\":\"10\"}"));
    store.update(wire("{\"t\":\"tf\",\"e\":\"NSE\",\"tk\":\"22\",\"lp\":\"2.50\"}"));
    store.update(wire("{\"t\":\"df\",\"e\":\"NSE\",\"tk\":\"22\",\"bp1\":\"2.45\"}"));
    Map<String, String> snapshot = store.get("NSE|22");
    assertThat(snapshot)
        .containsExactly(
            Map.entry("e", "NSE"),
            Map.entry("tk", "22"),
            Map.entry("lp", "2.50"),
            Map.entry("v", "10"),
            Map.entry("bp1", "2.45"));
    assertThat(snapshot).isUnmodifiable();
    assertThat(store.get("NSE|23")).isNull();
  }

  @Test
  void aSnapshotKeepsTheExactWireTextOfEveryValue() {
    SnapshotStore store = new SnapshotStore();
    store.update(
        wire(
            "{\"t\":\"tk\",\"e\":\"NSE\",\"tk\":22,\"lp\":1E+2,\"pc\":-0.50,\"ok\":true,"
                + "\"x\":null,\"n\":{\"a\":[1,\"b\"]},\"accesstoken\":\"tok\"}"));
    assertThat(store.get("NSE|22"))
        .containsEntry("tk", "22")
        .containsEntry("lp", "1E+2")
        .containsEntry("pc", "-0.50")
        .containsEntry("ok", "true")
        .containsEntry("x", "null")
        .containsEntry("n", "{\"a\":[1,\"b\"]}")
        .containsEntry("accesstoken", "***");
  }

  @Test
  void aMessageWithoutExchangeOrTokenIsIgnored() {
    SnapshotStore store = new SnapshotStore();
    store.update(wire("{\"t\":\"tk\",\"e\":\"NSE\",\"tk\":\"22\",\"lp\":\"2\"}"));
    store.update(wire("{\"t\":\"tf\",\"lp\":\"3\"}"));
    store.update(wire("{\"t\":\"tf\",\"e\":\"NSE\",\"tk\":\"\",\"lp\":\"4\"}"));
    assertThat(store.get("NSE|22")).containsEntry("lp", "2");
  }

  // --- subscriptions (§9.4) ----------------------------------------------------------------------

  @Test
  void theReplayIsTouchlineSortedDepthSortedOrdersPositions() {
    Subscriptions registry = new Subscriptions();
    registry.addClientTouchline(List.of("NSE|3", "NSE|1"));
    registry.addDepth(List.of("NSE|9", "BSE|2"));
    registry.orders(true);
    registry.positions(true);
    assertThat(registry.replay("U1"))
        .containsExactly(
            "{\"t\":\"t\",\"k\":\"NSE|1#NSE|3\"}",
            "{\"t\":\"d\",\"k\":\"BSE|2#NSE|9\"}",
            "{\"t\":\"o\",\"actid\":\"U1\"}",
            "{\"t\":\"p\",\"uid\":\"U1\"}");
    registry.removeClientTouchline(List.of("NSE|1", "NSE|3"));
    registry.orders(false);
    assertThat(registry.replay("U1"))
        .containsExactly("{\"t\":\"d\",\"k\":\"BSE|2#NSE|9\"}", "{\"t\":\"p\",\"uid\":\"U1\"}");
  }

  @Test
  void theReplaySortsByCodePointAsPythonDoes() {
    Subscriptions registry = new Subscriptions();
    // U+FF21 (a BMP character) sorts before U+1F600 (a surrogate pair) by code point, but after it
    // by UTF-16 code unit.
    registry.addClientTouchline(List.of("NSE|😀", "NSE|Ａ"));
    assertThat(registry.replay("U1")).containsExactly("{\"t\":\"t\",\"k\":\"NSE|Ａ#NSE|😀\"}");
  }

  @Test
  void allows1000SubscriptionsAndRefuses1001AKeyInBothCountsTwice() {
    assertThat(Subscriptions.MAX_SUBSCRIPTIONS).isEqualTo(1000);
    Subscriptions registry = new Subscriptions();
    List<String> keys = IntStream.range(0, 500).mapToObj(i -> "NSE|" + i).toList();
    registry.ensureCapacity(keys, List.of());
    registry.addClientTouchline(keys);
    registry.ensureCapacity(List.of(), keys);
    registry.addDepth(keys);
    registry.ensureCapacity(List.of("NSE|0"), List.of()); // already counted
    assertThatThrownBy(() -> registry.ensureCapacity(List.of(), List.of("NSE|9999")))
        .isInstanceOf(SubscriptionLimitException.class)
        .hasMessage("Subscription limit exceeded: 1001 > 1000 per connection");
  }

  // --- reconnect delay (§9.5) --------------------------------------------------------------------

  @Test
  void theReconnectDelayIsCappedExponentialWithJitter() {
    assertThat(ReconnectPolicy.delaySeconds(0, 1, 60, 0)).isEqualTo(0.5);
    assertThat(ReconnectPolicy.delaySeconds(0, 1, 60, 1)).isEqualTo(1.0);
    assertThat(ReconnectPolicy.delaySeconds(3, 1, 60, 0.5)).isEqualTo(8 * 0.75);
    assertThat(ReconnectPolicy.delaySeconds(10, 1, 60, 1)).isEqualTo(60.0);
    assertThat(ReconnectPolicy.delaySeconds(5000, 1, 60, 0)).isEqualTo(30.0);
    assertThat(ReconnectPolicy.delaySeconds(Integer.MAX_VALUE, 0.5, 8, 0)).isEqualTo(4.0);
  }

  @Test
  void thePolicyCountsAttemptsUpToTheLimitAndResets() {
    ReconnectPolicy policy = new ReconnectPolicy(2, 1.0, 60.0, () -> 0.0);
    assertThat(policy.hasAttemptsLeft()).isTrue();
    assertThat(policy.nextDelayNanos()).isEqualTo(500_000_000L);
    assertThat(policy.recordAttempt()).isEqualTo(1);
    assertThat(policy.nextDelayNanos()).isEqualTo(1_000_000_000L);
    assertThat(policy.recordAttempt()).isEqualTo(2);
    assertThat(policy.hasAttemptsLeft()).isFalse();
    policy.reset();
    assertThat(policy.attempts()).isZero();
    assertThat(policy.hasAttemptsLeft()).isTrue();

    ReconnectPolicy none = new ReconnectPolicy(0, 1.0, 60.0, () -> 0.0);
    assertThat(none.hasAttemptsLeft()).isFalse();

    ReconnectPolicy unlimited = new ReconnectPolicy(null, 1.0, 60.0, () -> 1.0);
    for (int i = 0; i < 100; i++) {
      unlimited.recordAttempt();
    }
    assertThat(unlimited.hasAttemptsLeft()).isTrue();
    assertThat(unlimited.nextDelayNanos()).isEqualTo(60_000_000_000L);
  }

  @Test
  void aHugeCapSaturatesInsteadOfOverflowing() {
    ReconnectPolicy policy = new ReconnectPolicy(null, 1e300, 1e300, () -> 1.0);
    assertThat(policy.nextDelayNanos()).isEqualTo(Long.MAX_VALUE);
    assertThat(ReconnectPolicy.delaySeconds(0, 0.001, 60, 0.5)).isCloseTo(0.00075, within(1e-15));
  }
}
