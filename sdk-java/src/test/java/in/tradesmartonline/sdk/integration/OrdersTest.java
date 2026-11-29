package in.tradesmartonline.sdk.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.GttAlertType;
import in.tradesmartonline.sdk.enums.GttValidity;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.enums.Validity;
import in.tradesmartonline.sdk.errors.OrderRejectedException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.call.RateLimiter;
import in.tradesmartonline.sdk.impl.call.Sleeper;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.json.JsonWriter;
import in.tradesmartonline.sdk.models.OrderMargin;
import in.tradesmartonline.sdk.params.ModifyGttParams;
import in.tradesmartonline.sdk.params.ModifyOrderParams;
import in.tradesmartonline.sdk.params.OrderMarginParams;
import in.tradesmartonline.sdk.params.PlaceGttParams;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.LoopbackServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The order and GTT writes end to end (§2.4, §2.8, §5.2-§5.6): both clients against a loopback
 * server that answers each endpoint with its {@code specifications/test-fixtures/*_success.json};
 * the outcome log has one line per call; a write is never retried; a {@code double} price is sent
 * as its shortest text.
 */
@Timeout(60)
class OrdersTest {

  private static final Path FIXTURES = Path.of("..", "specifications", "test-fixtures");

  private static final String ORDER_ID = "26111000000001";
  private static final String ALERT_ID = "26111200000010";

  /** The endpoint each fixture answers. */
  private static final Map<String, String> FIXTURE_OF =
      Map.ofEntries(
          Map.entry("PlaceOrder", "place_order_success.json"),
          Map.entry("ModifyOrder", "place_order_success.json"),
          Map.entry("CancelOrder", "cancel_order_success.json"),
          Map.entry("ExitSNOOrder", "cancel_order_success.json"),
          Map.entry("GetOrderMargin", "order_margin_success.json"),
          Map.entry("PlaceGTTOrder", "place_gtt_success.json"),
          Map.entry("ModifyGTTOrder", "modify_gtt_success.json"),
          Map.entry("CancelGTTOrder", "cancel_gtt_success.json"));

  /** What the server answers instead of the fixture ({@code null}: the fixture). */
  private volatile LoopbackServer.@Nullable Answer override;

  private final Harness h = new Harness();
  private LoopbackServer server;
  private TradeSmart sync;
  private AsyncTradeSmart async;

  @BeforeEach
  void start() throws IOException {
    server =
        new LoopbackServer(
            request -> {
              LoopbackServer.Answer answer = override;
              if (answer != null) {
                return answer;
              }
              String endpoint = request.path().substring(request.path().lastIndexOf('/') + 1);
              return new LoopbackServer.Answer(200, fixture(FIXTURE_OF.get(endpoint)));
            });
    ClientConfig config = ClientConfig.builder().baseUrl(server.baseUrl()).build();
    TradeSmart.Options options =
        TradeSmart.Options.builder().accessToken("synthetic-token").config(config).build();
    // The real JDK transport (null) with the harness's capturing loggers.
    ClientCore.Wiring wiring =
        new ClientCore.Wiring(
            null,
            Clock.systemUTC(),
            RateLimiter.monotonicClock(),
            Sleeper.system(),
            h.orders.log(),
            h.transportLog.log(),
            h.root.log());
    sync = TestClients.sync("TEST123", options, wiring);
    async = TestClients.async("TEST123", options, wiring);
  }

  @AfterEach
  void stop() {
    sync.close();
    async.close();
    server.close();
  }

  private static String fixture(String name) throws IOException {
    return Files.readString(FIXTURES.resolve(name), StandardCharsets.UTF_8);
  }

  /** Runs one call on both clients; asserts equal results and returns the blocking one. */
  private <T> T both(
      Function<TradeSmart, T> blocking, Function<AsyncTradeSmart, CompletableFuture<T>> future)
      throws Exception {
    T a = blocking.apply(sync);
    T b = future.apply(async).get(10, TimeUnit.SECONDS);
    assertThat(b).as("async equals sync").isEqualTo(a);
    return a;
  }

  private String lastBody() {
    return server.seen.get(server.seen.size() - 1).body();
  }

  private static PlaceOrderParams.Builder limitBuy() {
    return PlaceOrderParams.builder()
        .exchange(Exchange.NSE)
        .tradingsymbol("INFY-EQ")
        .quantity(1)
        .transactionType(TransactionType.BUY)
        .product(Product.CNC)
        .orderType(OrderType.LIMIT)
        .price("1500");
  }

  private static PlaceGttParams placeGtt() {
    return PlaceGttParams.builder()
        .exchange(Exchange.NSE)
        .tradingsymbol("INFY-EQ")
        .alertType(GttAlertType.LTP_BELOW)
        .triggerValue("1500")
        .quantity(1)
        .transactionType(TransactionType.BUY)
        .product(Product.CNC)
        .orderType(OrderType.LIMIT)
        .price("1500")
        .tag("gtt-1")
        .build();
  }

  private static ModifyGttParams modifyGtt() {
    return ModifyGttParams.builder()
        .exchange(Exchange.NSE)
        .tradingsymbol("INFY-EQ")
        .alertType(GttAlertType.LTP_BELOW)
        .triggerValue("1550")
        .quantity(1)
        .transactionType(TransactionType.BUY)
        .product(Product.CNC)
        .orderType(OrderType.LIMIT)
        .price("1500")
        .tag("gtt-1")
        .validity(Validity.DAY)
        .alertValidity(GttValidity.GTT)
        .build();
  }

  @Test
  void aPlacedOrderReturnsTheOrderIdAndLogsOneLinePerCall() throws Exception {
    PlaceOrderParams params = limitBuy().build();
    assertThat(this.<String>both(c -> c.placeOrder(params), c -> c.placeOrder(params)))
        .isEqualTo("26110700000001");
    assertThat(server.seen).hasSize(2);
    assertThat(h.outcomeLines())
        .containsExactly(
            "PlaceOrder accepted order_id=26110700000001",
            "PlaceOrder accepted order_id=26110700000001");
    assertThat(h.outcomeWarnings()).isEmpty();
  }

  @Test
  void placeOrderAnswered503IsNotRetriedAndIsUnknown() {
    override = new LoopbackServer.Answer(503, "<html><body>503 Service Unavailable</body></html>");
    assertThatThrownBy(() -> sync.placeOrder(limitBuy().build()))
        .isInstanceOf(OrderStatusUnknownException.class);
    assertThat(server.seen).hasSize(1);
    assertThatThrownBy(() -> async.placeOrder(limitBuy().build()).get(10, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .cause()
        .isInstanceOf(OrderStatusUnknownException.class);
    assertThat(server.seen).as("never resent").hasSize(2);
    assertThat(h.outcomeLines())
        .containsExactly("PlaceOrder unknown order_id=-", "PlaceOrder unknown order_id=-");
    assertThat(h.outcomeWarnings())
        .containsExactly(
            "PlaceOrder: order status unknown; check orders() before acting",
            "PlaceOrder: order status unknown; check orders() before acting");
  }

  @Test
  void placeOrderAnswered503WithAJsonNotOkBodyIsRejectedAndNotRetried() {
    // §5 (the body decides, whatever the status): a JSON Not_Ok on a 5xx is a rejection.
    override = new LoopbackServer.Answer(503, "{\"stat\":\"Not_Ok\",\"emsg\":\"busy\"}");
    assertThatThrownBy(() -> sync.placeOrder(limitBuy().build()))
        .isInstanceOf(OrderRejectedException.class);
    assertThat(server.seen).hasSize(1);
    assertThat(h.outcomeLines()).containsExactly("PlaceOrder rejected order_id=-");
  }

  @Test
  void anOkPlaceOrderAckWithoutAnOrderNumberIsUnknownAndNotResent() {
    override = new LoopbackServer.Answer(200, "{\"stat\":\"Ok\",\"norenordno\":\" \"}");
    assertThatThrownBy(() -> sync.placeOrder(limitBuy().build()))
        .isInstanceOf(OrderStatusUnknownException.class);
    override = new LoopbackServer.Answer(200, "{\"stat\":\"Ok\",\"norenordno\":[1]}");
    assertThatThrownBy(() -> async.placeOrder(limitBuy().build()).get(10, TimeUnit.SECONDS))
        .cause()
        .isInstanceOf(OrderStatusUnknownException.class);
    assertThat(server.seen).hasSize(2);
    assertThat(h.outcomeLines())
        .containsExactly("PlaceOrder unknown order_id=-", "PlaceOrder unknown order_id=-");
  }

  @Test
  void aModifyOrderAckWithoutAnOrderNumberReturnsItsResultElseTheIdSent() throws Exception {
    ModifyOrderParams params =
        ModifyOrderParams.builder()
            .exchange(Exchange.NSE)
            .tradingsymbol("INFY-EQ")
            .quantity(1)
            .price("1500")
            .orderType(OrderType.LIMIT)
            .product(Product.CNC)
            .build();
    override = new LoopbackServer.Answer(200, "{\"stat\":\"Ok\",\"result\":\" 26111000000002 \"}");
    assertThat(
            this.<String>both(
                c -> c.modifyOrder(ORDER_ID, params), c -> c.modifyOrder(ORDER_ID, params)))
        .isEqualTo("26111000000002");
    override = new LoopbackServer.Answer(200, "{\"stat\":\"Ok\"}");
    assertThat(
            this.<String>both(
                c -> c.modifyOrder(ORDER_ID, params), c -> c.modifyOrder(ORDER_ID, params)))
        .isEqualTo(ORDER_ID);
    assertThat(server.seen).hasSize(4);
  }

  @Test
  void aDoublePriceIsSentAsItsShortestTextAndALongAsItsInteger() throws Exception {
    sync.placeOrder(limitBuy().price(101.1).build());
    assertThat(lastBody()).contains("\"prc\":\"101.1\"");
    async.placeOrder(limitBuy().price(101.1).build()).get(10, TimeUnit.SECONDS);
    assertThat(lastBody()).contains("\"prc\":\"101.1\"");
    sync.placeOrder(limitBuy().price(2000).build());
    assertThat(lastBody()).contains("\"prc\":\"2000\"");
    async.placeOrder(limitBuy().price(2000).build()).get(10, TimeUnit.SECONDS);
    assertThat(lastBody()).contains("\"prc\":\"2000\"");
    sync.placeOrder(limitBuy().price(new BigDecimal("101.10")).build());
    assertThat(lastBody()).contains("\"prc\":\"101.10\"");
  }

  @Test
  void theConfigAlgoIdIsSentUnlessTheCallGivesItsOwn() throws Exception {
    ClientConfig config = ClientConfig.builder().baseUrl(server.baseUrl()).algoId("111111").build();
    try (TradeSmart client =
        new TradeSmart(
            "TEST123",
            TradeSmart.Options.builder().accessToken("synthetic-token").config(config).build())) {
      client.placeOrder(limitBuy().build());
      assertThat(lastBody()).endsWith("\"ordersource\":\"API\",\"algo_id\":\"111111\"}");
      client.placeOrder(limitBuy().algoId("222222").build());
      assertThat(lastBody()).endsWith("\"ordersource\":\"API\",\"algo_id\":\"222222\"}");
      client.modifyOrder(
          ORDER_ID,
          ModifyOrderParams.builder()
              .exchange("NSE")
              .tradingsymbol("INFY-EQ")
              .quantity(1)
              .price("1500")
              .orderType("LIMIT")
              .product("CNC")
              .build());
      assertThat(lastBody()).endsWith("\"algo_id\":\"111111\"}");
      client.cancelOrder(ORDER_ID);
      assertThat(lastBody()).doesNotContain("algo_id");
      client.placeGtt(placeGtt());
      assertThat(lastBody()).doesNotContain("algo_id").doesNotContain("ordersource");
    }
  }

  @Test
  void theLiveCancelAckShapeReturnsTheOrderIdOnBothClients() throws Exception {
    // The live server acknowledges a cancel with stat Ok and the order id in result (no
    // norenordno): the shared fixture cancel_order_ack_live_shape.json.
    String ack = fixture("cancel_order_ack_live_shape.json");
    Object result = ((Map<?, ?>) JsonReader.parse(ack)).get("result");
    assertThat(result).isInstanceOf(String.class);
    String orderId = (String) result;
    override = new LoopbackServer.Answer(200, ack);
    assertThat(this.<String>both(c -> c.cancelOrder(orderId), c -> c.cancelOrder(orderId)))
        .isEqualTo(orderId);
    assertThat(server.seen).as("one request per client").hasSize(2);
  }

  @Test
  void aRejectedCancelFromTheSharedErrorsFixtureIsAnOrderRejection() throws Exception {
    Object reject = ((Map<?, ?>) JsonReader.parse(fixture("errors.json"))).get("order_reject");
    override = new LoopbackServer.Answer(200, JsonWriter.write(reject));
    assertThatThrownBy(() -> sync.cancelOrder("123"))
        .isInstanceOf(OrderRejectedException.class)
        .hasMessageContaining("Order not found");
    assertThatThrownBy(() -> async.cancelOrder("123").get(10, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .cause()
        .isInstanceOf(OrderRejectedException.class)
        .hasMessageContaining("Order not found");
    assertThat(server.seen).as("never resent").hasSize(2);
  }

  @Test
  void modifyCancelExitAndMarginOnBothClients() throws Exception {
    ModifyOrderParams modify =
        ModifyOrderParams.builder()
            .exchange(Exchange.NSE)
            .tradingsymbol("INFY-EQ")
            .quantity(2)
            .price("1501")
            .orderType(OrderType.LIMIT)
            .product(Product.CNC)
            .build();
    // The ack's norenordno decides the modify's id (§5.4).
    assertThat(
            this.<String>both(
                c -> c.modifyOrder(ORDER_ID, modify), c -> c.modifyOrder(ORDER_ID, modify)))
        .isEqualTo("26110700000001");
    // A cancel or exit returns the id the caller gave.
    assertThat(this.<String>both(c -> c.cancelOrder(ORDER_ID), c -> c.cancelOrder(ORDER_ID)))
        .isEqualTo(ORDER_ID);
    assertThat(lastBody())
        .isEqualTo("jData={\"uid\":\"TEST123\",\"norenordno\":\"" + ORDER_ID + "\"}");
    assertThat(
            this.<String>both(
                c -> c.exitOrder(ORDER_ID, Product.BO), c -> c.exitOrder(ORDER_ID, "BO")))
        .isEqualTo(ORDER_ID);
    assertThat(lastBody()).endsWith("\"prd\":\"B\"}");

    OrderMarginParams margin =
        OrderMarginParams.builder()
            .exchange(Exchange.NSE)
            .tradingsymbol("INFY-EQ")
            .quantity(1)
            .price("1598")
            .product(Product.CNC)
            .transactionType(TransactionType.BUY)
            .orderType(OrderType.LIMIT)
            .build();
    OrderMargin result = both(c -> c.orderMargin(margin), c -> c.orderMargin(margin));
    assertThat(result.ordermargin()).isEqualByComparingTo("1598");
    assertThat(h.outcomeLines())
        .containsExactly(
            "ModifyOrder accepted order_id=26110700000001",
            "ModifyOrder accepted order_id=26110700000001",
            "CancelOrder accepted order_id=" + ORDER_ID,
            "CancelOrder accepted order_id=" + ORDER_ID,
            "ExitSNOOrder accepted order_id=" + ORDER_ID,
            "ExitSNOOrder accepted order_id=" + ORDER_ID);
  }

  @Test
  void theGttWritesReturnTheAlertId() throws Exception {
    PlaceGttParams place = placeGtt();
    assertThat(this.<String>both(c -> c.placeGtt(place), c -> c.placeGtt(place)))
        .isEqualTo(ALERT_ID);
    assertThat(lastBody())
        .isEqualTo(
            "jData={\"uid\":\"TEST123\",\"actid\":\"TEST123\",\"exch\":\"NSE\",\"tsym\":\"INFY-EQ\","
                + "\"ai_t\":\"LTP_B_O\",\"d\":\"1500\",\"validity\":\"GTT\",\"remarks\":\"gtt-1\","
                + "\"trantype\":\"B\",\"prctyp\":\"LMT\",\"prd\":\"C\",\"ret\":\"DAY\",\"qty\":\"1\","
                + "\"prc\":\"1500\"}");
    ModifyGttParams modify = modifyGtt();
    assertThat(
            this.<String>both(
                c -> c.modifyGtt(ALERT_ID, modify), c -> c.modifyGtt(ALERT_ID, modify)))
        .isEqualTo(ALERT_ID);
    assertThat(this.<String>both(c -> c.cancelGtt(ALERT_ID), c -> c.cancelGtt(ALERT_ID)))
        .isEqualTo(ALERT_ID);
    assertThat(h.outcomeLines())
        .containsExactly(
            "PlaceGTTOrder accepted al_id=" + ALERT_ID,
            "PlaceGTTOrder accepted al_id=" + ALERT_ID,
            "ModifyGTTOrder accepted al_id=" + ALERT_ID,
            "ModifyGTTOrder accepted al_id=" + ALERT_ID,
            "CancelGTTOrder accepted al_id=" + ALERT_ID,
            "CancelGTTOrder accepted al_id=" + ALERT_ID);
    assertThat(h.root.messages("DEBUG")).noneMatch(m -> m.contains("differs"));
  }

  @Test
  void aGttSuccessWordIsComparedIgnoringCase() throws Exception {
    override =
        new LoopbackServer.Answer(200, "{\"stat\":\"oi CREATED\",\"al_id\":\"" + ALERT_ID + "\"}");
    PlaceGttParams place = placeGtt();
    assertThat(this.<String>both(c -> c.placeGtt(place), c -> c.placeGtt(place)))
        .isEqualTo(ALERT_ID);
  }

  @Test
  void aGttAckWithABlankAlertIdIsUnknown() {
    override = new LoopbackServer.Answer(200, "{\"stat\":\"Oi created\",\"al_id\":\"  \"}");
    assertThatThrownBy(() -> sync.placeGtt(placeGtt()))
        .isInstanceOf(OrderStatusUnknownException.class);
    assertThatThrownBy(() -> async.placeGtt(placeGtt()).get(10, TimeUnit.SECONDS))
        .cause()
        .isInstanceOf(OrderStatusUnknownException.class);
    assertThat(server.seen).hasSize(2);
    assertThat(h.outcomeLines())
        .containsExactly("PlaceGTTOrder unknown al_id=-", "PlaceGTTOrder unknown al_id=-");
  }

  @Test
  void aDifferentAcknowledgedAlertIdIsReturnedAsSentByTheServerWithOneDebugLine() throws Exception {
    override = new LoopbackServer.Answer(200, "{\"stat\":\"OI deleted\",\"al_id\":\"99 \"}");
    assertThat(sync.cancelGtt(ALERT_ID)).isEqualTo("99 ");
    assertThat(h.root.messages("DEBUG"))
        .containsExactly("CancelGTTOrder: the acknowledged alert id differs from the one sent");
  }

  @Test
  void placeGttAndModifyGttRefuseTheOcoAlertTypes() {
    PlaceGttParams oco =
        PlaceGttParams.builder()
            .exchange(Exchange.NSE)
            .tradingsymbol("INFY-EQ")
            .alertType(GttAlertType.OCO_BUY)
            .triggerValue(1500L)
            .quantity(1)
            .transactionType(TransactionType.BUY)
            .product(Product.CNC)
            .orderType(OrderType.LIMIT)
            .price(1500L)
            .tag("gtt-1")
            .build();
    assertThatThrownBy(() -> sync.placeGtt(oco))
        .isInstanceOf(RequestValidationException.class)
        .hasMessageContaining("ai_t")
        .satisfies(
            e ->
                assertThat(((RequestValidationException) e).errors().get(0).msg())
                    .isEqualTo(
                        "an OCO alert type is placed and changed with placeOco / modifyOco,"
                            + " not placeGtt / modifyGtt"));
    assertThat(server.seen).isEmpty();
  }

  @Test
  void modifyGttWithoutValidityOrAlertValidityIsRefused() {
    ModifyGttParams missing =
        ModifyGttParams.builder()
            .exchange(Exchange.NSE)
            .tradingsymbol("INFY-EQ")
            .alertType(GttAlertType.LTP_BELOW)
            .triggerValue("1550")
            .quantity(1)
            .transactionType(TransactionType.BUY)
            .product(Product.CNC)
            .orderType(OrderType.LIMIT)
            .price("1500")
            .tag("gtt-1")
            .build();
    assertThatThrownBy(() -> sync.modifyGtt(ALERT_ID, missing))
        .isInstanceOf(RequestValidationException.class)
        .satisfies(
            e ->
                assertThat(
                        ((RequestValidationException) e)
                            .errors().stream().map(x -> x.loc()).toList())
                    .containsExactlyInAnyOrder(List.of("validity"), List.of("ret")));
    assertThat(server.seen).isEmpty();
  }

  @Test
  void aValidationErrorNeverHoldsTheValue() {
    assertThatThrownBy(() -> sync.placeOrder(limitBuy().price("-1234.5").build()))
        .isInstanceOf(RequestValidationException.class)
        .hasMessageNotContaining("1234");
    assertThat(server.seen).isEmpty();
    assertThat(h.outcomeLines()).isEmpty();
  }

  /**
   * A blank optional price is not given (Python {@code _parse_price}): the call is sent without its
   * key, on both clients, for place, modify and the GTT writes.
   */
  @Test
  void aBlankOptionalPriceIsNotGivenOnBothClients() throws Exception {
    sync.placeOrder(limitBuy().build());
    String plain = lastBody();
    PlaceOrderParams blank =
        limitBuy().triggerPrice("").bookLossPrice(" ").marketProtection(" ").build();
    both(c -> c.placeOrder(blank), c -> c.placeOrder(blank));
    assertThat(server.seen).hasSize(3);
    assertThat(server.seen.get(1).body()).isEqualTo(plain);
    assertThat(server.seen.get(2).body()).isEqualTo(plain);

    ModifyOrderParams modify =
        ModifyOrderParams.builder()
            .exchange(Exchange.NSE)
            .tradingsymbol("INFY-EQ")
            .quantity(1)
            .orderType(OrderType.LIMIT)
            .price("1500")
            .product(Product.CNC)
            .triggerPrice(" ")
            .build();
    both(c -> c.modifyOrder(ORDER_ID, modify), c -> c.modifyOrder(ORDER_ID, modify));
    assertThat(server.seen.get(3).body()).doesNotContain("trgprc");
    assertThat(server.seen.get(4).body()).isEqualTo(server.seen.get(3).body());

    PlaceGttParams gtt =
        PlaceGttParams.builder()
            .exchange(Exchange.NSE)
            .tradingsymbol("INFY-EQ")
            .alertType(GttAlertType.LTP_BELOW)
            .triggerValue("1500")
            .quantity(1)
            .transactionType(TransactionType.BUY)
            .product(Product.CNC)
            .orderType(OrderType.LIMIT)
            .price("1500")
            .triggerPrice("")
            .tag("gtt-1")
            .build();
    both(c -> c.placeGtt(gtt), c -> c.placeGtt(gtt));
    sync.placeGtt(placeGtt());
    assertThat(server.seen.get(5).body()).isEqualTo(server.seen.get(7).body());
    assertThat(server.seen.get(6).body()).isEqualTo(server.seen.get(7).body());
  }

  /** A blank required price ({@code prc}, the GTT's {@code d}) is still refused. */
  @Test
  void aBlankRequiredPriceIsStillRefusedOnBothClients() {
    PlaceOrderParams blankPrice = limitBuy().price(" ").build();
    assertThatThrownBy(() -> sync.placeOrder(blankPrice))
        .isInstanceOf(RequestValidationException.class)
        .hasMessageContaining("prc");
    assertThatThrownBy(() -> async.placeOrder(blankPrice).get(10, TimeUnit.SECONDS))
        .cause()
        .isInstanceOf(RequestValidationException.class)
        .hasMessageContaining("prc");
    PlaceGttParams blankTrigger =
        PlaceGttParams.builder()
            .exchange(Exchange.NSE)
            .tradingsymbol("INFY-EQ")
            .alertType(GttAlertType.LTP_BELOW)
            .triggerValue("  ")
            .quantity(1)
            .transactionType(TransactionType.BUY)
            .product(Product.CNC)
            .orderType(OrderType.LIMIT)
            .price("1500")
            .tag("gtt-1")
            .build();
    assertThatThrownBy(() -> sync.placeGtt(blankTrigger))
        .isInstanceOf(RequestValidationException.class)
        .hasMessageContaining("d");
    assertThatThrownBy(() -> async.placeGtt(blankTrigger).get(10, TimeUnit.SECONDS))
        .cause()
        .isInstanceOf(RequestValidationException.class);
    assertThat(server.seen).isEmpty();
  }
}
