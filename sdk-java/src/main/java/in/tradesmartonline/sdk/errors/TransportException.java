package in.tradesmartonline.sdk.errors;

/**
 * Base class of network-level failures.
 *
 * @since 2.1.0
 */
public class TransportException extends TradeSmartException {

  private static final long serialVersionUID = 1L;

  /**
   * Creates the exception.
   *
   * @param message the message; it is redacted
   */
  public TransportException(String message) {
    super(message);
  }
}
