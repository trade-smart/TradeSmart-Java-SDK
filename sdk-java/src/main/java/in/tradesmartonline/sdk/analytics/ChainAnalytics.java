package in.tradesmartonline.sdk.analytics;

import java.math.BigDecimal;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The PCR and max pain of a chain snapshot's rows (sdk-behaviour.md §11.4), as methods of {@link
 * OptionChainSnapshot}; each delegates to the same function of {@link Analytics}.
 *
 * @since 2.1.0
 */
public sealed interface ChainAnalytics permits OptionChainSnapshot {

  /**
   * The snapshot's rows.
   *
   * @return the rows, unmodifiable
   */
  List<ChainRow> rows();

  /**
   * The put-call ratio by open interest: {@link Analytics#pcr(List)} of {@link #rows()}.
   *
   * @return Σ PE / Σ CE open interest, or {@code null} when Σ CE is zero
   */
  default @Nullable BigDecimal pcr() {
    return Analytics.pcr(rows());
  }

  /**
   * The put-call ratio by open interest or volume: {@link Analytics#pcr(List, String)} of {@link
   * #rows()}.
   *
   * @param by {@code "oi"} or {@code "volume"}
   * @return Σ PE / Σ CE, or {@code null} when Σ CE is zero
   * @throws IllegalArgumentException when {@code by} is neither {@code "oi"} nor {@code "volume"}
   */
  default @Nullable BigDecimal pcr(@Nullable String by) {
    return Analytics.pcr(rows(), by);
  }

  /**
   * The max pain: {@link Analytics#maxPain(List)} of {@link #rows()}.
   *
   * @return the max-pain strike and every candidate's payout, or {@code null} when no row has an
   *     open interest
   */
  default @Nullable MaxPain maxPain() {
    return Analytics.maxPain(rows());
  }
}
