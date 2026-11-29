package in.tradesmartonline.sdk.errors;

import in.tradesmartonline.sdk.impl.log.Redactor;

/**
 * Base class of every exception thrown by this SDK. Unchecked.
 *
 * <p>The message is redacted when the exception is created (sdk-behaviour.md §13), so {@link
 * #getMessage()} and {@link #toString()} never show a token, secret key, checksum or auth code. The
 * constructors take no cause: on the REST call path the underlying exception is never chained, as
 * it could hold raw values, the unredacted body or the request headers (sdk-behaviour.md §4.1).
 *
 * @since 2.1.0
 */
public class TradeSmartException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /**
   * Creates the exception.
   *
   * @param message the message; it is redacted
   */
  public TradeSmartException(String message) {
    super(Redactor.redact(message));
  }
}
