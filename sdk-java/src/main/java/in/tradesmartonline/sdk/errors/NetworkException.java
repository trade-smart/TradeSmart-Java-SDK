package in.tradesmartonline.sdk.errors;

/**
 * The connection could not be opened or was lost. For an order, a definite failure only when the
 * connection never opened.
 *
 * @since 2.1.0
 */
public class NetworkException extends TransportException {

  private static final long serialVersionUID = 1L;

  /**
   * Creates the exception.
   *
   * @param message the message; it is redacted
   */
  public NetworkException(String message) {
    super(message);
  }
}
