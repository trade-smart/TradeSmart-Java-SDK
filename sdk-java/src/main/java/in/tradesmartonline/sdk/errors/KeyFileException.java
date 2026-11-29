package in.tradesmartonline.sdk.errors;

/**
 * The saved-keys file of the login command ({@code credentials.json}, sdk-behaviour.md §6.7) exists
 * but cannot be used: unreadable, not JSON, not in the expected format, or (on POSIX) owned by
 * another user or open to group/others. The message names the file, never its contents; the file is
 * never overwritten.
 *
 * @since 2.1.0
 */
public class KeyFileException extends ConfigurationException {

  private static final long serialVersionUID = 1L;

  /**
   * Creates the exception.
   *
   * @param message the message; it is redacted
   */
  public KeyFileException(String message) {
    super(message);
  }
}
