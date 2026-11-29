package in.tradesmartonline.sdk.impl.options;

import in.tradesmartonline.sdk.impl.instruments.RowCache;
import in.tradesmartonline.sdk.impl.types.Decimals;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Option contract and underlying-future selection from script-master rows (sdk-behaviour.md §10.4;
 * Python {@code _option_contracts.py}): pure functions, no I/O. A refusal is {@link
 * IllegalArgumentException} (Python's {@code ValueError}); a message names no trading symbol, price
 * or token, only the underlying {@code Symbol}s a future was looked up by. Not API.
 */
public final class OptionContracts {

  /** Strike column names, in order: NFO and MCX write {@code StrikePrice}, BFO {@code Strike}. */
  private static final List<String> STRIKE_COLUMNS = List.of("StrikePrice", "Strike");

  private static final List<String> MONTHS =
      List.of("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec");

  /** A script-master expiry such as {@code 26-NOV-2026} (Python {@code %d-%b-%Y}, any case). */
  private static final Pattern SCRIPT_DATE =
      Pattern.compile("([0-9]{1,2})-([A-Za-z]{3})-([0-9]{4})");

  private OptionContracts() {}

  /**
   * The option row for {@code tradingsymbol}: the first row whose {@code TradingSymbol} equals it
   * (trimmed, any case) and whose {@code Instrument} starts with {@code OPT}.
   *
   * @param rows the script-master rows, in file order
   * @param tradingsymbol the option's trading symbol
   * @return the contract
   * @throws IllegalArgumentException when the symbol is blank, no row matches, or the matching row
   *     is malformed (blank {@code Symbol}, {@code OptionType} not CE/PE, missing or unparseable
   *     {@code Expiry} or strike, a bad {@code LotSize})
   */
  public static OptionContract findOption(List<Map<String, String>> rows, String tradingsymbol) {
    String wanted = upper(tradingsymbol);
    if (wanted.isEmpty()) {
      throw new IllegalArgumentException("tradingsymbol is required");
    }
    for (Map<String, String> row : rows) {
      if (!upper(cell(row, "TradingSymbol")).equals(wanted)) {
        continue;
      }
      if (!cell(row, "Instrument").toUpperCase(Locale.ROOT).startsWith("OPT")) {
        continue;
      }
      return parseOption(row);
    }
    throw new IllegalArgumentException("option contract not found in the script master");
  }

  private static OptionContract parseOption(Map<String, String> row) {
    String symbol = Whitespace.strip(cell(row, "Symbol"));
    if (symbol.isEmpty()) {
      throw malformed("missing Symbol");
    }
    if (!row.containsKey("OptionType")) {
      throw malformed("missing OptionType");
    }
    String optionType = upper(cell(row, "OptionType"));
    if (!optionType.equals("CE") && !optionType.equals("PE")) {
      throw malformed("OptionType is not CE or PE");
    }
    if (!row.containsKey("Expiry")) {
      throw malformed("missing Expiry");
    }
    LocalDate expiry = parseExpiry(cell(row, "Expiry"));
    if (expiry == null) {
      throw malformed("unparseable Expiry");
    }
    String column = strikeColumn(row);
    if (column == null) {
      throw malformed("missing StrikePrice (or Strike)");
    }
    BigDecimal strike = decimal(cell(row, column));
    if (strike == null) {
      throw malformed("invalid " + column);
    }
    Integer lotSize;
    try {
      lotSize = lotSize(cell(row, "LotSize"));
    } catch (NumberFormatException | ArithmeticException e) {
      throw malformed("invalid LotSize");
    }
    return new OptionContract(
        upper(cell(row, "Exchange")),
        Whitespace.strip(cell(row, "TradingSymbol")),
        Whitespace.strip(cell(row, "Token")),
        symbol,
        expiry,
        optionType,
        strike,
        decimal(cell(row, "TickSize")),
        lotSize);
  }

  /**
   * The {@code Symbol}s to look the underlying future up by, in order: the option's own (trimmed,
   * upper-cased), then, when it ends in {@code OPT} after a non-empty stem, the stem plus {@code
   * FUT} (BFO files {@code BSXOPT} options under {@code BSXFUT}).
   *
   * @param symbol the option's {@code Symbol}
   * @return one or two symbols
   */
  public static List<String> futureSymbols(String symbol) {
    String own = upper(symbol);
    if (own.length() > 3 && own.endsWith("OPT")) {
      return List.of(own, own.substring(0, own.length() - 3) + "FUT");
    }
    return List.of(own);
  }

  /**
   * The future rows of an index for {@code option}: those of each of {@link #futureSymbols} on the
   * option's exchange, own symbol first, each in file order. {@link #selectFuture} on them gives
   * what it gives on every row.
   *
   * @param index the script master's index
   * @param option the option
   * @return the rows
   */
  public static List<Map<String, String>> futureRows(RowCache.Index index, OptionContract option) {
    List<Map<String, String>> rows = new ArrayList<>();
    for (String symbol : futureSymbols(option.symbol())) {
      rows.addAll(index.futureRows(symbol, option.exchange()));
    }
    return rows;
  }

  /**
   * The underlying future of {@code option}: the same expiry, else the nearest later, else the
   * nearest earlier; ties go to the first row in file order. Usable rows have an {@code Instrument}
   * starting {@code FUT}, the option's {@code Symbol} and {@code Exchange} (trimmed, any case), a
   * non-blank {@code TradingSymbol} and a parseable {@code Expiry}. Only when no row of the
   * option's own {@code Symbol} is usable are the rows of the {@code OPT}→{@code FUT} fallback
   * ({@link #futureSymbols}) used.
   *
   * @param rows the script-master rows, in file order
   * @param option the option
   * @return the future
   * @throws IllegalArgumentException when the option's {@code Symbol} is blank or no usable future
   *     exists (the message names the symbols tried)
   */
  public static UnderlyingFuture selectFuture(
      List<Map<String, String>> rows, OptionContract option) {
    List<String> symbols = futureSymbols(option.symbol());
    if (symbols.get(0).isEmpty()) {
      throw new IllegalArgumentException("the option has a blank Symbol; cannot find its future");
    }
    String exchange = upper(option.exchange());
    List<DatedRow> futures = List.of();
    for (String symbol : symbols) {
      futures = usableFutures(rows, symbol, exchange);
      if (!futures.isEmpty()) {
        break;
      }
    }
    if (futures.isEmpty()) {
      String tried = symbols.size() == 1 ? "" : " (tried " + String.join(", ", symbols) + ")";
      throw new IllegalArgumentException(
          "no underlying future found for symbol " + symbols.get(0) + tried);
    }
    LocalDate wanted = option.expiry();
    DatedRow same = null;
    DatedRow later = null;
    DatedRow earlier = null;
    for (DatedRow f : futures) { // strict comparisons keep the first of tied rows
      if (f.expiry().equals(wanted)) {
        if (same == null) {
          same = f;
        }
      } else if (f.expiry().isAfter(wanted)) {
        if (later == null || f.expiry().isBefore(later.expiry())) {
          later = f;
        }
      } else if (earlier == null || f.expiry().isAfter(earlier.expiry())) {
        earlier = f;
      }
    }
    DatedRow chosen = same != null ? same : later != null ? later : earlier;
    if (chosen == null) {
      throw new IllegalStateException("unreachable: futures is not empty");
    }
    return new UnderlyingFuture(
        Whitespace.strip(cell(chosen.row(), "TradingSymbol")),
        Whitespace.strip(cell(chosen.row(), "Token")),
        chosen.expiry(),
        chosen.expiry().equals(wanted));
  }

  private record DatedRow(LocalDate expiry, Map<String, String> row) {}

  private static List<DatedRow> usableFutures(
      List<Map<String, String>> rows, String symbol, String exchange) {
    List<DatedRow> out = new ArrayList<>();
    for (Map<String, String> row : rows) {
      if (!upper(cell(row, "Symbol")).equals(symbol)) {
        continue;
      }
      if (!cell(row, "Instrument").toUpperCase(Locale.ROOT).startsWith("FUT")) {
        continue;
      }
      if (!upper(cell(row, "Exchange")).equals(exchange)) {
        continue;
      }
      if (Whitespace.isBlank(cell(row, "TradingSymbol"))) {
        continue;
      }
      LocalDate expiry = parseExpiry(cell(row, "Expiry"));
      if (expiry != null) {
        out.add(new DatedRow(expiry, row));
      }
    }
    return out;
  }

  /**
   * The strike column of a row: {@code StrikePrice} (NFO, MCX) when present, else {@code Strike}
   * (BFO), else {@code null}.
   */
  static @Nullable String strikeColumn(Map<String, String> row) {
    for (String name : STRIKE_COLUMNS) {
      if (row.containsKey(name)) {
        return name;
      }
    }
    return null;
  }

  /** A script-master expiry ({@code dd-MMM-yyyy}, any case, trimmed), or {@code null}. */
  static @Nullable LocalDate parseExpiry(String value) {
    Matcher m = SCRIPT_DATE.matcher(Whitespace.strip(value));
    if (!m.matches()) {
      return null;
    }
    int month = MONTHS.indexOf(m.group(2).toLowerCase(Locale.ROOT));
    if (month < 0) {
      return null;
    }
    int year = Integer.parseInt(m.group(3));
    if (year < 1) { // Python's dates start at year 1
      return null;
    }
    try {
      return LocalDate.of(year, month + 1, Integer.parseInt(m.group(1)));
    } catch (DateTimeException e) {
      return null;
    }
  }

  /** Decimal text (the contract's grammar), or {@code null} when blank or not a decimal. */
  static @Nullable BigDecimal decimal(String text) {
    if (Whitespace.isBlank(text)) {
      return null;
    }
    try {
      return Decimals.parse(text);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /**
   * A lot size: blank is {@code null}; a fraction truncates toward zero.
   *
   * @throws NumberFormatException when not a decimal
   * @throws ArithmeticException when it does not fit an {@code int}
   */
  private static @Nullable Integer lotSize(String text) {
    if (Whitespace.isBlank(text)) {
      return null;
    }
    return Decimals.parse(text).setScale(0, RoundingMode.DOWN).intValueExact();
  }

  private static IllegalArgumentException malformed(String why) {
    return new IllegalArgumentException("malformed instrument row for the option: " + why);
  }

  private static String cell(Map<String, String> row, String key) {
    String value = row.get(key);
    return value == null ? "" : value;
  }

  private static String upper(String text) {
    return Whitespace.strip(text).toUpperCase(Locale.ROOT);
  }
}
