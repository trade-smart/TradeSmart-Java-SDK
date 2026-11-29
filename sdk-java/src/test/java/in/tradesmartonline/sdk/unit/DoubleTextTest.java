package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import in.tradesmartonline.sdk.impl.types.DoubleText;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

/** {@link DoubleText#shortestText}: the shortest digits in {@code Double.toString}'s layout. */
class DoubleTextTest {

  @Test
  void plainBetweenOneThousandthAndTenMillion() {
    assertThat(DoubleText.shortestText(2.0e-3)).isEqualTo("0.002");
    assertThat(DoubleText.shortestText(1e-3)).isEqualTo("0.001");
    assertThat(DoubleText.shortestText(0.065)).isEqualTo("0.065");
    assertThat(DoubleText.shortestText(1.0)).isEqualTo("1.0");
    assertThat(DoubleText.shortestText(-1e6)).isEqualTo("-1000000.0");
    assertThat(DoubleText.shortestText(1234567.25)).isEqualTo("1234567.25");
    assertThat(DoubleText.shortestText(9999999.0)).isEqualTo("9999999.0");
    assertThat(DoubleText.shortestText(0.1 + 0.2)).isEqualTo("0.30000000000000004");
  }

  @Test
  void scientificOutsideThatRange() {
    assertThat(DoubleText.shortestText(1e7)).isEqualTo("1.0E7");
    assertThat(DoubleText.shortestText(-1e300)).isEqualTo("-1.0E300");
    assertThat(DoubleText.shortestText(9.99e-4)).isEqualTo("9.99E-4");
    assertThat(DoubleText.shortestText(1.5e-5)).isEqualTo("1.5E-5");
    assertThat(DoubleText.shortestText(Double.MAX_VALUE)).isEqualTo("1.7976931348623157E308");
    assertThat(DoubleText.shortestText(Double.MIN_NORMAL)).isEqualTo("2.2250738585072014E-308");
  }

  /** JDK 17.0.21's {@code Double.toString} gives the text after each value here. */
  @Test
  void shortestWhereJdk17IsNot() {
    assertThat(DoubleText.shortestText(1e23)).isEqualTo("1.0E23"); // 9.999999999999999E22
    assertThat(DoubleText.shortestText(8.41e21)).isEqualTo("8.41E21"); // 8.409999999999999E21
    assertThat(DoubleText.shortestText(2.82879384806159E17))
        .isEqualTo("2.82879384806159E17"); // 2.82879384806159008E17
  }

  @Test
  void zerosAndNonFiniteValuesAsJava() {
    assertThat(DoubleText.shortestText(0.0)).isEqualTo("0.0");
    assertThat(DoubleText.shortestText(-0.0)).isEqualTo("-0.0");
    assertThat(DoubleText.shortestText(Double.NaN)).isEqualTo("NaN");
    assertThat(DoubleText.shortestText(Double.POSITIVE_INFINITY)).isEqualTo("Infinity");
    assertThat(DoubleText.shortestText(Double.NEGATIVE_INFINITY)).isEqualTo("-Infinity");
  }

  /**
   * From JDK 19 {@code Double.toString} is shortest (Schubfach), so the two agree (normal values).
   */
  @Test
  void matchesDoubleToStringFromJdk19() {
    assumeTrue(Runtime.version().feature() >= 19, "Double.toString is shortest from JDK 19");
    SplittableRandom random = new SplittableRandom(20261126L);
    for (int i = 0; i < 20_000; i++) {
      double value = Double.longBitsToDouble(random.nextLong());
      if (!Double.isFinite(value) || Math.abs(value) < Double.MIN_NORMAL) {
        continue;
      }
      assertThat(DoubleText.shortestText(value))
          .as("bits %x", Double.doubleToRawLongBits(value))
          .isEqualTo(Double.toString(value));
    }
    for (int i = 0; i < 20_000; i++) {
      double value = random.nextDouble(-2e7, 2e7) / Math.pow(10, random.nextInt(0, 12));
      assertThat(DoubleText.shortestText(value)).isEqualTo(Double.toString(value));
    }
  }
}
