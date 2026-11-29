package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.options.Carry;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code carry_forward.json} (sdk-behaviour.md §10.3): the forward within the file's tolerance,
 * {@code |got - expected| <= abs + rel * |expected|}; {@code same_expiry_future} exact; {@code
 * dividend_yield} absent means 0.
 */
class CarryForwardVectorsTest {

  static Stream<Arguments> cases() {
    VectorFiles.VectorFile file = VectorFiles.load("carry_forward.json");
    VectorFiles.Tolerance tolerance = file.tolerance();
    assertThat(tolerance).isNotNull();
    return file.cases().stream().map(c -> Arguments.of(c.name(), c, tolerance));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c, VectorFiles.Tolerance tolerance) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    double q = input.containsKey("dividend_yield") ? number(input.get("dividend_yield")) : 0.0;
    Supplier<Object> run =
        switch ((String) input.get("function")) {
          case "carry_adjusted_forward" ->
              () ->
                  Carry.adjustedForward(
                      number(input.get("future_price")),
                      number(input.get("rate")),
                      number(input.get("future_years")),
                      number(input.get("option_years")),
                      q);
          case "option_forward" ->
              () ->
                  Carry.optionForward(
                      (String) input.get("exchange"),
                      LocalDate.parse((String) input.get("option_expiry")),
                      LocalDate.parse((String) input.get("future_expiry")),
                      number(input.get("future_price")),
                      number(input.get("rate")),
                      q,
                      instant((String) input.get("now")),
                      (String) input.get("expiry_time"));
          default -> throw new AssertionError("unknown function in " + name);
        };
    if ("ValueError".equals(expected.get("error"))) {
      VectorFiles.assertKeys("expected", expected, "error");
      assertThatThrownBy(run::get)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageStartingWith("rate - dividendYield is out of range: ");
      return;
    }
    Object result = run.get();
    double forward;
    if (result instanceof Carry.Forward f) {
      VectorFiles.assertKeys("expected", expected, "forward", "same_expiry_future");
      forward = f.forward();
      assertThat(f.sameExpiryFuture()).isEqualTo(expected.get("same_expiry_future"));
    } else {
      VectorFiles.assertKeys("expected", expected, "forward");
      forward = (Double) result;
    }
    double want = number(expected.get("forward"));
    double allowed = value(tolerance.abs()) + value(tolerance.rel()) * Math.abs(want);
    assertThat(Math.abs(forward - want))
        .as("forward %s vs %s", forward, want)
        .isLessThanOrEqualTo(allowed);
  }

  @Test
  void theOverflowMessageNamesTheInputsInShortestForm() {
    assertThatThrownBy(() -> Carry.adjustedForward(100, -1e6, 1, 0, 0))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "rate - dividendYield is out of range: exp(-(rate - dividendYield) * (futureYears -"
                + " optionYears)) overflows a float (rate=-1000000.0, dividendYield=0.0,"
                + " futureYears=1.0, optionYears=0.0)");
  }

  /**
   * JDK 17-18's {@code Double.toString} is not always shortest (JDK-4511638): it prints {@code
   * 1e23} as {@code "9.999999999999999E22"} and {@code 2.82879384806159E17} as {@code
   * "2.82879384806159008E17"} (checked on 17.0.21).
   */
  @Test
  void theOverflowMessageUsesTheShortestDigitsOnEveryJdk() {
    assertThatThrownBy(() -> Carry.adjustedForward(100, 0.002, 2.82879384806159E17, 0, 1e23))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "rate - dividendYield is out of range: exp(-(rate - dividendYield) * (futureYears -"
                + " optionYears)) overflows a float (rate=0.002, dividendYield=1.0E23,"
                + " futureYears=2.82879384806159E17, optionYears=0.0)");
  }

  @Test
  void aNonFiniteInputGivesANonFiniteForwardNotAnError() {
    assertThat(Carry.adjustedForward(Double.NaN, 0.065, 0.2, 0.1, 0)).isNaN();
    assertThat(Carry.adjustedForward(1e308, -1, 2, 0, 0)).isInfinite();
  }

  private static Instant instant(String text) {
    return OffsetDateTime.parse(text).toInstant();
  }

  private static double number(@Nullable Object value) {
    return Double.parseDouble(((JsonNumber) value).text());
  }

  private static double value(java.math.@Nullable BigDecimal value) {
    return value == null ? 0.0 : value.doubleValue();
  }
}
