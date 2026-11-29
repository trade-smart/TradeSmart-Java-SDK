package in.tradesmartonline.sdk.impl.options;

import in.tradesmartonline.sdk.analytics.ChainRow;
import java.math.BigDecimal;
import java.util.Comparator;
import org.jspecify.annotations.Nullable;

/**
 * What an option chain snapshot and a live option chain share (sdk-behaviour.md §9.9, §11.4): the
 * row order and how a contract without values is named in {@code missing}. Not API.
 */
public final class ChainRows {

  /** Sorted by strike, then {@code CE} before {@code PE}. */
  public static final Comparator<ChainRow> ORDER =
      Comparator.comparing(ChainRow::strike).thenComparing(ChainRow::optionType);

  private ChainRows() {}

  /**
   * A contract's name in {@code missing}: its trading symbol, else its token, else {@code "<strike>
   * <type>"} ({@code ?} for an unknown part).
   *
   * @param tradingsymbol the trading symbol, or {@code null}
   * @param token the token, or {@code null}
   * @param strike the strike, or {@code null}
   * @param kind the option type, upper case ({@code ""} when unknown)
   * @return the name
   */
  public static String missingName(
      @Nullable String tradingsymbol,
      @Nullable String token,
      @Nullable BigDecimal strike,
      String kind) {
    if (tradingsymbol != null && !tradingsymbol.isEmpty()) {
      return tradingsymbol;
    }
    if (token != null && !token.isEmpty()) {
      return token;
    }
    // BigDecimal.toString and Python's str(Decimal) both follow the to-scientific-string rule.
    return (strike == null ? "?" : strike.toString()) + " " + (kind.isEmpty() ? "?" : kind);
  }
}
