package in.tradesmartonline.sdk.testing;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * An order the strategy sent, as the offline broker's order book holds it (sdk-behaviour.md §16
 * "Read access"). The object is live: it shows the order as it is now, so one taken before a fill
 * shows the fill. Codes are the API's: {@link #side()} is {@code B} or {@code S}, {@link
 * #orderType()} {@code LMT}, {@code MKT}, {@code SL-LMT} or {@code SL-MKT}, {@link #product()} a
 * product code such as {@code M}, and {@link #status()} one of {@code PENDING}, {@code OPEN},
 * {@code TRIGGER_PENDING}, {@code COMPLETE}, {@code CANCELED} and {@code REJECTED}.
 *
 * @since 2.1.0
 */
public interface OfflineOrder {

  /** {@return the order id} */
  String id();

  /** {@return the exchange code} */
  String exchange();

  /** {@return the trading symbol} */
  String symbol();

  /** {@return {@code B} or {@code S}} */
  String side();

  /** {@return the order quantity} */
  long quantity();

  /** {@return the limit price, or {@code null} for a market order} */
  @Nullable BigDecimal price();

  /** {@return the trigger price, or {@code null}} */
  @Nullable BigDecimal triggerPrice();

  /** {@return the order type code} */
  String orderType();

  /** {@return the product code} */
  String product();

  /** {@return the status} */
  String status();

  /** {@return the quantity filled so far} */
  long filledQuantity();

  /** {@return the average fill price, or {@code null} before the first fill} */
  @Nullable BigDecimal averagePrice();

  /** {@return the reason a rejected order was rejected, or {@code null}} */
  @Nullable String rejectReason();

  /** {@return the {@code PlaceOrder} payload as received, secrets masked; unmodifiable} */
  Map<String, @Nullable Object> payload();

  /** {@return the {@code SingleOrdHist} rows, newest first; an unmodifiable snapshot} */
  List<Map<String, @Nullable Object>> history();
}
