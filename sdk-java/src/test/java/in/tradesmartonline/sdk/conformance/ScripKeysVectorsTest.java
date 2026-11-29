package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.impl.stream.ScripKeys;
import in.tradesmartonline.sdk.stream.ScripKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code scrip_keys.json}: stream subscription keys (sdk-behaviour.md §9.2, §2.6) through {@link
 * ScripKeys#parse}.
 *
 * <p>Java spells the vectors' {@code [exchange, token]} pairs as {@link ScripKey} values (design
 * §7.10). A pair of two strings becomes {@code new ScripKey(exchange, token)}, built inside the
 * call under test so that a refusal of the constructor counts; any other pair (such as {@code
 * ["NSE", 22]}, a number token) cannot be a {@code ScripKey} and is passed as the raw list, which
 * is not an accepted instrument form and so is refused the same way.
 */
class ScripKeysVectorsTest {

  static Stream<Arguments> cases() {
    return VectorFiles.load("scrip_keys.json").cases().stream().map(c -> Arguments.of(c.name(), c));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    Object instruments = input.get("instruments");
    if (expected.containsKey("error")) {
      assertThat(expected.get("error")).isEqualTo("RequestValidationError");
      assertThatThrownBy(() -> ScripKeys.parse(javaForm(instruments)))
          .isInstanceOf(RequestValidationException.class)
          // The contract's text (§2.6): the item's index, then the reason in parentheses.
          .hasMessageMatching(
              "Invalid request parameters: instruments\\.\\d+ \\((unknown exchange"
                  + "|expected EXCH\\|TOKEN|invalid token"
                  + "|expected 'EXCH\\|TOKEN' or \\(exchange, token\\))\\)");
      return;
    }
    List<ScripKey> keys = ScripKeys.parse(javaForm(instruments));
    assertThat(keys).map(ScripKey::toString).isEqualTo(expected.get("keys"));
    assertThat(keys).isUnmodifiable();
  }

  /** The vector's instruments in the Java argument form (see the class description). */
  private static @Nullable Object javaForm(@Nullable Object instruments) {
    if (!(instruments instanceof List<?> items)) {
      return instruments;
    }
    List<Object> out = new ArrayList<>();
    for (Object item : items) {
      if (item instanceof List<?> pair
          && pair.size() == 2
          && pair.get(0) instanceof String exchange
          && pair.get(1) instanceof String token) {
        out.add(new ScripKey(exchange, token));
      } else {
        out.add(item);
      }
    }
    return out;
  }
}
