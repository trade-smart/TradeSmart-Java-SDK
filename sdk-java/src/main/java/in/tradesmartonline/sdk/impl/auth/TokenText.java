package in.tradesmartonline.sdk.impl.auth;

import in.tradesmartonline.sdk.errors.ConfigurationException;

/**
 * The token rule applied when a REST client's token is set (sdk-behaviour.md §6.3, §13): the token
 * goes into the {@code Authorization} header, so it must be visible ASCII only (U+0021 to U+007E).
 */
public final class TokenText {

  /** The message of a refused token; it never shows the value. */
  public static final String UNSENDABLE =
      "access_token must contain only printable ASCII characters (no spaces, line breaks or other"
          + " control characters); check how the token was copied or read";

  private TokenText() {}

  /**
   * Checks a token as it is (not stripped: the {@code access_token} of an {@code AccessToken}).
   *
   * @param token the token
   * @throws ConfigurationException when a character is outside U+0021 to U+007E
   */
  public static void requireSendable(String token) {
    for (int i = 0; i < token.length(); i++) {
      char c = token.charAt(i);
      if (c < 0x21 || c > 0x7e) {
        throw new ConfigurationException(UNSENDABLE);
      }
    }
  }
}
