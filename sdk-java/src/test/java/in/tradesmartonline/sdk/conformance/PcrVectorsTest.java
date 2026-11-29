package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.analytics.Analytics;
import in.tradesmartonline.sdk.analytics.ChainRow;
import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code pcr.json} (sdk-behaviour.md §11.1): {@code Analytics.pcr(rows, by)} and the same through
 * {@code OptionChainSnapshot.pcr(by)}, compared within the file's {@code decimal_abs}. An {@code
 * error} case expects {@code IllegalArgumentException} (the contract's {@code ValueError}).
 */
class PcrVectorsTest {

  private static final VectorFiles.VectorFile FILE = VectorFiles.load("pcr.json");

  static Stream<Arguments> cases() {
    return FILE.cases().stream().map(c -> Arguments.of(c.name(), c));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    List<ChainRow> rows = AnalyticsVectors.rows(input);
    String by = (String) input.get("by");
    OptionChainSnapshot snapshot =
        new OptionChainSnapshot(
            "NFO", "NIFTY", OffsetDateTime.of(2026, 1, 1, 9, 15, 0, 0, ZoneOffset.UTC), rows, null);
    if (expected.containsKey("error")) {
      VectorFiles.assertKeys("expected", expected, "error");
      assertThat(expected.get("error")).isEqualTo("ValueError");
      assertThatThrownBy(() -> Analytics.pcr(rows, by))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("by must be 'oi' or 'volume', not '" + by + "'");
      assertThatThrownBy(() -> snapshot.pcr(by)).isInstanceOf(IllegalArgumentException.class);
      return;
    }
    VectorFiles.assertKeys("expected", expected, "pcr");
    Object want = expected.get("pcr");
    assertPcr(Analytics.pcr(rows, by), want);
    assertPcr(snapshot.pcr(by), want);
    if ("oi".equals(by)) {
      assertPcr(Analytics.pcr(rows), want);
      assertPcr(snapshot.pcr(), want);
    }
  }

  private static void assertPcr(@Nullable BigDecimal actual, @Nullable Object want) {
    if (want == null) {
      assertThat(actual).isNull();
      return;
    }
    VectorFiles.Tolerance tol = FILE.tolerance();
    assertThat(tol).isNotNull();
    assertThat(tol.decimalAbs()).isNotNull();
    assertThat(actual).isNotNull();
    BigDecimal diff = actual.subtract(new BigDecimal((String) want)).abs();
    assertThat(diff.compareTo(tol.decimalAbs()))
        .as("%s vs %s", actual, want)
        .isLessThanOrEqualTo(0);
  }
}
