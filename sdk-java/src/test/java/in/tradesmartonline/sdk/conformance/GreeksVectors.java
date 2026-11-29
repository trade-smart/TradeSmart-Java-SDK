package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.greeks.Greeks;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Reading and comparing the numbers of the Greeks vector files ({@code greeks_prices.json}, {@code
 * implied_volatility.json}, {@code greeks_edge_cases.json}; conformance README "Value encoding" and
 * "Tolerances").
 */
final class GreeksVectors {

  private GreeksVectors() {}

  /** The {@code abs} and {@code rel} of a file's tolerance ({@code 0} when absent). */
  record Tol(double abs, double rel) {

    static Tol of(VectorFiles.VectorFile file) {
      VectorFiles.Tolerance t = file.tolerance();
      assertThat(t).as("%s has a tolerance", file.source()).isNotNull();
      return new Tol(
          t.abs() == null ? 0 : t.abs().doubleValue(), t.rel() == null ? 0 : t.rel().doubleValue());
    }
  }

  /**
   * A vector number as a double: a JSON number, or the strings {@code "NaN"}, {@code "Infinity"}
   * and {@code "-Infinity"} for the non-finite values; {@code null} stays {@code null}.
   */
  static @Nullable Double number(@Nullable Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof JsonNumber n) {
      return Double.parseDouble(n.text());
    }
    return switch ((String) value) {
      case "NaN" -> Double.NaN;
      case "Infinity" -> Double.POSITIVE_INFINITY;
      case "-Infinity" -> Double.NEGATIVE_INFINITY;
      default -> throw new AssertionError("not a vector number: " + value);
    };
  }

  /** A required vector number. */
  static double required(Map<?, ?> input, String key) {
    Double value = number(input.get(key));
    assertThat(value).as("input %s", key).isNotNull();
    return value;
  }

  /** An optional vector number ({@code fallback} when the key is absent). */
  static double optional(Map<?, ?> input, String key, double fallback) {
    Double value = number(input.get(key));
    return value == null ? fallback : value;
  }

  /** {@code |actual − expected| ≤ abs + rel·|expected|}; a {@code null} expected wants null. */
  static void assertClose(
      String field, @Nullable Double actual, @Nullable Object expected, Tol tol) {
    Double want = number(expected);
    if (want == null) {
      assertThat(actual).as(field).isNull();
      return;
    }
    assertThat(actual).as(field).isNotNull();
    assertThat(Double.isFinite(actual)).as("%s is finite", field).isTrue();
    double allowed = tol.abs() + tol.rel() * Math.abs(want);
    assertThat(Math.abs(actual - want))
        .as("%s: got %s, expected %s", field, actual, want)
        .isLessThanOrEqualTo(allowed);
  }

  /** Every field of {@code expected} (a {@code Greeks} object of the file) against {@code g}. */
  static void assertGreeks(Greeks g, Map<?, ?> expected, Tol tol) {
    assertThat(expected.keySet().stream().map(String::valueOf).toList())
        .containsExactlyInAnyOrder(
            "price", "iv", "delta", "gamma", "theta", "vega", "rho", "status", "years_to_expiry");
    assertClose("price", g.price(), expected.get("price"), tol);
    assertClose("iv", g.iv(), expected.get("iv"), tol);
    assertClose("delta", g.delta(), expected.get("delta"), tol);
    assertClose("gamma", g.gamma(), expected.get("gamma"), tol);
    assertClose("theta", g.theta(), expected.get("theta"), tol);
    assertClose("vega", g.vega(), expected.get("vega"), tol);
    assertClose("rho", g.rho(), expected.get("rho"), tol);
    assertThat(g.status()).as("status").isEqualTo(expected.get("status"));
    assertClose("years_to_expiry", g.yearsToExpiry(), expected.get("years_to_expiry"), tol);
  }
}
