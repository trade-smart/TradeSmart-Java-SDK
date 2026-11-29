package in.tradesmartonline.sdk.errors;

import org.jspecify.annotations.Nullable;

/**
 * {@code Not_Ok} on a state-changing call: the request was not accepted.
 *
 * @since 2.1.0
 */
public class OrderRejectedException extends APIException {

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
  public OrderRejectedException(
      String message,
      String endpoint,
      @Nullable Integer httpStatus,
      @Nullable String emsg,
      @Nullable String requestTime,
      @Nullable Object raw) {
    super(message, endpoint, httpStatus, emsg, requestTime, raw);
  }
}
