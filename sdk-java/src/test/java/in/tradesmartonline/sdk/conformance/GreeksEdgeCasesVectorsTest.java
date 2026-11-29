package in.tradesmartonline.sdk.conformance;

import static in.tradesmartonline.sdk.conformance.GreeksVectors.number;
import static in.tradesmartonline.sdk.conformance.GreeksVectors.optional;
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
 * {@code greeks_edge_cases.json} (sdk-behaviour.md §10.5): the {@code greeksFromPrice} status rules
 * and absurd inputs; every value is finite or {@code null}. A {@code null} {@code option_price} or
 * {@code underlying} is a {@code null} argument. A {@code black76} case with no dividend yield and
 * no tick size goes through the overload without them.
 */
class GreeksEdgeCasesVectorsTest {

  private static final VectorFiles.VectorFile FILE = VectorFiles.load("greeks_edge_cases.json");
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
    Double optionPrice = number(input.get("option_price"));
    Double underlying = number(input.get("underlying"));
    double strike = required(input, "strike");
    double years = required(input, "years");
    double rate = required(input, "rate");
    String optionType = (String) input.get("option_type");
    String model = (String) input.get("model");
    double dividendYield = optional(input, "dividend_yield", OptionPricing.DEFAULT_DIVIDEND_YIELD);
    double tickSize = optional(input, "tick_size", 0.0);
    if ("black76".equals(model) && dividendYield == 0.0 && tickSize == 0.0) {
      return OptionPricing.greeksFromPrice(
          optionPrice, underlying, strike, years, rate, optionType);
    }
    return OptionPricing.greeksFromPrice(
        optionPrice, underlying, strike, years, rate, optionType, model, dividendYield, tickSize);
  }
}
