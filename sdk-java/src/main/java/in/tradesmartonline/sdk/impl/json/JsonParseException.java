package in.tradesmartonline.sdk.impl.json;

/**
 * Invalid JSON text. The message names the character offset and what was wrong, never any part of
 * the input (a body can hold tokens).
 */
public final class JsonParseException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /** Creates the exception; {@code message} must not contain input text. */
  public JsonParseException(String message) {
    super(message);
  }
}
