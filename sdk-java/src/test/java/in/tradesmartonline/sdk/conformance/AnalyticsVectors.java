package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.analytics.ChainRow;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Reading the analytics vector files ({@code pcr.json}, {@code max_pain.json}, {@code
 * buildup.json}; conformance README "Value encoding"): decimal values are strings.
 */
final class AnalyticsVectors {

  private AnalyticsVectors() {}

  /**
   * The {@code input.rows} of a case as chain rows. The vectors give only {@code strike}, {@code
   * option_type}, {@code open_interest} and {@code volume}; the rest is blank or {@code null}.
   */
  static List<ChainRow> rows(Map<?, ?> input) {
    List<ChainRow> rows = new ArrayList<>();
    for (Object item : (List<?>) input.get("rows")) {
      Map<?, ?> row = (Map<?, ?>) item;
      BigDecimal strike = decimal(row.get("strike"));
      assertThat(strike).as("strike").isNotNull();
      rows.add(
          new ChainRow(
              strike,
              (String) row.get("option_type"),
              "",
              "",
              null,
              decimal(row.get("open_interest")),
              decimal(row.get("volume")),
              null,
              null,
              null,
              null,
              null));
    }
    return rows;
  }

  /** A decimal string as a {@code BigDecimal}; {@code null} stays {@code null}. */
  static @Nullable BigDecimal decimal(@Nullable Object value) {
    return value == null ? null : new BigDecimal((String) value);
  }

  /** {@code actual} equals the decimal string {@code expected} as a number (or both null). */
  static void assertDecimal(String what, @Nullable BigDecimal actual, @Nullable Object expected) {
    if (expected == null) {
      assertThat(actual).as(what).isNull();
      return;
    }
    assertThat(actual).as(what).isNotNull();
    assertThat(actual.compareTo(new BigDecimal((String) expected)))
        .as("%s: %s vs %s", what, actual, expected)
        .isZero();
  }
}
