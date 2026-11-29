package in.tradesmartonline.sdk.stream;

import in.tradesmartonline.sdk.impl.stream.ScripKeys;

/**
 * One stream instrument: an exchange and a token, written {@code EXCH|TOKEN} on the wire
 * (sdk-behaviour.md §9.2).
 *
 * <p>The exchange is accepted in any case and with surrounding whitespace, and is kept as the
 * exchange's upper-case wire code ({@code new ScripKey(" nse ", "22")} is {@code NSE|22}); it must
 * be a known exchange. The token must be non-empty, without {@code |}, {@code #} or whitespace. An
 * invalid key is a {@link in.tradesmartonline.sdk.errors.RequestValidationException} for the field
 * {@code instruments.0}, whose message never contains the value.
 *
 * @param exchange the exchange's wire code, such as {@code NSE}
 * @param token the instrument token, such as {@code 22}
 * @since 2.1.0
 */
public record ScripKey(String exchange, String token) {

  /**
   * Validates the key and normalises the exchange.
   *
   * @param exchange the exchange, in any case
   * @param token the instrument token
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException when the exchange is not a
   *     known one, or the token is empty or holds {@code |}, {@code #} or whitespace
   */
  public ScripKey {
    exchange = ScripKeys.checkedExchange(exchange, 0);
    ScripKeys.checkToken(token, 0);
  }

  /**
   * Parses one {@code EXCH|TOKEN} key, such as {@code "NSE|22"} or {@code "nse|22"}.
   *
   * @param key the key
   * @return the key, with the exchange in upper case
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException when {@code key} has no
   *     {@code |}, names an unknown exchange, or has an invalid token
   */
  public static ScripKey parse(String key) {
    return ScripKeys.parseKey(key, 0);
  }

  /**
   * The wire key.
   *
   * @return {@code EXCH|TOKEN}, such as {@code NSE|22}
   */
  @Override
  public String toString() {
    return exchange + "|" + token;
  }
}
