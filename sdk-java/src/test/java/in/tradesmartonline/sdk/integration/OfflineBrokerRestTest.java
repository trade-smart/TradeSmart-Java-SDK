package in.tradesmartonline.sdk.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TimeInput;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.errors.APIException;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.NetworkException;
import in.tradesmartonline.sdk.errors.OrderRejectedException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.RateLimitException;
import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.errors.ServerException;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.testing.BrokerState;
import in.tradesmartonline.sdk.models.Candle;
import in.tradesmartonline.sdk.models.Gtt;
import in.tradesmartonline.sdk.models.OcoSide;
import in.tradesmartonline.sdk.models.OptionContract;
import in.tradesmartonline.sdk.models.OrderUpdate;
import in.tradesmartonline.sdk.models.Position;
import in.tradesmartonline.sdk.models.PositionUpdate;
import in.tradesmartonline.sdk.models.TriggeredGtt;
import in.tradesmartonline.sdk.params.Expect;
import in.tradesmartonline.sdk.params.HistoricalDataParams;
import in.tradesmartonline.sdk.params.ModifyGttParams;
import in.tradesmartonline.sdk.params.ModifyOcoParams;
import in.tradesmartonline.sdk.params.ModifyOrderParams;
import in.tradesmartonline.sdk.params.OcoLeg;
import in.tradesmartonline.sdk.params.OrderMarginParams;
import in.tradesmartonline.sdk.params.PlaceGttParams;
import in.tradesmartonline.sdk.params.PlaceOcoParams;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import in.tradesmartonline.sdk.params.RequestParams;
import in.tradesmartonline.sdk.support.FakeSleeper;
import in.tradesmartonline.sdk.support.MutableClock;
import in.tradesmartonline.sdk.testing.Drills;
import in.tradesmartonline.sdk.testing.OfflineBroker;
import in.tradesmartonline.sdk.testing.OfflineBrokerAccess;
import in.tradesmartonline.sdk.testing.OfflineOrder;
import in.tradesmartonline.sdk.testing.OfflineRequest;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The offline broker's REST half (sdk-behaviour.md §16, every row except the stream rows): real
 * clients talk to {@link OfflineBroker} through its in-memory transport. No network, no socket.
 */
@Timeout(120)
class OfflineBrokerRestTest {

  private static final Path FIXTURES = Path.of("..", "specifications", "test-fixtures");
  private static final String OPTION = "NIFTY27NOV26C24000";
  private static final ZoneOffset IST = ZoneOffset.ofHoursMinutes(5, 30);

  private final List<AutoCloseable> open = new ArrayList<>();

  @AfterEach
  void closeAll() throws Exception {
    for (int i = open.size() - 1; i >= 0; i--) {
      open.get(i).close();
    }
  }

  private OfflineBroker broker() {
    OfflineBroker broker = new OfflineBroker();
    open.add(broker);
    return broker;
  }

  private TradeSmart client(OfflineBroker broker) {
    TradeSmart client = broker.client();
    open.add(client);
    return client;
  }

  private TradeSmart client(OfflineBroker broker, ClientConfig config) {
    TradeSmart client = broker.client(config);
    open.add(client);
    return client;
  }

  private static ClientConfig noRetries() {
    return ClientConfig.builder().maxRetries(0).build();
  }

  private static void addNifty(OfflineBroker broker) {
    broker.addInstrument(
        OfflineBroker.Instrument.builder("NFO", "2003", OPTION)
            .lotSize(75)
            .tickSize("0.05")
            .instrument("OPTIDX")
            .expiry(LocalDate.of(2026, 11, 27))
            .strike(24000)
            .optionType("CE")
            .underlying("NIFTY")
            .extra("frzqty", 1801)
            .build());
    broker.addInstrument(
        OfflineBroker.Instrument.builder("NFO", "2004", "NIFTY27NOV26C23900")
            .lotSize(75)
            .instrument("OPTIDX")
            .expiry(LocalDate.of(2026, 11, 27))
            .strike("23900")
            .optionType("CE")
            .underlying("NIFTY")
            .build());
    broker.addInstrument(
        OfflineBroker.Instrument.builder("NFO", "2005", "NIFTY27NOV26P24000")
            .lotSize(75)
            .instrument("OPTIDX")
            .expiry(LocalDate.of(2026, 11, 27))
            .strike(new BigDecimal("24000"))
            .optionType("PE")
            .underlying("NIFTY")
            .build());
    broker.addInstrument("NSE", "3045", "SBIN-EQ");
  }

  private static PlaceOrderParams.Builder limitBuy() {
    return PlaceOrderParams.builder()
        .exchange("NFO")
        .tradingsymbol(OPTION)
        .quantity(75)
        .transactionType("B")
        .product("M")
        .orderType("LMT")
        .price("101.50");
  }

  private static ModifyOrderParams.Builder modify() {
    return ModifyOrderParams.builder()
        .exchange("NFO")
        .tradingsymbol(OPTION)
        .quantity(150)
        .price("102.00")
        .orderType("LMT")
        .product("M");
  }

  private static PlaceGttParams gtt() {
    return PlaceGttParams.builder()
        .exchange("NSE")
        .tradingsymbol("SBIN-EQ")
        .alertType("LTP_B_O")
        .triggerValue("800")
        .alertValidity("GTT")
        .tag("Buy SBIN below 800")
        .transactionType("B")
        .orderType("LMT")
        .product("C")
        .validity("DAY")
        .quantity(1)
        .price("800")
        .build();
  }

  private static ModifyGttParams.Builder modifyGtt() {
    return ModifyGttParams.builder()
        .exchange("NSE")
        .tradingsymbol("SBIN-EQ")
        .alertType("LTP_B_O")
        .triggerValue("790")
        .alertValidity("GTT")
        .tag("Buy SBIN below 800")
        .transactionType("B")
        .orderType("LMT")
        .product("C")
        .validity("DAY")
        .quantity(1)
        .price("790");
  }

  private static OcoLeg leg(String trigger, String price) {
    return OcoLeg.builder().triggerValue(trigger).price(price).build();
  }

  private static PlaceOcoParams oco() {
    return PlaceOcoParams.builder()
        .exchange("NSE")
        .tradingsymbol("SBIN-EQ")
        .transactionType("B")
        .product("C")
        .quantity(1)
        .stopLoss(leg("820", "822"))
        .target(leg("760", "758"))
        .build();
  }

  private static ModifyOcoParams modifyOco(String stopTrigger, String targetTrigger) {
    return ModifyOcoParams.builder()
        .exchange("NSE")
        .tradingsymbol("SBIN-EQ")
        .transactionType("B")
        .product("C")
        .quantity(1)
        .validity("DAY")
        .alertValidity("GTT")
        .stopLoss(leg(stopTrigger, "832"))
        .target(leg(targetTrigger, "748"))
        .build();
  }

  private static String emsg(Runnable call) {
    try {
      call.run();
    } catch (APIException e) {
      return String.valueOf(e.emsg());
    }
    throw new AssertionError("expected an APIException");
  }

  private static List<String> endpoints(OfflineBroker broker) {
    return broker.requests().stream().map(OfflineRequest::endpoint).toList();
  }

  private static RequestParams read(Expect expect) {
    return RequestParams.builder().stateChanging(false).expect(expect).build();
  }

  private static RequestParams write() {
    return RequestParams.builder().stateChanging(true).build();
  }

  // ------------------------------------------------------------------ login

  @Nested
  class Login {

    @Test
    void clientIsLoggedInForTwentyFourHoursNotTheSixAmExpiry() {
      TradeSmart client = client(broker());
      AccessToken token = client.accessToken();
      assertThat(token).isNotNull();
      double hours =
          Duration.between(Instant.now(), token.expiresAt().toInstant()).toMillis() / 3_600_000.0;
      assertThat(hours).isGreaterThan(23.9).isLessThanOrEqualTo(24.0);
    }

    @Test
    void generateSessionAnswersASyntheticTokenWithTheSixAmIstExpiry() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      assertThat(client.loginUrl()).startsWith("https://offline.tradesmart.invalid/authorize?");
      AccessToken token = client.generateSession("offline-auth-code");
      assertThat(token.accessToken().reveal()).startsWith("offline-token-");
      assertThat(token.userId()).isEqualTo("OFFLINE01");
      OffsetDateTime expires = token.expiresAt().toInstant().atOffset(IST);
      assertThat(expires.getHour()).isEqualTo(6);
      assertThat(expires.getMinute()).isZero();
      assertThat(expires.toInstant()).isAfter(Instant.now());
      OfflineRequest recorded = broker.requests().get(broker.requests().size() - 1);
      assertThat(recorded.endpoint()).isEqualTo("GenAcsTok");
      assertThat(recorded.payload().toString()).doesNotContain("offline-auth-code");
      assertThat(recorded.payload().get("checksum")).isEqualTo("***");
    }

    @Test
    void theClientIdIsConfigurable() {
      OfflineBroker broker = new OfflineBroker("ASHA01");
      open.add(broker);
      assertThat(broker.clientId()).isEqualTo("ASHA01");
      assertThat(client(broker).clientId()).isEqualTo("ASHA01");
      assertThat(broker).hasToString("OfflineBroker(clientId=ASHA01)");
    }

    @Test
    void theAsyncClientIsWiredToTheSameBroker() throws Exception {
      OfflineBroker broker = broker();
      AsyncTradeSmart async = broker.asyncClient();
      open.add(async);
      String id = async.placeOrder(limitBuy().build()).get(10, TimeUnit.SECONDS);
      assertThat(broker.orders()).extracting(OfflineOrder::id).containsExactly(id);
      assertThat(async.orders().get(10, TimeUnit.SECONDS)).hasSize(1);
      broker.failNext("PlaceOrder", Drills.timeoutAfterSend());
      assertThatThrownBy(() -> async.placeOrder(limitBuy().build()).get(10, TimeUnit.SECONDS))
          .hasCauseInstanceOf(OrderStatusUnknownException.class);
      assertThat(broker.orders()).hasSize(2);
    }
  }

  // ------------------------------------------------------------------ account

  @Nested
  class Account {

    @Test
    void profileMarginsHoldingsAndPositionsReturnWhatTheTestSet() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      broker.setUser(Map.of("uname", "Asha"));
      broker.setFunds(Map.of("cash", "100000.00"));
      broker.setHoldings(
          List.of(
              Map.of(
                  "exch_tsym",
                  List.of(Map.of("exch", "NSE", "tsym", "SBIN-EQ", "token", "3045")),
                  "holdqty",
                  "10")));
      broker.setPositions(
          List.of(
              Map.of(
                  "exch",
                  "NSE",
                  "tsym",
                  "SBIN-EQ",
                  "prd",
                  "C",
                  "netqty",
                  "10",
                  "netavgprc",
                  "800")));
      assertThat(client.profile().userId()).isEqualTo("OFFLINE01");
      assertThat(client.profile().uname()).isEqualTo("Asha");
      assertThat(client.margins().cash()).isEqualByComparingTo("100000");
      assertThat(client.holdings()).singleElement().extracting(h -> h.holdqty()).isEqualTo(10L);
      List<Position> positions = client.positions();
      assertThat(positions).singleElement().extracting(Position::netQuantity).isEqualTo(10L);
      assertThat(positions.get(0).netavgprc()).isEqualByComparingTo("800");
    }

    @Test
    void emptyBooksAreEmptyLists() {
      TradeSmart client = client(broker());
      assertThat(client.orders()).isEmpty();
      assertThat(client.trades()).isEmpty();
      assertThat(client.positions()).isEmpty();
      assertThat(client.holdings()).isEmpty();
      assertThat(client.orderHistory("999")).isEmpty();
    }

    @Test
    void setPositionsAcceptsProductNamesAndRefusesAnUnknownOne() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      broker.setPositions(
          List.of(Map.of("exch", "NSE", "tsym", "SBIN-EQ", "prd", "MIS", "netqty", -5)));
      Position row = client.positions().get(0);
      assertThat(row.product()).hasToString("I");
      assertThat(row.netQuantity()).isEqualTo(-5L);
      assertThatThrownBy(
              () -> broker.setPositions(List.of(Map.of("exch", "NSE", "tsym", "X", "prd", "NO"))))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("unknown product");
      assertThatThrownBy(
              () ->
                  broker.setPositions(
                      List.of(Map.of("exch", "NSE", "tsym", "X", "prd", "C", "netqty", "1.5"))))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("whole number");
    }
  }

  // ------------------------------------------------------------------ orders

  @Nested
  class Orders {

    @Test
    void aNewOrderIsOpenAndReadBackFromTheBookHistoryTradesAndPositions() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      addNifty(broker);
      String id = client.placeOrder(limitBuy().build());
      OfflineOrder order = broker.orders().get(0);
      assertThat(order.id()).isEqualTo(id);
      assertThat(order.status()).isEqualTo("OPEN");
      assertThat(order.price()).isEqualByComparingTo("101.5");
      assertThat(order.payload()).containsEntry("tsym", OPTION);
      assertThat(client.orders())
          .singleElement()
          .satisfies(
              o -> {
                assertThat(o.orderId()).isEqualTo(id);
                assertThat(o.status()).hasToString("OPEN");
              });
      assertThat(client.orderHistory(id))
          .extracting(h -> String.valueOf(h.status()))
          .containsExactly("OPEN", "PENDING");

      broker.fill(id, "101.50");
      assertThat(client.trades())
          .singleElement()
          .satisfies(
              t -> {
                assertThat(t.flqty()).isEqualTo(75L);
                assertThat(t.flprc()).isEqualByComparingTo("101.5");
              });
      assertThat(client.positions().get(0).netQuantity()).isEqualTo(75L);
      assertThat(client.orders().get(0).status()).hasToString("COMPLETE");
      assertThat(order.status()).isEqualTo("COMPLETE"); // the order is live
    }

    @Test
    void partialFillsAccumulateToCompleteWithARunningAverage() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      addNifty(broker);
      String id = client.placeOrder(limitBuy().build());
      broker.fill(id, "100", 25);
      OfflineOrder order = broker.orders().get(0);
      assertThat(order.status()).isEqualTo("OPEN");
      assertThat(order.filledQuantity()).isEqualTo(25);
      broker.fill(id, new BigDecimal("102"), 50);
      assertThat(order.status()).isEqualTo("COMPLETE");
      assertThat(order.averagePrice()).isNotNull();
      assertThat(order.averagePrice().setScale(2, java.math.RoundingMode.HALF_UP))
          .isEqualByComparingTo("101.33");
      assertThat(client.orderHistory(id))
          .extracting(h -> String.valueOf(h.status()))
          .containsExactly("COMPLETE", "OPEN", "OPEN", "PENDING");
      assertThat(client.trades()).hasSize(2);
      assertThat(client.positions().get(0).netQuantity()).isEqualTo(75L);
      assertThat(client.orders().get(0).averagePrice()).isEqualByComparingTo("101.33");
    }

    @Test
    void aLiveOrderNeverShowsAStateNewerThanItsHistory() throws Exception {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      addNifty(broker);
      String id = client.placeOrder(limitBuy().build());
      OfflineOrder order = broker.orders().get(0);
      int placedRows = order.history().size();
      Thread filler =
          new Thread(
              () -> {
                for (int i = 0; i < 75; i++) {
                  broker.fill(id, "100", 1);
                }
              },
              "test-filler");
      filler.setDaemon(true);
      filler.start();
      while (filler.isAlive()) {
        long filled = order.filledQuantity();
        List<Map<String, @Nullable Object>> history = order.history();
        assertThat(history.size()).isGreaterThanOrEqualTo(placedRows + (int) filled);
        String newest = String.valueOf(history.get(0).get("status"));
        String status = order.status();
        if (status.equals("COMPLETE")) {
          assertThat(order.history().get(0).get("status")).isEqualTo("COMPLETE");
        } else {
          assertThat(newest).isIn("OPEN", "PENDING");
        }
      }
      filler.join(10_000);
      assertThat(order.status()).isEqualTo("COMPLETE");
      assertThat(order.history()).hasSize(placedRows + 75);
      assertThat(order.history().get(0)).containsEntry("status", "COMPLETE");
    }

    @Test
    void fillAcceptTriggerCancelAndRejectRefuseAWrongStateOrAmountAtOnce() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      String id = client.placeOrder(limitBuy().build());
      assertThatThrownBy(() -> broker.fill(id, "100", 76))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("fill quantity must be 1 to 75");
      assertThatThrownBy(() -> broker.fill(id, "abc"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("price must be a number");
      assertThatThrownBy(() -> broker.accept(id))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("cannot accept order");
      assertThatThrownBy(() -> broker.trigger(id))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("cannot trigger order");
      assertThatThrownBy(() -> broker.cancel("nosuch"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("no order with id");
      broker.cancel(id);
      assertThatThrownBy(() -> broker.reject(id, "late"))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("cannot reject order");
    }

    @Test
    void pendingWaitsForAcceptAndAStopOrderWaitsForTrigger() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      broker.defaultPlace("pending");
      String id = client.placeOrder(limitBuy().build());
      assertThat(broker.orders().get(0).status()).isEqualTo("PENDING");
      broker.accept(id);
      assertThat(broker.orders().get(0).status()).isEqualTo("OPEN");
      broker.defaultPlace("open");
      String stop = client.placeOrder(limitBuy().orderType("SL-LMT").triggerPrice("100").build());
      assertThat(broker.orders().get(1).status()).isEqualTo("TRIGGER_PENDING");
      assertThat(client.orders().get(0).triggerPrice()).isEqualByComparingTo("100");
      broker.trigger(stop);
      assertThat(broker.orders().get(1).status()).isEqualTo("OPEN");
      broker.defaultPlace("pending");
      String pendingStop =
          client.placeOrder(
              limitBuy().orderType("SL-MKT").triggerPrice("99").price((String) null).build());
      broker.accept(pendingStop);
      assertThat(broker.orders().get(2).status()).isEqualTo("TRIGGER_PENDING");
      assertThat(broker.orders().get(2).price()).isNull();
    }

    @Test
    void defaultPlaceRejectBooksRejectedWithTheRejectMessage() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      broker.defaultPlace("reject");
      broker.defaultRejectMessage("RMS:Margin Exceeds");
      assertThat(broker.defaultRejectMessage()).isEqualTo("RMS:Margin Exceeds");
      String id = client.placeOrder(limitBuy().build());
      assertThat(broker.orders().get(0).status()).isEqualTo("REJECTED");
      assertThat(broker.orders().get(0).rejectReason()).isEqualTo("RMS:Margin Exceeds");
      assertThat(client.orders())
          .singleElement()
          .satisfies(
              o -> {
                assertThat(o.status()).hasToString("REJECTED");
                assertThat(o.rejectReason()).isEqualTo("RMS:Margin Exceeds");
                assertThat(o.orderId()).isEqualTo(id);
              });
      assertThatThrownBy(() -> broker.defaultPlace("nosuch"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("'open', 'pending' or 'reject'");
      assertThat(broker.defaultPlace()).isEqualTo("reject");
    }

    @Test
    void theTestCanRejectAnOpenOrder() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      String id = client.placeOrder(limitBuy().build());
      broker.reject(id, "Exchange said no");
      assertThat(client.orders().get(0).rejectReason()).isEqualTo("Exchange said no");
    }

    @Test
    void modifyChangesTheBookAndAClosedOrUnknownOrderIsRefused() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      String id = client.placeOrder(limitBuy().build());
      assertThat(client.modifyOrder(id, modify().build())).isEqualTo(id);
      OfflineOrder order = broker.orders().get(0);
      assertThat(order.price()).isEqualByComparingTo("102");
      assertThat(order.quantity()).isEqualTo(150);
      broker.cancel(id);
      assertThatThrownBy(() -> client.modifyOrder(id, modify().build()))
          .isInstanceOfSatisfying(
              OrderRejectedException.class,
              e -> assertThat(e.emsg()).isEqualTo("order is not open to modify"));
      assertThat(emsg(() -> client.modifyOrder("nosuch", modify().build())))
          .isEqualTo("Order not found to Modify");
    }

    @Test
    void modifyBelowTheFilledQuantityIsRefused() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      String id = client.placeOrder(limitBuy().build());
      broker.fill(id, "100", 50);
      assertThat(emsg(() -> client.modifyOrder(id, modify().quantity(50).build())))
          .isEqualTo("quantity must be more than the filled quantity 50");
    }

    @Test
    void cancelCancelsOnceAndTheSecondCancelAndAnUnknownOrderAreRefused() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      String id = client.placeOrder(limitBuy().build());
      assertThat(client.cancelOrder(id)).isEqualTo(id);
      assertThat(broker.orders().get(0).status()).isEqualTo("CANCELED");
      assertThat(emsg(() -> client.cancelOrder(id))).isEqualTo("order is not open to cancel");
      assertThat(emsg(() -> client.cancelOrder("nosuch"))).isEqualTo("Order not found to Cancel");
      assertThat(client.orders().get(0).cancelqty()).isEqualTo(75L);
    }

    @Test
    void exitCancelsACoverOrderAndRefusesTheOthersWithTheExactTexts() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      String cover = client.placeOrder(limitBuy().product("H").bookLossPrice("95.00").build());
      assertThat(client.exitOrder(cover, "H")).isEqualTo(cover);
      assertThat(broker.orders().get(0).status()).isEqualTo("CANCELED");
      assertThat(emsg(() -> client.exitOrder(cover, "H"))).isEqualTo("order is not open to exit");
      String intraday = client.placeOrder(limitBuy().product("I").build());
      assertThat(emsg(() -> client.exitOrder(intraday, "H")))
          .isEqualTo("order is not a cover or bracket order");
      assertThat(broker.orders().get(1).status()).isEqualTo("OPEN");
      assertThat(emsg(() -> client.exitOrder("nosuch", "B"))).isEqualTo("Order not found to Exit");
    }

    @Test
    void ordersAndRequestsAreSnapshotListsOfLiveOrders() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      client.placeOrder(limitBuy().build());
      List<OfflineOrder> first = broker.orders();
      List<OfflineRequest> requests = broker.requests();
      client.placeOrder(limitBuy().exchange("NSE").tradingsymbol("NOSUCH-EQ").build());
      assertThat(first).hasSize(1);
      assertThat(requests).hasSize(1);
      assertThat(broker.orders()).hasSize(2);
      broker.cancel(first.get(0).id());
      assertThat(first.get(0).status()).isEqualTo("CANCELED");
      assertThatThrownBy(() -> first.clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void everyChangeQueuesAnOrderUpdateAndAFillAPositionUpdateThatParse() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      addNifty(broker);
      String id = client.placeOrder(limitBuy().build());
      BrokerState state = OfflineBrokerAccess.state(broker);
      List<Map<String, Object>> seen = new ArrayList<>();
      state.addListener(seen::add);
      broker.fill(id, "101.50", 25);
      assertThat(seen).extracting(m -> m.get("t")).containsExactly("om", "pm");
      OrderUpdate om = OrderUpdate.parse(seen.get(0));
      assertThat(om.orderId()).isEqualTo(id);
      assertThat(om.filledQuantity()).isEqualTo(25L);
      PositionUpdate pm = PositionUpdate.parse(seen.get(1));
      assertThat(pm.netQuantity()).isEqualTo(25L);
    }
  }

  // ------------------------------------------------------------------ GTT

  @Nested
  class Gtts {

    @Test
    void placeModifyAndCancelAnswerTheDocumentedWordsAndApplyToTheLists() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      broker.addInstrument("NSE", "3045", "SBIN-EQ");
      assertThat(client.gttAlertTypes()).containsExactly("ATP", "LTP");
      assertThat(client.pendingGtts()).isEmpty();
      String id = client.placeGtt(gtt());
      assertThat(id).matches("\\d{6}00000001");
      Gtt pending = client.pendingGtts().get(0);
      assertThat(pending.alertId()).isEqualTo(id);
      assertThat(pending.quantity()).isEqualTo(1L);
      assertThat(pending.tag()).isEqualTo("Buy SBIN below 800");
      assertThat(pending.isOco()).isFalse();
      assertThat(client.modifyGtt(id, modifyGtt().build())).isEqualTo(id);
      assertThat(client.pendingGtts().get(0).triggerValue()).isEqualByComparingTo("790");
      assertThat(client.cancelGtt(id)).isEqualTo(id);
      assertThat(client.pendingGtts()).isEmpty();
      Map<String, Object> cancel =
          wire(client, "CancelGTTOrder", Map.of("al_id", "nosuch"), write());
      assertThat(cancel).containsEntry("stat", "Not_Ok");
    }

    @Test
    void anUnknownAlertIdAndAnAiTChangeAreRefusedWithTheExactTexts() {
      TradeSmart client = client(broker());
      assertThat(emsg(() -> client.cancelGtt("nosuch"))).isEqualTo("GTT not found to Cancel");
      assertThat(emsg(() -> client.modifyGtt("nosuch", modifyGtt().build())))
          .isEqualTo("GTT not found to Modify");
      String id = client.placeGtt(gtt());
      assertThat(emsg(() -> client.modifyGtt(id, modifyGtt().alertType("LTP_A_O").build())))
          .isEqualTo("ai_t cannot be modified");
    }

    @Test
    void theCancelWordIsTheTestEnvironmentsOiDeleted() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      String id = client.placeGtt(gtt());
      Object reply = client.request("CancelGTTOrder", Map.of("al_id", id), write());
      assertThat(reply).isInstanceOf(Map.class);
      assertThat(((Map<?, ?>) reply).get("stat")).isEqualTo("OI deleted");
    }

    @Test
    void triggerGttPlacesAnOrderWithAddOrdIdAndListsTheGttAsTriggered() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      assertThat(client.triggeredGtts()).isEmpty();
      String id = client.placeGtt(gtt());
      String orderId = broker.triggerGtt(id);
      assertThat(broker.orders().get(0).id()).isEqualTo(orderId);
      assertThat(broker.orders().get(0).payload()).containsEntry("add_ord_id", id);
      assertThat(client.orders().get(0).raw()).containsEntry("add_ord_id", id);
      assertThat(client.pendingGtts()).isEmpty();
      TriggeredGtt triggered = client.triggeredGtts().get(0);
      assertThat(triggered.alertId()).isEqualTo(id);
      assertThat(triggered.norentm()).isNotNull();
      assertThat(triggered.isOco()).isFalse();
      assertThat(triggered.stopLoss()).isNull();
      assertThat(triggered.target()).isNull();
      assertThat(emsg(() -> client.cancelGtt(id))).isEqualTo("GTT not found to Cancel");
      assertThatThrownBy(() -> broker.triggerGtt(id))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("no pending GTT");
    }

    @Test
    void missingOrNonNumericFieldsAreAnInvalidInputRefusal() {
      TradeSmart client = client(broker());
      Map<String, Object> reply = wire(client, "ModifyGTTOrder", Map.of("al_id", "1"), write());
      assertThat((String) reply.get("emsg")).startsWith("Invalid Input : exch, tsym, ai_t");
    }

    private Map<String, Object> gttBody(String alertType) {
      Map<String, Object> body = new LinkedHashMap<>();
      body.put("exch", "NSE");
      body.put("tsym", "SBIN-EQ");
      body.put("ai_t", alertType);
      body.put("d", "800");
      body.put("validity", "GTT");
      body.put("remarks", "x");
      body.put("trantype", "B");
      body.put("prctyp", "LMT");
      body.put("prd", "C");
      body.put("ret", "DAY");
      body.put("qty", "1");
      body.put("prc", "800");
      return body;
    }

    @Test
    void anOcoAlertTypeOnTheGttPathIsAnInvalidInputRefusal() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      for (String type : List.of("LMT_BOS_O", "LMT_SOB_O")) {
        Map<String, Object> reply = wire(client, "PlaceGTTOrder", gttBody(type), write());
        assertThat(reply).containsEntry("stat", "Not_Ok");
        assertThat((String) reply.get("emsg"))
            .isEqualTo("Invalid Input : ai_t must not be an OCO alert type; use PlaceOCOOrder");
      }
      assertThat(client.pendingGtts()).isEmpty();
      String id = client.placeGtt(gtt());
      Map<String, Object> body = gttBody("LMT_BOS_O");
      body.put("al_id", id);
      Map<String, Object> reply = wire(client, "ModifyGTTOrder", body, write());
      assertThat((String) reply.get("emsg"))
          .isEqualTo("Invalid Input : ai_t must not be an OCO alert type; use PlaceOCOOrder");
      assertThat(client.pendingGtts()).extracting(Gtt::isOco).containsExactly(false);
    }
  }

  // ------------------------------------------------------------------ OCO

  @Nested
  class Ocos {

    @Test
    void placeListsOneOcoRowReadBackThroughItsSidesAndModifyMovesTheTriggers() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      broker.addInstrument("NSE", "3045", "SBIN-EQ");
      String id = client.placeOco(oco());
      assertThat(id).matches("\\d{6}00000001");
      Gtt row = client.pendingGtts().get(0);
      assertThat(row.isOco()).isTrue();
      OcoSide stop = row.stopLoss();
      OcoSide target = row.target();
      assertThat(stop).isNotNull();
      assertThat(target).isNotNull();
      assertThat(stop.triggerValue()).isEqualByComparingTo("820");
      assertThat(stop.leg().price()).isEqualByComparingTo("822");
      assertThat(target.triggerValue()).isEqualByComparingTo("760");
      assertThat(target.leg().price()).isEqualByComparingTo("758");
      assertThat(client.modifyOco(id, modifyOco("830", "750"))).isEqualTo(id);
      List<Gtt> moved = client.pendingGtts();
      assertThat(moved).hasSize(1);
      assertThat(moved.get(0).stopLoss().triggerValue()).isEqualByComparingTo("830");
      assertThat(moved.get(0).target().triggerValue()).isEqualByComparingTo("750");
    }

    @Test
    void theWordsAreOiCreatedOiReplacedAndOiDeleted() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      Map<String, Object> placed = wire(client, "PlaceOCOOrder", ocoBody("LMT_BOS_O"), write());
      assertThat(placed).containsEntry("stat", "OI created").containsKey("request_time");
      Object id = placed.get("al_id");
      Map<String, Object> body = new LinkedHashMap<>(ocoBody("LMT_BOS_O"));
      body.put("al_id", id);
      assertThat(wire(client, "ModifyOCOOrder", body, write()))
          .containsEntry("stat", "OI replaced");
      assertThat(wire(client, "CancelOCOOrder", Map.of("al_id", id), write()))
          .containsEntry("stat", "OI deleted")
          .containsEntry("al_id", id);
    }

    @Test
    void cancelLeavesThePendingListAndIsCancelledInTheTriggeredList() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      broker.addInstrument("NSE", "3045", "SBIN-EQ");
      String id = client.placeOco(oco());
      assertThat(client.cancelOco(id)).isEqualTo(id);
      assertThat(client.pendingGtts()).isEmpty();
      TriggeredGtt gone = client.triggeredGtts().get(0);
      assertThat(gone.alertId()).isEqualTo(id);
      assertThat(gone.stat()).isEqualTo("CANCELLED");
      assertThat(gone.isOco()).isTrue();
      assertThat(gone.stopLoss().triggerValue()).isEqualByComparingTo("820");
      assertThat(gone.target()).isNotNull();
      assertThat(gone.target().triggerValue()).isEqualByComparingTo("760");
      assertThat(gone.target().leg().price()).isEqualByComparingTo("758");
      assertThatThrownBy(() -> client.modifyOco(id, modifyOco("830", "750")))
          .isInstanceOf(OrderRejectedException.class);
      assertThatThrownBy(() -> client.cancelOco(id)).isInstanceOf(OrderRejectedException.class);
      assertThatThrownBy(() -> client.cancelOco("nosuch"))
          .isInstanceOf(OrderRejectedException.class);
      Map<String, Object> invalid =
          wire(client, "CancelOCOOrder", Map.of("al_id", "nosuch"), write());
      assertThat(invalid).containsEntry("stat", "Invalid Oi").containsEntry("al_id", "nosuch");
      assertThat(invalid).doesNotContainKey("emsg");
    }

    @Test
    void triggerGttOnAnOcoAlertSaysOcoAlertsAreNeverTriggered() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      String id = client.placeOco(oco());
      assertThatThrownBy(() -> broker.triggerGtt(id))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("OCO")
          .hasMessageContaining("never triggered");
      assertThat(client.pendingGtts()).hasSize(1);
      assertThat(broker.orders()).isEmpty();
    }

    @Test
    void aGttCallOnAnOcoIdIsNotFoundAndAnOcoModifyOfAGttIdIsInvalidOi() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      String ocoId = client.placeOco(oco());
      assertThat(emsg(() -> client.cancelGtt(ocoId))).isEqualTo("GTT not found to Cancel");
      assertThat(emsg(() -> client.modifyGtt(ocoId, modifyGtt().build())))
          .isEqualTo("GTT not found to Modify");
      String gttId = client.placeGtt(gtt());
      Map<String, Object> body = new LinkedHashMap<>(ocoBody("LMT_BOS_O"));
      body.put("al_id", gttId);
      assertThat(wire(client, "ModifyOCOOrder", body, write())).containsEntry("stat", "Invalid Oi");
      assertThat(client.pendingGtts()).extracting(Gtt::alertId).contains(gttId, ocoId);
    }

    @Test
    void aRefusalNamesTheProblemAsTheReferenceBrokerDoes() {
      TradeSmart client = client(broker());
      Map<String, Object> bad = new LinkedHashMap<>(ocoBody("LTP_B_O"));
      assertThat(wire(client, "PlaceOCOOrder", bad, write()))
          .containsEntry("emsg", "Invalid Input : ai_t must be one of LMT_BOS_O, LMT_SOB_O");
      Map<String, Object> blank = new LinkedHashMap<>(ocoBody("LMT_BOS_O"));
      blank.put("tsym", "");
      blank.put("exch", "");
      assertThat(wire(client, "PlaceOCOOrder", blank, write()))
          .containsEntry("emsg", "Invalid Input : exch, tsym required");
      Map<String, Object> oneTrigger = new LinkedHashMap<>(ocoBody("LMT_BOS_O"));
      oneTrigger.put("oivariable", List.of(Map.of("var_name", "x", "d", "820")));
      assertThat(wire(client, "PlaceOCOOrder", oneTrigger, write()))
          .containsEntry(
              "emsg", "Invalid Input : oivariable required: one trigger each for x and y");
      Map<String, Object> noLeg = new LinkedHashMap<>(ocoBody("LMT_BOS_O"));
      noLeg.put("place_order_params", "x");
      assertThat(wire(client, "PlaceOCOOrder", noLeg, write()))
          .containsEntry("emsg", "Invalid Input : place_order_params required");
      Map<String, Object> legGap = new LinkedHashMap<>(ocoBody("LMT_BOS_O"));
      Map<String, Object> second = new LinkedHashMap<>(ocoLeg("758"));
      second.put("ret", "");
      second.put("qty", "");
      legGap.put("place_order_params_leg2", second);
      assertThat(wire(client, "PlaceOCOOrder", legGap, write()))
          .containsEntry("emsg", "Invalid Input : place_order_params_leg2: ret, qty required");
      assertThat(client.pendingGtts()).isEmpty();
    }

    @Test
    void theRowsCarryTheObservedShape() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      Map<String, Object> body = new LinkedHashMap<>(ocoBody("LMT_BOS_O"));
      Map<String, Object> second = new LinkedHashMap<>(ocoLeg("758"));
      second.put("prctyp", "SL-LMT");
      second.put("trgprc", "759");
      body.put("place_order_params_leg2", second);
      wire(client, "PlaceOCOOrder", body, write());
      @SuppressWarnings("unchecked")
      Map<String, Object> row =
          (Map<String, Object>)
              ((List<?>) client.request("GetPendingGTTOrder", Map.of(), read(Expect.LIST))).get(0);
      assertThat((String) row.get("norentm")).matches("\\d\\d:\\d\\d:\\d\\d \\d\\d-\\d\\d-\\d{4}");
      assertThat(row.get("upd_tm")).isEqualTo(row.get("norentm"));
      assertThat(((Map<?, ?>) row.get("place_order_params")).containsKey("trgprc")).isFalse();
      assertThat(((Map<?, ?>) row.get("place_order_params_leg2")).get("trgprc"))
          .isEqualTo("759.00");
      assertThat(row).containsEntry("remarks", "");
    }
  }

  private static Map<String, Object> ocoLeg(String price) {
    Map<String, Object> leg = new LinkedHashMap<>();
    leg.put("tsym", "SBIN-EQ");
    leg.put("exch", "NSE");
    leg.put("trantype", "B");
    leg.put("prctyp", "LMT");
    leg.put("prd", "C");
    leg.put("ret", "DAY");
    leg.put("actid", "OFFLINE01");
    leg.put("qty", "1");
    leg.put("prc", price);
    leg.put("ordersource", "API");
    return leg;
  }

  private static Map<String, Object> ocoBody(String alertType) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("tsym", "SBIN-EQ");
    body.put("exch", "NSE");
    body.put("validity", "GTT");
    body.put("ai_t", alertType);
    body.put(
        "oivariable",
        List.of(Map.of("var_name", "x", "d", "820"), Map.of("var_name", "y", "d", "760")));
    body.put("place_order_params", ocoLeg("822"));
    body.put("place_order_params_leg2", ocoLeg("758"));
    return body;
  }

  /** The raw reply object of {@code endpoint}, whatever its {@code stat}. */
  @SuppressWarnings("unchecked")
  private static Map<String, Object> wire(
      TradeSmart client, String endpoint, Map<String, ?> payload, RequestParams params) {
    try {
      return (Map<String, Object>) client.request(endpoint, payload, params);
    } catch (APIException e) {
      return (Map<String, Object>) e.raw();
    }
  }

  // ------------------------------------------------------------------ market data

  @Nested
  class MarketData {

    @Test
    void quoteSearchSecurityInfoAndTheOptionChainComeFromTheAddedInstruments() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      addNifty(broker);
      broker.setQuote("NFO", "2003", Map.of("lastPrice", "101.50", "volume", 1000));
      var quote = client.quote("NFO", "2003");
      assertThat(quote.lastPrice()).isEqualByComparingTo("101.5");
      assertThat(quote.volume()).isEqualByComparingTo("1000");
      assertThat(quote.open()).isEqualByComparingTo("0"); // unset fields are 0
      assertThat(quote.tradingsymbol()).isEqualTo(OPTION);
      assertThatThrownBy(() -> client.quote("NSE", "424242")).isInstanceOf(APIException.class);

      assertThat(client.searchInstruments("sbin"))
          .extracting(m -> m.tradingsymbol())
          .containsExactly("SBIN-EQ");
      assertThat(client.searchInstruments("NOSUCH")).isEmpty();

      var info = client.securityInfo("NFO", "2003");
      assertThat(info.tradingsymbol()).isEqualTo(OPTION);
      assertThat(info.frzqty()).isEqualTo(1801L);
      assertThatThrownBy(() -> client.securityInfo("NSE", "424242"))
          .isInstanceOfSatisfying(
              APIException.class, e -> assertThat(e.httpStatus()).isEqualTo(400));

      List<OptionContract> chain = client.optionChain("NFO", OPTION, new BigDecimal("24000"), 1);
      assertThat(chain)
          .extracting(c -> c.strikePrice().stripTrailingZeros().toPlainString() + c.optionType())
          .containsExactlyInAnyOrder("23900CE", "24000CE", "24000PE");
      assertThat(client.optionChain("NFO", "NOSUCH", new BigDecimal("24000"), 1)).isEmpty();
    }

    @Test
    void anInstrumentAddedLaterReachesTheScriptMaster() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      addNifty(broker);
      List<Map<String, String>> rows = client.instruments("NFO");
      assertThat(rows).extracting(r -> r.get("TradingSymbol")).contains(OPTION);
      assertThat(rows)
          .filteredOn(r -> OPTION.equals(r.get("TradingSymbol")))
          .singleElement()
          .satisfies(r -> assertThat(r.get("Expiry")).isEqualTo("27-NOV-2026"));
      broker.addInstrument(
          OfflineBroker.Instrument.builder("NFO", "9001", "BANKNIFTY-FUT")
              .instrument("FUTIDX")
              .lotSize(30)
              .build());
      assertThat(client.instruments("NFO"))
          .extracting(r -> r.get("TradingSymbol"))
          .contains("BANKNIFTY-FUT");
      broker.addInstrument(
          OfflineBroker.Instrument.builder("BFO", "7001", "SENSEX27NOV26C80000")
              .strike(80000)
              .optionType("CE")
              .instrument("OPTIDX")
              .build());
      assertThat(client.instruments("BFO").get(0).get("Strike")).isEqualTo("80000.00");
      assertThat(client.config().instrumentsDir()).contains("tradesmart-offline-");
    }

    @Test
    void candlesComeNewestFirstAndRangeFiltered() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      addNifty(broker);
      List<Instant> times =
          List.of(
              Instant.parse("2026-11-10T03:15:00Z"),
              Instant.parse("2026-11-10T03:16:00Z"),
              Instant.parse("2026-11-10T03:17:00Z"));
      List<Map<String, ?>> candles = new ArrayList<>();
      for (int i = 0; i < times.size(); i++) {
        candles.add(
            Map.of("time", times.get(i), "close", 100 + i, "open", 99, "high", 103, "low", 98));
      }
      broker.setCandles("NSE", "3045", candles);
      assertThat(closes(client, null, null)).containsExactly("102", "101", "100");
      assertThat(closes(client, times.get(1), times.get(2))).containsExactly("102", "101");
      assertThat(closes(client, times.get(2).plus(Duration.ofDays(10)), null)).isEmpty();
      assertThat(client.historicalData("NSE", "999")).isEmpty();

      List<Map<String, ?>> days = new ArrayList<>();
      for (int i = 0; i < 3; i++) {
        days.add(Map.of("time", LocalDate.of(2026, 11, 3 + i), "close", 800 + i));
      }
      broker.setCandles("NSE", "3045", days);
      assertThat(daily(client, LocalDate.of(2026, 11, 3), LocalDate.of(2026, 11, 5)))
          .containsExactly("802", "801", "800");
      assertThat(daily(client, LocalDate.of(2026, 11, 4), LocalDate.of(2026, 11, 5)))
          .containsExactly("802", "801");
      assertThat(daily(client, LocalDate.of(2026, 11, 20), LocalDate.of(2026, 11, 20))).isEmpty();
      assertThat(
              client.dailyHistory(
                  "NSE",
                  "NOSUCH-EQ",
                  TimeInput.of(LocalDate.of(2026, 11, 1)),
                  TimeInput.of(LocalDate.of(2026, 11, 11))))
          .isEmpty();
    }

    @Test
    void candlesWithoutATimeAreKeptLastAndBadBoundsAreRefused() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      broker.setCandles(
          "NSE",
          "3045",
          List.of(
              Map.of("time", "no time", "close", "1"),
              Map.of("time", "blank epoch", "ssboe", "", "close", "2"),
              Map.of("time", Instant.parse("2026-11-10T03:15:00Z"), "close", "3")));
      assertThat(tpCloses(client, Map.of())).containsExactly("3", "1", "2");
      assertThat(tpCloses(client, Map.of("st", "1", "et", "1"))).containsExactly("1", "2");
      assertThat(
              emsg(
                  () ->
                      client.request(
                          "TPSeries",
                          Map.of("exch", "NSE", "token", "3045", "st", "today"),
                          read(Expect.OBJECT))))
          .startsWith("Invalid Input : ")
          .contains("st and et");
      assertThat(
              emsg(
                  () ->
                      client.request(
                          "EODChartData",
                          Map.of("sym", "NSE:SBIN-EQ", "from", "x", "to", "1"),
                          read(Expect.OBJECT))))
          .startsWith("Invalid Input : ")
          .contains("from and to");
    }

    @Test
    void quoteAndCandleSettersRejectUnknownFieldsAndNonNumericValuesAtOnce() {
      OfflineBroker broker = broker();
      assertThatThrownBy(() -> broker.setQuote("NSE", "3045", Map.of("lastPrize", "1")))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("unknown quote field 'lastPrize'");
      assertThatThrownBy(() -> broker.setQuote("NSE", "3045", Map.of("lastPrice", "abc")))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("lastPrice must be a number");
      assertThatThrownBy(() -> broker.setQuote("NSE", "3045", Map.of("lastPrice", Double.NaN)))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("lastPrice must be a number");
      assertThatThrownBy(() -> broker.setQuote("NSE", "3045", Map.of("v", "1e3x")))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("v must be a number");
      broker.setQuote("NSE", "3045", Map.of("lp", "1", "lut", 1700000000));
      Instant now = Instant.now();
      assertThatThrownBy(
              () -> broker.setCandles("NSE", "3045", List.of(Map.of("time", now, "colse", 1))))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("unknown candle field 'colse'");
      assertThatThrownBy(
              () -> broker.setCandles("NSE", "3045", List.of(Map.of("time", now, "close", "x"))))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("close must be a number");
      assertThatThrownBy(() -> broker.setCandles("NSE", "3045", List.of(Map.of("time", 12))))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("candle time must be");
    }
  }

  private static List<String> closes(
      TradeSmart client, @Nullable Instant from, @Nullable Instant to) {
    HistoricalDataParams.Builder params = HistoricalDataParams.builder();
    if (from != null) {
      params.from(TimeInput.of(from));
    }
    if (to != null) {
      params.to(TimeInput.of(to));
    }
    return client.historicalData("NSE", "3045", params.build()).stream()
        .map(Candle::intc)
        .map(c -> c == null ? "" : c.stripTrailingZeros().toPlainString())
        .toList();
  }

  private static List<String> daily(TradeSmart client, LocalDate from, LocalDate to) {
    return client.dailyHistory("NSE", "SBIN-EQ", TimeInput.of(from), TimeInput.of(to)).stream()
        .map(c -> c.intc() == null ? "" : c.intc().stripTrailingZeros().toPlainString())
        .toList();
  }

  private static List<String> tpCloses(TradeSmart client, Map<String, String> extra) {
    Map<String, String> payload = new LinkedHashMap<>(Map.of("exch", "NSE", "token", "3045"));
    payload.putAll(extra);
    List<?> rows = (List<?>) client.request("TPSeries", payload, read(Expect.LIST));
    return rows.stream().map(r -> String.valueOf(((Map<?, ?>) r).get("intc"))).toList();
  }

  // ------------------------------------------------------------------ not modelled

  @Nested
  class NotModelled {

    @Test
    void anEndpointWithoutARouteAnswersNotOkWithAHintAndSetReplyWins() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      addNifty(broker);
      OrderMarginParams margin =
          OrderMarginParams.builder()
              .exchange("NFO")
              .tradingsymbol(OPTION)
              .quantity(75)
              .price("101.50")
              .product("M")
              .transactionType("B")
              .orderType("LMT")
              .build();
      assertThat(emsg(() -> client.orderMargin(margin)))
          .isEqualTo(
              "OfflineBroker does not model GetOrderMargin; set a reply with"
                  + " broker.setReply(...)");
      assertThatThrownBy(() -> client.request("PlaceMultiOrder", Map.of("exch", "NSE"), write()))
          .isInstanceOfSatisfying(
              OrderRejectedException.class,
              e -> assertThat(e.emsg()).contains("does not model PlaceMultiOrder"));
      assertThat(emsg(() -> client.request("PlaceIceBergOrder", Map.of(), write())))
          .contains("does not model PlaceIceBergOrder");
      broker.setReply("PlaceMultiOrder", Map.of("stat", "Ok", "values", List.of()));
      assertThat(client.request("PlaceMultiOrder", Map.of("exch", "NSE"), write()))
          .isEqualTo(Map.of("stat", "Ok", "values", List.of()));
      broker.setReply("Limits", Map.of("stat", "Ok", "cash", "7.00"));
      assertThat(client.margins().cash()).isEqualByComparingTo("7");
    }
  }

  // ------------------------------------------------------------------ drills

  @Nested
  class DrillsTest {

    @Test
    void rejectAnswersNotOkWithTheMessageOncePlacingNothing() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      broker.failNext("PlaceOrder", Drills.reject("RMS:Margin Exceeds"));
      assertThatThrownBy(() -> client.placeOrder(limitBuy().build()))
          .isInstanceOfSatisfying(
              OrderRejectedException.class,
              e -> assertThat(e.emsg()).isEqualTo("RMS:Margin Exceeds"));
      assertThat(broker.orders()).isEmpty();
      assertThat(endpoints(broker)).containsExactly("PlaceOrder");
      client.placeOrder(limitBuy().build());
      assertThat(broker.orders()).hasSize(1);
    }

    @Test
    void timeoutAfterSendPlacesTheOrderButTheOutcomeIsUnknown() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      broker.failNext("PlaceOrder", Drills.timeoutAfterSend());
      assertThatThrownBy(() -> client.placeOrder(limitBuy().build()))
          .isInstanceOf(OrderStatusUnknownException.class);
      assertThat(broker.orders()).hasSize(1);
      assertThat(broker.orders().get(0).status()).isEqualTo("OPEN");
      client.placeOrder(limitBuy().build());
      assertThat(endpoints(broker)).containsExactly("PlaceOrder", "PlaceOrder");
    }

    @Test
    void connectErrorIsANetworkExceptionWithNothingSentOrRecorded() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      broker.failNext("PlaceOrder", Drills.connectError());
      assertThatThrownBy(() -> client.placeOrder(limitBuy().build()))
          .isInstanceOf(NetworkException.class);
      assertThat(broker.orders()).isEmpty();
      assertThat(broker.requests()).isEmpty();
      client.placeOrder(limitBuy().build());
      assertThat(broker.orders()).hasSize(1);
    }

    @Test
    void rateLimitIsHttp429WithRetryAfter() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      broker.failNext("PlaceOrder", Drills.rateLimit(Duration.ofSeconds(2)));
      assertThatThrownBy(() -> client.placeOrder(limitBuy().build()))
          .isInstanceOfSatisfying(
              RateLimitException.class,
              e -> {
                assertThat(e.httpStatus()).isEqualTo(429);
                assertThat(e.retryAfter()).isEqualTo(Duration.ofSeconds(2));
              });
      assertThat(broker.orders()).isEmpty();
      broker.failNext("PlaceOrder", Drills.rateLimit());
      assertThatThrownBy(() -> client.placeOrder(limitBuy().build()))
          .isInstanceOf(RateLimitException.class);
    }

    @Test
    void serverErrorOnAReadIsAServerExceptionWithEitherBody() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker, noRetries());
      for (boolean json : new boolean[] {false, true}) {
        broker.failNext("Limits", Drills.serverError(502, json));
        assertThatThrownBy(client::margins)
            .isInstanceOfSatisfying(
                ServerException.class, e -> assertThat(e.httpStatus()).isEqualTo(502));
        assertThat(client.margins().stat()).isEqualTo("Ok");
      }
    }

    @Test
    void serverErrorOnAnOrderIsUnknownForAPageAndARejectionForAJsonBody() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      broker.failNext("PlaceOrder", Drills.serverError());
      assertThatThrownBy(() -> client.placeOrder(limitBuy().build()))
          .isInstanceOfSatisfying(
              OrderStatusUnknownException.class, e -> assertThat(e.httpStatus()).isEqualTo(503));
      broker.failNext("PlaceOrder", Drills.serverError(503, true));
      assertThatThrownBy(() -> client.placeOrder(limitBuy().build()))
          .isInstanceOf(OrderRejectedException.class)
          .isNotInstanceOf(ServerException.class);
      assertThat(broker.orders()).isEmpty();
      assertThat(endpoints(broker)).containsExactly("PlaceOrder", "PlaceOrder");
    }

    @Test
    void badBodyIsAParseErrorOnAReadAndUnknownOnAnOrder() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker, noRetries());
      broker.failNext("Limits", Drills.badBody());
      assertThatThrownBy(client::margins).isInstanceOf(ResponseParseException.class);
      broker.failNext("PlaceOrder", Drills.badBody());
      assertThatThrownBy(() -> client.placeOrder(limitBuy().build()))
          .isInstanceOf(OrderStatusUnknownException.class);
      client.placeOrder(limitBuy().build());
      assertThat(broker.orders()).hasSize(1);
    }

    @Test
    void sessionExpiredIsAnAuthenticationExceptionWithTheDocumentedText() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      broker.failNext("OrderBook", Drills.sessionExpired());
      assertThatThrownBy(client::orders)
          .isInstanceOfSatisfying(
              AuthenticationException.class,
              e -> assertThat(e.emsg()).isEqualTo("Session Expired :  Invalid Session Key"));
      assertThat(client.orders()).isEmpty();
    }

    @Test
    void aReadDrillIsRetriedWithTheProductionCountAndNoRealWait() {
      for (var drill :
          List.of(
              Map.entry(Drills.rateLimit(Duration.ofSeconds(5)), 2),
              Map.entry(Drills.serverError(), 2),
              Map.entry(Drills.connectError(), 1))) {
        OfflineBroker broker = broker();
        TradeSmart client = client(broker);
        broker.failNext("Limits", drill.getKey());
        long started = System.nanoTime();
        assertThat(client.margins().stat()).isEqualTo("Ok");
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(4));
        assertThat(endpoints(broker)).filteredOn("Limits"::equals).hasSize(drill.getValue());
      }
    }

    @Test
    void maxRetriesZeroSurfacesTheReadDrill() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker, noRetries());
      broker.failNext("Limits", Drills.rateLimit(Duration.ofSeconds(5)));
      assertThatThrownBy(client::margins).isInstanceOf(RateLimitException.class);
      assertThat(endpoints(broker)).containsExactly("Limits");
    }

    @Test
    void drillsQueueUpPerEndpointAndFireInOrder() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker, noRetries());
      broker.failNext("Limits", Drills.reject("one"));
      broker.failNext("Limits", Drills.reject("two"));
      assertThat(emsg(client::margins)).isEqualTo("one");
      assertThat(emsg(client::margins)).isEqualTo("two");
      assertThat(client.margins().stat()).isEqualTo("Ok");
    }

    @Test
    void drillsShowTheirKind() {
      assertThat(Drills.serverError().kind())
          .isEqualTo(in.tradesmartonline.sdk.testing.Drill.Kind.SERVER_ERROR);
      assertThat(Drills.serverError().status()).isEqualTo(503);
      assertThat(Drills.serverError().json()).isFalse();
      assertThat(Drills.reject("x").message()).isEqualTo("x");
      assertThat(Drills.rateLimit().retryAfter()).isNull();
      assertThatThrownBy(() -> Drills.serverError(200, false))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  // ------------------------------------------------------------------ requests, config, limits

  @Nested
  class RequestsAndConfig {

    @Test
    void requestsAreRecordedInOrderWithSecretsMasked() {
      OfflineBroker broker = broker();
      TradeSmart client = client(broker);
      client.margins();
      client.placeOrder(limitBuy().tag("my-tag").build());
      client.generateSession("auth-code-xyz");
      assertThat(endpoints(broker)).containsExactly("Limits", "PlaceOrder", "GenAcsTok");
      Map<String, Object> place = broker.requests().get(1).payload();
      assertThat(place).containsEntry("tsym", OPTION).containsEntry("remarks", "my-tag");
      String login = broker.requests().get(2).payload().toString();
      assertThat(login).doesNotContain("auth-code-xyz").contains("***");
      String dump = broker.requests().toString() + broker.orders().toString();
      assertThat(dump).doesNotContain("offline-token-").doesNotContain("offline-secret-key");
      assertThatThrownBy(() -> place.put("x", "y"))
          .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void theBrokerRefusesTheUrlSettingsItOwnsAndBuildsNoClientOnceClosed() {
      OfflineBroker broker = new OfflineBroker();
      List<ClientConfig> configs =
          List.of(
              ClientConfig.builder().baseUrl("https://elsewhere.invalid").build(),
              ClientConfig.builder().wsUrl("wss://elsewhere.invalid").build(),
              ClientConfig.builder().authorizeUrl("https://elsewhere.invalid").build(),
              ClientConfig.builder().scriptMasterBaseUrl("https://elsewhere.invalid").build());
      for (ClientConfig config : configs) {
        assertThatThrownBy(() -> broker.client(config)).isInstanceOf(ConfigurationException.class);
      }
      broker.close();
      broker.close(); // idempotent
      assertThatThrownBy(broker::client)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("closed");
    }

    @Test
    void closeRemovesThePrivateScriptMasterFolder() {
      Path folder;
      try (OfflineBroker broker = new OfflineBroker()) {
        broker.addInstrument("NSE", "3045", "SBIN-EQ");
        try (TradeSmart client = broker.client()) {
          folder = Path.of(String.valueOf(client.config().instrumentsDir()));
          assertThat(client.instruments("NSE")).hasSize(1);
          assertThat(folder).isDirectory();
        }
      }
      assertThat(folder).doesNotExist();
    }

    @Test
    void keepsTheProductionRetryCountWithAOneMillisecondBackoff() {
      TradeSmart client = client(broker());
      ClientConfig config = client.config();
      assertThat(config.maxRetries()).isEqualTo(2);
      assertThat(config.backoffBase()).isEqualTo(0.001);
      assertThat(config.backoffCap()).isEqualTo(0.001);
      assertThat(config.baseUrl())
          .isEqualTo("https://offline.tradesmart.invalid/NorenWClientAPIv2");
      assertThat(config.orderRateLimitPerMinute()).isEqualTo(600);
      assertThat(config.orderRateLimitPerSecond()).isEqualTo(10);
      assertThat(config.orderRateLimitMaxWait()).isEqualTo(1.0);
      ClientConfig mine =
          client(broker(), ClientConfig.builder().maxRetries(5).orderRateLimitMaxWait(60).build())
              .config();
      assertThat(mine.maxRetries()).isEqualTo(5);
      assertThat(mine.orderRateLimitMaxWait()).isEqualTo(60.0);
      assertThat(mine.backoffBase()).isEqualTo(0.001);
    }

    /**
     * The broker's client, with its rate limiter on a clock that stands still until the test moves
     * it, so the twelve orders fall in one second however slow the machine is. On the real clock
     * the 11th order is refused only when it comes within 1 s of the 1st; a loaded run spread them
     * over more than a second and none was refused.
     */
    @Test
    void theClientOrderRateLimitStillAppliesPerSecond() {
      OfflineBroker broker = broker();
      MutableClock limiterClock = new MutableClock();
      TradeSmart client =
          OfflineBrokerAccess.client(
              broker,
              ClientConfig.builder().orderRateLimitMaxWait(0).build(),
              limiterClock,
              new FakeSleeper(limiterClock));
      open.add(client);
      for (int i = 0; i < 10; i++) {
        client.placeOrder(limitBuy().build());
      }
      for (int i = 0; i < 2; i++) {
        assertThatThrownBy(() -> client.placeOrder(limitBuy().build()))
            .isInstanceOfSatisfying(
                RateLimitException.class,
                e -> {
                  assertThat(e).hasMessageContaining("(10 per second)");
                  assertThat(e.retryAfter()).isEqualTo(Duration.ofSeconds(1));
                });
      }
      assertThat(broker.orders()).hasSize(10); // the refused orders never reached the broker
      limiterClock.advance(Duration.ofSeconds(1)); // the second is over: orders go through again
      client.placeOrder(limitBuy().build());
      assertThat(broker.orders()).hasSize(11);
    }

    /**
     * On a clock that moves only by the limiter's own waits and the test: the 600 orders (30 per
     * second) take about 20 s of that clock, inside the minute however slow the machine. On the
     * real clock a run slower than 60 s let the 601st through. 60 s after the first order it leaves
     * the window and an order goes through again.
     */
    @Test
    void the601stOrderInAMinuteIsRefusedByTheClient() {
      OfflineBroker broker = broker();
      MutableClock limiterClock = new MutableClock();
      TradeSmart client =
          OfflineBrokerAccess.client(
              broker,
              ClientConfig.builder().algoId("111111").orderRateLimitPerSecond(30).build(),
              limiterClock,
              new FakeSleeper(limiterClock));
      open.add(client);
      Instant first = limiterClock.instant();
      for (int i = 0; i < 600; i++) {
        client.placeOrder(limitBuy().build());
      }
      assertThat(Duration.between(first, limiterClock.instant()))
          .isLessThan(Duration.ofSeconds(60));
      assertThatThrownBy(() -> client.placeOrder(limitBuy().build()))
          .isInstanceOf(RateLimitException.class)
          .hasMessageContaining("client-side rate limit for orders (600 per minute)");
      assertThat(broker.orders()).hasSize(600);

      limiterClock.advanceTo(first.plus(Duration.ofSeconds(60))); // the first order leaves
      client.placeOrder(limitBuy().build());
      assertThat(broker.orders()).hasSize(601);
    }
  }

  // ------------------------------------------------------------------ shapes

  @Test
  void everyReplyHasTheKeysOfTheSharedFixtures() throws IOException {
    OfflineBroker broker = broker();
    TradeSmart client = client(broker);
    addNifty(broker);
    broker.setQuote("NFO", "2003", Map.of("lastPrice", "1"));
    String id = client.placeOrder(limitBuy().build());
    broker.fill(id, "100");
    client.placeGtt(gtt());
    List<String> sentOnly = List.of("trgprc", "blprc", "bpprc", "trailprc", "algo_id");
    Map<String, Map<String, String>> cases = new LinkedHashMap<>();
    cases.put("order_book_success.json", Map.of());
    cases.put("trade_book_success.json", Map.of());
    cases.put("position_book_success.json", Map.of());
    cases.put("limits_success.json", Map.of());
    cases.put("user_details_success.json", Map.of());
    cases.put("pending_gtts_success.json", Map.of());
    cases.put("get_quotes_success.json", Map.of("exch", "NFO", "token", "2003"));
    cases.put("single_ord_hist_success.json", Map.of("norenordno", id));
    Map<String, String> endpointOf =
        Map.of(
            "order_book_success.json", "OrderBook",
            "trade_book_success.json", "TradeBook",
            "position_book_success.json", "PositionBook",
            "limits_success.json", "Limits",
            "user_details_success.json", "UserDetails",
            "pending_gtts_success.json", "GetPendingGTTOrder",
            "get_quotes_success.json", "GetQuotes",
            "single_ord_hist_success.json", "SingleOrdHist");
    for (Map.Entry<String, Map<String, String>> c : cases.entrySet()) {
      String endpoint = endpointOf.get(c.getKey());
      Expect shape =
          List.of("Limits", "UserDetails", "GetQuotes").contains(endpoint)
              ? Expect.OBJECT
              : Expect.LIST;
      Object reply = client.request(endpoint, c.getValue(), read(shape));
      Map<?, ?> row = (Map<?, ?>) (reply instanceof List<?> l ? l.get(0) : reply);
      Object fixture =
          JsonReader.parse(Files.readString(FIXTURES.resolve(c.getKey()), StandardCharsets.UTF_8));
      Map<?, ?> first = (Map<?, ?>) (fixture instanceof List<?> l ? l.get(0) : fixture);
      List<String> missing = new ArrayList<>();
      for (Object key : first.keySet()) {
        if (!row.containsKey(key) && !sentOnly.contains(key)) {
          missing.add(String.valueOf(key));
        }
      }
      assertThat(missing).as("%s lacks", c.getKey()).isEmpty();
    }
  }
}
