package in.tradesmartonline.sdk.conformance;

import static in.tradesmartonline.sdk.conformance.AnalyticsVectors.assertDecimal;
import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.analytics.Analytics;
import in.tradesmartonline.sdk.analytics.ChainRow;
import in.tradesmartonline.sdk.analytics.MaxPain;
import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code max_pain.json} (sdk-behaviour.md §11.2): {@code Analytics.maxPain(rows)} and {@code
 * OptionChainSnapshot.maxPain()}, exact as decimals ({@code decimal_abs} 0, {@code compareTo}); the
 * payout keys are compared numerically, in ascending order, and looked up by the expected key.
 */
class MaxPainVectorsTest {

  static Stream<Arguments> cases() {
    return VectorFiles.load("max_pain.json").cases().stream().map(c -> Arguments.of(c.name(), c));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    List<ChainRow> rows = AnalyticsVectors.rows(input);
    OptionChainSnapshot snapshot =
        new OptionChainSnapshot(
            "NFO",
            "NIFTY",
            OffsetDateTime.of(2026, 1, 1, 9, 15, 0, 0, ZoneOffset.UTC),
            rows,
            List.of());
    VectorFiles.assertKeys("expected", expected, "max_pain");
    Map<?, ?> want = (Map<?, ?>) expected.get("max_pain");
    if (want != null) {
      VectorFiles.assertKeys("expected.max_pain", want, "payouts", "strike");
    }
    assertMaxPain(Analytics.maxPain(rows), want);
    assertMaxPain(snapshot.maxPain(), want);
  }

  private static void assertMaxPain(@Nullable MaxPain actual, @Nullable Map<?, ?> want) {
    if (want == null) {
      assertThat(actual).isNull();
      return;
    }
    assertThat(actual).isNotNull();
    assertDecimal("strike", actual.strike(), want.get("strike"));
    Map<?, ?> payouts = (Map<?, ?>) want.get("payouts");
    assertThat(actual.payouts()).hasSameSizeAs(payouts);
    List<BigDecimal> wantKeys = new ArrayList<>();
    for (Map.Entry<?, ?> e : payouts.entrySet()) {
      BigDecimal key = new BigDecimal((String) e.getKey());
      wantKeys.add(key);
      assertDecimal("payout at " + key, actual.payouts().get(key), e.getValue());
    }
    wantKeys.sort(BigDecimal::compareTo);
    List<BigDecimal> keys = new ArrayList<>(actual.payouts().keySet());
    assertThat(keys).hasSameSizeAs(wantKeys);
    for (int i = 0; i < keys.size(); i++) {
      assertThat(keys.get(i).compareTo(wantKeys.get(i))).as("key %s in order", i).isZero();
    }
  }
}
