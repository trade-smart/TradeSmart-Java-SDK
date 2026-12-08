package in.tradesmartonline.sdk.errors;

import org.jspecify.annotations.Nullable;

/**
 * An {@link OrderRejectedException} whose reason is a price band: the price of the order is outside
 * the band the exchange or TradeSmart's risk system allows (an exchange LPP range, a circuit
 * limit). Raised for {@code Not_Ok} on {@code placeOrder}, {@code PlaceMultiOrder}, {@code
 * modifyOrder} and {@code exitOrder} whose {@code emsg} holds an observed price-band text
 * (sdk-behaviour.md §4.2.2, {@link in.tradesmartonline.sdk.Rejections#kind}). Nothing was accepted;
 * send the order again only with a price inside the band. It keeps every field of {@link
 * OrderRejectedException}, so a {@code catch} of {@code OrderRejectedException} or {@code
 * APIException} still catches it.
 *
 * @since 2.2.0
 */
public class PriceBandException extends OrderRejectedException {

  private static final long serialVersionUID = 1L;

  /**
   * Creates the exception.
   *
   * @param message the message; it is redacted
   * @param endpoint the endpoint name
   * @param httpStatus the HTTP status, when a response was received
   * @param emsg the server's {@code emsg} as it is, or {@code null}
   * @param requestTime the server's {@code request_time}, when present
   * @param raw the response body (parsed JSON or text); it is redacted
   */
  public PriceBandException(
      String message,
      String endpoint,
      @Nullable Integer httpStatus,
      @Nullable String emsg,
      @Nullable String requestTime,
      @Nullable Object raw) {
    super(message, endpoint, httpStatus, emsg, requestTime, raw);
  }
}
