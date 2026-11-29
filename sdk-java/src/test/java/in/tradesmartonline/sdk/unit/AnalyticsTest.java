package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.analytics.Analytics;
import in.tradesmartonline.sdk.analytics.BuildupReading;
import in.tradesmartonline.sdk.analytics.ChainAnalytics;
import in.tradesmartonline.sdk.analytics.ChainRow;
import in.tradesmartonline.sdk.analytics.MaxPain;
import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;
import in.tradesmartonline.sdk.enums.Buildup;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * Analytics behaviour beyond the conformance vectors (sdk-behaviour.md §11.1-11.3): Java number
 * types, numerically equal strikes, PCR rounding, and the records' immutability.
 */
class AnalyticsTest {

  private static ChainRow row(String strike, String type, @Nullable String oi) {
    return new ChainRow(
        new BigDecimal(strike),
        type,
        "",
        "",
        null,
        oi == null ? null : new BigDecimal(oi),
        null,
        null,
        null,
        null,
        null,
        null);
  }

  @Test
  void pcrDividesWithPythonsDefaultContextOf28DigitsHalfEven() {
    // 2/3 = 0.6666666666666666666666666667 (28 significant digits, half-even rounding).
    BigDecimal pcr = Analytics.pcr(List.of(row("1", "CE", "3"), row("1", "PE", "2")));
    assertThat(pcr).isEqualTo(new BigDecimal("0.6666666666666666666666666667"));
  }

  @Test
  void pcrRefusesAnUnknownOrNullBy() {
    List<ChainRow> rows = List.of(row("1", "CE", "3"));
    assertThatThrownBy(() -> Analytics.pcr(rows, "OI"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("by must be 'oi' or 'volume', not 'OI'");
    assertThatThrownBy(() -> Analytics.pcr(rows, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("by must be 'oi' or 'volume', not null");
  }

  @Test
  void numericallyEqualStrikesAreOneCandidateKeptAsFirstSeen() {
    MaxPain pain =
        Analytics.maxPain(
            List.of(row("24000.00", "CE", "10"), row("24000", "PE", "5"), row("24100", "PE", "1")));
    assertThat(pain).isNotNull();
    assertThat(pain.payouts()).hasSize(2);
    assertThat(pain.strike()).isEqualTo(new BigDecimal("24000.00"));
    assertThat(pain.payouts().get(new BigDecimal("24000"))).isEqualByComparingTo("100");
    assertThat(pain.payouts().get(new BigDecimal("24100.0"))).isEqualByComparingTo("1000");
  }

  @Test
  void maxPainPayoutsAreAnUnmodifiableNumericallyOrderedCopy() {
    Map<BigDecimal, BigDecimal> source = new HashMap<>();
    source.put(new BigDecimal("24100"), BigDecimal.ONE);
    source.put(new BigDecimal("9000"), BigDecimal.TEN);
    MaxPain pain = new MaxPain(new BigDecimal("9000"), source);
    source.clear();
    assertThat(pain.payouts().keySet())
        .containsExactly(new BigDecimal("9000"), new BigDecimal("24100"));
    assertThat(pain.payouts().get(new BigDecimal("9000.000"))).isEqualTo(BigDecimal.TEN);
    assertThatThrownBy(() -> pain.payouts().put(BigDecimal.ONE, BigDecimal.ONE))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(pain).isEqualTo(new MaxPain(new BigDecimal("9000"), new TreeMap<>(pain.payouts())));
  }

  @Test
  void classifyBuildupTakesAnyJavaNumberType() {
    assertThat(Analytics.classifyBuildup(1, 2L)).isEqualTo(Buildup.LONG_BUILDUP);
    assertThat(Analytics.classifyBuildup(1.5f, -2)).isEqualTo(Buildup.SHORT_COVERING);
    assertThat(Analytics.classifyBuildup(BigInteger.valueOf(-1), (short) 3))
        .isEqualTo(Buildup.SHORT_BUILDUP);
    assertThat(Analytics.classifyBuildup(new AtomicLong(-1), (byte) -3))
        .isEqualTo(Buildup.LONG_UNWINDING);
    assertThat(Analytics.classifyBuildup(Float.NaN, 1)).isEqualTo(Buildup.NEUTRAL);
    assertThat(Analytics.classifyBuildup(1, Float.NEGATIVE_INFINITY)).isEqualTo(Buildup.NEUTRAL);
    assertThat(Analytics.classifyBuildup(-0.0, 1)).isEqualTo(Buildup.NEUTRAL);
    assertThat(Analytics.classifyBuildup(new BigDecimal("0E-10"), 1)).isEqualTo(Buildup.NEUTRAL);
  }

  @Test
  void buildupFromSnapshotReadsDoublesAndTreatsNonFiniteAndBooleansAsMissing() {
    Map<String, Object> snapshot = new HashMap<>();
    snapshot.put("lp", 105.5);
    snapshot.put("c", 100L);
    snapshot.put("oi", Double.POSITIVE_INFINITY);
    snapshot.put("poi", "1000");
    BuildupReading reading = Analytics.buildupFromSnapshot(snapshot);
    assertThat(reading.priceChange()).isEqualByComparingTo("5.5");
    assertThat(reading.oiChange()).isNull();
    assertThat(reading.state()).isEqualTo(Buildup.NEUTRAL);
    assertThat(reading.basis()).isEqualTo("previous_close_and_previous_oi");

    snapshot.put("oi", Boolean.TRUE);
    assertThat(Analytics.buildupFromSnapshot(snapshot).oiChange()).isNull();
    snapshot.put("oi", " 1e3 ");
    snapshot.put("poi", "900");
    assertThat(Analytics.buildupFromSnapshot(snapshot).oiChange()).isEqualByComparingTo("100");
    assertThat(Analytics.buildupFromSnapshot(snapshot).state()).isEqualTo(Buildup.LONG_BUILDUP);
  }

  @Test
  void theSnapshotIsTheOnlyChainAnalyticsAndItsListsAreUnmodifiable() {
    assertThat(ChainAnalytics.class.isSealed()).isTrue();
    assertThat(ChainAnalytics.class.getPermittedSubclasses())
        .containsExactly(OptionChainSnapshot.class);
    OptionChainSnapshot snapshot =
        new OptionChainSnapshot(
            "NFO", "NIFTY", java.time.OffsetDateTime.now(), List.of(row("1", "CE", "1")), null);
    assertThat(snapshot.missing()).isEmpty();
    assertThatThrownBy(() -> snapshot.rows().clear())
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void aDoubleSnapshotValueIsReadAsItsShortestDecimalOnEveryJdk() {
    // Python: str(2.82879384806159e17) is '2.82879384806159e+17', exactly 282879384806159000, so
    // the price is unchanged; JDK 17's Double.toString has extra digits and would differ.
    Map<String, Object> snapshot = new HashMap<>();
    snapshot.put("lp", 2.82879384806159e17);
    snapshot.put("c", "282879384806159000");
    snapshot.put("oi", "1200");
    snapshot.put("poi", "1000");
    BuildupReading reading = Analytics.buildupFromSnapshot(snapshot);
    assertThat(reading.priceChange()).isEqualByComparingTo("0");
    assertThat(reading.state()).isEqualTo(Buildup.NEUTRAL);
  }

  @Test
  void snapshotTextFollowsTheSdkDecimalGrammar() {
    Map<String, Object> snapshot = new HashMap<>();
    snapshot.put("c", "100");
    snapshot.put("oi", "1200");
    snapshot.put("poi", "1000");
    snapshot.put("lp", "\u00a0105\u202f");
    assertThat(Analytics.buildupFromSnapshot(snapshot).priceChange()).isEqualByComparingTo("5");
    snapshot.put("lp", "\u00a0\u2007\u0085");
    assertThat(Analytics.buildupFromSnapshot(snapshot).priceChange()).isNull();
    snapshot.put("lp", "1_000");
    assertThat(Analytics.buildupFromSnapshot(snapshot).priceChange()).isNull();
    snapshot.put("lp", "1e5000");
    assertThat(Analytics.buildupFromSnapshot(snapshot).priceChange()).isNull();
    snapshot.put("lp", "\u0661\u0660\u0665"); // Arabic-Indic digits
    assertThat(Analytics.buildupFromSnapshot(snapshot).priceChange()).isNull();
    assertThat(Analytics.buildupFromSnapshot(snapshot).state()).isEqualTo(Buildup.NEUTRAL);
  }

  @Test
  void maxPainRefusesANullPayoutValue() {
    Map<BigDecimal, BigDecimal> payouts = new HashMap<>();
    payouts.put(BigDecimal.ONE, null);
    assertThatThrownBy(() -> new MaxPain(BigDecimal.ONE, payouts))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("payouts value");
  }
}
