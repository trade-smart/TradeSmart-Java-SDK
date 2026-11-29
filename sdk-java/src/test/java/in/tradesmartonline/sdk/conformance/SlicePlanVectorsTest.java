package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.slicing.SlicePlanner;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code slice_plan.json} (sdk-behaviour.md §5.7): the slices {@link SlicePlanner#plan} makes, or
 * the refusal ({@code ValueError} is Java's {@link IllegalArgumentException}) before anything is
 * sent. The planner takes {@code long} quantities: a fractional or boolean argument cannot be
 * written in Java and goes through {@link Skips}. The exchange does not change the sizing (§5.7:
 * the rule is the same on every exchange, MCX included), so the planner does not take it.
 */
class SlicePlanVectorsTest {

  private static final String FILE = "slice_plan.json";

  static Stream<Arguments> cases() {
    return VectorFiles.load(FILE).cases().stream().map(c -> Arguments.of(c.name(), c));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    assertThat(input).isNotNull();
    Long quantity = whole(input.get("quantity"));
    Long lotSize = whole(input.get("lot_size"));
    Long maxSlices = whole(input.get("max_slices"));
    Object maxSliceRaw = input.get("max_slice_quantity");
    Object freezeRaw = input.get("freeze_quantity");
    Long maxSliceQuantity = maxSliceRaw == null ? null : whole(maxSliceRaw);
    Long freeze = freezeRaw == null ? null : whole(freezeRaw);
    if (quantity == null
        || lotSize == null
        || maxSlices == null
        || (maxSliceRaw != null && maxSliceQuantity == null)
        || (freezeRaw != null && freeze == null)) {
      Skips.skip(FILE, name);
      return;
    }
    int slices = Math.toIntExact(maxSlices);
    if (c.expected() instanceof Map<?, ?> error) {
      assertThat(error.get("error")).isEqualTo("ValueError");
      assertThatThrownBy(
              () -> SlicePlanner.plan(quantity, lotSize, freeze, maxSliceQuantity, slices))
          .isInstanceOf(IllegalArgumentException.class);
      return;
    }
    List<Long> expected = new ArrayList<>();
    for (Object item : (List<?>) c.expected()) {
      expected.add(whole(item));
    }
    assertThat(SlicePlanner.plan(quantity, lotSize, freeze, maxSliceQuantity, slices))
        .isEqualTo(expected);
  }

  /**
   * A JSON integer as a {@code long}; {@code null} for anything Java's {@code long} cannot take.
   */
  private static @Nullable Long whole(@Nullable Object value) {
    if (!(value instanceof JsonNumber n)) {
      return null; // a boolean
    }
    BigDecimal number = new BigDecimal(n.text());
    try {
      return number.longValueExact();
    } catch (ArithmeticException fraction) {
      return null; // 1.5
    }
  }
}
