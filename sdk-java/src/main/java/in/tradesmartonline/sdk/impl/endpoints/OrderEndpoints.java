package in.tradesmartonline.sdk.impl.endpoints;

import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.impl.call.CallSpec;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.models.ModelParseException;
import in.tradesmartonline.sdk.impl.models.ModelSupport;
import in.tradesmartonline.sdk.impl.models.Specs;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import in.tradesmartonline.sdk.impl.validate.OrderValidation;
import in.tradesmartonline.sdk.models.Order;
import in.tradesmartonline.sdk.models.OrderAck;
import in.tradesmartonline.sdk.models.OrderHistoryEntry;
import in.tradesmartonline.sdk.models.OrderMargin;
import in.tradesmartonline.sdk.models.Trade;
import in.tradesmartonline.sdk.params.Expect;
import in.tradesmartonline.sdk.params.ModifyOrderParams;
import in.tradesmartonline.sdk.params.OrderMarginParams;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

/**
 * The order reads {@code OrderBook}, {@code SingleOrdHist}, {@code TradeBook} and {@code
 * GetOrderMargin}, and the order writes {@code PlaceOrder}, {@code ModifyOrder}, {@code
 * CancelOrder} and {@code ExitSNOOrder} (sdk-behaviour.md §2.3, §2.4, §5.2, §5.4; Python {@code
 * endpoints/orders.py}). The writes are state-changing: never retried, an ambiguous outcome is
 * {@code OrderStatusUnknownException}. Not API.
 */
public final class OrderEndpoints {

  private static final String ORDER_BOOK = "OrderBook";
  private static final String SINGLE_ORD_HIST = "SingleOrdHist";
  private static final String TRADE_BOOK = "TradeBook";
  private static final String GET_ORDER_MARGIN = "GetOrderMargin";
  private static final String PLACE_ORDER = "PlaceOrder";
  private static final String MODIFY_ORDER = "ModifyOrder";
  private static final String CANCEL_ORDER = "CancelOrder";
  private static final String EXIT_SNO_ORDER = "ExitSNOOrder";

  private OrderEndpoints() {}

  /**
   * {@code orders()}: {@code uid} only (the docs' examples send no {@code actid}).
   *
   * @param core the client core
   * @return the call
   */
  public static CallSpec<List<Order>> orders(ClientCore core) {
    return Reads.read(
        ORDER_BOOK,
        Reads.payload("uid", core.clientId()),
        Expect.LIST,
        true,
        Reads.list(core, ORDER_BOOK, Specs.ORDER));
  }

  /**
   * {@code orderHistory(orderId)}: {@code uid}, {@code norenordno}.
   *
   * @param core the client core
   * @param orderId the order id
   * @return the call
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException on field {@code norenordno}
   *     for a {@code null} id
   */
  public static CallSpec<List<OrderHistoryEntry>> orderHistory(
      ClientCore core, @Nullable String orderId) {
    return Reads.read(
        SINGLE_ORD_HIST,
        Reads.payload("uid", core.clientId(), "norenordno", Reads.text(orderId, "norenordno")),
        Expect.LIST,
        true,
        Reads.list(core, SINGLE_ORD_HIST, Specs.ORDER_HISTORY_ENTRY));
  }

  /**
   * {@code trades()}: {@code uid}, {@code actid}.
   *
   * @param core the client core
   * @return the call
   */
  public static CallSpec<List<Trade>> trades(ClientCore core) {
    String uid = core.clientId();
    return Reads.read(
        TRADE_BOOK,
        Reads.payload("uid", uid, "actid", uid),
        Expect.LIST,
        true,
        Reads.list(core, TRADE_BOOK, Specs.TRADE));
  }

  // ------------------------------------------------------------------ order margin (a read)

  /**
   * {@code orderMargin(params)}: {@code GetOrderMargin}, a read (retried like every read).
   *
   * @param core the client core
   * @param params the parameters
   * @return the call
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException when a parameter is invalid
   */
  public static CallSpec<OrderMargin> orderMargin(ClientCore core, OrderMarginParams params) {
    Objects.requireNonNull(params, "params");
    return Reads.read(
        GET_ORDER_MARGIN,
        OrderValidation.orderMargin(core.clientId(), params),
        Expect.OBJECT,
        false,
        Reads.object(core, GET_ORDER_MARGIN, Specs.ORDER_MARGIN));
  }

  // ------------------------------------------------------------------ writes (§2.4, §5.4)

  /**
   * {@code placeOrder(params)}: the ack's {@code norenordno} as received (not trimmed); a missing
   * or blank one is {@code OrderStatusUnknownException}. The per-call algo id, else the configured
   * one, is sent.
   *
   * @param core the client core
   * @param params the parameters
   * @return the call
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException when a parameter is invalid
   */
  public static CallSpec<String> placeOrder(ClientCore core, PlaceOrderParams params) {
    Objects.requireNonNull(params, "params");
    Map<String, String> payload =
        OrderValidation.placeOrder(core.clientId(), params, core.config().algoId());
    return write(
        core,
        PLACE_ORDER,
        payload,
        (ack, body) -> {
          String id = ack.orderId();
          if (id == null || Whitespace.isBlank(id)) {
            throw unknownAck(PLACE_ORDER, body);
          }
          return id;
        });
  }

  /**
   * {@code modifyOrder(orderId, params)}: the ack's {@code norenordno}, else its {@code result},
   * else {@code orderId} (the ack values trimmed, a blank one skipped).
   *
   * @param core the client core
   * @param orderId the order id (non-empty)
   * @param params the parameters
   * @return the call
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException when a parameter is invalid
   */
  public static CallSpec<String> modifyOrder(
      ClientCore core, @Nullable String orderId, ModifyOrderParams params) {
    Objects.requireNonNull(params, "params");
    Map<String, String> payload =
        OrderValidation.modifyOrder(core.clientId(), orderId, params, core.config().algoId());
    String sent = Objects.requireNonNull(payload.get("norenordno"));
    return write(
        core,
        MODIFY_ORDER,
        payload,
        (ack, body) -> {
          String id = ackText(ack.orderId());
          if (id == null && body instanceof Map<?, ?> map) {
            id = ackText(map.get("result"));
          }
          return id != null ? id : sent;
        });
  }

  /**
   * {@code cancelOrder(orderId)}: returns {@code orderId}.
   *
   * @param core the client core
   * @param orderId the order id (non-empty)
   * @return the call
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException on {@code norenordno}
   */
  public static CallSpec<String> cancelOrder(ClientCore core, @Nullable String orderId) {
    Map<String, String> payload = OrderValidation.cancelOrder(core.clientId(), orderId);
    String sent = Objects.requireNonNull(payload.get("norenordno"));
    return write(core, CANCEL_ORDER, payload, (ack, body) -> sent);
  }

  /**
   * {@code exitOrder(orderId, product)}: {@code ExitSNOOrder}; returns {@code orderId}.
   *
   * @param core the client core
   * @param orderId the order id (non-empty)
   * @param product the product, CO or BO
   * @return the call
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException when a parameter is invalid
   */
  public static CallSpec<String> exitOrder(
      ClientCore core, @Nullable String orderId, @Nullable Product product) {
    Map<String, String> payload = OrderValidation.exitOrder(core.clientId(), orderId, product);
    String sent = Objects.requireNonNull(payload.get("norenordno"));
    return write(core, EXIT_SNO_ORDER, payload, (ack, body) -> sent);
  }

  /**
   * {@code exitOrder(orderId, product)} with the product by its name or wire code, in any case.
   *
   * @param core the client core
   * @param orderId the order id (non-empty)
   * @param product the product text (an unknown one is refused on {@code prd})
   * @return the call
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException when a parameter is invalid
   */
  public static CallSpec<String> exitOrder(
      ClientCore core, @Nullable String orderId, @Nullable String product) {
    return exitOrder(core, orderId, product == null ? null : Product.of(product));
  }

  /** The method's id from the parsed acknowledgement and the success body. */
  @FunctionalInterface
  private interface AckResult {
    String of(OrderAck ack, @Nullable Object body);
  }

  /**
   * An order write: state-changing (never retried), an object acknowledgement parsed as {@link
   * OrderAck}; one that cannot be parsed is {@code OrderStatusUnknownException} (the server
   * accepted the request). The outcome line names the ack's {@code norenordno}, else the payload's.
   */
  private static CallSpec<String> write(
      ClientCore core, String endpoint, Map<String, String> payload, AckResult result) {
    // One spec per call: the decoder hands the ack's order id to the outcome line.
    AtomicReference<@Nullable String> ackOrderId = new AtomicReference<>();
    return CallSpec.<String>builder(
            endpoint,
            payload,
            classified -> {
              Object body = Reads.body(classified);
              OrderAck ack = readAck(core, endpoint, body);
              ackOrderId.set(ack.orderId());
              return result.of(ack, body);
            })
        .stateChanging(true)
        .ackId(id -> ackOrderId.get())
        .build();
  }

  /** The {@link OrderAck} of an accepted request; an unreadable one is an unknown outcome. */
  private static OrderAck readAck(ClientCore core, String endpoint, @Nullable Object body) {
    OrderAck ack = null;
    if (body instanceof Map<?, ?>) {
      try {
        ack = ModelSupport.parse(Specs.ORDER_ACK, body, core.parseContext(endpoint));
      } catch (RuntimeException e) {
        ack = null; // reported below, unchained: the server accepted the request
      }
    }
    if (ack == null) {
      throw unknownAck(endpoint, body);
    }
    return ack;
  }

  private static OrderStatusUnknownException unknownAck(String endpoint, @Nullable Object body) {
    return new OrderStatusUnknownException(
        endpoint,
        endpoint
            + " was accepted by the server (stat Ok) but the acknowledgement could not be parsed"
            + " or carried no order number; check orders()/order_history() before acting",
        null,
        ModelParseException.redactedBody(body));
  }

  /** A non-blank text or integer ack value, trimmed (Python {@code _ack_text}), else null. */
  private static @Nullable String ackText(@Nullable Object value) {
    String text = null;
    if (value instanceof String s) {
      text = s;
    } else if (value instanceof JsonNumber n && n.text().matches("-?\\d+")) {
      text = n.text();
    }
    if (text == null || Whitespace.isBlank(text)) {
      return null;
    }
    return Whitespace.strip(text);
  }
}
