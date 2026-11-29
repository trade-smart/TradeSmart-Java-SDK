package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.impl.wire.PriceText;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.List;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@link PriceText}: the wire text of a price input (sdk-behaviour.md §7.3). Run on {@code jdk17}
 * and {@code dev}: a {@code double} must give the same text on every JDK.
 */
class PriceTextTest {

  @Test
  void aDoubleIsSentAsItsShortestRoundTripTextInPlainNotation() {
    assertThat(PriceText.of(101.1, "prc")).isEqualTo("101.1");
    assertThat(PriceText.of(0.1 + 0.2, "prc")).isEqualTo("0.30000000000000004");
    assertThat(PriceText.of(1e-7, "prc")).isEqualTo("0.0000001");
    assertThat(PriceText.of(2.0E-3, "prc")).isEqualTo("0.002");
    assertThat(PriceText.of(1.0E23, "prc")).isEqualTo("100000000000000000000000");
  }

  @Test
  void moreDoublesWhoseOldJdkTextWasNotShortest() {
    // Large, tiny and integral values: the shortest digits, written without an exponent.
    assertThat(PriceText.of(2.0E23, "prc")).isEqualTo("200000000000000000000000");
    assertThat(PriceText.of(8.41E21, "prc")).isEqualTo("8410000000000000000000");
    assertThat(PriceText.of(5.0E-324, "prc")).isEqualTo("0." + "0".repeat(323) + "5");
    assertThat(PriceText.of(Double.MAX_VALUE, "prc"))
        .isEqualTo("17976931348623157" + "0".repeat(292));
    assertThat(PriceText.of(2000.0, "prc")).isEqualTo("2000");
    assertThat(PriceText.of(-1.5, "prc")).isEqualTo("-1.5");
    assertThat(PriceText.of(0.0, "prc")).isEqualTo("0");
    assertThat(PriceText.of(-0.0, "prc")).isEqualTo("0");
  }

  @Test
  void aBigDecimalKeepsItsTrailingZerosAndIsNeverScientific() {
    assertThat(PriceText.of(new BigDecimal("101.10"), "prc")).isEqualTo("101.10");
    assertThat(PriceText.of(new BigDecimal("1E+3"), "prc")).isEqualTo("1000");
    assertThat(PriceText.of(new BigDecimal("1E-7"), "prc")).isEqualTo("0.0000001");
  }

  @Test
  void integersAreSentAsTheirText() {
    assertThat(PriceText.of(2000L, "prc")).isEqualTo("2000");
    assertThat(PriceText.of(2000, "prc")).isEqualTo("2000");
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "2001.00|2001.00",
        "-0.00|-0.00",
        "0|0",
        "'  101.50 '|101.50",
        "1e2|100",
        "1.50E+1|15.0",
        "+5|5",
        ".5|0.5",
        "5.|5",
        "007.10|7.10",
        "-1e-3|-0.001"
      })
  void aStringIsSentWithItsOwnDigitsAsPythonWritesTheDecimal(String input, String wire) {
    assertThat(PriceText.of(input, "prc")).isEqualTo(wire);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"2_000", "", "  ", "NaN", "Infinity", "abc", "1,5", "١٢", "1e1001", "0x10"})
  void aStringOutsideTheGrammarIsRefusedOnTheField(String input) {
    assertThatThrownBy(() -> PriceText.of(input, "prc"))
        .isInstanceOfSatisfying(
            RequestValidationException.class,
            e -> {
              assertThat(e.errors()).hasSize(1);
              assertThat(e.errors().get(0).loc()).isEqualTo(List.of("prc"));
              assertThat(e.errors().get(0).type()).isEqualTo("decimal_parsing");
            });
  }

  @Test
  void aNonFiniteDoubleIsRefusedNamingTheField() {
    for (double bad :
        new double[] {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
      assertThatThrownBy(() -> PriceText.of(bad, "prc"))
          .isInstanceOfSatisfying(
              RequestValidationException.class,
              e -> {
                assertThat(e.errors().get(0).loc()).isEqualTo(List.of("prc"));
                assertThat(e.errors().get(0).type()).isEqualTo("finite_number");
                assertThat(e.getMessage()).contains("prc");
              });
    }
  }

  @Test
  void otherTypesAreRefusedOnTheField() {
    for (Object bad : new Object[] {true, 1.5f, new Object(), BigInteger.TEN}) {
      assertThatThrownBy(() -> PriceText.of(bad, "trgprc"))
          .isInstanceOfSatisfying(
              RequestValidationException.class,
              e -> {
                assertThat(e.errors().get(0).loc()).isEqualTo(List.of("trgprc"));
                assertThat(e.errors().get(0).type()).isEqualTo("decimal_type");
              });
    }
  }

  @Test
  void aBigDecimalWithAnOutOfRangeExponentIsRefused() {
    assertThatThrownBy(() -> PriceText.of(new BigDecimal("1E+1001"), "prc"))
        .isInstanceOf(RequestValidationException.class);
    assertThatThrownBy(() -> PriceText.of(new BigDecimal("1E-1001"), "prc"))
        .isInstanceOf(RequestValidationException.class);
  }

  /**
   * For random doubles (every finite bit pattern is equally likely, so every exponent range is
   * hit): the text parses back to the same double, has no exponent, and has the fewest significant
   * digits that do (neither neighbour with one digit fewer parses back to it).
   */
  @Test
  void randomDoublesRoundTripWithTheFewestDigits() {
    SplittableRandom random = new SplittableRandom(20261118L);
    int checked = 0;
    while (checked < 10_000) {
      double d = Double.longBitsToDouble(random.nextLong());
      if (!Double.isFinite(d)) {
        continue;
      }
      checked++;
      String text = PriceText.of(d, "prc");
      assertThat(text).doesNotContain("E").doesNotContain("e");
      assertThat(Double.parseDouble(text)).as(text).isEqualTo(d);
      assertFewestDigits(d, new BigDecimal(text));
    }
  }

  /**
   * On a JDK whose {@code Double.toString} gives the shortest text (19 and later), the digits are
   * the same as its digits, except where JDK picks two digits although one suffices (its documented
   * rule for a one-digit shortest decimal; Python and JavaScript keep the one digit).
   */
  @Test
  void theDigitsMatchTheModernJdkWhereThatIsShortest() {
    if (Runtime.version().feature() < 19) {
      return; // JDK 17 and 18: Double.toString is not always shortest; nothing to compare with
    }
    SplittableRandom random = new SplittableRandom(42L);
    for (int i = 0; i < 10_000; i++) {
      double d = Double.longBitsToDouble(random.nextLong());
      if (!Double.isFinite(d) || d == 0) {
        continue;
      }
      BigDecimal ours = new BigDecimal(PriceText.of(d, "prc")).stripTrailingZeros();
      BigDecimal jdk = new BigDecimal(Double.toString(d)).stripTrailingZeros();
      if (ours.precision() == 1 && jdk.precision() == 2) {
        continue;
      }
      assertThat(ours).as(Double.toString(d)).isEqualTo(jdk);
    }
  }

  private static void assertFewestDigits(double d, BigDecimal value) {
    BigDecimal stripped = value.stripTrailingZeros();
    if (stripped.precision() <= 1) {
      return;
    }
    int shorterScale = stripped.scale() - 1;
    for (RoundingMode mode : new RoundingMode[] {RoundingMode.FLOOR, RoundingMode.CEILING}) {
      BigDecimal shorter = stripped.setScale(shorterScale, mode);
      assertThat(Double.parseDouble(shorter.toString()))
          .as("%s has a shorter neighbour %s", value, shorter)
          .isNotEqualTo(d);
    }
  }
}
