package in.tradesmartonline.sdk.conformance;

import static in.tradesmartonline.sdk.conformance.GreeksVectors.required;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.greeks.Greeks;
import in.tradesmartonline.sdk.greeks.OptionPricing;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code greeks_prices.json} (sdk-behaviour.md §10.1): Black-76 and Black-Scholes-Merton price and
 * Greeks at a given volatility. {@code underlying} is {@code forward} for {@code black76} and
 * {@code spot} for {@code bsm}; an absent {@code dividend_yield} is the default, so those cases go
 * through the overload without it.
 */
class GreeksPricesVectorsTest {

  private static final VectorFiles.VectorFile FILE = VectorFiles.load("greeks_prices.json");
  private static final GreeksVectors.Tol TOL = GreeksVectors.Tol.of(FILE);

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
    } else {
      GreeksVectors.assertGreeks(run(input), expected, TOL);
    }
  }

  private static Greeks run(Map<?, ?> input) {
    double underlying = required(input, "underlying");
    double strike = required(input, "strike");
    double years = required(input, "years");
    double rate = required(input, "rate");
    double volatility = required(input, "volatility");
    String optionType = (String) input.get("option_type");
    return switch ((String) input.get("model")) {
      case "black76" ->
          OptionPricing.black76(underlying, strike, years, rate, volatility, optionType);
      case "bsm" ->
          input.containsKey("dividend_yield")
              ? OptionPricing.blackScholes(
                  underlying,
                  strike,
                  years,
                  rate,
                  volatility,
                  optionType,
                  required(input, "dividend_yield"))
              : OptionPricing.blackScholes(underlying, strike, years, rate, volatility, optionType);
      default -> throw new AssertionError("unknown model " + input.get("model"));
    };
  }
}
