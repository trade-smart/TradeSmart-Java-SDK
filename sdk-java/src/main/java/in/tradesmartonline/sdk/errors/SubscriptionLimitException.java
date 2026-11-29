package in.tradesmartonline.sdk.errors;

/**
 * More than 1000 stream subscriptions were requested.
 *
 * @since 2.1.0
 */
public class SubscriptionLimitException extends TradeSmartException {

  private static final long serialVersionUID = 1L;

  /**
   * Creates the exception.
   *
   * @param message the message; it is redacted
   */
  public SubscriptionLimitException(String message) {
    super(message);
  }
}
