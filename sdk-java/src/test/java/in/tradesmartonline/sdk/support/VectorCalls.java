package in.tradesmartonline.sdk.support;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.GttAlertType;
import in.tradesmartonline.sdk.enums.GttValidity;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.enums.Validity;
import in.tradesmartonline.sdk.errors.APIException;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.NetworkException;
import in.tradesmartonline.sdk.errors.NotFoundException;
import in.tradesmartonline.sdk.errors.OrderRejectedException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.RateLimitException;
import in.tradesmartonline.sdk.errors.RequestTimeoutException;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.errors.ServerException;
import in.tradesmartonline.sdk.params.Expect;
import in.tradesmartonline.sdk.params.ModifyGttParams;
import in.tradesmartonline.sdk.params.ModifyOcoParams;
import in.tradesmartonline.sdk.params.ModifyOrderParams;
import in.tradesmartonline.sdk.params.OcoLeg;
import in.tradesmartonline.sdk.params.PlaceGttParams;
import in.tradesmartonline.sdk.params.PlaceOcoParams;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import in.tradesmartonline.sdk.params.RequestParams;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

/**
 * The {@code input.call} words of {@code outcome_words.json} and {@code transport_failures.json} on
 * a real client.
 *
 * <p>The {@code request_*} calls go through the public {@code request()}; the order and GTT writes
 * ({@code place_order}, {@code modify_order}, {@code cancel_order}, {@code exit_order}, {@code
 * place_gtt}, {@code modify_gtt}, {@code cancel_gtt}) and the OCO writes ({@code place_oco}, {@code
 * modify_oco}, {@code cancel_oco}) through the typed methods, with valid synthetic parameters
 * ({@code place_order_invalid}: a quantity of 0, refused before sending); the read {@code limits}
 * is {@code margins()}. Any other word is an {@link IllegalArgumentException}: every call runs
 * through a real public method, none through a stand-in.
 */
public final class VectorCalls {

  /** The client id of the vectors ({@code order_validation.json}: uid {@code TEST123}). */
  public static final String CLIENT_ID = "TEST123";

  private static final String ORDER_ID = "26111000000001";
  private static final String ALERT_ID = "26111200000010";
  private static final String OCO_ALERT_ID = "26111800000001";

  /**
   * The {@code input.call} words {@link #run} maps to a typed client method ({@code request_*}
   * words go through {@code request()}); {@code CompletenessTest} checks that every word the vector
   * files use is one of them.
   */
  public static final Set<String> TYPED_CALLS =
      Set.of(
          "limits",
          "place_order",
          "place_order_invalid",
          "modify_order",
          "cancel_order",
          "exit_order",
          "place_gtt",
          "modify_gtt",
          "cancel_gtt",
          "place_oco",
          "modify_oco",
          "cancel_oco");

  private VectorCalls() {}

  /** Runs {@code call} on a blocking client; returns its result or throws its exception. */
  public static Object run(TradeSmart client, String call) {
    if (call.startsWith("request_")) {
      Request r = request(call);
      return client.request(r.endpoint(), r.payload(), r.params());
    }
    return switch (call) {
      case "limits" -> client.margins();
      case "place_order" -> client.placeOrder(placeOrder(1));
      case "place_order_invalid" -> client.placeOrder(placeOrder(0));
      case "modify_order" -> client.modifyOrder(ORDER_ID, modifyOrder());
      case "cancel_order" -> client.cancelOrder(ORDER_ID);
      case "exit_order" -> client.exitOrder(ORDER_ID, Product.CO);
      case "place_gtt" -> client.placeGtt(placeGtt());
      case "modify_gtt" -> client.modifyGtt(ALERT_ID, modifyGtt());
      case "cancel_gtt" -> client.cancelGtt(ALERT_ID);
      case "place_oco" -> client.placeOco(placeOco());
      case "modify_oco" -> client.modifyOco(OCO_ALERT_ID, modifyOco());
      case "cancel_oco" -> client.cancelOco(OCO_ALERT_ID);
      default -> throw new IllegalArgumentException("unknown call: " + call);
    };
  }

  /** Runs {@code call} on an async client. */
  public static CompletableFuture<Object> run(AsyncTradeSmart client, String call) {
    if (call.startsWith("request_")) {
      Request r = request(call);
      return client.request(r.endpoint(), r.payload(), r.params());
    }
    CompletableFuture<?> future =
        switch (call) {
          case "limits" -> client.margins();
          case "place_order" -> client.placeOrder(placeOrder(1));
          case "place_order_invalid" -> client.placeOrder(placeOrder(0));
          case "modify_order" -> client.modifyOrder(ORDER_ID, modifyOrder());
          case "cancel_order" -> client.cancelOrder(ORDER_ID);
          case "exit_order" -> client.exitOrder(ORDER_ID, Product.CO);
          case "place_gtt" -> client.placeGtt(placeGtt());
          case "modify_gtt" -> client.modifyGtt(ALERT_ID, modifyGtt());
          case "cancel_gtt" -> client.cancelGtt(ALERT_ID);
          case "place_oco" -> client.placeOco(placeOco());
          case "modify_oco" -> client.modifyOco(OCO_ALERT_ID, modifyOco());
          case "cancel_oco" -> client.cancelOco(OCO_ALERT_ID);
          default -> throw new IllegalArgumentException("unknown call: " + call);
        };
    // The returned future itself (no thenApply), so a test's cancel() reaches the call.
    @SuppressWarnings("unchecked")
    CompletableFuture<Object> same = (CompletableFuture<Object>) future;
    return same;
  }

  /** The vectors' error name for {@code error} (conformance README "Errors"). */
  public static String errorName(Throwable error) {
    if (error instanceof CancellationException) {
      return "KeyboardInterrupt";
    }
    if (error instanceof IllegalArgumentException) {
      return "TypeError";
    }
    if (error instanceof OrderStatusUnknownException) {
      return "OrderStatusUnknownError";
    }
    if (error instanceof OrderRejectedException) {
      return "OrderRejectedError";
    }
    if (error instanceof AuthenticationException) {
      return "AuthenticationError";
    }
    if (error instanceof RateLimitException) {
      return "RateLimitError";
    }
    if (error instanceof NotFoundException) {
      return "NotFoundError";
    }
    if (error instanceof ServerException) {
      return "ServerError";
    }
    if (error instanceof APIException) {
      return "APIError";
    }
    if (error instanceof NetworkException) {
      return "NetworkError";
    }
    if (error instanceof RequestTimeoutException) {
      return "RequestTimeoutError";
    }
    if (error instanceof ConfigurationException) {
      return "ConfigurationError";
    }
    if (error instanceof RequestValidationException) {
      return "RequestValidationError";
    }
    if (error instanceof ResponseParseException) {
      return "ResponseParseError";
    }
    throw new AssertionError("unexpected error type", error);
  }

  // ------------------------------------------------------------------ typed parameters

  private static PlaceOrderParams placeOrder(long quantity) {
    return PlaceOrderParams.builder()
        .exchange(Exchange.NSE)
        .tradingsymbol("INFY-EQ")
        .quantity(quantity)
        .transactionType(TransactionType.BUY)
        .product(Product.CNC)
        .orderType(OrderType.LIMIT)
        .price("1500")
        .build();
  }

  private static ModifyOrderParams modifyOrder() {
    return ModifyOrderParams.builder()
        .exchange(Exchange.NSE)
        .tradingsymbol("INFY-EQ")
        .quantity(1)
        .price("1500")
        .orderType(OrderType.LIMIT)
        .product(Product.CNC)
        .build();
  }

  private static PlaceGttParams placeGtt() {
    return PlaceGttParams.builder()
        .exchange(Exchange.NSE)
        .tradingsymbol("INFY-EQ")
        .alertType(GttAlertType.LTP_ABOVE)
        .triggerValue("1600")
        .quantity(1)
        .transactionType(TransactionType.BUY)
        .product(Product.CNC)
        .orderType(OrderType.LIMIT)
        .price("1600")
        .tag("gtt-1")
        .alertValidity(GttValidity.DAY)
        .build();
  }

  private static ModifyGttParams modifyGtt() {
    return ModifyGttParams.builder()
        .exchange(Exchange.NSE)
        .tradingsymbol("INFY-EQ")
        .alertType(GttAlertType.LTP_ABOVE)
        .triggerValue("1600")
        .quantity(1)
        .transactionType(TransactionType.BUY)
        .product(Product.CNC)
        .orderType(OrderType.LIMIT)
        .price("1600")
        .tag("gtt-1")
        .validity(Validity.DAY)
        .alertValidity(GttValidity.DAY)
        .build();
  }

  // ------------------------------------------------------------------ request() calls

  private record Request(String endpoint, Map<String, Object> payload, RequestParams params) {}

  private static Request request(String call) {
    RequestParams writeFlag = RequestParams.builder().stateChanging(false).build();
    return switch (call) {
      case "request_place_order" ->
          new Request(
              "placeorder",
              Map.of("exch", "NSE"),
              RequestParams.builder().stateChanging(true).build());
      case "request_place_gtt" -> new Request("placegttorder", Map.of("exch", "NSE"), writeFlag);
      case "request_cancel_gtt" ->
          new Request("CANCELGTTORDER", Map.of("al_id", "26111200000099"), writeFlag);
      case "request_place_iceberg" ->
          new Request("placeicebergorder", Map.of("exch", "NSE"), writeFlag);
      case "request_cancel_oco" ->
          new Request("CANCELOCOORDER", Map.of("al_id", "26111800000099"), writeFlag);
      case "request_order_book_state_changing" ->
          new Request(
              "OrderBook",
              Map.of(),
              RequestParams.builder().stateChanging(true).expect(Expect.LIST).build());
      default -> throw new IllegalArgumentException("unknown request call: " + call);
    };
  }

  // ------------------------------------------------------------------ OCO parameters

  /** {@code oco_requests.json} {@code place_buy_limit_limit}: a BUY OCO, stop-loss above target. */
  private static PlaceOcoParams placeOco() {
    return PlaceOcoParams.builder()
        .exchange(Exchange.NSE)
        .tradingsymbol("RELIANCE-EQ")
        .transactionType(TransactionType.BUY)
        .quantity(1)
        .product(Product.CNC)
        .stopLoss(OcoLeg.builder().triggerValue("1430").price("1440").build())
        .target(OcoLeg.builder().triggerValue("1170").price("1160").build())
        .build();
  }

  private static ModifyOcoParams modifyOco() {
    return ModifyOcoParams.builder()
        .exchange(Exchange.NSE)
        .tradingsymbol("RELIANCE-EQ")
        .transactionType(TransactionType.BUY)
        .quantity(1)
        .product(Product.CNC)
        .stopLoss(OcoLeg.builder().triggerValue("1430").price("1440").build())
        .target(OcoLeg.builder().triggerValue("1170").price("1160").build())
        .validity(Validity.DAY)
        .alertValidity(GttValidity.GTT)
        .build();
  }
}
