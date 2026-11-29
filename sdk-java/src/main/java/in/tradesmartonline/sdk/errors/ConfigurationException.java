package in.tradesmartonline.sdk.errors;

/**
 * Bad configuration, missing keys, a closed client or a bad {@code request()} name. Nothing was
 * sent.
 *
 * @since 2.1.0
 */
public class ConfigurationException extends TradeSmartException {

  private static final long serialVersionUID = 1L;

  /**
   * Creates the exception.
   *
   * @param message the message; it is redacted
   */
  public ConfigurationException(String message) {
    super(message);
  }
}
