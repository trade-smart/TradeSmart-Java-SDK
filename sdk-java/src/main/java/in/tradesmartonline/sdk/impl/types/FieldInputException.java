package in.tradesmartonline.sdk.impl.types;

/**
 * A request argument of the wrong kind (for example a time given as text). Internal: the client
 * turns it into a {@code RequestValidationException} for {@link #field()}. The message names the
 * field and the expected kind, never the value.
 */
public final class FieldInputException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  private final String field;
  private final String kind;

  /**
   * Creates the exception.
   *
   * @param field the field the error names, as the contract says (for every time argument it is
   *     {@code "time"}, §2.3, never the wire key {@code st}/{@code et})
   * @param kind what was expected, such as {@code "time"}
   */
  public FieldInputException(String field, String kind) {
    super("invalid " + kind + " for " + field);
    this.field = field;
    this.kind = kind;
  }

  /** The field the error names (such as {@code "time"}). */
  public String field() {
    return field;
  }

  /** What was expected, such as {@code "time"}. */
  public String kind() {
    return kind;
  }
}
