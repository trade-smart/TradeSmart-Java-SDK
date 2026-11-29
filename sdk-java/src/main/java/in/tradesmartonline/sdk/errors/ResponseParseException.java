package in.tradesmartonline.sdk.errors;

import in.tradesmartonline.sdk.impl.log.Redactor;
import org.jspecify.annotations.Nullable;

/**
 * The response body was not the expected JSON, or a record in it could not be parsed. Definite for
 * a read (a state-changing call gets {@link OrderStatusUnknownException} instead).
 *
 * @since 2.1.0
 */
public class ResponseParseException extends TradeSmartException {

  private static final long serialVersionUID = 1L;

  /** The endpoint name. */
  private final String endpoint;

  /** The HTTP status, or {@code null}. */
  private final @Nullable Integer httpStatus;

  /** The redacted, cut response body. */
  private final String body;

  /**
   * Creates the exception.
   *
   * @param message the message; it is redacted
   * @param endpoint the endpoint name, such as {@code OrderBook}
   * @param httpStatus the HTTP status, when known
   * @param body the response body (or the failing part of it); it is redacted and cut to 2000
   *     characters
   */
  public ResponseParseException(
      String message, String endpoint, @Nullable Integer httpStatus, String body) {
    super(message);
    this.endpoint = endpoint;
    this.httpStatus = httpStatus;
    this.body = Redactor.redact(body, Redactor.BODY_LIMIT);
  }

  /**
   * The endpoint name.
   *
   * @return the endpoint name, such as {@code OrderBook}
   */
  public String endpoint() {
    return endpoint;
  }

  /**
   * The HTTP status.
   *
   * @return the HTTP status, or {@code null} when not known
   */
  public @Nullable Integer httpStatus() {
    return httpStatus;
  }

  /**
   * The response body.
   *
   * @return the response body or its failing part, redacted, at most 2000 characters
   */
  public String body() {
    return body;
  }
}
