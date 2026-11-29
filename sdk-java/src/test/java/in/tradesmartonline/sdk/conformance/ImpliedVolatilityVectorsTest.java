package in.tradesmartonline.sdk.conformance;

import static in.tradesmartonline.sdk.conformance.GreeksVectors.optional;
import static in.tradesmartonline.sdk.conformance.GreeksVectors.required;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.greeks.Greeks;
import in.tradesmartonline.sdk.greeks.OptionPricing;
import java.util.Map;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code implied_volatility.json} (sdk-behaviour.md §10.6): {@code iv} within the file's {@code
 * abs}, and (README "Tolerances") re-pricing at the returned volatility gives the input price
 * within 1e-8. {@code volatility_used} is informational. A {@code black76} case without a {@code
 * dividend_yield} goes through the overload without {@code model} and {@code dividendYield}.
 */
class ImpliedVolatilityVectorsTest {

  private static final VectorFiles.VectorFile FILE = VectorFiles.load("implied_volatility.json");
  private static final GreeksVectors.Tol TOL = GreeksVectors.Tol.of(FILE);
  private static final double PRICE_TOLERANCE = 1e-8;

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
    if (expected.containsKey("error")) {
      assertThat(expected.get("error")).isEqualTo("ValueError");
      assertThatThrownBy(() -> run(input)).isInstanceOf(IllegalArgumentException.class);
      return;
    }
    assertThat(expected.keySet().stream().map(String::valueOf).toList()).containsExactly("iv");
    Double iv = run(input);
    GreeksVectors.assertClose("iv", iv, expected.get("iv"), TOL);
    if (iv != null) {
      Double repriced = reprice(input, iv).price();
      assertThat(repriced).isNotNull();
      assertThat(Math.abs(repriced - required(input, "option_price")))
          .as("re-pricing at the returned iv")
          .isLessThanOrEqualTo(PRICE_TOLERANCE);
    }
  }

  private static @Nullable Double run(Map<?, ?> input) {
    double optionPrice = required(input, "option_price");
    double underlying = required(input, "underlying");
    double strike = required(input, "strike");
    double years = required(input, "years");
    double rate = required(input, "rate");
    String optionType = (String) input.get("option_type");
    String model = (String) input.get("model");
    if ("black76".equals(model) && !input.containsKey("dividend_yield")) {
      return OptionPricing.impliedVolatility(
          optionPrice, underlying, strike, years, rate, optionType);
    }
    return OptionPricing.impliedVolatility(
        optionPrice,
        underlying,
        strike,
        years,
        rate,
        optionType,
        model,
        optional(input, "dividend_yield", OptionPricing.DEFAULT_DIVIDEND_YIELD));
  }

  private static Greeks reprice(Map<?, ?> input, double iv) {
    double underlying = required(input, "underlying");
    double strike = required(input, "strike");
    double years = required(input, "years");
    double rate = required(input, "rate");
    String optionType = (String) input.get("option_type");
    if ("bsm".equals(input.get("model"))) {
      return OptionPricing.blackScholes(
          underlying,
          strike,
          years,
          rate,
          iv,
          optionType,
          optional(input, "dividend_yield", OptionPricing.DEFAULT_DIVIDEND_YIELD));
    }
    return OptionPricing.black76(underlying, strike, years, rate, iv, optionType);
  }
}
