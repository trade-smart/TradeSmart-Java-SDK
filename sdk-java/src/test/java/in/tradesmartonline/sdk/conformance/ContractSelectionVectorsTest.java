package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.impl.instruments.RowCache;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.options.OptionContract;
import in.tradesmartonline.sdk.impl.options.OptionContracts;
import in.tradesmartonline.sdk.impl.options.UnderlyingFuture;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code contract_selection.json} (sdk-behaviour.md §10.4), exact: strike and tick size compared as
 * the text of the {@code BigDecimal} (trailing zeros kept), dates as {@code YYYY-MM-DD}.
 */
class ContractSelectionVectorsTest {

  static Stream<Arguments> cases() {
    return VectorFiles.load("contract_selection.json").cases().stream()
        .map(c -> Arguments.of(c.name(), c));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    List<Map<String, String>> rows = rows(input.get("rows"));
    boolean error = "ValueError".equals(expected.get("error"));
    if (error) {
      VectorFiles.assertKeys("expected", expected, "error");
    }
    switch ((String) input.get("function")) {
      case "find_option" -> {
        String wanted = (String) input.get("tradingsymbol");
        if (error) {
          assertThatThrownBy(() -> OptionContracts.findOption(rows, wanted))
              .isInstanceOf(IllegalArgumentException.class);
        } else {
          VectorFiles.assertKeys(
              "expected",
              expected,
              "exchange",
              "expiry",
              "lot_size",
              "option_type",
              "strike",
              "symbol",
              "tick_size",
              "token",
              "tradingsymbol");
          assertOption(OptionContracts.findOption(rows, wanted), expected);
        }
      }
      case "select_future" -> {
        OptionContract option = option((Map<?, ?>) input.get("option"));
        if (error) {
          assertThatThrownBy(() -> OptionContracts.selectFuture(rows, option))
              .isInstanceOf(IllegalArgumentException.class);
        } else {
          VectorFiles.assertKeys(
              "expected", expected, "expiry", "same_expiry", "token", "tradingsymbol");
          assertFuture(OptionContracts.selectFuture(rows, option), expected);
        }
      }
      default -> throw new AssertionError("unknown function in " + name);
    }
  }

  @Test
  void futureSymbolsAddTheFutFallbackOnlyForAnOptStem() {
    assertThat(OptionContracts.futureSymbols(" bsxopt ")).containsExactly("BSXOPT", "BSXFUT");
    assertThat(OptionContracts.futureSymbols("NIFTY")).containsExactly("NIFTY");
    assertThat(OptionContracts.futureSymbols("OPT")).containsExactly("OPT");
  }

  @Test
  void theFallbackErrorNamesBothSymbolsTried() {
    OptionContract option =
        new OptionContract(
            "BFO",
            "X",
            "t",
            "BSXOPT",
            LocalDate.of(2026, 11, 19),
            "CE",
            BigDecimal.ONE,
            null,
            null);
    assertThatThrownBy(() -> OptionContracts.selectFuture(List.of(), option))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("BSXOPT")
        .hasMessageContaining("BSXFUT");
  }

  @Test
  void findOptionMessagesNameNoTradingsymbol() {
    Map<String, String> row = new LinkedHashMap<>();
    row.put("TradingSymbol", "SECRETSYM26NOV");
    row.put("Instrument", "OPTIDX");
    row.put("Symbol", "");
    assertThatThrownBy(() -> OptionContracts.findOption(List.of(row), "SECRETSYM26NOV"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageNotContaining("SECRETSYM");
    assertThatThrownBy(() -> OptionContracts.findOption(List.of(), "SECRETSYM26NOV"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageNotContaining("SECRETSYM");
  }

  @Test
  void anIntegerOverflowingLotSizeIsMalformed() {
    Map<String, String> row = new LinkedHashMap<>();
    row.put("TradingSymbol", "A");
    row.put("Instrument", "OPTSTK");
    row.put("Symbol", "A");
    row.put("OptionType", "CE");
    row.put("Expiry", "26-Nov-2026");
    row.put("StrikePrice", "10");
    row.put("LotSize", "1e30");
    assertThatThrownBy(() -> OptionContracts.findOption(List.of(row), "A"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  /** Python's {@code strptime} has no year 0 ({@code date.min} is year 1). */
  @Test
  void anExpiryInYearZeroIsMalformed() {
    Map<String, String> row = new LinkedHashMap<>();
    row.put("TradingSymbol", "A");
    row.put("Instrument", "OPTSTK");
    row.put("Symbol", "A");
    row.put("OptionType", "CE");
    row.put("Expiry", "26-Nov-0000");
    row.put("StrikePrice", "10");
    assertThatThrownBy(() -> OptionContracts.findOption(List.of(row), "A"))
        .isInstanceOf(IllegalArgumentException.class);
    row.put("Expiry", "26-Nov-0001");
    assertThat(OptionContracts.findOption(List.of(row), "A").expiry())
        .isEqualTo(LocalDate.of(1, 11, 26));
  }

  @Test
  void futureRowsOfAnIndexTakeTheOwnSymbolThenTheFallback() {
    Map<String, String> own = future("BSXOPT", "own");
    Map<String, String> fallback = future("BSXFUT", "fallback");
    RowCache.Index index =
        new RowCache.Index(
            List.of(own, fallback),
            Map.of(),
            Map.of(
                RowCache.FutureKey.of("BSXFUT", "BFO"), List.of(fallback),
                RowCache.FutureKey.of("BSXOPT", "BFO"), List.of(own)),
            Map.of(),
            Map.of());
    OptionContract option =
        new OptionContract(
            "bfo",
            "X",
            "t",
            "bsxopt",
            LocalDate.of(2026, 11, 19),
            "CE",
            BigDecimal.ONE,
            null,
            null);
    assertThat(OptionContracts.futureRows(index, option)).containsExactly(own, fallback);
  }

  private static Map<String, String> future(String symbol, String tradingsymbol) {
    Map<String, String> row = new LinkedHashMap<>();
    row.put("Exchange", "BFO");
    row.put("Instrument", "FUTIDX");
    row.put("Symbol", symbol);
    row.put("Expiry", "26-NOV-2026");
    row.put("TradingSymbol", tradingsymbol);
    return row;
  }

  private static void assertOption(OptionContract got, Map<?, ?> expected) {
    assertThat(got.exchange()).isEqualTo(expected.get("exchange"));
    assertThat(got.tradingsymbol()).isEqualTo(expected.get("tradingsymbol"));
    assertThat(got.token()).isEqualTo(expected.get("token"));
    assertThat(got.symbol()).isEqualTo(expected.get("symbol"));
    assertThat(got.expiry().toString()).isEqualTo(expected.get("expiry"));
    assertThat(got.optionType()).isEqualTo(expected.get("option_type"));
    assertThat(got.strike().toPlainString()).isEqualTo(expected.get("strike"));
    assertThat(text(got.tickSize())).isEqualTo(expected.get("tick_size"));
    Object lot = expected.get("lot_size");
    assertThat(got.lotSize())
        .isEqualTo(lot == null ? null : Integer.valueOf(((JsonNumber) lot).text()));
  }

  private static void assertFuture(UnderlyingFuture got, Map<?, ?> expected) {
    assertThat(got.tradingsymbol()).isEqualTo(expected.get("tradingsymbol"));
    assertThat(got.token()).isEqualTo(expected.get("token"));
    assertThat(got.expiry().toString()).isEqualTo(expected.get("expiry"));
    assertThat(got.sameExpiry()).isEqualTo(expected.get("same_expiry"));
  }

  private static @Nullable String text(@Nullable BigDecimal value) {
    return value == null ? null : value.toPlainString();
  }

  /** The case's option: only the fields {@code select_future} reads are in the vector. */
  private static OptionContract option(Map<?, ?> o) {
    return new OptionContract(
        (String) o.get("exchange"),
        (String) o.get("tradingsymbol"),
        "",
        (String) o.get("symbol"),
        LocalDate.parse((String) o.get("expiry")),
        "CE",
        BigDecimal.ZERO,
        null,
        null);
  }

  private static List<Map<String, String>> rows(@Nullable Object value) {
    List<Map<String, String>> rows = new ArrayList<>();
    for (Object item : (List<?>) value) {
      Map<String, String> row = new LinkedHashMap<>();
      ((Map<?, ?>) item).forEach((k, v) -> row.put((String) k, (String) v));
      rows.add(row);
    }
    return rows;
  }
}
