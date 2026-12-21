package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Buildup;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.errors.APIException;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.NetworkException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.RequestTimeoutException;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.errors.ServerException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.call.CallSpec;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.call.RateLimiter;
import in.tradesmartonline.sdk.impl.call.Sleeper;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.json.JsonWriter;
import in.tradesmartonline.sdk.impl.models.ParseContext;
import in.tradesmartonline.sdk.impl.transport.PreparedRequest;
import in.tradesmartonline.sdk.impl.transport.RawResponse;
import in.tradesmartonline.sdk.impl.transport.Transport;
import in.tradesmartonline.sdk.params.Expect;
import in.tradesmartonline.sdk.params.RequestParams;
import in.tradesmartonline.sdk.stream.StreamState;
import in.tradesmartonline.sdk.support.FakeSleeper;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import in.tradesmartonline.sdk.support.LoopbackServer;
import in.tradesmartonline.sdk.support.Poll;
import in.tradesmartonline.sdk.support.TestEnvironment;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code TradeSmart}'s core (§2.2, §2.5, §5.2, §5.6, §6.1-6.4): construction, the token rules, the
 * closed client, {@code request()}, interruption, {@code generateSession} and the SDK's threads
 * after {@code close()}. Isolated: the thread checks look at every live thread.
 */
@Isolated
class ClientCoreTest {

  private static final String ID = "TEST123";
  private static final String TOKEN = "synthetic-token";
  private static final RequestParams READ = RequestParams.builder().stateChanging(false).build();
  private static final RequestParams WRITE = RequestParams.builder().stateChanging(true).build();
  private static final String ACK =
      "{\"stat\":\"Ok\",\"norenordno\":\"26111000000001\",\"request_time\":\"10:00:00 10-11-2026\"}";

  private static TradeSmart client(Harness h) {
    return client(h, TradeSmart.Options.builder().accessToken(TOKEN));
  }

  private static TradeSmart client(Harness h, TradeSmart.Options.Builder options) {
    return TestClients.sync(ID, options.build(), h.wiring());
  }

  private static Map<String, Object> exch() {
    return Map.of("exch", "NSE");
  }

  // ---------------------------------------------------------------- construction, token

  @Test
  void anEmptyClientIdIsAConfigurationError() {
    assertThatThrownBy(() -> new TradeSmart(""))
        .isInstanceOf(ConfigurationException.class)
        .hasMessage("client_id must not be empty");
    Harness h = new Harness();
    assertThatThrownBy(() -> TestClients.sync("", TradeSmart.Options.builder().build(), h.wiring()))
        .isInstanceOf(ConfigurationException.class);
  }

  @Test
  void aTokenThatCannotBeSentIsRefusedAtOnceAndTheOldTokenIsKept() {
    Harness h = new Harness();
    try (TradeSmart ts = client(h)) {
      assertThatThrownBy(() -> ts.setAccessToken("bad token"))
          .isInstanceOf(ConfigurationException.class)
          .hasMessageContaining("printable ASCII")
          .hasMessageNotContaining("bad token");
      assertThatThrownBy(() -> ts.setAccessToken(AccessToken.of("tab\tbed", OffsetDateTime.now())))
          .isInstanceOf(ConfigurationException.class);
      h.transport.reply(InMemoryTransport.ok("{\"stat\":\"Ok\"}"));
      ts.request("UserDetails", Map.of(), READ);
      assertThat(h.transport.requests().get(0).headers())
          .containsEntry("Authorization", "Bearer " + TOKEN);
    }
    assertThatThrownBy(() -> client(h, TradeSmart.Options.builder().accessToken("tokén")).close())
        .isInstanceOf(ConfigurationException.class);
  }

  @Test
  void aTextTokenIsStrippedAndABlankOneIsNoToken() {
    Harness h = new Harness();
    try (TradeSmart ts = client(h, TradeSmart.Options.builder().accessToken("  \n"))) {
      assertThatThrownBy(() -> ts.request("UserDetails", Map.of(), READ))
          .isInstanceOf(AuthenticationException.class)
          .hasMessageContaining("No access token set");
      assertThat(h.transport.count()).isZero();
      ts.setAccessToken(" " + TOKEN + "\n");
      h.transport.reply(InMemoryTransport.ok("{\"stat\":\"Ok\"}"));
      ts.request("UserDetails", Map.of(), READ);
      assertThat(h.transport.requests().get(0).headers())
          .containsEntry("Authorization", "Bearer " + TOKEN);
    }
  }

  @Test
  void anExpiredAccessTokenSendsNothing() {
    Harness h = new Harness();
    AccessToken expired = AccessToken.of(TOKEN, OffsetDateTime.now().minusDays(3));
    try (TradeSmart ts = client(h, TradeSmart.Options.builder().accessToken(expired))) {
      assertThat(ts.accessToken()).isSameAs(expired);
      assertThatThrownBy(() -> ts.request("UserDetails", Map.of(), READ))
          .isInstanceOf(AuthenticationException.class)
          .hasMessageContaining("Access token expired at")
          .hasMessageContaining("06:00 IST");
      assertThat(h.transport.count()).isZero();
    }
  }

  @Test
  void withTheExpiryCheckOffAnExpiredTokenIsSent() {
    Harness h = new Harness();
    AccessToken expired = AccessToken.of(TOKEN, OffsetDateTime.now().minusDays(3));
    ClientConfig config = ClientConfig.builder().checkTokenExpiry(false).build();
    try (TradeSmart ts =
        client(h, TradeSmart.Options.builder().accessToken(expired).config(config))) {
      h.transport.reply(InMemoryTransport.ok("{\"stat\":\"Ok\"}"));
      ts.request("UserDetails", Map.of(), READ);
      assertThat(h.transport.count()).isOne();
    }
  }

  @Test
  void withoutATokenNothingIsSentAndAnOrderLogsNotSent() {
    Harness h = new Harness();
    try (TradeSmart ts = client(h, TradeSmart.Options.builder())) {
      assertThat(ts.accessToken()).isNull();
      assertThatThrownBy(() -> ts.request("placeorder", exch(), WRITE))
          .isInstanceOf(AuthenticationException.class)
          .hasMessageContaining("generateSession()")
          .hasMessageContaining("setAccessToken()");
      assertThat(h.transport.count()).isZero();
      assertThat(h.outcomeLines()).containsExactly("PlaceOrder not_sent order_id=-");
      assertThat(h.outcomeWarnings()).isEmpty();
    }
  }

  @Test
  void toStringShowsTheClientIdAndNeverTheToken() {
    Harness h = new Harness();
    try (TradeSmart ts = client(h)) {
      assertThat(ts.toString()).isEqualTo("TradeSmart(client_id=TEST123, environment=production)");
      assertThat(ts.clientId()).isEqualTo(ID);
      assertThat(ts.config())
          .isEqualTo(
              ClientConfig.defaults().toBuilder()
                  .apiEnvironment(ApiEnvironment.PRODUCTION)
                  .build());
    }
  }

  // ---------------------------------------------------------------- closing

  @Test
  void afterCloseNothingIsSentAndAnOrderLogsNotSent() {
    Harness h = new Harness();
    TradeSmart ts = client(h);
    ts.close();
    ts.close(); // idempotent
    assertThat(h.transport.isClosed()).isTrue();
    assertThatThrownBy(() -> ts.request("Limits", Map.of(), READ))
        .isInstanceOf(ConfigurationException.class)
        .hasMessage("client is closed; create a new client");
    assertThatThrownBy(() -> ts.request("PlaceOrder", exch(), WRITE))
        .isInstanceOf(ConfigurationException.class)
        .hasMessage("client is closed; create a new client");
    assertThat(h.transport.count()).isZero();
    assertThat(h.outcomeLines()).containsExactly("PlaceOrder not_sent order_id=-");
  }

  @Test
  void tryWithResourcesClosesTheClient() {
    Harness h = new Harness();
    TradeSmart outside;
    try (TradeSmart ts = client(h)) {
      outside = ts;
    }
    assertThat(h.transport.isClosed()).isTrue();
    assertThatThrownBy(() -> outside.request("Limits", Map.of(), READ))
        .hasMessage("client is closed; create a new client");
  }

  // ---------------------------------------------------------------- request()

  @Test
  void requestCanonicalisesAnOrderNameAndNeverRetriesIt() {
    Harness h = new Harness();
    h.transport.reply(
        InMemoryTransport.status(503, "Service Unavailable"),
        InMemoryTransport.status(503, "Service Unavailable"),
        InMemoryTransport.status(503, "Service Unavailable"));
    try (TradeSmart ts = client(h)) {
      assertThatThrownBy(() -> ts.request("placeorder", exch(), READ))
          .isInstanceOf(OrderStatusUnknownException.class)
          .hasMessageContaining("check orders()");
    }
    assertThat(h.transport.count()).isOne();
    URI uri = h.transport.requests().get(0).uri();
    assertThat(uri.toString())
        .isEqualTo("https://v2api.tradesmartonline.in/NorenWClientAPIv2/PlaceOrder");
    assertThat(h.transport.stateChangingFlags()).containsExactly(true);
    assertThat(h.outcomeLines()).containsExactly("PlaceOrder unknown order_id=-");
  }

  @Test
  void aReadIsRetriedOnA503AndAStateChangingRequestIsNot() {
    Harness h = new Harness();
    for (int i = 0; i < 4; i++) {
      h.transport.reply(InMemoryTransport.status(503, "Service Unavailable"));
    }
    try (TradeSmart ts = client(h)) {
      assertThatThrownBy(() -> ts.request("Limits", Map.of(), READ))
          .isInstanceOf(ServerException.class);
      assertThat(h.transport.count()).isEqualTo(3);
      assertThatThrownBy(() -> ts.request("Limits", Map.of(), WRITE))
          .isInstanceOf(OrderStatusUnknownException.class);
      assertThat(h.transport.count()).isEqualTo(4);
      assertThat(h.outcomeLines()).as("Limits is not an order endpoint").isEmpty();
    }
  }

  @Test
  void requestSendsTheWireTextInTheCallersOrderWithUidLast() {
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok("{\"stat\":\"Ok\"}"));
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("flag", true);
    payload.put("off", false);
    payload.put("count", 5);
    payload.put("big", 12345678901234567L);
    payload.put("price", new BigDecimal("101.10"));
    payload.put("text", "M&M+1%");
    try (TradeSmart ts = client(h)) {
      ts.request(" /Custom/ ", payload, READ);
    }
    assertThat(h.transport.body(0))
        .isEqualTo(
            "jData={\"flag\":\"Yes\",\"off\":\"No\",\"count\":\"5\",\"big\":\"12345678901234567\","
                + "\"price\":\"101.10\",\"text\":\"M%26M%2B1%25\",\"uid\":\"TEST123\"}");
    assertThat(h.transport.requests().get(0).uri().getPath())
        .isEqualTo("/NorenWClientAPIv2/Custom");
  }

  @Test
  void aGivenUidIsKept() {
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok("{\"stat\":\"Ok\"}"));
    try (TradeSmart ts = client(h)) {
      ts.request("Limits", Map.of("uid", "OTHER1"), READ);
    }
    assertThat(h.transport.body(0)).isEqualTo("jData={\"uid\":\"OTHER1\"}");
  }

  static Stream<Arguments> refusedValues() {
    Map<String, @Nullable Object> withNull = new HashMap<>();
    withNull.put("actid", null);
    Map<String, @Nullable Object> nestedNull = new LinkedHashMap<>();
    nestedNull.put("var_name", "x");
    nestedNull.put("d", null);
    List<Object> cycle = new ArrayList<>();
    cycle.add(cycle);
    Object deep = "x";
    for (int i = 0; i <= 101; i++) {
      deep = List.of(deep);
    }
    return Stream.of(
        Arguments.of("Double", Map.of("prc", 101.5d)),
        Arguments.of("Float", Map.of("prc", 1.5f)),
        Arguments.of("null", withNull),
        Arguments.of("null in a nested map", Map.of("legs", List.of(nestedNull))),
        Arguments.of("null in a nested list", Map.of("legs", Arrays.asList("a", null))),
        Arguments.of("Double in a nested map", Map.of("legs", Map.of("prc", 101.5d))),
        Arguments.of("nested key not a String", Map.of("legs", Map.of(1, "a"))),
        Arguments.of("a cycle", Map.of("legs", cycle)),
        Arguments.of("nested too deeply", Map.of("legs", deep)),
        Arguments.of("BigInteger", Map.of("x", BigInteger.TEN)),
        Arguments.of("Object", Map.of("x", new Object())));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("refusedValues")
  void aValueWithoutAWireFormIsAProgrammingErrorAndNothingIsSent(
      String name, Map<String, ?> payload) {
    Harness h = new Harness();
    try (TradeSmart ts = client(h)) {
      assertThatThrownBy(() -> ts.request("PlaceOrder", payload, WRITE))
          .isInstanceOf(IllegalArgumentException.class)
          // Only the top-level key is named: a nested path or value could carry a secret.
          .hasMessageStartingWith(
              "request() payload value for '" + payload.keySet().iterator().next() + "'")
          .hasMessageNotContaining("var_name");
    }
    assertThat(h.transport.count()).isZero();
    assertThat(h.outcomeLines()).as("refused before the logged block").isEmpty();
  }

  /** §2.5, §3.2 (the OCO bodies): a nested object or list keeps its key and item order. */
  @Test
  void aNestedPayloadIsSentInItsOwnOrder() {
    Harness h = new Harness();
    h.transport.reply(
        InMemoryTransport.ok("{\"stat\":\"OI created\",\"al_id\":\"26111800000001\"}"));
    Map<String, Object> first = new LinkedHashMap<>();
    first.put("var_name", "x");
    first.put("d", "1430");
    Map<String, Object> second = new LinkedHashMap<>();
    second.put("var_name", "y");
    second.put("d", "1170");
    Map<String, Object> order = new LinkedHashMap<>();
    order.put("tsym", "RELIANCE-EQ");
    order.put("qty", "1");
    order.put("prc", "1440");
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("tsym", "RELIANCE-EQ");
    payload.put("oivariable", List.of(first, second));
    payload.put("place_order_params", order);
    try (TradeSmart ts = client(h)) {
      ts.request("PlaceOCOOrder", payload, WRITE);
    }
    // request_names.json "place_oco_nested_payload_is_kept_in_order".
    assertThat(h.transport.body(0))
        .isEqualTo(
            "jData={\"tsym\":\"RELIANCE-EQ\",\"oivariable\":[{\"var_name\":\"x\",\"d\":\"1430\"},"
                + "{\"var_name\":\"y\",\"d\":\"1170\"}],\"place_order_params\":{\"tsym\":"
                + "\"RELIANCE-EQ\",\"qty\":\"1\",\"prc\":\"1440\"},\"uid\":\"TEST123\"}");
    // An OCO write is an order endpoint whose line names the acknowledged al_id (§5.6).
    assertThat(h.outcomeLines()).containsExactly("PlaceOCOOrder accepted al_id=26111800000001");
  }

  @Test
  void nestedValuesBecomeWireTextAtAnyDepth() {
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok("{\"stat\":\"Ok\"}"));
    Map<String, Object> leg = new LinkedHashMap<>();
    leg.put("amo", true);
    leg.put("qty", 5);
    leg.put("big", 12345678901234567L);
    leg.put("prc", new BigDecimal("101.10"));
    leg.put("tsym", "M&M+1%");
    leg.put("empty", List.of(Map.of(), List.of()));
    try (TradeSmart ts = client(h)) {
      ts.request("Custom", Map.of("legs", List.of(leg)), READ);
    }
    assertThat(h.transport.body(0))
        .isEqualTo(
            "jData={\"legs\":[{\"amo\":\"Yes\",\"qty\":\"5\",\"big\":\"12345678901234567\","
                + "\"prc\":\"101.10\",\"tsym\":\"M%26M%2B1%25\",\"empty\":[{},[]]}],"
                + "\"uid\":\"TEST123\"}");
  }

  @Test
  void aLoneSurrogateAtAnyDepthIsRefusedOnItsTopLevelKey() {
    Harness h = new Harness();
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("tsym", "RELIANCE-EQ");
    payload.put("place_order_params", Map.of("tsym", "A\ud800"));
    payload.put("oivariable", List.of(Map.of("var\udc00", "x")));
    try (TradeSmart ts = client(h)) {
      assertThatThrownBy(() -> ts.request("PlaceOrder", payload, WRITE))
          .isInstanceOfSatisfying(
              RequestValidationException.class,
              e -> {
                assertThat(e.errors())
                    .extracting(RequestValidationException.FieldError::loc)
                    .containsExactly(List.of("oivariable"), List.of("place_order_params"));
                assertThat(e.errors())
                    .extracting(RequestValidationException.FieldError::type)
                    .containsOnly("string_unicode");
              });
    }
    assertThat(h.transport.count()).isZero();
    assertThat(h.outcomeLines()).containsExactly("PlaceOrder not_sent order_id=-");
  }

  /** §2.5 → §7.3, as Python and JavaScript: an enum is sent as its wire code. */
  @Test
  void openAndValueEnumsAreSentAsTheirWireCodeAtAnyDepth() {
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok("{\"stat\":\"Ok\"}"));
    Map<String, Object> leg = new LinkedHashMap<>();
    leg.put("trantype", TransactionType.BUY);
    leg.put("state", StreamState.CONNECTED);
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("exch", Exchange.NSE);
    payload.put("prd", Product.CNC);
    payload.put("unknown", Exchange.of("XYZ"));
    payload.put("trend", Buildup.LONG_BUILDUP);
    payload.put("legs", List.of(leg));
    try (TradeSmart ts = client(h)) {
      ts.request("Custom", payload, READ);
    }
    assertThat(h.transport.body(0))
        .isEqualTo(
            "jData={\"exch\":\"NSE\",\"prd\":\"C\",\"unknown\":\"XYZ\",\"trend\":\"long_buildup\","
                + "\"legs\":[{\"trantype\":\"B\",\"state\":\""
                + StreamState.CONNECTED.value()
                + "\"}],\"uid\":\"TEST123\"}");
  }

  /** A known name keeps its own rate group, whatever the spec says (CallSpec's guard). */
  @Test
  void aKnownNameKeepsItsOwnRateGroup() {
    assertThat(
            CallSpec.builder("PlaceOrder", Map.of(), r -> r)
                .rateGroup("quotes")
                .build()
                .rateGroup())
        .isEqualTo("orders");
    assertThat(CallSpec.builder("placeorder", Map.of(), r -> r).build().rateGroup())
        .isEqualTo("orders");
    assertThat(CallSpec.builder("Custom", Map.of(), r -> r).rateGroup("quotes").build().rateGroup())
        .isEqualTo("quotes");
  }

  @Test
  void aHugeDecimalExponentIsRefusedNeverExpanded() {
    Harness h = new Harness();
    try (TradeSmart ts = client(h)) {
      assertThatThrownBy(
              () -> ts.request("Custom", Map.of("prc", new BigDecimal("1E+2147483647")), READ))
          .isInstanceOf(RequestValidationException.class);
      assertThatThrownBy(() -> ts.request("Custom", Map.of("prc", new BigDecimal("1E-5000")), READ))
          .isInstanceOf(RequestValidationException.class);
    }
    assertThat(h.transport.count()).isZero();
  }

  @Test
  void aLoneSurrogateIsRefusedBeforeSendingAndAnOrderLogsNotSent() {
    Harness h = new Harness();
    try (TradeSmart ts = client(h)) {
      assertThatThrownBy(() -> ts.request("PlaceOrder", Map.of("tsym", "A\ud800"), WRITE))
          .isInstanceOf(RequestValidationException.class);
    }
    assertThat(h.transport.count()).isZero();
    assertThat(h.outcomeLines()).containsExactly("PlaceOrder not_sent order_id=-");
  }

  @Test
  void aMissingStateChangingFlagIsRefusedBeforeSending() {
    Harness h = new Harness();
    try (TradeSmart ts = client(h)) {
      assertThatThrownBy(() -> ts.request("Limits", Map.of(), RequestParams.builder().build()))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("stateChanging");
    }
    assertThat(h.transport.count()).isZero();
  }

  @Test
  void aBadEndpointNameIsAConfigurationErrorAndNothingIsSent() {
    Harness h = new Harness();
    try (TradeSmart ts = client(h)) {
      for (String bad : List.of("Place.Order", "api/PlaceOrder", " / ", "PlaceOrder2")) {
        assertThatThrownBy(() -> ts.request(bad, Map.of(), WRITE))
            .isInstanceOf(ConfigurationException.class);
      }
    }
    assertThat(h.transport.count()).isZero();
    assertThat(h.outcomeLines()).isEmpty();
  }

  @Test
  void requestReturnsTheParsedBodyWithExactNumbers() {
    Harness h = new Harness();
    h.transport.reply(
        InMemoryTransport.ok(
            "{\"stat\":\"Ok\",\"norenordno\":26111500000123,\"v\":12345678901234567,"
                + "\"prc\":1E+2,\"list\":[1.50,\"x\",null,true]}"),
        InMemoryTransport.ok("[{\"a\":1}]"));
    try (TradeSmart ts = client(h)) {
      Object body = ts.request("Custom", Map.of(), READ);
      assertThat(body).isInstanceOf(Map.class);
      Map<?, ?> map = (Map<?, ?>) body;
      assertThat(map.get("norenordno")).isEqualTo(new BigDecimal("26111500000123"));
      assertThat(map.get("v")).isEqualTo(new BigDecimal("12345678901234567"));
      assertThat(((BigDecimal) map.get("prc")).toPlainString()).isEqualTo("100");
      assertThat(new ArrayList<Object>((List<?>) map.get("list")))
          .containsExactly(new BigDecimal("1.50"), "x", null, true);
      assertThatThrownBy(map::clear).isInstanceOf(UnsupportedOperationException.class);
      Object list =
          ts.request(
              "Custom",
              Map.of(),
              RequestParams.builder().stateChanging(false).expect(Expect.LIST).build());
      assertThat(new ArrayList<Object>((List<?>) list))
          .containsExactly(Map.of("a", BigDecimal.ONE));
    }
  }

  /**
   * A number whose exponent or scale is out of {@code BigDecimal}'s safe range stays its text: the
   * body never exposes an unbounded decimal (the rule of C1's {@code JsonNumber.exactValue}).
   */
  @Test
  void requestKeepsANumberOutOfRangeAsItsText() {
    Harness h = new Harness();
    h.transport.reply(
        InMemoryTransport.ok(
            "{\"stat\":\"Ok\",\"a\":1E2147483648,\"b\":1.0E2147483649,\"c\":1E-2147483648,"
                + "\"d\":[1E+2]}"));
    try (TradeSmart ts = client(h)) {
      Map<?, ?> map = (Map<?, ?>) ts.request("Custom", Map.of(), READ);
      assertThat(map.get("a")).isEqualTo("1E2147483648");
      assertThat(map.get("b")).isEqualTo("1.0E2147483649");
      assertThat(map.get("c")).isEqualTo("1E-2147483648");
      assertThat(((List<?>) map.get("d")).get(0)).isEqualTo(new BigDecimal("1E+2"));
    }
  }

  @Test
  void aNotOkNoDataReplyIsAnErrorNeverAnEmptyList() {
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok("{\"stat\":\"Not_Ok\",\"emsg\":\"no data\"}"));
    try (TradeSmart ts = client(h)) {
      assertThatThrownBy(
              () ->
                  ts.request(
                      "OrderBook",
                      Map.of(),
                      RequestParams.builder().stateChanging(false).expect(Expect.LIST).build()))
          .isInstanceOf(APIException.class)
          .hasMessage("OrderBook failed: no data");
    }
  }

  // Built from code points: the formatter turns a printable escape into the literal character, and
  // no bidi control may stand in the source.
  private static final String RLO = Character.toString(0x202e);
  private static final String ELLIPSIS = Character.toString(0x2026);

  private static InMemoryTransport.Reply notOk(String emsg) {
    return InMemoryTransport.ok(JsonWriter.write(Map.of("stat", "Not_Ok", "emsg", emsg)));
  }

  @Test
  void aFailureMessageIsCleanedAndCutButEmsgStaysRaw() {
    String emsg = "bad" + RLO + "order" + "x".repeat(3000);
    Harness h = new Harness();
    h.transport.reply(notOk(emsg));
    try (TradeSmart ts = client(h)) {
      assertThatThrownBy(() -> ts.request("PlaceOrder", Map.of(), WRITE))
          .isInstanceOf(APIException.class)
          .satisfies(
              e -> {
                String message = e.getMessage();
                assertThat(message).startsWith("PlaceOrder failed: bad order");
                String text = message.substring("PlaceOrder failed: ".length());
                assertThat(text.codePointCount(0, text.length())).isEqualTo(2001);
                assertThat(text).endsWith(ELLIPSIS);
                assertThat(((APIException) e).emsg()).isEqualTo(emsg);
              });
    }
  }

  @Test
  void aSecretInEmsgIsMaskedBeforeTheCutNeverHalfShown() {
    String emsg = "x".repeat(1990) + " code=SECRETVALUE";
    Harness h = new Harness();
    h.transport.reply(notOk(emsg));
    try (TradeSmart ts = client(h)) {
      assertThatThrownBy(() -> ts.request("PlaceOrder", Map.of(), WRITE))
          .isInstanceOf(APIException.class)
          .satisfies(
              e -> {
                assertThat(e.getMessage()).contains("code=***").doesNotContain("SECRETVALUE");
                assertThat(e.getMessage()).doesNotContain("code=SECRET");
              });
    }
  }

  @Test
  void aGenAcsTokFailureMessageIsCleanedAndEmsgStaysRaw() {
    String emsg = "Invalid\u001bcode" + RLO + "!";
    Harness h = new Harness();
    h.transport.reply(notOk(emsg));
    try (TradeSmart ts = keyed(h)) {
      assertThatThrownBy(() -> ts.generateSession("auth-code"))
          .isExactlyInstanceOf(AuthenticationException.class)
          .hasMessage("GenAcsTok failed: Invalid code !" + NOTE)
          .satisfies(e -> assertThat(((APIException) e).emsg()).isEqualTo(emsg));
    }
  }

  @Test
  void aGenAcsTokFailureMessageIsCutAtTheLimitAndEmsgStaysRaw() {
    String emsg = "y".repeat(2500);
    Harness h = new Harness();
    h.transport.reply(notOk(emsg));
    try (TradeSmart ts = keyed(h)) {
      assertThatThrownBy(() -> ts.generateSession("auth-code"))
          .isExactlyInstanceOf(AuthenticationException.class)
          .satisfies(
              e -> {
                String prefix = "GenAcsTok failed: ";
                assertThat(e.getMessage()).startsWith(prefix);
                assertThat(e.getMessage()).endsWith(NOTE);
                String message = e.getMessage();
                String text = message.substring(prefix.length(), message.length() - NOTE.length());
                assertThat(text).isEqualTo("y".repeat(2000) + ELLIPSIS);
                assertThat(text.codePointCount(0, text.length())).isEqualTo(2001);
                assertThat(((APIException) e).emsg()).isEqualTo(emsg);
              });
    }
  }

  @Test
  void aBearerTokenSplitByAnEscapeIsMaskedAfterCleaningInAFailureMessage() {
    // "Bearer" + ESC is no "Bearer" + whitespace to the first redaction; cleaning would turn it
    // into a readable "Bearer tok123", so the text is redacted again after cleaning.
    String emsg = "bad Bearer" + Character.toString(0x1b) + "tok123 end";
    Harness h = new Harness();
    h.transport.reply(notOk(emsg));
    try (TradeSmart ts = client(h)) {
      assertThatThrownBy(() -> ts.request("PlaceOrder", Map.of(), WRITE))
          .isInstanceOf(APIException.class)
          .satisfies(
              e -> {
                assertThat(e.getMessage()).doesNotContain("tok123").contains("Bearer ***");
                assertThat(((APIException) e).emsg()).isEqualTo(emsg);
              });
    }
    Harness g = new Harness();
    g.transport.reply(notOk(emsg));
    try (TradeSmart ts = keyed(g)) {
      assertThatThrownBy(() -> ts.generateSession("auth-code"))
          .isExactlyInstanceOf(AuthenticationException.class)
          .satisfies(e -> assertThat(e.getMessage()).doesNotContain("tok123"));
    }
  }

  @Test
  void aServer429RetryAfterIsUsedForTheBackOff() {
    Harness h = new Harness();
    h.transport.reply(
        new InMemoryTransport.Answer(
            429, "{\"stat\":\"Not_Ok\",\"emsg\":\"slow\"}", Map.of("Retry-After", List.of("0.25"))),
        InMemoryTransport.ok("{\"stat\":\"Ok\"}"));
    try (TradeSmart ts = client(h)) {
      ts.request("Limits", Map.of(), READ);
    }
    assertThat(h.transport.count()).isEqualTo(2);
    assertThat(((FakeSleeper) h.sleeper).sleeps()).containsExactly(Duration.ofMillis(250));
  }

  @Test
  void anErrorFromTheCallersOwnHookIsNeverRetried() {
    Harness h = new Harness();
    h.transport.reply(
        InMemoryTransport.failure("hook_exception"), InMemoryTransport.ok("{\"stat\":\"Ok\"}"));
    try (TradeSmart ts = client(h)) {
      assertThatThrownBy(() -> ts.request("Limits", Map.of(), READ))
          .isInstanceOf(NetworkException.class)
          .hasMessage("Limits: unexpected error (IllegalStateException)");
    }
    assertThat(h.transport.count()).isOne();
  }

  /** The transport refuses the hand-over of a write; §5.6 {@code not_sent}. */
  static final String ALL_METHOD_RETRY_REFUSAL =
      "state-changing call refused: the JVM property jdk.httpclient.enableAllMethodRetry is on,"
          + " so the JDK HTTP client could send the request twice; remove the property; nothing"
          + " was sent";

  @Test
  void aTransportRefusalBeforeTheHandOverLogsNotSentAndIsNeverRetried() {
    Harness h = new Harness();
    h.transport.reply(
        InMemoryTransport.refuse(new ConfigurationException(ALL_METHOD_RETRY_REFUSAL)),
        InMemoryTransport.ok(ACK));
    try (TradeSmart ts = client(h)) {
      assertThatThrownBy(() -> ts.request("PlaceOrder", exch(), WRITE))
          .isInstanceOf(ConfigurationException.class)
          .hasMessage(ALL_METHOD_RETRY_REFUSAL);
    }
    assertThat(h.transport.count()).as("one refused hand-over, never retried").isOne();
    assertThat(h.outcomeLines()).containsExactly("PlaceOrder not_sent order_id=-");
    assertThat(h.outcomeWarnings()).isEmpty();
  }

  // ---------------------------------------------------------------- interruption

  /** Interrupted while an order waits for the order rate limiter. */
  @Test
  void anInterruptDuringTheRateLimitWaitSendsNothingAndLogsNothing() throws Exception {
    Harness h = new Harness();
    CountDownLatch waiting = new CountDownLatch(1);
    h.sleeper =
        duration -> {
          waiting.countDown();
          Sleeper.system().sleep(Duration.ofSeconds(30));
        };
    for (int i = 0; i < 10; i++) {
      h.transport.reply(InMemoryTransport.ok(ACK));
    }
    try (TradeSmart ts = client(h)) {
      for (int i = 0; i < 10; i++) {
        ts.request("PlaceOrder", exch(), WRITE);
      }
      h.orders.clear();
      h.transport.clearRequests();
      AtomicReference<@Nullable Throwable> thrown = new AtomicReference<>();
      AtomicBoolean flagAfter = new AtomicBoolean();
      Thread caller =
          new Thread(
              () -> {
                try {
                  ts.request("PlaceOrder", exch(), WRITE);
                } catch (Throwable t) {
                  thrown.set(t);
                  flagAfter.set(Thread.currentThread().isInterrupted());
                }
              },
              "test-order-caller");
      caller.start();
      assertThat(waiting.await(10, TimeUnit.SECONDS)).as("the order waits").isTrue();
      caller.interrupt();
      caller.join(10_000);
      assertThat(caller.isAlive()).isFalse();
      assertThat(thrown.get()).isInstanceOf(CancellationException.class);
      assertThat(flagAfter.get()).as("interrupt flag still set").isTrue();
    }
    assertThat(h.transport.count()).isZero();
    assertThat(h.orders.lines()).isEmpty();
  }

  /** End to end: interrupted while an order waits for a connection permit. */
  @Test
  void anInterruptDuringThePoolWaitSendsNothingAndLogsNothing() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    try (LoopbackServer server =
        new LoopbackServer(
            request -> {
              release.await(20, TimeUnit.SECONDS);
              return new LoopbackServer.Answer(200, "{\"stat\":\"Ok\"}");
            })) {
      Harness h = new Harness();
      ClientConfig config =
          ClientConfig.builder()
              .baseUrl(server.baseUrl())
              .maxConnections(1)
              .maxKeepaliveConnections(1)
              .connectTimeout(10)
              .readTimeout(20)
              .build();
      try (TradeSmart ts = realClient(h, config)) {
        Thread reader = new Thread(() -> ts.request("Limits", Map.of(), READ), "test-held-reader");
        reader.setDaemon(true);
        reader.start();
        server.awaitRequests(1);
        AtomicReference<@Nullable Throwable> thrown = new AtomicReference<>();
        AtomicBoolean flagAfter = new AtomicBoolean();
        Thread caller =
            new Thread(
                () -> {
                  try {
                    ts.request("PlaceOrder", exch(), WRITE);
                  } catch (Throwable t) {
                    thrown.set(t);
                    flagAfter.set(Thread.currentThread().isInterrupted());
                  }
                },
                "test-order-caller");
        caller.start();
        awaitParked(caller);
        caller.interrupt();
        caller.join(10_000);
        assertThat(thrown.get()).isInstanceOf(CancellationException.class);
        assertThat(flagAfter.get()).as("interrupt flag still set").isTrue();
        release.countDown();
        reader.join(10_000);
        assertThat(server.seen).hasSize(1);
        assertThat(server.seen.get(0).path()).endsWith("/Limits");
      }
      assertThat(h.orders.lines()).isEmpty();
    }
  }

  @Test
  void aThreadInterruptedBeforeTheCallSendsNothing() {
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok(ACK), InMemoryTransport.ok(ACK));
    try (TradeSmart ts = client(h)) {
      // PlaceOrder waits for the order rate limiter; CancelOrder has no rate group, so only the
      // engine's own check before the hand-over stops it.
      for (String endpoint : List.of("PlaceOrder", "CancelOrder")) {
        Thread.currentThread().interrupt();
        try {
          assertThatThrownBy(() -> ts.request(endpoint, exch(), WRITE))
              .isInstanceOf(CancellationException.class);
          assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
          Thread.interrupted();
        }
      }
    }
    assertThat(h.transport.count()).isZero();
    assertThat(h.orders.lines()).isEmpty();
  }

  @Test
  void anInterruptAfterSendingAReadIsNotRetried() {
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.hang(), InMemoryTransport.hang());
    h.transport.afterSent(() -> Thread.currentThread().interrupt());
    try (TradeSmart ts = client(h)) {
      try {
        assertThatThrownBy(() -> ts.request("Limits", Map.of(), READ))
            .isInstanceOf(CancellationException.class);
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
      } finally {
        Thread.interrupted();
      }
    }
    assertThat(h.transport.count()).isOne();
    assertThat(h.orders.lines()).isEmpty();
  }

  @Test
  void anInterruptDuringTheBackOffStopsTheRetries() {
    Harness h = new Harness();
    h.sleeper =
        duration -> {
          throw new InterruptedException();
        };
    h.transport.reply(
        InMemoryTransport.status(503, "busy"), InMemoryTransport.ok("{\"stat\":\"Ok\"}"));
    try (TradeSmart ts = client(h)) {
      try {
        assertThatThrownBy(() -> ts.request("Limits", Map.of(), READ))
            .isInstanceOf(CancellationException.class);
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
      } finally {
        Thread.interrupted();
      }
    }
    assertThat(h.transport.count()).isOne();
  }

  // ---------------------------------------------------------------- login (§6.1-6.3)

  private static TradeSmart keyed(Harness h) {
    return client(
        h, TradeSmart.Options.builder().appKey("synthetic-app").secretKey("synthetic-secret"));
  }

  @Test
  void loginUrlNeedsTheAppKey() {
    Harness h = new Harness();
    try (TradeSmart ts = client(h)) {
      assertThatThrownBy(ts::loginUrl)
          .isInstanceOf(ConfigurationException.class)
          .hasMessage("app_key is required to build the authorize URL");
    }
    try (TradeSmart ts = keyed(h)) {
      assertThat(ts.loginUrl())
          .isEqualTo(
              "https://v2api.tradesmartonline.in/OAuthlogin/authorize/oauth?client_id=synthetic-app");
    }
  }

  @Test
  void generateSessionSendsNoAuthorizationHeaderAndStoresTheToken() {
    Harness h = new Harness();
    h.transport.reply(
        InMemoryTransport.ok(
            "{\"stat\":\"Ok\",\"access_token\":\"new-token\",\"uid\":\"TEST123\","
                + "\"susertoken\":\"x\"}"),
        InMemoryTransport.ok("{\"stat\":\"Ok\"}"));
    try (TradeSmart ts = keyed(h)) {
      AccessToken token = ts.generateSession("auth-code");
      assertThat(token.accessToken().reveal()).isEqualTo("new-token");
      assertThat(ts.accessToken()).isSameAs(token);
      assertThat(token.isExpired()).isFalse();
      ts.request("UserDetails", Map.of(), READ);
    }
    assertThat(h.transport.requests().get(0).headers()).doesNotContainKey("Authorization");
    assertThat(h.transport.requests().get(0).uri().getPath())
        .isEqualTo("/NorenWClientAPIv2/GenAcsTok");
    assertThat(h.transport.body(0))
        .startsWith("jData={\"code\":\"auth-code\",\"checksum\":\"")
        .doesNotContain("uid");
    assertThat(h.transport.stateChangingFlags()).containsExactly(true, false);
    assertThat(h.transport.requests().get(1).headers())
        .containsEntry("Authorization", "Bearer new-token");
    assertThat(h.orders.lines()).as("GenAcsTok is not an order").isEmpty();
  }

  /** A file of the shared {@code specifications/test-fixtures}. */
  static String sharedFixture(String name) {
    try {
      return Files.readString(
          Path.of("..", "specifications", "test-fixtures", name), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Test
  void generateSessionReadsTheSharedGenAcsTokFixtureAndSendsItsToken() {
    Harness h = new Harness();
    h.transport.reply(
        InMemoryTransport.ok(sharedFixture("gen_acs_tok_success.json")),
        InMemoryTransport.ok("{\"stat\":\"Ok\"}"));
    try (TradeSmart ts = keyed(h)) {
      AccessToken token = ts.generateSession("x1y2z3");
      assertThat(token.userId()).isEqualTo("TEST123");
      assertThat(token.accessToken().reveal()).isEqualTo("test-access-token");
      ts.request("UserDetails", Map.of(), READ);
    }
    assertThat(h.transport.requests().get(1).headers())
        .containsEntry("Authorization", "Bearer test-access-token");
  }

  @Test
  void generateSessionAnsweredTheSharedNoDataErrorIsAnAuthenticationError() {
    Harness h = new Harness();
    Map<?, ?> noData =
        (Map<?, ?>) ((Map<?, ?>) JsonReader.parse(sharedFixture("errors.json"))).get("no_data");
    h.transport.reply(InMemoryTransport.ok(JsonWriter.write(noData)));
    try (TradeSmart ts = keyed(h)) {
      assertThatThrownBy(() -> ts.generateSession("used-code"))
          .isExactlyInstanceOf(AuthenticationException.class)
          .satisfies(
              e -> {
                AuthenticationException error = (AuthenticationException) e;
                assertThat(error.emsg()).isEqualTo(noData.get("emsg"));
                assertThat(error.httpStatus()).isEqualTo(200);
                assertThat(error.getMessage()).doesNotContain("used-code");
              });
    }
    assertThat(h.transport.count()).as("GenAcsTok is never retried").isOne();
  }

  /** The environment note of a refusal the production server sent (§4.2). */
  private static final String NOTE = " (this client: production, v2api.tradesmartonline.in)";

  static Stream<Arguments> sessionFailures() {
    return Stream.of(
        Arguments.of(
            InMemoryTransport.ok("{\"stat\":\"Not_Ok\",\"emsg\":\"Invalid code\"}"),
            AuthenticationException.class,
            "GenAcsTok failed: Invalid code" + NOTE),
        Arguments.of(
            InMemoryTransport.ok("{\"stat\":\"Not_Ok\",\"emsg\":\"  \"}"),
            AuthenticationException.class,
            "GenAcsTok failed (no error message from the server)" + NOTE),
        Arguments.of(
            InMemoryTransport.status(401, "{\"stat\":\"Not_Ok\",\"emsg\":\"Invalid session\"}"),
            AuthenticationException.class,
            "GenAcsTok failed: Invalid session" + NOTE),
        Arguments.of(
            InMemoryTransport.status(429, "{\"stat\":\"Not_Ok\"}"),
            AuthenticationException.class,
            "GenAcsTok failed (no error message from the server)" + NOTE),
        Arguments.of(
            InMemoryTransport.failure("read_timeout"),
            AuthenticationException.class,
            "GenAcsTok outcome unknown: the authorisation code is single-use; restart the login"),
        Arguments.of(
            InMemoryTransport.status(502, "<html>bad gateway</html>"),
            AuthenticationException.class,
            "GenAcsTok outcome unknown: the authorisation code is single-use; restart the login"),
        Arguments.of(
            InMemoryTransport.ok("{\"stat\":\"Ok\",\"access_token\":5}"),
            AuthenticationException.class,
            "GenAcsTok response could not be parsed; the authorisation code is single-use;"
                + " restart the login"),
        Arguments.of(
            InMemoryTransport.failure("connect_error"),
            NetworkException.class,
            "GenAcsTok: could not connect (ConnectException)"),
        Arguments.of(
            InMemoryTransport.failure("connect_timeout"),
            RequestTimeoutException.class,
            "GenAcsTok: connect timed out"));
  }

  @ParameterizedTest
  @MethodSource("sessionFailures")
  void generateSessionErrorsFollowSection63(
      InMemoryTransport.Reply reply, Class<? extends TradeSmartException> type, String message) {
    Harness h = new Harness();
    h.transport.reply(reply, reply);
    try (TradeSmart ts = keyed(h)) {
      assertThatThrownBy(() -> ts.generateSession("auth-code"))
          .isExactlyInstanceOf(type)
          .hasMessage(message)
          .hasNoCause();
      assertThat(ts.accessToken()).isNull();
    }
    assertThat(h.transport.count()).as("never retried").isOne();
  }

  @Test
  void generateSessionNeedsBothKeysAndACode() {
    Harness h = new Harness();
    try (TradeSmart ts = client(h, TradeSmart.Options.builder().appKey("synthetic-app"))) {
      assertThatThrownBy(() -> ts.generateSession("auth-code"))
          .isInstanceOf(ConfigurationException.class)
          .hasMessage("app_key and secret_key are required to generate an access token");
    }
    try (TradeSmart ts = keyed(h)) {
      assertThatThrownBy(() -> ts.generateSession(""))
          .isInstanceOf(ConfigurationException.class)
          .hasMessage("app_key, secret_key and code must all be non-empty");
    }
    assertThat(h.transport.count()).isZero();
  }

  // ---------------------------------------------------------------- fromEnv (§6.4)

  @Test
  void fromEnvWithAnAppKeyButNoTokenNamesTheReasonOnTheFirstCall() {
    Map<String, String> env = new HashMap<>(TestEnvironment.current());
    env.put("TRADESMART_CLIENT_ID", " ENV123 ");
    env.put("TRADESMART_APP_KEY", "synthetic-app");
    ClientConfig config = ClientConfig.builder().environment(env::get).build();
    try (TradeSmart ts = TradeSmart.fromEnv(config)) {
      assertThat(ts.clientId()).isEqualTo("ENV123");
      assertThat(ts.loginUrl()).endsWith("?client_id=synthetic-app");
      assertThatThrownBy(() -> ts.request("UserDetails", Map.of(), READ))
          .isInstanceOf(AuthenticationException.class)
          .hasMessageContaining("No access token set: there is no saved login at");
    }
  }

  @Test
  void fromEnvSendsTheEnvironmentToken() throws Exception {
    try (LoopbackServer server = LoopbackServer.answering(200, "{\"stat\":\"Ok\"}")) {
      Map<String, String> env = new HashMap<>(TestEnvironment.current());
      env.put("TRADESMART_CLIENT_ID", "ENV123");
      env.put("TRADESMART_ACCESS_TOKEN", " env-token\n");
      ClientConfig config =
          ClientConfig.builder().baseUrl(server.baseUrl()).environment(env::get).build();
      try (TradeSmart ts = TradeSmart.fromEnv(config)) {
        ts.request("UserDetails", Map.of(), READ);
      }
      assertThat(server.seen).hasSize(1);
      assertThat(server.seen.get(0).header("Authorization")).isEqualTo("Bearer env-token");
      assertThat(server.seen.get(0).body()).isEqualTo("jData={\"uid\":\"ENV123\"}");
    }
  }

  @Test
  void fromEnvWithoutAnythingIsAConfigurationError() {
    Map<String, String> env = TestEnvironment.current();
    ClientConfig config = ClientConfig.builder().environment(env::get).build();
    assertThatThrownBy(() -> TradeSmart.fromEnv(config))
        .isInstanceOf(ConfigurationException.class)
        .hasMessageContaining("TRADESMART_CLIENT_ID is not set");
  }

  // ---------------------------------------------------------------- the real transport, threads

  /** The real JDK transport and time, with the harness's capturing loggers. */
  static ClientCore.Wiring realWiring(Harness h) {
    return new ClientCore.Wiring(
        null,
        Clock.systemUTC(),
        RateLimiter.monotonicClock(),
        Sleeper.system(),
        h.orders.log(),
        h.transportLog.log(),
        h.root.log());
  }

  private static TradeSmart realClient(Harness h, ClientConfig config) {
    return TestClients.sync(
        ID, TradeSmart.Options.builder().accessToken(TOKEN).config(config).build(), realWiring(h));
  }

  @Test
  void aClosedRealClientRefusesNewCalls() throws Exception {
    try (LoopbackServer server = LoopbackServer.answering(200, "{\"stat\":\"Ok\"}")) {
      Harness h = new Harness();
      TradeSmart ts = realClient(h, ClientConfig.builder().baseUrl(server.baseUrl()).build());
      ts.request("UserDetails", Map.of(), READ);
      ts.close();
      assertThatThrownBy(() -> ts.request("PlaceOrder", exch(), WRITE))
          .isInstanceOf(ConfigurationException.class)
          .hasMessage("client is closed; create a new client");
      assertThat(server.seen).hasSize(1);
      assertThat(h.outcomeLines()).containsExactly("PlaceOrder not_sent order_id=-");
    }
  }

  /** §2.2: a call after the caller closed its injected HTTP client is refused as closed. */
  @Test
  @EnabledForJreRange(min = JRE.JAVA_21) // HttpClient can be closed from JDK 21
  void aCallerClosedInjectedHttpClientRefusesEveryCallAsClosed() throws Exception {
    try (LoopbackServer server = LoopbackServer.answering(200, "{\"stat\":\"Ok\"}")) {
      Harness h = new Harness();
      HttpClient injected =
          HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
      ClientConfig config = ClientConfig.builder().baseUrl(server.baseUrl()).build();
      try (TradeSmart ts =
          TestClients.sync(
              ID,
              TradeSmart.Options.builder()
                  .accessToken(TOKEN)
                  .config(config)
                  .httpClient(injected)
                  .build(),
              realWiring(h))) {
        ts.request("UserDetails", Map.of(), READ);
        assertThat(server.seen).hasSize(1);
        closeHttpClient(injected);
        assertThatThrownBy(() -> ts.request("PlaceOrder", exch(), WRITE))
            .isInstanceOf(ConfigurationException.class)
            .hasMessage("client is closed; create a new client");
        assertThatThrownBy(() -> ts.request("UserDetails", Map.of(), READ))
            .hasMessage("client is closed; create a new client");
      }
      assertThat(server.seen).as("nothing sent after the close").hasSize(1);
      assertThat(h.outcomeLines()).containsExactly("PlaceOrder not_sent order_id=-");
    }
  }

  /** Closes a JDK 21+ {@code HttpClient} (it is {@code AutoCloseable} there). */
  static void closeHttpClient(HttpClient client) throws Exception {
    if (!(client instanceof AutoCloseable closeable)) {
      throw new AssertionError("HttpClient is not AutoCloseable on this JDK");
    }
    closeable.close();
  }

  /**
   * The blocking client re-checks close after the rate-limit wait, before it sends: a {@code
   * Transport} without its own closed check (a test wiring) still sends nothing after {@code
   * close()}, and the order is {@code not_sent}.
   */
  @Test
  void aBlockingCallClosedDuringItsRateLimitWaitSendsNothing() {
    Harness h = new Harness();
    FakeSleeper sleeper = new FakeSleeper(h.limiterClock);
    AtomicInteger sends = new AtomicInteger();
    Transport unguarded =
        new Transport() {
          @Override
          public RawResponse send(PreparedRequest request, SendOptions options) {
            sends.incrementAndGet();
            options.onSent().run();
            return new RawResponse(200, Map.of(), ACK);
          }

          @Override
          public CompletableFuture<RawResponse> sendAsync(
              PreparedRequest request, SendOptions options) {
            throw new AssertionError("blocking only");
          }

          @Override
          public boolean isClosed() {
            return false; // no closed check of its own
          }

          @Override
          public void close() {}
        };
    ClientCore.Wiring wiring =
        new ClientCore.Wiring(
            unguarded,
            h.wallClock,
            h.limiterClock,
            sleeper,
            h.orders.log(),
            h.transportLog.log(),
            h.root.log());
    TradeSmart ts =
        TestClients.sync(
            ID,
            TradeSmart.Options.builder()
                .accessToken(TOKEN)
                .config(
                    ClientConfig.builder()
                        .orderRateLimitPerSecond(1)
                        .orderRateLimitMaxWait(5)
                        .build())
                .build(),
            wiring);
    ts.request("PlaceOrder", Map.of("exch", "NSE"), WRITE);
    h.orders.clear();
    sleeper.during(requested -> ts.close()); // close() while the second order waits

    assertThatThrownBy(() -> ts.request("PlaceOrder", Map.of("exch", "NSE"), WRITE))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage("client is closed; create a new client");
    assertThat(sleeper.sleeps()).hasSize(1);
    assertThat(sends.get()).isEqualTo(1);
    assertThat(h.outcomeLines()).containsExactly("PlaceOrder not_sent order_id=-");
  }

  @Test
  @EnabledForJreRange(min = JRE.JAVA_21)
  void afterCloseNoSdkThreadIsLeft() throws Exception {
    Set<Thread> before = sdkThreads();
    try (LoopbackServer server = LoopbackServer.answering(200, "{\"stat\":\"Ok\"}")) {
      Harness h = new Harness();
      TradeSmart ts = realClient(h, ClientConfig.builder().baseUrl(server.baseUrl()).build());
      ts.request("UserDetails", Map.of(), READ);
      assertThat(newSdkThreads(before)).as("the client runs its own threads").isNotEmpty();
      ts.close();
      awaitNoNewSdkThreads(before);
    }
  }

  static Set<Thread> sdkThreads() {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(
            t ->
                t.getName().startsWith("tradesmart-http-")
                    || t.getName().startsWith("tradesmart-timer-")
                    || t.getName().startsWith("tradesmart-async-"))
        .collect(Collectors.toSet());
  }

  static List<String> newSdkThreads(Set<Thread> before) {
    return sdkThreads().stream()
        .filter(t -> !before.contains(t) && t.isAlive())
        .map(Thread::getName)
        .toList();
  }

  static void awaitNoNewSdkThreads(Set<Thread> before) throws InterruptedException {
    Poll.until(
        () -> newSdkThreads(before).isEmpty(),
        Duration.ofSeconds(10),
        () -> "SDK threads still alive after close(): " + newSdkThreads(before));
  }

  static void awaitParked(Thread thread) throws InterruptedException {
    Poll.until(
        () ->
            thread.getState() == Thread.State.TIMED_WAITING
                || thread.getState() == Thread.State.WAITING,
        Duration.ofSeconds(10),
        () -> "thread never parked: " + thread.getState());
  }

  // ---------------------------------------------------------------- model warnings (§7.1, §7.2)

  @Test
  void modelParseWarningsGoToTheRootLogger() {
    Harness h = new Harness();
    try (TradeSmart ts = client(h)) {
      ParseContext ctx = TestClients.core(ts).parseContext("OrderBook");
      assertThat(ctx.endpoint()).isEqualTo("OrderBook");
      ctx.onUnknownShape().accept("99:99 99/99");
      ctx.onLenientFields().accept("OrderBook", List.of("prc", "qty"));
    }
    assertThat(h.root.messages("WARN"))
        .containsExactly(
            "Unrecognised timestamp format '99:99 99/99'; value left as null",
            "Could not parse field(s) prc, qty of a OrderBook record; set to null"
                + " (original value kept in raw())");
  }
}
