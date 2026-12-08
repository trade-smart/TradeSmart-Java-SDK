package in.tradesmartonline.sdk.unit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.Secret;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.Version;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.PriceBandException;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.impl.auth.Expiry;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.impl.auth.StoredLogin;
import in.tradesmartonline.sdk.impl.auth.TokenFile;
import in.tradesmartonline.sdk.impl.instruments.ScriptMaster;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.impl.testing.BrokerTransport;
import in.tradesmartonline.sdk.impl.testing.RestRoutes;
import in.tradesmartonline.sdk.impl.transport.FailureKinds.Phase;
import in.tradesmartonline.sdk.impl.transport.PreparedRequest;
import in.tradesmartonline.sdk.impl.transport.RawResponse;
import in.tradesmartonline.sdk.impl.transport.Transport;
import in.tradesmartonline.sdk.impl.transport.TransportFailure;
import in.tradesmartonline.sdk.liveorders.Driver;
import in.tradesmartonline.sdk.liveorders.DriverOffline;
import in.tradesmartonline.sdk.liveorders.DriverProtocol;
import in.tradesmartonline.sdk.support.LoopbackServer;
import in.tradesmartonline.sdk.support.TestEnvironment;
import in.tradesmartonline.sdk.testing.Drill;
import in.tradesmartonline.sdk.testing.Drills;
import in.tradesmartonline.sdk.testing.OfflineBroker;
import in.tradesmartonline.sdk.testing.OfflineBrokerAccess;
import in.tradesmartonline.sdk.testing.OfflineOrder;
import in.tradesmartonline.sdk.testing.OfflineRequest;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

/**
 * The Java live-order driver (specifications/live-driver.md, protocol 2) against the offline
 * broker: the handshake, one reply per request, exactly one SDK call per request (the broker's
 * {@code requests()}), the wire body of every write, each error type with its fields, the value
 * encoding, no retry, the protocol violations, and the two rules of specifications/live-driver.md
 * ("Reply", "Transport") an unexpected failure must keep (an unexpected throwable after the
 * hand-over is an unknown outcome, and the protocol channel carries nothing else). Nothing here
 * reaches a network: the broker is in memory, the live client's tests use a loopback server, and
 * the child JVMs run the offline driver with a fake environment (no real opt-in, no login).
 */
class DriverTest {

  static final String ACCOUNT = "TEST01";
  static final String NONCE = "nonce-driver-test-0123456789abcdef";
  static final String SYNTHETIC_TOKEN = "synthetic-access-token-driver-0001";
  static final String OPTION = "NIFTY27NOV27C24000";

  static final String PLACE =
      "{\"exchange\":\"NSE\",\"tradingsymbol\":\"ITC-EQ\",\"quantity\":1,"
          + "\"transaction_type\":\"BUY\",\"product\":\"CNC\",\"order_type\":\"LIMIT\","
          + "\"price\":\"360.00\",\"validity\":\"DAY\",\"tag\":\"sdkuat-t-v000-1\"}";
  static final String COVER =
      "{\"exchange\":\"NFO\",\"tradingsymbol\":\""
          + OPTION
          + "\",\"quantity\":75,\"transaction_type\":\"BUY\",\"product\":\"CO\","
          + "\"order_type\":\"LIMIT\",\"price\":\"100.00\",\"book_loss_price\":\"95.00\","
          + "\"tag\":\"sdkuat-t-v000-3\"}";
  static final String SLICED =
      "{\"exchange\":\"NFO\",\"tradingsymbol\":\""
          + OPTION
          + "\",\"quantity\":3600,\"transaction_type\":\"BUY\",\"product\":\"NRML\","
          + "\"order_type\":\"LIMIT\",\"price\":\"100.00\",\"tag\":\"sdkuat-t-v000-2\","
          + "\"max_slices\":5,\"max_slice_quantity\":1800}";
  static final String GTT =
      "{\"exchange\":\"NSE\",\"tradingsymbol\":\"ITC-EQ\",\"alert_type\":\"LTP_B_O\","
          + "\"trigger_value\":\"300\",\"quantity\":1,\"transaction_type\":\"BUY\","
          + "\"product\":\"CNC\",\"order_type\":\"LIMIT\",\"tag\":\"sdkuat-t-v000-g\","
          + "\"price\":\"300\",\"validity\":\"DAY\",\"alert_validity\":\"GTT\"}";
  static final String GTT_CHANGED = GTT.replace("\"300\"", "\"290\"");
  static final String OCO =
      "{\"exchange\":\"NSE\",\"tradingsymbol\":\"ITC-EQ\",\"transaction_type\":\"SELL\","
          + "\"quantity\":1,\"product\":\"CNC\","
          + "\"stop_loss\":{\"trigger_value\":\"95\",\"price\":\"94.5\",\"order_type\":\"LMT\","
          + "\"trigger_price\":null},"
          + "\"target\":{\"trigger_value\":\"105\",\"price\":\"105\",\"order_type\":\"LMT\","
          + "\"trigger_price\":null},"
          + "\"validity\":\"DAY\",\"alert_validity\":\"GTT\",\"tag\":\"sdkuat-t-v000-o\"}";
  static final String OCO_CHANGED =
      OCO.replace("\"trigger_value\":\"95\"", "\"trigger_value\":\"96\"");

  private OfflineBroker broker;
  private final List<Driver.Built> open = new ArrayList<>();

  @BeforeEach
  void setUp() {
    broker = new OfflineBroker(ACCOUNT);
    broker.addInstrument("NSE", "3045", "ITC-EQ");
    broker.setQuote("NSE", "3045", Map.of("lastPrice", "360.05")); // no quote is "no data"
    broker.addInstrument(
        OfflineBroker.Instrument.builder("NFO", "2003", OPTION)
            .lotSize(75)
            .tickSize("0.05")
            .instrument("OPTIDX")
            .expiry(LocalDate.of(2027, 11, 25))
            .strike(24000)
            .optionType("CE")
            .underlying("NIFTY")
            .extra("frzqty", 1801)
            .build());
  }

  @AfterEach
  void tearDown() {
    for (Driver.Built built : open) {
      built.close().run();
    }
    broker.close();
  }

  // ------------------------------------------------------------------ handshake and the loop

  @Test
  void theHandshakeIsTheFirstLineAndEndOfInputEndsTheDriver() {
    Served served = serve(driver());
    assertThat(served.status()).isZero();
    assertThat(served.out())
        .isEqualTo(
            "{\"hello\":{\"sdk\":\"java\",\"version\":\""
                + Version.VERSION
                + "\",\"environment\":\"uat\",\"client_id\":\""
                + ACCOUNT
                + "\",\"run\":\""
                + NONCE
                + "\",\"protocol\":2}}\n");
    assertThat(broker.requests()).isEmpty();
  }

  @Test
  void theDriverAnswersTheElevenWritesAndTheReadsOfTheProtocol() {
    assertThat(Driver.methods())
        .containsExactlyInAnyOrder(
            "place_order",
            "place_sliced_order",
            "modify_order",
            "cancel_order",
            "exit_order",
            "place_gtt",
            "modify_gtt",
            "cancel_gtt",
            "place_oco",
            "modify_oco",
            "cancel_oco",
            "profile",
            "margins",
            "positions",
            "holdings",
            "orders",
            "order_history",
            "trades",
            "order_margin",
            "pending_gtts",
            "triggered_gtts",
            "gtt_alert_types",
            "search_instruments",
            "quote",
            "security_info",
            "option_chain",
            "historical_data",
            "daily_history",
            "instruments",
            "download_instruments",
            "request");
    assertThat(Driver.writes())
        .containsExactlyInAnyOrder(
            "place_order",
            "place_sliced_order",
            "modify_order",
            "cancel_order",
            "exit_order",
            "place_gtt",
            "modify_gtt",
            "cancel_gtt",
            "place_oco",
            "modify_oco",
            "cancel_oco");
  }

  @Test
  void everyRequestGetsOneReplyInOrderAndStdoutHoldsNothingElse() {
    broker.failNext("PlaceOrder", Drills.reject("RMS:Margin Exceeds"));
    Served served =
        serve(
            driver(),
            req(1, "place_order", PLACE),
            req(2, "orders", "{}"),
            req(3, "place_order", PLACE.replace("\"360.00\"", "\"not a price\"")),
            req(4, "place_order", PLACE));
    assertThat(served.status()).isZero();
    String[] lines = served.out().split("\n", -1);
    assertThat(lines).hasSize(6); // the hello, four replies, and the empty rest after the last \n
    assertThat(lines[5]).isEmpty();
    for (int i = 1; i <= 4; i++) {
      Map<String, @Nullable Object> reply = served.reply(i);
      assertThat(num(reply.get("id"))).isEqualTo(Integer.toString(i));
      assertThat(reply.containsKey("result") ^ reply.containsKey("error")).isTrue();
    }
    assertThat(map(served.reply(1).get("error")).get("type")).isEqualTo("OrderRejectedError");
    assertThat(served.reply(2)).containsKey("result");
    assertThat(map(served.reply(3).get("error")).get("type")).isEqualTo("ValueError");
    assertThat(served.reply(4)).containsKey("result");
    // One request per call; the refused argument sent nothing; the rejection was not retried.
    assertThat(endpoints(broker.requests()))
        .containsExactly("PlaceOrder", "OrderBook", "PlaceOrder");
  }

  @Test
  void argsMayBeLeftOutOrNull() {
    Served served =
        serve(
            driver(),
            "{\"id\":1,\"method\":\"orders\"}",
            "{\"id\":2,\"method\":\"orders\",\"args\":null}");
    assertThat(served.status()).isZero();
    assertThat(served.reply(1)).containsKey("result");
    assertThat(served.reply(2)).containsKey("result");
  }

  // ------------------------------------------------------------------ writes

  @Test
  void aPlacedOrderRepliesWithItsIdAndTheWireBodyOfItsOneRequest() {
    Map<String, @Nullable Object> reply = call(driver(), "place_order", PLACE);
    assertThat(reply).containsOnlyKeys("id", "result", "raw", "http_status");
    String id = text(reply.get("result"));
    assertThat(broker.orders()).extracting(OfflineOrder::id).containsExactly(id);
    Map<String, @Nullable Object> raw = map(reply.get("raw"));
    assertThat(raw.get("stat")).isEqualTo("Ok");
    assertThat(raw.get("norenordno")).isEqualTo(id);
    assertThat(num(reply.get("http_status"))).isEqualTo("200");
    assertThat(endpoints(broker.requests())).containsExactly("PlaceOrder");
    // The values reached the SDK as its own types: the price as the exact decimal text.
    assertThat(broker.requests().get(0).payload()).containsEntry("prc", "360.00");
  }

  @Test
  void everyStateChangingCallSendsExactlyOneRequestAndRepliesWithItsWireBody() {
    Driver.Built driver = driver();
    String id = writeOk(driver, "place_order", PLACE, "PlaceOrder");
    String modify =
        "{\"order_id\":\""
            + id
            + "\",\"exchange\":\"NSE\",\"tradingsymbol\":\"ITC-EQ\",\"order_type\":\"LIMIT\","
            + "\"product\":\"CNC\",\"price\":\"361.00\",\"quantity\":1}";
    assertThat(writeOk(driver, "modify_order", modify, "ModifyOrder")).isEqualTo(id);
    assertThat(writeOk(driver, "cancel_order", orderArg(id), "CancelOrder")).isEqualTo(id);
    String cover = writeOk(driver, "place_order", COVER, "PlaceOrder");
    String exit = "{\"order_id\":\"" + cover + "\",\"product\":\"CO\"}";
    assertThat(writeOk(driver, "exit_order", exit, "ExitSNOOrder")).isEqualTo(cover);
    String alert = writeOk(driver, "place_gtt", GTT, "PlaceGTTOrder");
    assertThat(writeOk(driver, "modify_gtt", withAlert(alert, GTT_CHANGED), "ModifyGTTOrder"))
        .isEqualTo(alert);
    assertThat(writeOk(driver, "cancel_gtt", alertArg(alert), "CancelGTTOrder")).isEqualTo(alert);
    String oco = writeOk(driver, "place_oco", OCO, "PlaceOCOOrder");
    assertThat(writeOk(driver, "modify_oco", withAlert(oco, OCO_CHANGED), "ModifyOCOOrder"))
        .isEqualTo(oco);
    assertThat(writeOk(driver, "cancel_oco", alertArg(oco), "CancelOCOOrder")).isEqualTo(oco);
  }

  @Test
  void anOcoLegReachesTheSdkAsItsLegWithExactPrices() {
    call(driver(), "place_oco", OCO);
    OfflineRequest sent = broker.requests().get(0);
    assertThat(sent.endpoint()).isEqualTo("PlaceOCOOrder");
    String wire = sent.payload().toString();
    assertThat(wire).contains("94.5").contains("105").doesNotContain("94.50000");
  }

  @Test
  void aSlicedOrderRepliesWithOneWireBodyPerPlacedSlice() {
    Map<String, @Nullable Object> reply = call(driver(), "place_sliced_order", SLICED);
    assertThat(reply).containsOnlyKeys("id", "result");
    Map<String, @Nullable Object> result = map(reply.get("result"));
    assertThat(result)
        .containsOnlyKeys(
            "requested_quantity",
            "slice_quantities",
            "order_ids",
            "placed_quantity",
            "unsent_quantity",
            "complete",
            "error",
            "slices");
    assertThat(result.get("complete")).isEqualTo(true);
    assertThat(result.get("error")).isNull();
    assertThat(num(result.get("requested_quantity"))).isEqualTo("3600");
    assertThat(num(result.get("placed_quantity"))).isEqualTo("3600");
    assertThat(num(result.get("unsent_quantity"))).isEqualTo("0");
    assertThat(list(result.get("slice_quantities")))
        .extracting(DriverTest::num)
        .containsExactly("1800", "1800");
    List<String> ids = list(result.get("order_ids")).stream().map(DriverTest::text).toList();
    assertThat(ids).hasSize(2).doesNotHaveDuplicates();
    List<@Nullable Object> slices = list(result.get("slices"));
    assertThat(slices).hasSize(2);
    for (int i = 0; i < 2; i++) {
      Map<String, @Nullable Object> slice = map(slices.get(i));
      assertThat(slice).containsOnlyKeys("order_id", "raw", "http_status");
      assertThat(slice.get("order_id")).isEqualTo(ids.get(i));
      assertThat(map(slice.get("raw")).get("norenordno")).isEqualTo(ids.get(i));
      assertThat(num(slice.get("http_status"))).isEqualTo("200");
    }
    assertThat(endpoints(broker.requests()).stream().filter("PlaceOrder"::equals)).hasSize(2);
  }

  @Test
  void aSlicedOrderWhoseFirstSliceIsRejectedComesBackIncompleteWithItsError() {
    broker.failNext("PlaceOrder", Drills.reject("RMS:Margin Exceeds"));
    Map<String, @Nullable Object> result =
        map(call(driver(), "place_sliced_order", SLICED).get("result"));
    assertThat(result.get("complete")).isEqualTo(false);
    assertThat(list(result.get("order_ids"))).isEmpty();
    assertThat(list(result.get("slices"))).isEmpty();
    assertThat(num(result.get("placed_quantity"))).isEqualTo("0");
    assertThat(num(result.get("unsent_quantity"))).isEqualTo("3600");
    Map<String, @Nullable Object> error = map(result.get("error"));
    assertThat(error.get("type")).isEqualTo("OrderRejectedError");
    assertThat(map(error.get("raw")).get("stat")).isEqualTo("Not_Ok");
    assertThat(endpoints(broker.requests()).stream().filter("PlaceOrder"::equals)).hasSize(1);
  }

  @Test
  void aSlicedOrderWithAnUnknownSliceIsAnUnknownOutcomeWithItsPartialResult() {
    Driver.Built driver =
        driver(inner -> failingAfterSend(inner, "PlaceOrder", 2, DriverTest::timeout));
    Map<String, @Nullable Object> reply = call(driver, "place_sliced_order", SLICED);
    Map<String, @Nullable Object> error = map(reply.get("error"));
    assertThat(error.get("type")).isEqualTo("OrderStatusUnknownError");
    Map<String, @Nullable Object> partial = map(error.get("sliced_result"));
    assertThat(partial.get("complete")).isEqualTo(false);
    assertThat(partial.get("error")).isNull();
    List<@Nullable Object> ids = list(partial.get("order_ids"));
    assertThat(ids).hasSize(1);
    List<@Nullable Object> slices = list(partial.get("slices"));
    assertThat(slices).hasSize(1);
    assertThat(map(slices.get(0)).get("order_id")).isEqualTo(ids.get(0));
    assertThat(map(map(slices.get(0)).get("raw")).get("norenordno")).isEqualTo(ids.get(0));
    assertThat(num(partial.get("placed_quantity"))).isEqualTo("1800");
    assertThat(num(partial.get("unsent_quantity"))).isEqualTo("1800");
  }

  @Test
  void aSlicedOrderTheSdkRefusesAfterItsReadsIsAValueErrorAndNothingIsPlaced() {
    // The SDK reads the instrument (GetSecurityInfo, after the script master) before it refuses a
    // plan with more slices than max_slices: a definite "nothing was sent" for the orders, even
    // though requests were handed over (reads), so the harness sees it as not sent.
    String oneSlice = SLICED.replace("\"max_slices\":5", "\"max_slices\":1");
    Served served = serve(driver(), req(1, "place_sliced_order", oneSlice), req(2, "orders", "{}"));
    Map<String, @Nullable Object> error = map(served.reply(1).get("error"));
    assertThat(error.get("type")).isEqualTo("ValueError");
    assertThat(error.get("http_status")).isNull();
    assertThat(error.get("raw")).isNull();
    assertThat(error.get("sliced_result")).isNull();
    assertThat(served.reply(2)).containsKey("result");
    assertThat(endpoints(broker.requests())).containsExactly("GetSecurityInfo", "OrderBook");
    assertThat(broker.orders()).isEmpty();
  }

  @Test
  void anIllegalArgumentAfterASliceWasHandedOverIsAnUnknownOutcome() {
    Driver.Built driver =
        driver(
            inner ->
                failingAfterSend(
                    inner,
                    "PlaceOrder",
                    1,
                    () -> new IllegalArgumentException("synthetic failure")));
    Map<String, @Nullable Object> error =
        map(call(driver, "place_sliced_order", SLICED).get("error"));
    assertThat(error.get("type")).isEqualTo("OrderStatusUnknownError");
    assertThat(endpoints(broker.requests())).doesNotContain("PlaceOrder"); // handed over, then lost
  }

  // ------------------------------------------------------------------ reads

  static Stream<Arguments> reads() {
    return Stream.of(
        Arguments.of("profile", "{}", "UserDetails"),
        Arguments.of("margins", "{}", "Limits"),
        Arguments.of("positions", "{}", "PositionBook"),
        Arguments.of("holdings", "{}", "Holdings"),
        Arguments.of("holdings", "{\"product\":\"CNC\"}", "Holdings"),
        Arguments.of("orders", "{}", "OrderBook"),
        Arguments.of("trades", "{}", "TradeBook"),
        Arguments.of("pending_gtts", "{}", "GetPendingGTTOrder"),
        Arguments.of("triggered_gtts", "{}", "GetTrgOi"),
        Arguments.of("gtt_alert_types", "{}", "GetEnabledGTTs"),
        Arguments.of("search_instruments", "{\"text\":\"ITC\"}", "SearchScrip"),
        Arguments.of("quote", "{\"exchange\":\"NSE\",\"token\":\"3045\"}", "GetQuotes"),
        Arguments.of(
            "security_info", "{\"exchange\":\"NSE\",\"token\":\"3045\"}", "GetSecurityInfo"),
        Arguments.of(
            "option_chain",
            "{\"exchange\":\"NFO\",\"tradingsymbol\":\""
                + OPTION
                + "\",\"strike_price\":\"24000\",\"count\":1}",
            "GetOptionChain"),
        Arguments.of(
            "historical_data",
            "{\"exchange\":\"NSE\",\"token\":\"3045\",\"from_date\":\"2026-11-13\","
                + "\"to_date\":\"2026-11-13T15:30:00+05:30\",\"interval\":5}",
            "TPSeries"),
        Arguments.of(
            "daily_history",
            "{\"exchange\":\"NSE\",\"tradingsymbol\":\"ITC-EQ\",\"from_date\":\"2026-11-01\","
                + "\"to_date\":\"2026-11-13\"}",
            "EODChartData"),
        Arguments.of(
            "request",
            "{\"endpoint\":\"Limits\",\"payload\":{},\"state_changing\":false}",
            "Limits"),
        Arguments.of("instruments", "{\"exchange\":\"NSE\"}", null),
        Arguments.of("download_instruments", "{\"exchange\":\"NSE\"}", null));
  }

  @ParameterizedTest(name = "{0} {1}")
  @MethodSource("reads")
  void everyReadIsOneRequestWithAResultAndNoAccountId(
      String method, String args, @Nullable String endpoint) {
    Served served = serve(driver(), req(1, method, args));
    assertThat(served.status()).isZero();
    Map<String, @Nullable Object> reply = served.reply(1);
    assertThat(reply).as(method).containsOnlyKeys("id", "result");
    assertThat(endpoints(broker.requests()))
        .containsExactlyElementsOf(endpoint == null ? List.of() : List.of(endpoint));
    // The handshake is the one line that names the account id.
    String replies = served.out().substring(served.out().indexOf('\n') + 1);
    assertThat(replies.toUpperCase(Locale.ROOT)).doesNotContain(ACCOUNT);
  }

  @Test
  void aModelIsAnObjectOfItsContractNamesWithDecimalsAsStringsAndItsRaw() {
    Driver.Built driver = driver();
    call(driver, "place_order", PLACE);
    List<@Nullable Object> book = list(call(driver, "orders", "{}").get("result"));
    Map<String, @Nullable Object> order = map(book.get(0));
    assertThat(order).containsKeys("order_id", "tradingsymbol", "price", "raw", "extra");
    assertThat(order.get("price")).isEqualTo("360.00");
    Map<String, @Nullable Object> raw = map(order.get("raw"));
    assertThat(raw).containsKey("norenordno").doesNotContainKeys("uid", "actid");
    assertThat(order).doesNotContainKeys("user_id", "account_id", "client_id");
  }

  @Test
  void aProfileCarriesNoAccountIdAtAnyDepth() {
    Map<String, @Nullable Object> profile = map(call(driver(), "profile", "{}").get("result"));
    assertThat(profile).containsKey("uname").doesNotContainKeys("user_id", "account_id");
    assertThat(map(profile.get("raw"))).doesNotContainKeys("uid", "actid");
  }

  @Test
  void anOrderHistoryAndAnOrderMarginAreOneRequestEach() {
    Driver.Built driver = driver();
    String id = text(call(driver, "place_order", PLACE).get("result"));
    assertThat(call(driver, "order_history", orderArg(id))).containsKey("result");
    broker.setReply(
        "GetOrderMargin", Map.of("stat", "Ok", "remarks", "Order Success", "cash", "1000"));
    String margin =
        "{\"exchange\":\"NSE\",\"tradingsymbol\":\"ITC-EQ\",\"quantity\":1,\"price\":\"360.00\","
            + "\"product\":\"CNC\",\"transaction_type\":\"BUY\",\"order_type\":\"LIMIT\"}";
    assertThat(call(driver, "order_margin", margin)).containsKey("result");
    assertThat(endpoints(broker.requests()))
        .containsExactly("PlaceOrder", "SingleOrdHist", "GetOrderMargin");
  }

  // ------------------------------------------------------------------ errors

  @Test
  void aRejectionIsADefiniteErrorWithItsWireBodyAndTheDriverGoesOn() {
    broker.failNext("PlaceOrder", Drills.reject("RMS:Margin Exceeds"));
    Served served = serve(driver(), req(1, "place_order", PLACE), req(2, "place_order", PLACE));
    Map<String, @Nullable Object> error = map(served.reply(1).get("error"));
    assertThat(error)
        .containsOnlyKeys(
            "type", "message", "stat", "emsg", "http_status", "raw", "sliced_result", "fields");
    assertThat(error.get("type")).isEqualTo("OrderRejectedError");
    assertThat(error.get("stat")).isEqualTo("Not_Ok");
    assertThat(text(error.get("emsg"))).contains("Margin Exceeds");
    assertThat(text(error.get("message"))).contains("Margin Exceeds");
    assertThat(num(error.get("http_status"))).isEqualTo("200");
    assertThat(map(error.get("raw")).get("stat")).isEqualTo("Not_Ok");
    assertThat(error.get("sliced_result")).isNull();
    assertThat(list(error.get("fields"))).isEmpty();
    assertThat(served.reply(2)).containsKey("result");
    assertThat(endpoints(broker.requests())).containsExactly("PlaceOrder", "PlaceOrder");
  }

  /**
   * specifications/live-driver.md: a price-band refusal is the protocol's {@code
   * OrderRejectedError}.
   */
  @Test
  void aPriceBandRefusalIsReportedAsAnOrderRejectionNotAnUnknownOutcome() {
    String lpp = "17070: The Price is out of the current LPP range.";
    broker.failNext("PlaceOrder", Drills.reject(lpp));
    Served served = serve(driver(), req(1, "place_order", PLACE), req(2, "place_order", PLACE));
    Map<String, @Nullable Object> error = map(served.reply(1).get("error"));
    assertThat(error.get("type")).isEqualTo("OrderRejectedError");
    assertThat(error.get("stat")).isEqualTo("Not_Ok");
    assertThat(text(error.get("emsg"))).isEqualTo(lpp);
    assertThat(served.reply(2)).containsKey("result"); // the driver goes on
    assertThat(endpoints(broker.requests())).containsExactly("PlaceOrder", "PlaceOrder");
  }

  @Test
  void aPriceBandExceptionOfAWriteIsNamedOrderRejectedError() {
    Supplier<Throwable> failure =
        () ->
            new PriceBandException(
                "PlaceOrder failed: LPP",
                "PlaceOrder",
                200,
                "The Price is out of the LPP range",
                null,
                null);
    Driver.Built driver = driver(inner -> failingAfterSend(inner, "PlaceOrder", 1, failure));
    Served served = serve(driver, req(1, "place_order", PLACE), req(2, "orders", "{}"));
    Map<String, @Nullable Object> error = map(served.reply(1).get("error"));
    assertThat(error.get("type")).isEqualTo("OrderRejectedError");
    assertThat(served.reply(2)).containsKey("result");
  }

  static Stream<Arguments> drills() {
    return Stream.of(
        Arguments.of(Drills.reject("RMS:Margin Exceeds"), "OrderRejectedError", 1),
        Arguments.of(Drills.timeoutAfterSend(), "OrderStatusUnknownError", 1),
        Arguments.of(Drills.connectError(), "NetworkError", 0),
        Arguments.of(Drills.rateLimit(), "RateLimitError", 1),
        Arguments.of(Drills.serverError(), "OrderStatusUnknownError", 1),
        Arguments.of(Drills.badBody(), "OrderStatusUnknownError", 1),
        Arguments.of(Drills.sessionExpired(), "AuthenticationError", 1));
  }

  @ParameterizedTest(name = "{1}")
  @MethodSource("drills")
  void aFailedWriteIsItsContractErrorAndIsNeverRetried(Drill drill, String type, int recorded) {
    broker.failNext("PlaceOrder", drill);
    Served served = serve(driver(), req(1, "place_order", PLACE), req(2, "orders", "{}"));
    Map<String, @Nullable Object> error = map(served.reply(1).get("error"));
    assertThat(error.get("type")).isEqualTo(type);
    assertThat(served.reply(2)).containsKey("result"); // the driver goes on
    assertThat(endpoints(broker.requests()).stream().filter("PlaceOrder"::equals))
        .hasSize(recorded);
    assertThat(error.get("sliced_result")).isNull();
  }

  @Test
  void anAmbiguousWriteKeepsItsHttpStatusAndBodyAndTheOrderMayExist() {
    broker.failNext("PlaceOrder", Drills.serverError());
    Map<String, @Nullable Object> error = map(call(driver(), "place_order", PLACE).get("error"));
    assertThat(error.get("type")).isEqualTo("OrderStatusUnknownError");
    assertThat(num(error.get("http_status"))).isEqualTo("503");
    assertThat(error.get("raw")).isInstanceOf(String.class); // a gateway page is not JSON
    assertThat(error.get("stat")).isNull();
    broker.failNext("PlaceOrder", Drills.timeoutAfterSend());
    Map<String, @Nullable Object> lost = map(call(driver(), "place_order", PLACE).get("error"));
    assertThat(lost.get("type")).isEqualTo("OrderStatusUnknownError");
    assertThat(lost.get("http_status")).isNull();
    assertThat(lost.get("raw")).isNull();
    assertThat(broker.orders()).hasSize(1); // the lost reply's order took effect
  }

  @Test
  void aServerRateLimitWasSentAndTheClientsOwnWasNot() {
    broker.failNext("PlaceOrder", Drills.rateLimit());
    Map<String, @Nullable Object> server = map(call(driver(), "place_order", PLACE).get("error"));
    assertThat(server.get("type")).isEqualTo("RateLimitError");
    assertThat(server.get("sent")).isEqualTo(true);
    assertThat(num(server.get("http_status"))).isEqualTo("429");

    Driver.Built limited =
        driver(
            inner -> inner,
            ClientConfig.builder()
                .orderRateLimitPerSecond(1)
                .orderRateLimitPerMinute(1)
                .orderRateLimitMaxWait(0)
                .build());
    Served served = serve(limited, req(1, "place_order", PLACE), req(2, "place_order", PLACE));
    assertThat(served.reply(1)).containsKey("result");
    Map<String, @Nullable Object> own = map(served.reply(2).get("error"));
    assertThat(own.get("type")).isEqualTo("RateLimitError");
    assertThat(own.get("sent")).isEqualTo(false);
    assertThat(own.get("http_status")).isNull();
  }

  @Test
  void aReadFailureIsItsOwnContractError() {
    broker.failNext("OrderBook", Drills.sessionExpired());
    Map<String, @Nullable Object> error = map(call(driver(), "orders", "{}").get("error"));
    assertThat(error.get("type")).isEqualTo("AuthenticationError");
    assertThat(text(error.get("emsg"))).contains("Session Expired");
  }

  @Test
  void anArgumentTheSdkRefusesIsARequestValidationErrorNamingItsFields() {
    Map<String, @Nullable Object> error =
        map(
            call(driver(), "place_order", PLACE.replace("\"quantity\":1", "\"quantity\":0"))
                .get("error"));
    assertThat(error.get("type")).isEqualTo("RequestValidationError");
    List<String> fields = list(error.get("fields")).stream().map(DriverTest::text).toList();
    assertThat(fields).contains("qty").isSorted();
    assertThat(broker.requests()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "place_order|" + "{\"price\":\"not a number\"}",
        "place_order|" + "{\"price\":\"NaN\"}",
        "place_order|" + "{\"price\":360.5}",
        "place_order|" + "{\"quantity\":\"1\"}",
        "place_order|" + "{\"quantity\":1.0}",
        "place_order|" + "{\"amo\":\"yes\"}",
        "place_order|" + "{\"frobnicate\":1}",
        "cancel_order|{}",
        "cancel_order|{\"order_id\":5}",
        "cancel_order|{\"order_id\":\"\"}",
        "cancel_order|{\"order_id\":\"24112700000001\",\"quantity\":1}",
        "exit_order|{\"order_id\":\"24112700000001\",\"product\":\"CO\",\"price\":\"1\"}",
        "orders|{\"product\":\"CNC\"}",
        "place_oco|{\"stop_loss\":\"95\"}",
        "place_oco|{\"stop_loss\":{\"trigger_value\":\"95\",\"colour\":\"red\"}}",
        "option_chain|{\"exchange\":\"NFO\",\"tradingsymbol\":\"X\",\"strike_price\":\"24000\",\"count\":\"1\"}",
        "historical_data|{\"exchange\":\"NSE\",\"token\":\"3045\",\"from_date\":\"yesterday\"}",
        "request|{\"endpoint\":\"Limits\",\"payload\":[]}"
      })
  void anArgumentTheDriverCannotConvertIsAValueErrorAndNothingIsSent(String spec) {
    String[] parts = spec.split("\\|", 2);
    String args = parts[1];
    if (parts[0].equals("place_order") || parts[0].equals("place_oco")) {
      String base = parts[0].equals("place_order") ? PLACE : OCO;
      args = merge(base, args);
    }
    Served served = serve(driver(), req(1, parts[0], args), req(2, "orders", "{}"));
    assertThat(served.status()).isZero();
    Map<String, @Nullable Object> error = map(served.reply(1).get("error"));
    assertThat(error.get("type")).as(spec).isEqualTo("ValueError");
    assertThat(error.get("http_status")).isNull();
    assertThat(served.reply(2)).containsKey("result");
    assertThat(endpoints(broker.requests())).containsExactly("OrderBook");
  }

  // ------------------------------------------------------------------ unexpected failures
  // specifications/live-driver.md, "Reply": an unknown error of a state-changing call is
  // OrderStatusUnknownError (its outcome is ambiguous), of a read NetworkError; the driver goes on.

  static Stream<Arguments> unexpected() {
    return Stream.of(
        Arguments.of((Supplier<Throwable>) () -> new IllegalStateException("synthetic failure")),
        Arguments.of((Supplier<Throwable>) () -> new IllegalArgumentException("synthetic failure")),
        Arguments.of((Supplier<Throwable>) () -> new NullPointerException("synthetic failure")),
        Arguments.of((Supplier<Throwable>) () -> new AssertionError("synthetic failure")),
        Arguments.of((Supplier<Throwable>) () -> new StackOverflowError("synthetic failure")),
        Arguments.of((Supplier<Throwable>) () -> new OutOfMemoryError("synthetic failure")),
        Arguments.of((Supplier<Throwable>) () -> new ConfigurationException("synthetic failure")),
        Arguments.of(
            (Supplier<Throwable>)
                () -> RequestValidationException.of("qty", "value_error", "synthetic failure")));
  }

  @ParameterizedTest
  @MethodSource("unexpected")
  void aThrowableAfterAWriteWasHandedOverIsAnUnknownOutcomeAndTheDriverGoesOn(
      Supplier<Throwable> failure) {
    Driver.Built driver = driver(inner -> failingAfterSend(inner, "PlaceOrder", 1, failure));
    Served served = serve(driver, req(1, "place_order", PLACE), req(2, "orders", "{}"));
    assertThat(served.status()).isZero();
    Map<String, @Nullable Object> error = map(served.reply(1).get("error"));
    assertThat(error.get("type")).isEqualTo("OrderStatusUnknownError");
    assertThat(error.get("http_status")).isNull();
    assertThat(served.reply(2)).containsKey("result"); // the driver continues
    assertThat(served.lines()).hasSize(3); // and wrote nothing but the protocol
  }

  @ParameterizedTest
  @MethodSource("unexpected")
  void aThrowableDuringAReadIsANetworkErrorUnlessItIsAContractError(Supplier<Throwable> failure) {
    Throwable sample = failure.get();
    // A contract error keeps its own name on a read (only a write's "nothing was sent" errors
    // after the hand-over are not believed); anything else is a NetworkError.
    String expected =
        sample instanceof ConfigurationException
            ? "ConfigurationError"
            : sample instanceof RequestValidationException
                ? "RequestValidationError"
                : "NetworkError";
    Driver.Built driver = driver(inner -> failingAfterSend(inner, "OrderBook", 1, failure));
    Served served = serve(driver, req(1, "orders", "{}"), req(2, "orders", "{}"));
    Map<String, @Nullable Object> error = map(served.reply(1).get("error"));
    assertThat(error.get("type")).isEqualTo(expected);
    assertThat(served.reply(2)).containsKey("result");
  }

  @Test
  void anIllegalArgumentOfARequestRefusedBeforeSendingIsAValueError() {
    // request() refuses a null value at any depth with IllegalArgumentException, nothing sent.
    Served served =
        serve(
            driver(),
            req(
                1,
                "request",
                "{\"endpoint\":\"Limits\",\"payload\":{\"x\":null},\"state_changing\":false}"),
            req(
                2,
                "request",
                "{\"endpoint\":\"PlaceOrder\",\"payload\":{\"x\":null},\"state_changing\":true}"));
    assertThat(map(served.reply(1).get("error")).get("type")).isEqualTo("ValueError");
    assertThat(map(served.reply(2).get("error")).get("type")).isEqualTo("ValueError");
    assertThat(broker.requests()).isEmpty();
  }

  @Test
  void anUnexpectedThrowableBeforeAnythingIsSentIsStillAnUnknownOutcomeForAWrite() {
    Driver.Built driver =
        driver(
            inner ->
                new Delegating(inner) {
                  @Override
                  public RawResponse send(PreparedRequest request, SendOptions options)
                      throws TransportFailure {
                    if (endpointOf(request).equals("PlaceOrder")) {
                      throw new IllegalStateException("synthetic failure before the hand-over");
                    }
                    return super.send(request, options);
                  }
                });
    Map<String, @Nullable Object> error = map(call(driver, "place_order", PLACE).get("error"));
    assertThat(error.get("type")).isEqualTo("OrderStatusUnknownError");
    assertThat(text(error.get("message"))).contains("IllegalStateException");
  }

  @Test
  void anUnexpectedThrowableIsLoggedToStderrWithItsTypeAndNoStackTrace() {
    Driver.Built driver =
        driver(
            inner ->
                failingAfterSend(inner, "PlaceOrder", 1, () -> new IllegalStateException("boom")));
    Served served = serve(driver, req(1, "place_order", PLACE));
    assertThat(served.log())
        .contains("place_order")
        .contains("IllegalStateException")
        .contains("boom");
    assertThat(served.log()).doesNotContain("\tat ");
    assertThat(served.out()).doesNotContain("\tat ");
  }

  @Test
  void aSuccessWithoutItsWireBodyIsNeverReportedAsASuccess() {
    // A client whose transport bypasses the tap: the SDK succeeds, the driver has no wire body.
    TradeSmart untapped = broker.client();
    Driver.Built built = driver();
    Driver.Built bypass =
        new Driver.Built(untapped, built.tap(), "uat", List.of(), untapped::close);
    open.add(bypass);
    Map<String, @Nullable Object> reply = call(bypass, "place_order", PLACE);
    Map<String, @Nullable Object> error = map(reply.get("error"));
    assertThat(error.get("type")).isEqualTo("OrderStatusUnknownError");
    assertThat(reply).doesNotContainKey("result");
    assertThat(broker.orders()).hasSize(1); // it was placed: the outcome is unknown, not a guess
  }

  // ------------------------------------------------------------------ protocol violations

  @ParameterizedTest
  @ValueSource(
      strings = {
        "not json",
        "",
        "[1,2]",
        "\"text\"",
        "{}",
        "{\"id\":1}",
        "{\"method\":\"orders\"}",
        "{\"id\":\"1\",\"method\":\"orders\"}",
        "{\"id\":1.5,\"method\":\"orders\"}",
        "{\"id\":true,\"method\":\"orders\"}",
        "{\"id\":99999999999999999999,\"method\":\"orders\"}",
        "{\"id\":1,\"method\":5}",
        "{\"id\":1,\"method\":\"\"}",
        "{\"id\":1,\"method\":\"orders\",\"args\":[]}",
        "{\"id\":1,\"method\":\"frobnicate\",\"args\":{}}",
        "{\"id\":1,\"method\":\"placeOrder\",\"args\":{}}",
        "{\"id\":1,\"method\":\"toString\",\"args\":{}}"
      })
  void aMalformedLineOrAnUnknownMethodStopsTheDriverWithNoReplyAndNoCall(String line) {
    Served served = serve(driver(), line, req(2, "orders", "{}"));
    assertThat(served.status()).isEqualTo(1);
    assertThat(served.lines()).hasSize(1); // the hello only: no reply, never a guess
    assertThat(broker.requests()).isEmpty();
    assertThat(served.log()).contains("protocol violation");
  }

  @Test
  void aLastLineWithoutItsNewlineIsAViolationAndIsNotCalled() {
    Served served =
        serveText(driver(), req(1, "orders", "{}") + "\n" + req(2, "place_order", PLACE));
    assertThat(served.status()).isEqualTo(1);
    assertThat(served.lines()).hasSize(2);
    assertThat(endpoints(broker.requests())).containsExactly("OrderBook");
    assertThat(broker.orders()).isEmpty();
  }

  @Test
  void inputThatIsNotUtf8IsAViolation() {
    byte[] bytes = {'{', '"', 'i', 'd', '"', ':', '1', ',', (byte) 0xff, '}', '\n'};
    Served served = serveReader(driver(), Driver.input(new ByteArrayInputStream(bytes)));
    assertThat(served.status()).isEqualTo(1);
    assertThat(served.lines()).hasSize(1);
  }

  @Test
  void aLineLongerThanTheLimitIsAViolation() {
    String huge =
        "{\"id\":1,\"method\":\"orders\",\"args\":{\"x\":\"" + "a".repeat(2_000_000) + "\"}}";
    Served served = serve(driver(), huge);
    assertThat(served.status()).isEqualTo(1);
    assertThat(served.lines()).hasSize(1);
    assertThat(broker.requests()).isEmpty();
  }

  @Test
  void aValidRequestBeforeAViolationIsAnsweredAndNothingAfterIt() {
    Served served = serve(driver(), req(1, "orders", "{}"), "oops", req(3, "place_order", PLACE));
    assertThat(served.status()).isEqualTo(1);
    assertThat(served.lines()).hasSize(2);
    assertThat(broker.orders()).isEmpty();
  }

  // ------------------------------------------------------------------ redaction

  @Test
  void knownSecretsAndTheAccountIdAreMaskedInErrorTextsAndInTheLog() {
    String secret = "very-secret-value-0042";
    broker.failNext("PlaceOrder", Drills.reject("rejected for " + ACCOUNT + " with " + secret));
    Driver.Built driver = driver();
    Driver.Built masked =
        new Driver.Built(driver.client(), driver.tap(), "uat", List.of(secret), () -> {});
    Served served =
        serve(masked, req(1, "place_order", PLACE), "{\"id\":2,\"method\":\"" + secret + "\"}");
    Map<String, @Nullable Object> error = map(served.reply(1).get("error"));
    assertThat(text(error.get("message")))
        .doesNotContain(secret)
        .doesNotContain(ACCOUNT)
        .contains("***");
    assertThat(text(error.get("emsg"))).doesNotContain(secret).doesNotContain(ACCOUNT);
    assertThat(served.log()).contains("protocol violation").doesNotContain(secret);
  }

  @Test
  void theRedactingStreamMasksWholeLinesAndKeepsAPartialLineUntilItEnds() throws IOException {
    ByteArrayOutputStream sink = new ByteArrayOutputStream();
    DriverProtocol.Masker masker = new DriverProtocol.Masker(List.of(SYNTHETIC_TOKEN));
    DriverProtocol.RedactingOutput out = new DriverProtocol.RedactingOutput(sink, masker);
    PrintStream print = new PrintStream(out, true, UTF_8);
    print.print("a line with " + SYNTHETIC_TOKEN.substring(0, 10));
    print.flush();
    assertThat(sink.size()).isZero(); // a partial line is held: a secret may still be split
    print.println(SYNTHETIC_TOKEN.substring(10) + " in it");
    print.println("Bearer abc.def and access_token=xyz");
    out.drain();
    String text = sink.toString(UTF_8);
    assertThat(text)
        .doesNotContain(SYNTHETIC_TOKEN)
        .doesNotContain("abc.def")
        .doesNotContain("xyz");
    assertThat(text).contains("a line with ***").contains("Bearer ***");
  }

  @Test
  void theEnvironmentsSecretValuesAreKnownToTheMasker() {
    Map<String, String> env = new HashMap<>();
    env.put("TRADESMART_ACCESS_TOKEN", SYNTHETIC_TOKEN);
    env.put("TRADESMART_SECRET_KEY", "synthetic-secret-key-77");
    env.put("TRADESMART_LIVE_ORDER_ACCOUNT", "ACCT99");
    env.put("TRADESMART_ENV", "uat");
    env.put("PATH", "/usr/bin");
    assertThat(DriverProtocol.Masker.envSecrets(env))
        .containsExactlyInAnyOrder(SYNTHETIC_TOKEN, "synthetic-secret-key-77", "ACCT99");
  }

  // ------------------------------------------------------------------ the live client

  @Test
  void theLiveClientSendsThroughTheSdksOwnTransportAndRepliesWithTheWireBody() throws Exception {
    try (LoopbackServer server =
        new LoopbackServer(
            request ->
                new LoopbackServer.Answer(
                    200,
                    "{\"request_time\":\"10:00:00 27-11-2026\",\"stat\":\"Ok\","
                        + "\"norenordno\":\"24112700000001\",\"uid\":\"TEST01\","
                        + "\"actid\":\"TEST01\",\"nested\":{\"client_id\":\"TEST01\",\"n\":1.50}}"))) {
      Map<String, String> env = new HashMap<>(production());
      env.put("TRADESMART_CLIENT_ID", ACCOUNT);
      env.put("TRADESMART_ACCESS_TOKEN", SYNTHETIC_TOKEN);
      env.put("TRADESMART_BASE_URL", server.baseUrl());
      Driver.Built built = Driver.buildFromEnvironment(env);
      open.add(built);
      assertThat(built.environment()).isEqualTo("production");
      assertThat(built.secrets()).contains(SYNTHETIC_TOKEN);
      Served served = serve(built, req(1, "place_order", PLACE));
      Map<String, @Nullable Object> reply = served.reply(1);
      assertThat(reply.get("result")).isEqualTo("24112700000001");
      assertThat(num(reply.get("http_status"))).isEqualTo("200");
      Map<String, @Nullable Object> raw = map(reply.get("raw"));
      assertThat(raw).doesNotContainKeys("uid", "actid").containsEntry("stat", "Ok");
      Map<String, @Nullable Object> nested = map(raw.get("nested"));
      assertThat(nested).doesNotContainKey("client_id");
      assertThat(num(nested.get("n"))).isEqualTo("1.50"); // the wire number, exactly
      assertThat(server.seen).hasSize(1);
      assertThat(server.seen.get(0).path()).endsWith("/PlaceOrder");
      assertThat(server.seen.get(0).header("Authorization")).isEqualTo("Bearer " + SYNTHETIC_TOKEN);
      assertThat(served.log()).doesNotContain(SYNTHETIC_TOKEN);
    }
  }

  @Test
  void withoutAUsableLoginTheLiveDriverRefusesToStart() {
    Map<String, String> env = new HashMap<>(production());
    env.put("TRADESMART_CLIENT_ID", ACCOUNT);
    env.putAll(optIns());
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int status =
        Driver.run(
            env,
            new BufferedReader(new StringReader(req(1, "orders", "{}") + "\n")),
            new PrintStream(out, true, UTF_8),
            new DriverProtocol.Log(
                new PrintStream(err, true, UTF_8), new DriverProtocol.Masker(List.of())),
            Driver::buildFromEnvironment);
    assertThat(status).isEqualTo(2);
    assertThat(out.size()).isZero();
    assertThat(err.toString(UTF_8)).contains("could not build the client");
  }

  // ------------------------------------------------------------------ the environment plan

  @Test
  void productionIsTheDefaultAndKeepsTheBaseUrlOverride() {
    Driver.EnvironmentPlan plain = plan(production());
    assertThat(plain.name()).isEqualTo("production");
    assertThat(plain.config().baseUrl()).isEqualTo(ClientConfig.defaults().baseUrl());
    Map<String, String> env = new HashMap<>(production());
    env.put("TRADESMART_BASE_URL", "https://example.invalid/NorenWClientAPIv2");
    assertThat(plan(env).config().baseUrl()).isEqualTo("https://example.invalid/NorenWClientAPIv2");
    env.put("TRADESMART_ENV", " Production ");
    assertThat(plan(env).name()).isEqualTo("production");
  }

  @Test
  void anotherEnvironmentNeedsItsUrlsAndUsesItsOwnTokenFile() {
    Driver.EnvironmentPlan uat = plan(uat());
    assertThat(uat.name()).isEqualTo("uat");
    assertThat(uat.config().baseUrl()).isEqualTo("https://uat.example.invalid/NorenWClientAPIv2");
    assertThat(uat.config().wsUrl()).isEqualTo("wss://uat.example.invalid/NorenWSAPI/");
    assertThat(uat.config().authorizeUrl()).isEqualTo("https://uat.example.invalid/authorize");
    assertThat(uat.config().scriptMasterBaseUrl())
        .isEqualTo(ClientConfig.defaults().scriptMasterBaseUrl());
    Path production = productionTokenFile();
    assertThat(uat.env().get("TRADESMART_TOKEN_FILE"))
        .isEqualTo(production.resolveSibling("uat-token.json").toString());
    assertThat(uat.config().environment().apply("TRADESMART_TOKEN_FILE"))
        .isEqualTo(uat.env().get("TRADESMART_TOKEN_FILE"));
    Map<String, String> withMaster = new HashMap<>(uat());
    withMaster.put("TRADESMART_ENV_SCRIPT_MASTER_URL", "https://uat.example.invalid");
    assertThat(plan(withMaster).config().scriptMasterBaseUrl())
        .isEqualTo("https://uat.example.invalid");
  }

  @Test
  void aMissingUrlOrABadNameIsRefusedNeverAFallbackToProduction() {
    Map<String, String> env = new HashMap<>(uat());
    env.remove("TRADESMART_ENV_WS_URL");
    assertThatThrownBy(() -> plan(env))
        .isInstanceOf(Driver.Refusal.class)
        .hasMessageContaining("TRADESMART_ENV=uat needs: TRADESMART_ENV_WS_URL");
    Map<String, String> bad = new HashMap<>(uat());
    bad.put("TRADESMART_ENV", "u a t");
    assertThatThrownBy(() -> plan(bad))
        .isInstanceOf(Driver.Refusal.class)
        .hasMessageContaining("not a valid environment name");
  }

  @Test
  void anotherEnvironmentRefusesTheProductionLoginAndAShellToken() {
    Map<String, String> productionFile = new HashMap<>(uat());
    productionFile.put("TRADESMART_TOKEN_FILE", productionTokenFile().toString());
    assertThatThrownBy(() -> plan(productionFile))
        .isInstanceOf(Driver.Refusal.class)
        .hasMessageContaining("is the production token file");
    Map<String, String> named = new HashMap<>(uat());
    named.put(
        "TRADESMART_TOKEN_FILE",
        productionTokenFile().resolveSibling("x").resolve("Token.JSON").toString());
    assertThatThrownBy(() -> plan(named))
        .isInstanceOf(Driver.Refusal.class)
        .hasMessageContaining("named token.json");
    Map<String, String> own = new HashMap<>(uat());
    String file = productionTokenFile().resolveSibling("mine.json").toString();
    own.put("TRADESMART_TOKEN_FILE", file);
    assertThat(plan(own).env().get("TRADESMART_TOKEN_FILE")).isEqualTo(file);
    Map<String, String> shell = new HashMap<>(uat());
    shell.put("TRADESMART_ACCESS_TOKEN", SYNTHETIC_TOKEN);
    assertThatThrownBy(() -> plan(shell))
        .isInstanceOf(Driver.Refusal.class)
        .hasMessageContaining("TRADESMART_ACCESS_TOKEN is set")
        .hasMessageNotContaining(SYNTHETIC_TOKEN);
  }

  @Test
  void anotherEnvironmentRefusesAClientIdThatIsNotItsLogins() throws IOException {
    Path file = productionTokenFile().resolveSibling("uat-token.json");
    Files.createDirectories(file.getParent());
    OffsetDateTime issued = OffsetDateTime.now(ZoneOffset.ofHoursMinutes(5, 30)).minusMinutes(1);
    TokenFile.write(
        file,
        new StoredLogin("SAVED1", Secret.of("saved-token-0001"), issued, Expiry.next(issued)));
    Map<String, String> other = new HashMap<>(uat());
    other.put("TRADESMART_CLIENT_ID", "OTHER2");
    assertThatThrownBy(() -> plan(other))
        .isInstanceOf(Driver.Refusal.class)
        .hasMessageContaining("TRADESMART_CLIENT_ID differs");
    Map<String, String> same = new HashMap<>(uat());
    same.put("TRADESMART_CLIENT_ID", "saved1");
    assertThat(plan(same).name()).isEqualTo("uat");
  }

  // ------------------------------------------------------------------ the order rate (mock only)

  /** Rates that are not a plain integer from 10 to 600 (live-driver.md, "Order rate"). */
  static Stream<String> badRates() {
    return Stream.of(
        "0",
        "1",
        "9",
        "601",
        "1000",
        "600.0",
        "0600",
        "+600",
        "-1",
        " 600",
        "600 ",
        "600\n",
        "",
        "six hundred",
        "1e2",
        "٦٠٠"); // Arabic-Indic digits for 600
  }

  @Test
  void theOrderRateVariableIsTheDocumentedOne() {
    assertThat(Driver.ORDER_RATE_ENV).isEqualTo("TRADESMART_LIVE_DRIVER_ORDER_RATE");
  }

  @ParameterizedTest(name = "starts with the rate {0}")
  @ValueSource(strings = {"10", "200", "540", "600"})
  void aPlainIntegerRateFrom10To600Starts(String rate) {
    Map<String, String> env = new HashMap<>(optIns());
    env.put(Driver.ORDER_RATE_ENV, rate);
    assertThat(Driver.startRefusal(env)).isNull();
  }

  @ParameterizedTest(name = "refuses to start with the rate [{0}]")
  @MethodSource("badRates")
  void anyOtherRateIsAStartUpRefusalNamingTheVariableAndTheRange(String rate) {
    Map<String, String> env = new HashMap<>(optIns());
    env.put(Driver.ORDER_RATE_ENV, rate);
    assertThat(Driver.startRefusal(env))
        .contains("refusing")
        .contains(Driver.ORDER_RATE_ENV)
        .contains("from 10 to 600");
  }

  @Test
  void theMockSessionVariableIsNeverReadByTheDriver() {
    Map<String, String> env = new HashMap<>(optIns());
    env.put("TRADESMART_LIVE_MOCK_ORDER_RATE", "601 orders per minute in mock session 2026-11-14");
    assertThat(Driver.startRefusal(env)).isNull();
    assertThat(plan(env).config().orderRateLimitPerMinute())
        .isEqualTo(ClientConfig.defaults().orderRateLimitPerMinute());
  }

  @Test
  void aBadRateExits2BeforeAnyClientIsBuilt() {
    Map<String, String> env = new HashMap<>(optIns());
    env.put(Driver.ORDER_RATE_ENV, "601");
    AtomicInteger built = new AtomicInteger();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int status =
        Driver.run(
            env,
            new BufferedReader(new StringReader("")),
            new PrintStream(out, true, UTF_8),
            new DriverProtocol.Log(
                new PrintStream(err, true, UTF_8), new DriverProtocol.Masker(List.of())),
            given -> {
              built.incrementAndGet();
              throw new AssertionError("no client may be built");
            });
    assertThat(status).isEqualTo(2);
    assertThat(built).hasValue(0);
    assertThat(out.size()).isZero();
    assertThat(err.toString(UTF_8)).contains(Driver.ORDER_RATE_ENV);
  }

  @Test
  void theClientConfigCarriesTheRateWhenItIsSetAndTheSdkDefaultOtherwise() {
    int sdkDefault = ClientConfig.defaults().orderRateLimitPerMinute();
    assertThat(sdkDefault).isEqualTo(600);
    Map<String, String> prod = new HashMap<>(production());
    prod.put(Driver.ORDER_RATE_ENV, "540");
    ClientConfig fast = plan(prod).config();
    assertThat(fast.orderRateLimitPerMinute()).isEqualTo(540);
    assertThat(fast.orderRateLimitPerSecond())
        .isEqualTo(ClientConfig.defaults().orderRateLimitPerSecond()); // nothing per second
    Map<String, String> other = new HashMap<>(uat());
    other.put(Driver.ORDER_RATE_ENV, "540");
    ClientConfig fastUat = plan(other).config();
    assertThat(fastUat.orderRateLimitPerMinute()).isEqualTo(540);
    assertThat(fastUat.baseUrl()).isEqualTo("https://uat.example.invalid/NorenWClientAPIv2");
    assertThat(plan(production()).config().orderRateLimitPerMinute()).isEqualTo(sdkDefault);
    assertThat(plan(uat()).config().orderRateLimitPerMinute()).isEqualTo(sdkDefault);
    Map<String, String> bad = new HashMap<>(production());
    bad.put(Driver.ORDER_RATE_ENV, "601");
    assertThatThrownBy(() -> plan(bad))
        .isInstanceOf(Driver.Refusal.class)
        .hasMessageContaining(Driver.ORDER_RATE_ENV);
  }

  @Test
  void theLiveClientIsBuiltWithTheHarnessRate() {
    Map<String, String> env = new HashMap<>(production());
    env.put("TRADESMART_CLIENT_ID", ACCOUNT);
    env.put("TRADESMART_ACCESS_TOKEN", SYNTHETIC_TOKEN);
    env.put(Driver.ORDER_RATE_ENV, "540");
    Driver.Built fast = Driver.buildFromEnvironment(env);
    open.add(fast);
    assertThat(fast.client().config().orderRateLimitPerMinute()).isEqualTo(540);
    env.remove(Driver.ORDER_RATE_ENV);
    Driver.Built plain = Driver.buildFromEnvironment(env);
    open.add(plain);
    assertThat(plain.client().config().orderRateLimitPerMinute()).isEqualTo(600);
  }

  // ------------------------------------------------------------------ the protocol channel, end to
  // end

  @Test
  void theProtocolChannelCarriesOnlyProtocolLinesWhateverTheProcessPrints() throws Exception {
    Map<String, String> env = childEnv();
    env.put("TRADESMART_ACCESS_TOKEN", SYNTHETIC_TOKEN);
    Child child =
        runChild(
            List.of(
                "-Xlog:disable",
                "-Xlog:all=warning:stderr",
                "-Dorg.slf4j.simpleLogger.logFile=System.out",
                "-Dorg.slf4j.simpleLogger.defaultLogLevel=debug"),
            classPath(true),
            NoisyChild.class.getName(),
            env,
            req(1, "place_order", PLACE) + "\n" + req(2, "orders", "{}") + "\n");
    assertThat(child.exit()).as("stderr: %s", child.stderr()).isZero();
    assertProtocolOnly(child.stdout(), 2);
    assertThat(child.stdout()).doesNotContain("stray").doesNotContain(SYNTHETIC_TOKEN);
    assertThat(child.stderr())
        .contains("stray stdout line while the client is built")
        .contains("stray stdout line during a call")
        .contains("slf4j line during a call")
        .contains("sdk log line during a call")
        .contains("***")
        .doesNotContain(SYNTHETIC_TOKEN);
  }

  /**
   * A child JVM gets only the test's fake environment, except on Windows its temporary folder
   * ({@code TMP}, {@code TEMP}: without them {@code java.io.tmpdir} falls back to the Windows
   * folder) and {@code SystemRoot} (sockets need it); nothing else of this JVM's environment.
   */
  @Test
  void aChildJvmOnWindowsKeepsOnlyItsTemporaryFolderAndSystemRoot() {
    Map<String, String> parent =
        Map.of(
            "TMP", "C:\\tmp-a",
            "TEMP", "C:\\tmp-b",
            "SystemRoot", "C:\\Windows",
            "TRADESMART_LIVE_TESTS", "1",
            "PATH", "C:\\bin");
    Map<String, String> env = Map.of("HOME", "/home/test", "TEMP", "C:\\own");
    assertThat(childEnvironment(env, true, parent))
        .isEqualTo(
            Map.of(
                "HOME", "/home/test",
                "TMP", "C:\\tmp-a",
                "TEMP", "C:\\own",
                "SystemRoot", "C:\\Windows"));
    assertThat(childEnvironment(env, false, parent)).isEqualTo(env);
    assertThat(childEnvironment(Map.of(), true, Map.of())).isEmpty();
  }

  @Test
  void withoutAnSlf4jProviderItsOwnWarningStaysOffTheProtocolChannel() throws Exception {
    Child child =
        runChild(
            List.of(
                "-Xlog:disable",
                "-Xlog:all=warning:stderr",
                "-Dslf4j.internal.report.stream=System.out"),
            classPath(false),
            DriverOffline.class.getName(),
            childEnv(),
            req(1, "orders", "{}") + "\n");
    assertThat(child.exit()).as("stderr: %s", child.stderr()).isZero();
    assertProtocolOnly(child.stdout(), 1);
    assertThat(child.stderr()).contains("SLF4J");
  }

  // ------------------------------------------------------------------ helpers

  /** Runs in a child JVM: the offline driver, with a process that prints and logs everywhere. */
  public static final class NoisyChild {

    private NoisyChild() {}

    public static void main(String[] args) {
      String token = Objects.requireNonNullElse(System.getenv("TRADESMART_ACCESS_TOKEN"), "");
      System.exit(
          Driver.launch(
              System.getenv(),
              env -> {
                noise(token, "while the client is built");
                return DriverOffline.build(
                    env,
                    inner ->
                        new Delegating(inner) {
                          @Override
                          public RawResponse send(PreparedRequest request, SendOptions options)
                              throws TransportFailure {
                            noise(token, "during a call");
                            return super.send(request, options);
                          }
                        });
              }));
    }

    static void noise(String token, String when) {
      System.out.println("stray stdout line " + when + " token=" + token);
      System.out.print("a partial stray stdout line " + when);
      System.out.println();
      System.err.println("stray stderr line " + when + " " + token);
      LoggerFactory.getLogger("tradesmart").warn("slf4j line {} {}", when, token);
      SdkLog.of("tradesmart").warn("sdk log line {} access_token={}", when, token);
    }
  }

  /** A transport that passes every call to another one. */
  static class Delegating implements Transport {
    private final Transport inner;

    Delegating(Transport inner) {
      this.inner = inner;
    }

    @Override
    public RawResponse send(PreparedRequest request, SendOptions options) throws TransportFailure {
      return inner.send(request, options);
    }

    @Override
    public CompletableFuture<RawResponse> sendAsync(PreparedRequest request, SendOptions options) {
      return inner.sendAsync(request, options);
    }

    @Override
    public boolean isClosed() {
      return inner.isClosed();
    }

    @Override
    public void close() {
      inner.close();
    }
  }

  static String endpointOf(PreparedRequest request) {
    String path = request.uri().getRawPath();
    return path.substring(path.lastIndexOf('/') + 1);
  }

  /**
   * {@code inner}, except that the {@code nth} call of {@code endpoint} is handed over, then fails.
   */
  static Transport failingAfterSend(
      Transport inner, String endpoint, int nth, Supplier<Throwable> failure) {
    AtomicInteger seen = new AtomicInteger();
    return new Delegating(inner) {
      @Override
      public RawResponse send(PreparedRequest request, SendOptions options)
          throws TransportFailure {
        if (endpointOf(request).equals(endpoint) && seen.incrementAndGet() == nth) {
          options.onSent().run();
          Throwable t = failure.get();
          if (t instanceof TransportFailure f) {
            throw f;
          }
          if (t instanceof RuntimeException r) {
            throw r;
          }
          throw (Error) t;
        }
        return super.send(request, options);
      }
    };
  }

  static Throwable timeout() {
    return TransportFailure.of(new HttpTimeoutException("request timed out"), Phase.SENT);
  }

  /** A driver client on the broker: the broker's own settings and login, through the wire tap. */
  private Driver.Built driver() {
    return driver(inner -> inner, ClientConfig.defaults());
  }

  private Driver.Built driver(UnaryOperator<Transport> around) {
    return driver(around, ClientConfig.defaults());
  }

  private Driver.Built driver(UnaryOperator<Transport> around, ClientConfig settings) {
    TradeSmart probe = broker.client(settings);
    ClientConfig config = probe.config();
    AccessToken token = Objects.requireNonNull(probe.accessToken());
    probe.close();
    Transport inner =
        around.apply(
            new BrokerTransport(new RestRoutes(OfflineBrokerAccess.state(broker)), broker));
    Driver.WireTap tap = new Driver.WireTap(inner, () -> ScriptMaster.unclosed(inner));
    TradeSmart client = Driver.client(ACCOUNT, token, config, tap);
    Driver.Built built =
        new Driver.Built(client, tap, "uat", List.of(token.accessToken().reveal()), client::close);
    open.add(built);
    return built;
  }

  record Served(int status, List<Map<String, @Nullable Object>> lines, String out, String log) {
    Map<String, @Nullable Object> reply(int n) {
      return lines.get(n);
    }
  }

  private Served serve(Driver.Built built, String... requests) {
    StringBuilder input = new StringBuilder();
    for (String request : requests) {
      input.append(request).append('\n');
    }
    return serveText(built, input.toString());
  }

  private Served serveText(Driver.Built built, String input) {
    return serveReader(built, new BufferedReader(new StringReader(input)));
  }

  private Served serveReader(Driver.Built built, BufferedReader in) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    DriverProtocol.Log log =
        new DriverProtocol.Log(
            new PrintStream(err, true, UTF_8), new DriverProtocol.Masker(built.secrets()));
    int status =
        Driver.serve(
            in,
            new PrintStream(out, true, UTF_8),
            built.client(),
            DriverProtocol.Hello.of(built.environment(), built.client().clientId(), NONCE),
            built.tap(),
            log);
    String text = out.toString(UTF_8);
    assertThat(text).endsWith("\n");
    List<Map<String, @Nullable Object>> lines = new ArrayList<>();
    for (String line : text.substring(0, text.length() - 1).split("\n", -1)) {
      lines.add(map(JsonReader.parse(line)));
    }
    return new Served(status, lines, text, err.toString(UTF_8));
  }

  /** One request in a session of its own: its one reply. */
  private Map<String, @Nullable Object> call(Driver.Built built, String method, String args) {
    Served served = serve(built, req(7, method, args));
    assertThat(served.status()).isZero();
    assertThat(served.lines()).hasSize(2);
    assertThat(num(served.reply(1).get("id"))).isEqualTo("7");
    return served.reply(1);
  }

  /** One write: exactly one request, to {@code endpoint}; its reply carries that wire body. */
  private String writeOk(Driver.Built built, String method, String args, String endpoint) {
    int before = broker.requests().size();
    Map<String, @Nullable Object> reply = call(built, method, args);
    assertThat(reply)
        .as(method + " " + reply)
        .containsOnlyKeys("id", "result", "raw", "http_status");
    List<OfflineRequest> sent = broker.requests().subList(before, broker.requests().size());
    assertThat(endpoints(sent)).as(method).containsExactly(endpoint);
    assertThat(num(reply.get("http_status"))).isEqualTo("200");
    Map<String, @Nullable Object> raw = map(reply.get("raw"));
    assertThat(raw).containsKey("stat").doesNotContainKeys("uid", "actid", "client_id");
    return text(reply.get("result"));
  }

  static String req(int id, String method, String args) {
    return "{\"id\":" + id + ",\"method\":\"" + method + "\",\"args\":" + args + "}";
  }

  static String orderArg(String id) {
    return "{\"order_id\":\"" + id + "\"}";
  }

  static String alertArg(String id) {
    return "{\"alert_id\":\"" + id + "\"}";
  }

  static String withAlert(String id, String args) {
    return "{\"alert_id\":\"" + id + "\"," + args.substring(1);
  }

  /** {@code base} with the keys of {@code changes} replaced or added (one level). */
  static String merge(String base, String changes) {
    Map<String, @Nullable Object> merged = new LinkedHashMap<>(map(JsonReader.parse(base)));
    merged.putAll(map(JsonReader.parse(changes)));
    return DriverProtocol.json(merged);
  }

  static List<String> endpoints(List<OfflineRequest> requests) {
    return requests.stream().map(OfflineRequest::endpoint).toList();
  }

  @SuppressWarnings("unchecked")
  static Map<String, @Nullable Object> map(@Nullable Object value) {
    assertThat(value).isInstanceOf(Map.class);
    return (Map<String, @Nullable Object>) Objects.requireNonNull(value);
  }

  @SuppressWarnings("unchecked")
  static List<@Nullable Object> list(@Nullable Object value) {
    assertThat(value).isInstanceOf(List.class);
    return (List<@Nullable Object>) Objects.requireNonNull(value);
  }

  static String num(@Nullable Object value) {
    assertThat(value).isInstanceOf(JsonNumber.class);
    return ((JsonNumber) Objects.requireNonNull(value)).text();
  }

  static String text(@Nullable Object value) {
    assertThat(value).isInstanceOf(String.class);
    return (String) Objects.requireNonNull(value);
  }

  /** The isolated test environment without its token-file override (the production default). */
  static Map<String, String> production() {
    Map<String, String> env = new HashMap<>(TestEnvironment.current());
    env.remove("TRADESMART_TOKEN_FILE");
    return env;
  }

  static Map<String, String> uat() {
    Map<String, String> env = new HashMap<>(production());
    env.put("TRADESMART_ENV", "uat");
    env.put("TRADESMART_ENV_BASE_URL", "https://uat.example.invalid/NorenWClientAPIv2");
    env.put("TRADESMART_ENV_WS_URL", "wss://uat.example.invalid/NorenWSAPI/");
    env.put("TRADESMART_ENV_AUTHORIZE_URL", "https://uat.example.invalid/authorize");
    return env;
  }

  static Map<String, String> optIns() {
    return Map.of(
        Driver.NONCE_ENV, NONCE, "TRADESMART_LIVE_TESTS", "1", "TRADESMART_LIVE_ORDER_TESTS", "1");
  }

  static Path productionTokenFile() {
    Map<String, String> env = production();
    return TokenFile.resolvePath(env::get, Platform.current(), Path.of("").toAbsolutePath());
  }

  static Driver.EnvironmentPlan plan(Map<String, String> env) {
    return Driver.planEnvironment(
        env, Platform.current(), Path.of("").toAbsolutePath(), Clock.systemUTC());
  }

  // ---- child JVMs

  record Child(int exit, String stdout, String stderr) {}

  /** The offline driver's fake environment: the nonce, both opt-ins and the account (no login). */
  static Map<String, String> childEnv() {
    Map<String, String> env = new HashMap<>(optIns());
    env.put("TRADESMART_LIVE_ORDER_ACCOUNT", ACCOUNT);
    env.put("TRADESMART_ENV", "uat");
    return env;
  }

  /** This test JVM's class path, without slf4j-simple when {@code withProvider} is false. */
  static String classPath(boolean withProvider) {
    String sep = System.getProperty("path.separator");
    return Stream.of(
            System.getProperty("java.class.path").split(java.util.regex.Pattern.quote(sep)))
        .filter(entry -> withProvider || !entry.contains("slf4j-simple"))
        .collect(Collectors.joining(sep));
  }

  /** What a child JVM on Windows takes from this JVM's environment (see the test above). */
  private static final List<String> WINDOWS_PASS_THROUGH = List.of("TMP", "TEMP", "SystemRoot");

  /**
   * A child JVM's whole environment: {@code env}, plus on Windows {@link #WINDOWS_PASS_THROUGH}
   * from {@code parent} where {@code env} does not set them.
   */
  static Map<String, String> childEnvironment(
      Map<String, String> env, boolean windows, Map<String, String> parent) {
    Map<String, String> out = new HashMap<>();
    if (windows) {
      for (String name : WINDOWS_PASS_THROUGH) {
        String value = parent.get(name);
        if (value != null) {
          out.put(name, value);
        }
      }
    }
    out.putAll(env);
    return out;
  }

  static Child runChild(
      List<String> jvm, String classPath, String mainClass, Map<String, String> env, String stdin)
      throws Exception {
    List<String> command = new ArrayList<>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    command.addAll(jvm);
    command.add("-cp");
    command.add(classPath);
    command.add(mainClass);
    ProcessBuilder builder = new ProcessBuilder(command);
    builder.environment().clear();
    builder
        .environment()
        .putAll(
            childEnvironment(
                env, System.getProperty("os.name").startsWith("Windows"), System.getenv()));
    Process process = builder.start();
    CompletableFuture<String> out = readAll(process.getInputStream());
    CompletableFuture<String> err = readAll(process.getErrorStream());
    try (OutputStream in = process.getOutputStream()) {
      in.write(stdin.getBytes(UTF_8));
    }
    if (!process.waitFor(60, TimeUnit.SECONDS)) {
      process.destroyForcibly();
      throw new AssertionError("child JVM did not finish: " + err.getNow(""));
    }
    return new Child(
        process.exitValue(), out.get(10, TimeUnit.SECONDS), err.get(10, TimeUnit.SECONDS));
  }

  private static CompletableFuture<String> readAll(InputStream in) {
    CompletableFuture<String> text = new CompletableFuture<>();
    Thread t =
        new Thread(
            () -> {
              try (in) {
                text.complete(new String(in.readAllBytes(), UTF_8));
              } catch (IOException e) {
                text.completeExceptionally(e);
              }
            },
            "test-child-output");
    t.setDaemon(true);
    t.start();
    return text;
  }

  /**
   * Every stdout line is a protocol line: the hello, then {@code replies} replies, nothing else.
   */
  static void assertProtocolOnly(String stdout, int replies) {
    assertThat(stdout).endsWith("\n");
    String[] lines = stdout.substring(0, stdout.length() - 1).split("\n", -1);
    assertThat(lines).as(stdout).hasSize(1 + replies);
    assertThat(map(JsonReader.parse(lines[0]))).containsOnlyKeys("hello");
    for (int i = 1; i < lines.length; i++) {
      Map<String, @Nullable Object> reply = map(JsonReader.parse(lines[i]));
      assertThat(num(reply.get("id"))).isEqualTo(Integer.toString(i));
      assertThat(reply.containsKey("result") ^ reply.containsKey("error")).isTrue();
    }
    Set<Integer> ascii = stdout.chars().filter(c -> c > 0x7e).boxed().collect(Collectors.toSet());
    assertThat(ascii).isEmpty(); // the protocol is written as ASCII JSON
  }
}
