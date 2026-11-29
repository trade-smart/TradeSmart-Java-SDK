package in.tradesmartonline.sdk.errors;

/**
 * The request timed out. For an order, a definite failure only for a connect or pool timeout.
 *
 * @since 2.1.0
 */
public class RequestTimeoutException extends TransportException {

  private static final long serialVersionUID = 1L;

  /**
   * Creates the exception.
   *
   * @param message the message; it is redacted
   */
  public RequestTimeoutException(String message) {
    super(message);
  }
}
