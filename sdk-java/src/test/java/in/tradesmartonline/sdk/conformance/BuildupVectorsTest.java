package in.tradesmartonline.sdk.conformance;

import static in.tradesmartonline.sdk.conformance.AnalyticsVectors.assertDecimal;
import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.analytics.Analytics;
import in.tradesmartonline.sdk.analytics.BuildupReading;
import in.tradesmartonline.sdk.enums.Buildup;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code buildup.json} (sdk-behaviour.md §11.3), exact as decimals ({@code decimal_abs} 0, {@code
 * compareTo}). {@code classify_buildup} runs twice: {@code [double]} with the inputs as {@code
 * Double} (the strings {@code NaN}, {@code Infinity}, {@code -Infinity} are the non-finite doubles)
 * and {@code [decimal]} with them as {@code BigDecimal} (only where both are finite: a {@code
 * BigDecimal} cannot be non-finite). {@code buildup_from_snapshot} gets the snapshot as a map; its
 * JSON numbers become {@code BigDecimal} values (a caller may pass any {@code Number}).
 */
class BuildupVectorsTest {

  static Stream<Arguments> cases() {
    List<Arguments> out = new ArrayList<>();
    for (VectorFiles.VectorCase c : VectorFiles.load("buildup.json").cases()) {
      Map<?, ?> input = (Map<?, ?>) c.input();
      if ("classify_buildup".equals(input.get("function"))) {
        out.add(Arguments.of(c.name() + " [double]", c, "double"));
        if (!(input.get("price_change") instanceof String)
            && !(input.get("oi_change") instanceof String)) {
          out.add(Arguments.of(c.name() + " [decimal]", c, "decimal"));
        }
      } else {
        out.add(Arguments.of(c.name(), c, "snapshot"));
      }
    }
    return out.stream();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c, String variant) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    Buildup state = Buildup.of((String) expected.get("state"));
    switch (variant) {
      case "double" -> {
        VectorFiles.assertKeys("expected", expected, "state");
        assertThat(
                Analytics.classifyBuildup(
                    asDouble(input.get("price_change")), asDouble(input.get("oi_change"))))
            .isEqualTo(state);
      }
      case "decimal" -> {
        VectorFiles.assertKeys("expected", expected, "state");
        assertThat(
                Analytics.classifyBuildup(
                    asDecimal(input.get("price_change")), asDecimal(input.get("oi_change"))))
            .isEqualTo(state);
      }
      default -> {
        VectorFiles.assertKeys("expected", expected, "basis", "oi_change", "price_change", "state");
        Map<String, Object> snapshot = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : ((Map<?, ?>) input.get("snapshot")).entrySet()) {
          Object value = e.getValue();
          snapshot.put(
              (String) e.getKey(),
              value instanceof JsonNumber n ? new BigDecimal(n.text()) : value);
        }
        BuildupReading reading = Analytics.buildupFromSnapshot(snapshot);
        assertThat(reading.state()).isEqualTo(state);
        assertDecimal("price_change", reading.priceChange(), expected.get("price_change"));
        assertDecimal("oi_change", reading.oiChange(), expected.get("oi_change"));
        assertThat(reading.basis()).isEqualTo(expected.get("basis"));
      }
    }
  }

  private static @Nullable Double asDouble(@Nullable Object value) {
    if (value == null) {
      return null;
    }
    return Double.parseDouble(value instanceof JsonNumber n ? n.text() : (String) value);
  }

  private static @Nullable BigDecimal asDecimal(@Nullable Object value) {
    return value == null ? null : new BigDecimal(((JsonNumber) value).text());
  }
}
