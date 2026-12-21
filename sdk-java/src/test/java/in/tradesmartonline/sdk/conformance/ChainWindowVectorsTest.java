package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.impl.instruments.RowCache;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.options.ChainContract;
import in.tradesmartonline.sdk.impl.options.ChainWindow;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code chain_window.json} (sdk-behaviour.md §9.9): {@code cases} through {@link
 * ChainWindow#selectWindow}, {@code recenter_cases} through {@link ChainWindow#recenterTarget},
 * {@code name_cases} through {@link ChainWindow#commonName} and {@code symbol_cases} through {@link
 * ChainWindow#seriesContracts}; strikes compared as decimal numbers ({@code compareTo}), so {@code
 * 24000.00} equals {@code 24000}. The file's cases carry their fields at the top level (no {@code
 * input} / {@code expected}), so it is read here with the SDK's JSON reader.
 */
class ChainWindowVectorsTest {

  private static final Map<?, ?> ROOT = root();

  @TempDir Path dir;

  static Stream<Arguments> cases() {
    return list("cases").stream().map(c -> Arguments.of(((Map<?, ?>) c).get("name"), c));
  }

  static Stream<Arguments> recenterCases() {
    return list("recenter_cases").stream().map(c -> Arguments.of(((Map<?, ?>) c).get("name"), c));
  }

  static Stream<Arguments> nameCases() {
    return list("name_cases").stream().map(c -> Arguments.of(((Map<?, ?>) c).get("name"), c));
  }

  static Stream<Arguments> symbolCases() {
    return list("symbol_cases").stream().map(c -> Arguments.of(((Map<?, ?>) c).get("name"), c));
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

  @ParameterizedTest(name = "{0}")
  @MethodSource("nameCases")
  void commonName(String name, Map<?, ?> c) {
    VectorFiles.assertKeys(name, c, "name", "row", "expect");
    assertThat(ChainWindow.commonName(row(c.get("row")))).isEqualTo(c.get("expect"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("symbolCases")
  void symbol(String name, Map<?, ?> c) throws IOException {
    VectorFiles.assertKeys(
        name,
        c,
        "name",
        "exchange",
        "symbol",
        "expiry",
        "now",
        "rows",
        "expect_tokens",
        "expect_error");
    String exchange = (String) c.get("exchange");
    RowCache.Index index = index(exchange, (List<?>) c.get("rows"));
    String symbol = (String) c.get("symbol");
    Object day = c.get("expiry");
    @Nullable LocalDate expiry = day == null ? null : LocalDate.parse((String) day);
    Instant now = OffsetDateTime.parse((String) c.get("now")).toInstant();
    Object error = c.get("expect_error");
    if (error == null) {
      assertThat(ChainWindow.seriesContracts(index, exchange, symbol, expiry, now).contracts())
          .extracting(ChainContract::token)
          .isEqualTo(c.get("expect_tokens"));
    } else {
      assertThatThrownBy(() -> ChainWindow.seriesContracts(index, exchange, symbol, expiry, now))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage((String) error);
    }
  }

  /** The index of {@code rows}, read from a script-master file as the SDK reads one. */
  private RowCache.Index index(String exchange, List<?> rows) throws IOException {
    Set<String> header = new LinkedHashSet<>();
    rows.forEach(r -> header.addAll(row(r).keySet()));
    StringBuilder text = new StringBuilder(String.join(",", header)).append('\n');
    for (Object r : rows) {
      Map<String, String> cells = row(r);
      text.append(String.join(",", header.stream().map(k -> cells.getOrDefault(k, "")).toList()))
          .append('\n');
    }
    Path file = dir.resolve(exchange + "_symbols.txt");
    Files.writeString(file, text, StandardCharsets.UTF_8);
    return new RowCache().get(exchange, file);
  }

  private static Map<String, String> row(@Nullable Object value) {
    Map<String, String> out = new LinkedHashMap<>();
    ((Map<?, ?>) value).forEach((k, v) -> out.put((String) k, (String) v));
    return out;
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
