package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.options.ChainWindow;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code chain_window.json} (sdk-behaviour.md §9.9): {@code cases} through {@link
 * ChainWindow#selectWindow}, {@code recenter_cases} through {@link ChainWindow#recenterTarget};
 * strikes compared as decimal numbers ({@code compareTo}), so {@code 24000.00} equals {@code
 * 24000}. The file's cases carry their fields at the top level (no {@code input} / {@code
 * expected}), so it is read here with the SDK's JSON reader.
 */
class ChainWindowVectorsTest {

  private static final Map<?, ?> ROOT = root();

  static Stream<Arguments> cases() {
    return list("cases").stream().map(c -> Arguments.of(((Map<?, ?>) c).get("name"), c));
  }

  static Stream<Arguments> recenterCases() {
    return list("recenter_cases").stream().map(c -> Arguments.of(((Map<?, ?>) c).get("name"), c));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void window(String name, Map<?, ?> c) {
    VectorFiles.assertKeys(name, c, "name", "strikes", "centre", "count", "expect");
    int count = Integer.parseInt(((JsonNumber) c.get("count")).text());
    List<BigDecimal> actual =
        ChainWindow.selectWindow(decimals(c.get("strikes")), decimal(c.get("centre")), count);
    assertSameNumbers(actual, decimals(c.get("expect")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("recenterCases")
  void recenter(String name, Map<?, ?> c) {
    VectorFiles.assertKeys(
        name, c, "name", "strikes", "centre", "underlying", "expect_recenter", "expect_centre");
    @Nullable BigDecimal target =
        ChainWindow.recenterTarget(
            decimals(c.get("strikes")), decimal(c.get("centre")), decimal(c.get("underlying")));
    assertThat(target != null).as("recentre").isEqualTo(c.get("expect_recenter"));
    Object want = c.get("expect_centre");
    if (want == null) {
      assertThat(target).isNull();
    } else {
      assertThat(target).isNotNull();
      assertThat(target.compareTo(decimal(want))).as("%s vs %s", target, want).isZero();
    }
  }

  private static void assertSameNumbers(List<BigDecimal> actual, List<BigDecimal> expected) {
    assertThat(actual).as("window %s vs %s", actual, expected).hasSameSizeAs(expected);
    for (int i = 0; i < expected.size(); i++) {
      assertThat(actual.get(i).compareTo(expected.get(i)))
          .as("window %s vs %s", actual, expected)
          .isZero();
    }
  }

  private static List<BigDecimal> decimals(@Nullable Object values) {
    return ((List<?>) values).stream().map(ChainWindowVectorsTest::decimal).toList();
  }

  private static BigDecimal decimal(@Nullable Object value) {
    return new BigDecimal((String) value);
  }

  private static List<?> list(String key) {
    return (List<?>) ROOT.get(key);
  }

  private static Map<?, ?> root() {
    Path file = Path.of("..", "specifications", "conformance", "chain_window.json");
    try {
      return (Map<?, ?>) JsonReader.parse(Files.readString(file, StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read conformance vector file chain_window.json", e);
    }
  }
}
