package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.errors.APIException;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.OrderRejectedException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.RateLimitException;
import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.errors.ServerException;
import in.tradesmartonline.sdk.impl.call.SuccessWords;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.wire.JData;
import in.tradesmartonline.sdk.impl.wire.PriceText;
import in.tradesmartonline.sdk.impl.wire.RequestNames;
import in.tradesmartonline.sdk.impl.wire.RequestNames.CanonicalName;
import in.tradesmartonline.sdk.params.Expect;
import in.tradesmartonline.sdk.params.RequestParams;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code request_names.json} (§2.5). {@link #vector} checks what the wire layer decides: the
 * canonical name, the state-changing flag (the caller's flag or a state-changing name), the rate
 * group, the refused names, the body the encoder writes for the payload with {@code uid} appended
 * and the values as wire strings, nested objects and lists kept in order ({@code null} is a
 * programming error), and the success words and required ack field as {@code SuccessWords} gives
 * them. {@link #throughRequest} drives the client's {@code request()} over the in-memory transport
 * and checks every field by behaviour: the endpoint and body sent, {@code success_stats} (each word
 * succeeds; {@code Ok} does not when it is not listed), {@code requires_ack_id} (the word without
 * it is unknown), {@code allow_empty} false (a {@code Not_Ok} "no data" reply is an error), {@code
 * expect} (the other shape is refused), {@code state_changing} (a 503 is retried only on a read)
 * and {@code rate_group} (which limit refuses).
 */
class RequestNamesVectorsTest {

  private static final String CLIENT_ID = "TEST123";
  private static final String UNAVAILABLE = "Service Unavailable";

  static Stream<Arguments> cases() {
    return VectorFiles.load("request_names.json").cases().stream()
        .map(c -> Arguments.of(c.name(), c));
  }

  /** What one {@code request()} did: its result or error, and the transport's requests. */
  private record Run(@Nullable Object result, @Nullable Throwable error, InMemoryTransport sent) {}

  private static Run run(
      ClientConfig config,
      String endpoint,
      Map<String, ?> payload,
      RequestParams params,
      InMemoryTransport.Reply... replies) {
    Harness h = new Harness();
    h.transport.reply(replies);
    TradeSmart.Options options =
        TradeSmart.Options.builder().accessToken("synthetic-token").config(config).build();
    try (TradeSmart ts = TestClients.sync(CLIENT_ID, options, h.wiring())) {
      return new Run(ts.request(endpoint, payload, params), null, h.transport);
    } catch (RuntimeException e) {
      return new Run(null, e, h.transport);
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void throughRequest(String name, VectorFiles.VectorCase c) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    String endpoint = (String) input.get("endpoint");
    Map<String, @Nullable Object> payload = clientPayload((List<?>) input.get("payload"));
    Expect expect = NotOkClassificationVectorsTest.expect(input.get("expect"));
    RequestParams params =
        RequestParams.builder()
            .stateChanging((Boolean) input.get("state_changing"))
            .expect(expect)
            .build();
    ClientConfig config = ClientConfig.defaults();
    Object error = expected.get("error");
    if (error != null) {
      Run refused = run(config, endpoint, payload, params);
      assertThat(refused.error())
          .isInstanceOf(
              "ConfigurationError".equals(error)
                  ? ConfigurationException.class
                  : IllegalArgumentException.class);
      assertThat(refused.sent().count()).as("nothing sent").isZero();
      return;
    }
    assertThat(expected.get("allow_empty")).isEqualTo(false);
    assertThat(NotOkClassificationVectorsTest.expect(expected.get("expect"))).isEqualTo(expect);
    String canonical = (String) expected.get("endpoint");
    boolean stateChanging = (Boolean) expected.get("state_changing");
    List<?> stats = (List<?>) expected.get("success_stats");
    String ackField = (String) expected.get("requires_ack_id");

    // The endpoint and body sent; each success word succeeds.
    for (Object stat : stats) {
      String reply =
          expect == Expect.LIST
              ? "[]"
              : "{\"stat\":\""
                  + stat
                  + "\""
                  + (ackField == null ? "" : ",\"" + ackField + "\":\"1\"")
                  + "}";
      Run ok = run(config, endpoint, payload, params, InMemoryTransport.ok(reply));
      assertThat(ok.error()).as("success on " + stat).isNull();
      assertThat(ok.sent().count()).isOne();
      assertThat(ok.sent().requests().get(0).uri().getPath())
          .isEqualTo("/NorenWClientAPIv2/" + canonical);
      assertThat(ok.sent().body(0)).isEqualTo(expected.get("body"));
      assertThat(ok.sent().stateChangingFlags()).containsExactly(stateChanging);
    }
    // Ok is not a success where it is not listed.
    if (!stats.contains("Ok")) {
      Run okWord =
          run(
              config,
              endpoint,
              payload,
              params,
              InMemoryTransport.ok("{\"stat\":\"Ok\",\"al_id\":\"1\"}"));
      assertThat(okWord.error()).isInstanceOf(OrderStatusUnknownException.class);
    }
    // The required ack field.
    if (ackField != null) {
      Run noAck =
          run(
              config,
              endpoint,
              payload,
              params,
              InMemoryTransport.ok("{\"stat\":\"" + stats.get(0) + "\"}"));
      assertThat(noAck.error()).isInstanceOf(OrderStatusUnknownException.class);
    }
    // allow_empty is false: "no data" is an error, never an empty list.
    Run noData =
        run(
            config,
            endpoint,
            payload,
            params,
            InMemoryTransport.ok("{\"stat\":\"Not_Ok\",\"emsg\":\"no data\"}"));
    assertThat(noData.error())
        .isExactlyInstanceOf(stateChanging ? OrderRejectedException.class : APIException.class);
    // expect: the other shape is refused.
    String otherShape = expect == Expect.LIST ? "{\"stat\":\"Ok\"}" : "[]";
    Run wrongShape = run(config, endpoint, payload, params, InMemoryTransport.ok(otherShape));
    if (stateChanging || !stats.contains("Ok")) {
      assertThat(wrongShape.error()).isInstanceOf(OrderStatusUnknownException.class);
    } else {
      assertThat(wrongShape.error()).isInstanceOf(ResponseParseException.class);
    }
    // state_changing: a 503 is retried only on a read.
    Run unavailable =
        run(
            config,
            endpoint,
            payload,
            params,
            InMemoryTransport.status(503, UNAVAILABLE),
            InMemoryTransport.status(503, UNAVAILABLE),
            InMemoryTransport.status(503, UNAVAILABLE));
    assertThat(unavailable.sent().count()).isEqualTo(stateChanging ? 1 : 3);
    assertThat(unavailable.error())
        .isInstanceOf(stateChanging ? OrderStatusUnknownException.class : ServerException.class);
    // rate_group: the limit that refuses in raise mode (the limiter clock is frozen).
    assertRateGroup(
        endpoint,
        payload,
        params,
        expect,
        (String) stats.get(0),
        (String) expected.get("rate_group"));
  }

  /** {@code successWord}: the vector's own success word (its {@code success_stats}). */
  private static void assertRateGroup(
      String endpoint,
      Map<String, ?> payload,
      RequestParams params,
      Expect expect,
      String successWord,
      @Nullable String group) {
    int allowed =
        group == null
            ? 101
            : switch (group) {
              case "orders" -> 10;
              case "option_chain" -> 5;
              default -> 100;
            };
    Harness h = new Harness();
    String reply =
        expect == Expect.LIST ? "[]" : "{\"stat\":\"" + successWord + "\",\"al_id\":\"1\"}";
    for (int i = 0; i < allowed; i++) {
      h.transport.reply(InMemoryTransport.ok(reply));
    }
    ClientConfig config = ClientConfig.builder().rateLimitMode("raise").build();
    TradeSmart.Options options =
        TradeSmart.Options.builder().accessToken("synthetic-token").config(config).build();
    try (TradeSmart ts = TestClients.sync(CLIENT_ID, options, h.wiring())) {
      for (int i = 0; i < allowed; i++) {
        ts.request(endpoint, payload, params);
      }
      if (group != null) {
        assertThatThrownBy(() -> ts.request(endpoint, payload, params))
            .isInstanceOf(RateLimitException.class)
            .hasMessageStartingWith("client-side rate limit for " + group + " (");
      }
    }
    assertThat(h.transport.count()).isEqualTo(allowed);
  }

  /**
   * The vector payload as a caller hands it to {@code request()}: booleans and text as they are, a
   * JSON integer as a {@code Long}, any other JSON number as a {@code BigDecimal} (a {@code double}
   * has no exact wire form in Java), nested objects and lists as maps and lists, and {@code null}
   * as {@code null}.
   */
  private static Map<String, @Nullable Object> clientPayload(List<?> pairs) {
    Map<String, @Nullable Object> payload = new LinkedHashMap<>();
    for (Object pair : pairs) {
      List<?> kv = (List<?>) pair;
      payload.put((String) kv.get(0), clientValue(kv.get(1)));
    }
    return payload;
  }

  /** A vector value as a caller writes it; nested objects and lists (§2.5) keep their order. */
  private static @Nullable Object clientValue(@Nullable Object value) {
    if (value instanceof JsonNumber n) {
      return n.text().matches("-?[0-9]+") ? Long.valueOf(n.text()) : new BigDecimal(n.text());
    }
    if (value instanceof Map<?, ?> map) {
      Map<String, @Nullable Object> out = new LinkedHashMap<>();
      map.forEach((k, v) -> out.put((String) k, clientValue(v)));
      return out;
    }
    if (value instanceof List<?> list) {
      List<@Nullable Object> out = new ArrayList<>();
      list.forEach(item -> out.add(clientValue(item)));
      return out;
    }
    return value;
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    String endpoint = (String) input.get("endpoint");
    Object error = expected.get("error");

    if ("ConfigurationError".equals(error)) {
      assertThatThrownBy(() -> RequestNames.canonical(endpoint))
          .isInstanceOf(ConfigurationException.class)
          .hasMessageNotContaining(endpoint.strip());
      return;
    }
    CanonicalName canonical = RequestNames.canonical(endpoint);
    Map<String, @Nullable Object> payload = wirePayload((List<?>) input.get("payload"));
    if ("TypeError".equals(error)) {
      assertThatThrownBy(() -> JData.encode(payload)).isInstanceOf(IllegalArgumentException.class);
      return;
    }
    assertThat(error).isNull();
    assertThat(canonical.endpoint()).isEqualTo(expected.get("endpoint"));
    boolean callerFlag = (Boolean) input.get("state_changing");
    assertThat(callerFlag || canonical.stateChanging()).isEqualTo(expected.get("state_changing"));
    assertThat(canonical.rateGroup()).isEqualTo(expected.get("rate_group"));
    assertThat(SuccessWords.ackField(canonical.endpoint()))
        .isEqualTo(expected.get("requires_ack_id"));
    for (Object word : (List<?>) expected.get("success_stats")) {
      assertThat(SuccessWords.isSuccess(canonical.endpoint(), word)).as("%s", word).isTrue();
    }
    assertThat(new String(JData.encode(payload), StandardCharsets.UTF_8))
        .isEqualTo(expected.get("body"));
  }

  private static final java.util.Set<String> ORDERS_GROUP =
      java.util.Set.of(
          "PlaceOrder", "PlaceMultiOrder", "ModifyOrder", "CancelOrder", "ExitSNOOrder");

  @Test
  void onlyTheFifteenWritesAreStateChangingByName() {
    for (String name :
        List.of(
            "PlaceOrder",
            "PlaceMultiOrder",
            "ModifyOrder",
            "CancelOrder",
            "ExitSNOOrder",
            "GenAcsTok",
            "PlaceGTTOrder",
            "ModifyGTTOrder",
            "CancelGTTOrder",
            "PlaceOCOOrder",
            "ModifyOCOOrder",
            "CancelOCOOrder",
            "PlaceIceBergOrder",
            "ModifyIceBergOrder",
            "CancelIceBergOrder")) {
      assertThat(RequestNames.canonical(name.toLowerCase(java.util.Locale.ROOT)))
          .isEqualTo(new CanonicalName(name, true, ORDERS_GROUP.contains(name) ? "orders" : null));
    }
    assertThat(RequestNames.canonical("GetQuotes").stateChanging()).isFalse();
    assertThat(RequestNames.canonical("tpseries"))
        .isEqualTo(new CanonicalName("TPSeries", false, "tpseries"));
  }

  @Test
  void pythonWhitespaceIsTrimmedBeforeTheSlashes() {
    // U+00A0 and U+0085 are whitespace for Python's str.strip(), not for Java's String.strip().
    assertThat(RequestNames.canonical(" /placeorder/\u0085").endpoint()).isEqualTo("PlaceOrder");
    // Slashes are trimmed once, after the whitespace: a space inside them stays and is refused.
    assertThatThrownBy(() -> RequestNames.canonical("/ PlaceOrder /"))
        .isInstanceOf(ConfigurationException.class);
    assertThat(RequestNames.canonical("//Limits//").endpoint()).isEqualTo("Limits");
  }

  /**
   * The vector payload as the client's {@code request()} turns it into wire strings: booleans
   * {@code Yes}/{@code No}, a JSON number through its integer or decimal text, then {@code uid}
   * appended when absent. A {@code null} stays {@code null} for the encoder to refuse.
   */
  private static Map<String, @Nullable Object> wirePayload(List<?> pairs) {
    Map<String, @Nullable Object> payload = new LinkedHashMap<>();
    for (Object pair : pairs) {
      List<?> kv = (List<?>) pair;
      String key = (String) kv.get(0);
      Object value = kv.get(1);
      if (value instanceof Boolean b) {
        payload.put(key, b ? "Yes" : "No");
      } else if (value instanceof JsonNumber n) {
        Object number =
            n.text().matches("-?[0-9]+") ? Long.valueOf(n.text()) : new BigDecimal(n.text());
        payload.put(key, PriceText.of(number, key));
      } else {
        payload.put(key, value);
      }
    }
    payload.putIfAbsent("uid", CLIENT_ID);
    return payload;
  }
}
