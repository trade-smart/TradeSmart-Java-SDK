package in.tradesmartonline.sdk.errors;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * Request parameters failed client-side validation; nothing was sent. {@link #errors()} holds one
 * entry per failed check. The message is {@code "Invalid request parameters: "} followed by the
 * failing wire keys (or a cross-field rule's message); it never contains a parameter value.
 *
 * @since 2.1.0
 */
public class RequestValidationException extends TradeSmartException {

  private static final long serialVersionUID = 1L;

  /** The failed checks. */
  // Serializable: a List.copyOf of Serializable FieldError records.
  @SuppressWarnings("serial")
  private final List<FieldError> errors;

  /**
   * Creates the exception.
   *
   * @param errors the failed checks
   */
  public RequestValidationException(List<FieldError> errors) {
    super(message(errors));
    this.errors = List.copyOf(errors);
  }

  /**
   * Creates the exception with a fixed detail after the field names, as the stream's instruments
   * argument has it (sdk-behaviour.md §2.6): {@code "Invalid request parameters: instruments.0
   * (unknown exchange)"}.
   *
   * @param errors the failed checks
   * @param detail a fixed text that never holds a parameter value; it is redacted
   */
  public RequestValidationException(List<FieldError> errors, String detail) {
    super(message(errors) + " (" + detail + ")");
    this.errors = List.copyOf(errors);
  }

  /**
   * One failed check on one field.
   *
   * @param field the wire key of the field, such as {@code "qty"}
   * @param type a short machine-readable kind, such as {@code value_error} or {@code enum}
   * @param msg an English description that never contains the value
   * @return the exception with that single entry
   */
  public static RequestValidationException of(String field, String type, String msg) {
    return new RequestValidationException(List.of(new FieldError(List.of(field), msg, type)));
  }

  /**
   * The failed checks.
   *
   * @return one entry per failed check; unmodifiable
   */
  public List<FieldError> errors() {
    return errors;
  }

  private static String message(List<FieldError> errors) {
    List<String> names = new ArrayList<>(errors.size());
    for (FieldError error : errors) {
      if (error.loc().isEmpty()) {
        names.add(error.msg());
      } else {
        List<String> parts = new ArrayList<>(error.loc().size());
        for (Object part : error.loc()) {
          parts.add(String.valueOf(part));
        }
        names.add(String.join(".", parts));
      }
    }
    return "Invalid request parameters: " + String.join(", ", names);
  }

  /**
   * One failed check.
   *
   * @param loc the path of the failing field: its wire key (for example {@code ["qty"]}), empty for
   *     a rule that spans several fields; each element a {@code String} (a name) or an {@code
   *     Integer} (a list index); unmodifiable
   * @param msg an English description that never contains the value
   * @param type a short machine-readable kind, for example {@code value_error}, {@code enum} or
   *     {@code greater_than_equal}
   */
  public record FieldError(List<Object> loc, String msg, String type) implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * Copies {@code loc} into an unmodifiable list.
     *
     * @throws IllegalArgumentException when an element of {@code loc} is not a {@code String} or an
     *     {@code Integer}
     */
    public FieldError {
      loc = List.copyOf(loc);
      for (Object part : loc) {
        if (!(part instanceof String) && !(part instanceof Integer)) {
          throw new IllegalArgumentException("loc elements are String or Integer");
        }
      }
    }
  }
}
