package in.tradesmartonline.sdk.errors;

import in.tradesmartonline.sdk.impl.log.Redactor;
import in.tradesmartonline.sdk.models.SlicedOrderResult;
import org.jspecify.annotations.Nullable;

/**
 * A state-changing request may or may not have been executed by the server: the outcome is
 * <b>ambiguous</b>. Check {@code orders()} (or {@code pendingGtts()} for a GTT write) before trying
 * again; the SDK never retries it.
 *
 * <p>The message is {@code "<endpoint>: order status unknown: <message>"}. {@link #httpStatus()}
 * and {@link #body()} (redacted, at most 2000 characters) are set when a response was received.
 * {@link #slicedResult()} is set when {@code placeSlicedOrder} raised it (sdk-behaviour.md §5.7).
 *
 * @since 2.1.0
 */
public class OrderStatusUnknownException extends TradeSmartException {

  private static final long serialVersionUID = 1L;

  /** The endpoint name. */
  private final String endpoint;

  /** The HTTP status, or {@code null}. */
  private final @Nullable Integer httpStatus;

  /** The redacted, cut response body, or {@code null}. */
  private final @Nullable String body;

  /**
   * The partial result of a sliced order, or {@code null}. Transient: a record is not serializable,
   * and a deserialized exception has none.
   */
  private final transient @Nullable SlicedOrderResult slicedResult;

  /**
   * Creates the exception for a call that got no response.
   *
   * @param endpoint the endpoint name, such as {@code PlaceOrder}
   * @param message what happened; it is redacted
   */
  public OrderStatusUnknownException(String endpoint, String message) {
    this(endpoint, message, null, null);
  }

  /**
   * Creates the exception.
   *
   * @param endpoint the endpoint name, such as {@code PlaceOrder}
   * @param message what happened; it is redacted
   * @param httpStatus the HTTP status, when a response was received
   * @param body the response body, when one was received; it is redacted and cut to 2000 characters
   */
  public OrderStatusUnknownException(
      String endpoint, String message, @Nullable Integer httpStatus, @Nullable String body) {
    this(endpoint, message, httpStatus, body, null);
  }

  /**
   * Creates the exception {@code placeSlicedOrder} raises for a slice whose outcome is unknown
   * (sdk-behaviour.md §5.7): the slice's own exception with the partial result attached.
   *
   * @param endpoint the endpoint name, such as {@code PlaceOrder}
   * @param message what happened; it is redacted
   * @param httpStatus the HTTP status, when a response was received
   * @param body the response body, when one was received; it is redacted and cut to 2000 characters
   * @param slicedResult the slices placed before this one, or {@code null}
   */
  public OrderStatusUnknownException(
      String endpoint,
      String message,
      @Nullable Integer httpStatus,
      @Nullable String body,
      @Nullable SlicedOrderResult slicedResult) {
    super(endpoint + ": order status unknown: " + message);
    this.endpoint = endpoint;
    this.httpStatus = httpStatus;
    this.body = body == null ? null : Redactor.redact(body, Redactor.BODY_LIMIT);
    this.slicedResult = slicedResult;
  }

  /**
   * The endpoint name.
   *
   * @return the endpoint name, such as {@code PlaceOrder}
   */
  public String endpoint() {
    return endpoint;
  }

  /**
   * The HTTP status.
   *
   * @return the HTTP status, or {@code null} when no response was received
   */
  public @Nullable Integer httpStatus() {
    return httpStatus;
  }

  /**
   * The response body.
   *
   * @return the response body (redacted, at most 2000 characters), or {@code null} without one
   */
  public @Nullable String body() {
    return body;
  }

  /**
   * The partial result of a sliced order (sdk-behaviour.md §5.7): the slices placed before the one
   * whose outcome is unknown. That slice is in neither {@code orderIds} nor {@code placedQuantity}
   * and is counted in {@code unsentQuantity}.
   *
   * @return the partial result, or {@code null} unless raised by {@code placeSlicedOrder}
   */
  public @Nullable SlicedOrderResult slicedResult() {
    return slicedResult;
  }
}
