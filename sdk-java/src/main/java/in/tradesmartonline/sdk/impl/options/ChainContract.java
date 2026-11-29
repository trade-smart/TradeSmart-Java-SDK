package in.tradesmartonline.sdk.impl.options;

import java.math.BigDecimal;

/**
 * One option contract of a live chain's series (sdk-behaviour.md §9.9). Not API.
 *
 * @param exchange the exchange, trimmed and upper-cased
 * @param token the instrument token
 * @param tradingsymbol the trading symbol, trimmed
 * @param strike the strike
 * @param optionType {@code CE} or {@code PE}
 */
public record ChainContract(
    String exchange, String token, String tradingsymbol, BigDecimal strike, String optionType) {

  /**
   * The stream instrument key, {@code EXCHANGE|token}.
   *
   * @return the key
   */
  public String key() {
    return exchange + "|" + token;
  }
}
