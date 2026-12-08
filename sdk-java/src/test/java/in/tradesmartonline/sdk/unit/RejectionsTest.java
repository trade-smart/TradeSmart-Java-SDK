package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.Rejections;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.errors.APIException;
import in.tradesmartonline.sdk.errors.OrderRejectedException;
import in.tradesmartonline.sdk.errors.PriceBandException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.params.ModifyOrderParams;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import in.tradesmartonline.sdk.params.RequestParams;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Typed price-band refusals (sdk-behaviour.md §4.2.2): the classifier {@link Rejections#kind}, the
 * {@link PriceBandException} subtype, and the endpoints on both clients that raise it. The shared
 * vectors are run by {@code RejectionTextsVectorsTest} and {@code NotOkClassificationVectorsTest}.
 */
class RejectionsTest {

  /** The observed NSE text. */
  private static final String LPP = "17070: The Price is out of the current LPP range.";

  private static final String ORDER_ID = "26111000000001";

  // ------------------------------------------------------------------ Rejections.kind

  @Test
  void noneAndEmptyAreNone() {
    assertThat(Rejections.kind(null)).isNull();
    assertThat(Rejections.kind("")).isNull();
    assertThat(Rejections.kind("   ")).isNull();
  }

  @Test
  void theKindIsThePriceBandWord() {
    assertThat(Rejections.kind(LPP)).isEqualTo("price_band").isEqualTo(Rejections.PRICE_BAND);
  }

  @Test
  void everyMarkerMatchesInAnyAsciiLetterCaseAndWithTextAround() {
    for (String marker :
        List.of("LPP RANGE", "BEYOND LPP LIMIT", "CHECK CIRCUIT LIMIT", "BEYOND CIRCUIT LIMITS")) {
      assertThat(Rejections.kind(marker)).as(marker).isEqualTo("price_band");
      assertThat(Rejections.kind(marker.toLowerCase(Locale.ROOT))).as(marker).isNotNull();
      assertThat(Rejections.kind("x " + marker + " y")).as(marker).isNotNull();
    }
    assertThat(Rejections.kind("LOWER CIRCUIT")).isNull(); // never a single word of a marker
    assertThat(Rejections.kind("LPP")).isNull();
  }

  @Test
  void caseFoldingIsAsciiOnly() {
    // The dotless i, the long s and the full-width L look like ASCII letters to a Unicode case
    // mapping, even with Locale.ROOT; the contract folds a-z only.
    assertThat(Rejections.kind("BEYOND LPP LıMıT")).isNull();
    assertThat(Rejections.kind("BEYOND CIRCUIT LIMITſ")).isNull();
    assertThat(Rejections.kind("beyond circuit limitſ")).isNull();
    assertThat(Rejections.kind("ＬPP RANGE")).isNull();
    assertThat(Rejections.kind("beyond lpp limit")).isEqualTo("price_band");
  }

  // ------------------------------------------------------------------ the subtype

  @Test
  void priceBandIsAnOrderRejection() {
    PriceBandException e =
        new PriceBandException("PlaceOrder failed: " + LPP, "PlaceOrder", 200, LPP, null, null);
    assertThat(e).isInstanceOf(OrderRejectedException.class);
    assertThat(e).isInstanceOf(APIException.class);
    assertThat(e).isInstanceOf(TradeSmartException.class);
    assertThat(e.emsg()).isEqualTo(LPP);
    assertThat(e.endpoint()).isEqualTo("PlaceOrder");
    assertThat(e.httpStatus()).isEqualTo(200);
    assertThat(e.getCause()).isNull();
  }

  // ------------------------------------------------------------------ both clients

  private static String notOk(String emsg) {
    return "{\"stat\":\"Not_Ok\",\"emsg\":\""
        + emsg
        + "\",\"request_time\":\"10:00:00 10-11-2026\"}";
  }

  private static TradeSmart.Options options() {
    return TradeSmart.Options.builder()
        .accessToken("synthetic-token")
        .config(ClientConfig.builder().build())
        .build();
  }

  private static PlaceOrderParams place() {
    return PlaceOrderParams.builder()
        .exchange(Exchange.NSE)
        .tradingsymbol("INFY-EQ")
        .quantity(1)
        .transactionType(TransactionType.BUY)
        .product(Product.CNC)
        .orderType(OrderType.LIMIT)
        .price("1500")
        .build();
  }

  private static ModifyOrderParams modify() {
    return ModifyOrderParams.builder()
        .exchange(Exchange.NSE)
        .tradingsymbol("INFY-EQ")
        .quantity(1)
        .price("1500")
        .orderType(OrderType.LIMIT)
        .product(Product.CNC)
        .build();
  }

  /** One call on each client. */
  private record Call(
      String name,
      Function<TradeSmart, Object> blocking,
      Function<AsyncTradeSmart, CompletableFuture<?>> future) {
    @Override
    public String toString() {
      return name;
    }
  }

  private static Call placeCall() {
    return new Call("PlaceOrder", c -> c.placeOrder(place()), c -> c.placeOrder(place()));
  }

  private static Call requestCall(String endpoint) {
    RequestParams params = RequestParams.builder().stateChanging(true).build();
    Map<String, Object> payload = Map.of("exch", "NSE");
    return new Call(
        "request(" + endpoint + ")",
        c -> c.request(endpoint, payload, params),
        c -> c.request(endpoint, payload, params));
  }

  static Stream<Arguments> priceBandEndpoints() {
    return Stream.of(
        Arguments.of(placeCall()),
        Arguments.of(
            new Call(
                "ModifyOrder",
                c -> c.modifyOrder(ORDER_ID, modify()),
                c -> c.modifyOrder(ORDER_ID, modify()))),
        Arguments.of(
            new Call(
                "ExitSNOOrder",
                c -> c.exitOrder(ORDER_ID, Product.CO),
                c -> c.exitOrder(ORDER_ID, Product.CO))),
        Arguments.of(requestCall("PlaceMultiOrder")),
        Arguments.of(requestCall("placemultiorder")));
  }

  /** What the blocking client throws for {@code call} against one {@code reply}; one request. */
  private static Throwable blocking(Call call, InMemoryTransport.Reply reply) {
    Harness h = new Harness();
    h.transport.reply(reply);
    try (TradeSmart ts = TestClients.sync("TEST123", options(), h.wiring())) {
      Throwable thrown = catchThrowable(() -> call.blocking().apply(ts));
      assertThat(h.transport.requests()).as("one request, never resent").hasSize(1);
      assertThat(thrown).isNotNull();
      return thrown;
    }
  }

  /** What the async client's future fails with for {@code call} against one {@code reply}. */
  private static Throwable async(Call call, InMemoryTransport.Reply reply) {
    Harness h = new Harness();
    h.transport.reply(reply);
    try (AsyncTradeSmart ts = TestClients.async("TEST123", options(), h.wiring())) {
      Throwable thrown = catchThrowable(() -> call.future().apply(ts).get(10, TimeUnit.SECONDS));
      assertThat(h.transport.requests()).as("one request, never resent").hasSize(1);
      assertThat(thrown).isInstanceOf(ExecutionException.class);
      return thrown.getCause();
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("priceBandEndpoints")
  void anLppRefusalIsAPriceBandExceptionOnBothClients(Call call) {
    for (Throwable thrown :
        List.of(
            blocking(call, InMemoryTransport.ok(notOk(LPP))),
            async(call, InMemoryTransport.ok(notOk(LPP))))) {
      assertThat(thrown).isExactlyInstanceOf(PriceBandException.class);
      assertThat(thrown).isInstanceOf(OrderRejectedException.class);
      APIException api = (APIException) thrown;
      assertThat(api.emsg()).isEqualTo(LPP);
      assertThat(api.httpStatus()).isEqualTo(200);
      assertThat(api.getMessage()).endsWith(" failed: " + LPP);
      assertThat(api.requestTime()).isEqualTo("10:00:00 10-11-2026");
    }
  }

  @Test
  void aCatchOfOrderRejectedStillCatchesAPriceBand() {
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok(notOk(LPP)));
    try (TradeSmart ts = TestClients.sync("TEST123", options(), h.wiring())) {
      OrderRejectedException caught =
          (OrderRejectedException) catchThrowable(() -> ts.placeOrder(place()));
      assertThat(caught).isInstanceOf(PriceBandException.class);
    }
  }

  @Test
  void anLppRefusalWithHttp500IsStillAPriceBandException() {
    Throwable thrown = blocking(placeCall(), InMemoryTransport.status(500, notOk(LPP)));
    assertThat(thrown).isExactlyInstanceOf(PriceBandException.class);
    assertThat(((APIException) thrown).httpStatus()).isEqualTo(500);
  }

  @Test
  void cancelOrderWithAnLppTextStaysAnOrderRejection() {
    Call cancel =
        new Call("CancelOrder", c -> c.cancelOrder(ORDER_ID), c -> c.cancelOrder(ORDER_ID));
    assertThat(blocking(cancel, InMemoryTransport.ok(notOk(LPP))))
        .isExactlyInstanceOf(OrderRejectedException.class);
    assertThat(async(cancel, InMemoryTransport.ok(notOk(LPP))))
        .isExactlyInstanceOf(OrderRejectedException.class);
  }

  @Test
  void anotherRefusalStaysAnOrderRejection() {
    String turnover = "RMS:Margin Exceeds, Turnover limit";
    assertThat(blocking(placeCall(), InMemoryTransport.ok(notOk(turnover))))
        .isExactlyInstanceOf(OrderRejectedException.class);
    assertThat(async(placeCall(), InMemoryTransport.ok(notOk(turnover))))
        .isExactlyInstanceOf(OrderRejectedException.class);
  }

  @Test
  void aRefusalWithNoMessageStaysAnOrderRejection() {
    Throwable thrown = blocking(placeCall(), InMemoryTransport.ok("{\"stat\":\"Not_Ok\"}"));
    assertThat(thrown).isExactlyInstanceOf(OrderRejectedException.class);
    assertThat(((APIException) thrown).emsg()).isNull();
  }
}
