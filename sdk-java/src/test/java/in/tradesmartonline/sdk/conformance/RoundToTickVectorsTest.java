package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.Prices;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import java.math.BigDecimal;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code round_to_tick.json} (§2.7). String inputs go through the {@code String} overload; JSON
 * numbers are what a Java caller writes as a {@code double} literal, so they go through the {@code
 * double} overload. The result is compared as text ({@code toPlainString}).
 */
class RoundToTickVectorsTest {

  static Stream<Arguments> cases() {
    return VectorFiles.load("round_to_tick.json").cases().stream()
        .map(c -> Arguments.of(c.name(), c));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    Object price = input.get("price");
    Object tick = input.get("tick_size");

    if ("ValueError".equals(expected.get("error"))) {
      assertThatThrownBy(() -> round(price, tick)).isInstanceOf(IllegalArgumentException.class);
    } else {
      assertThat(round(price, tick).toPlainString()).isEqualTo(expected.get("result"));
    }
  }

  @Test
  void theBigDecimalOverloadRoundsHalfAwayFromZeroWithTheTickPlaces() {
    assertThat(Prices.roundToTick(new BigDecimal("-100.075"), new BigDecimal("0.05")))
        .hasToString("-100.10");
    assertThat(Prices.roundToTick(new BigDecimal("1234"), new BigDecimal("50")))
        .hasToString("1250");
    assertThat(Prices.roundToTick(new BigDecimal("100.04"), new BigDecimal("0.100")))
        .hasToString("100.0");
  }

  @Test
  void aDoubleIsReadThroughItsShortestTextNotItsBinaryExpansion() {
    assertThat(Prices.roundToTick(1584.45 * 1.001, 0.05)).hasToString("1586.05");
    assertThat(Prices.roundToTick(0.1 + 0.2, 0.05)).hasToString("0.30");
  }

  @Test
  void badInputsAreRefusedWithoutTheValueInTheMessage() {
    assertThatThrownBy(() -> Prices.roundToTick(new BigDecimal("100"), BigDecimal.ZERO))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> Prices.roundToTick(Double.NaN, 0.05))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> Prices.roundToTick(100.0, Double.POSITIVE_INFINITY))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> Prices.roundToTick("hunter2.5x", "0.05"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageNotContaining("hunter");
    assertThatThrownBy(() -> Prices.roundToTick("100", "-7.77"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageNotContaining("7.77");
  }

  private static BigDecimal round(Object price, Object tick) {
    if (price instanceof JsonNumber p && tick instanceof JsonNumber t) {
      return Prices.roundToTick(Double.parseDouble(p.text()), Double.parseDouble(t.text()));
    }
    return Prices.roundToTick((String) price, (String) tick);
  }
}
