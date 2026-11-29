package in.tradesmartonline.sdk.impl.types;

/**
 * A response field value that its field type cannot read (for example a non-numeric price or a
 * fractional quantity). The message names the field type only, never the value.
 */
public final class FieldParseException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  private final String reason;

  /**
   * Creates the exception.
   *
   * @param reason what was expected, such as {@code "price"} or {@code "quantity"}; never the value
   */
  public FieldParseException(String reason) {
    super("invalid " + reason);
    this.reason = reason;
  }

  /** What was expected, such as {@code "price"} or {@code "quantity"}. */
  public String reason() {
    return reason;
  }
}
