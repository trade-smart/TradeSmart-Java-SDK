package in.tradesmartonline.sdk.impl.options;

import in.tradesmartonline.sdk.impl.instruments.RowCache;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * The live option chain's pure parts (sdk-behaviour.md §9.9; Python {@code _chain_window.py},
 * JavaScript {@code chain-window.ts}): the series contracts from the script master, the window of
 * listed strikes around the pivot and the auto-recentre distance rule. No I/O. A refusal is {@link
 * IllegalArgumentException} (Python's {@code ValueError}). Not API.
 */
public final class ChainWindow {

  /** How many similar {@code Symbol}s a no-match message lists. */
  private static final int SIMILAR_LIMIT = 5;

  /** A recentre happens when the target is at least this many listed strikes from the pivot. */
  private static final int RECENTER_STEPS = 2;

  private static final List<String> MONTHS =
      List.of("JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC");

  /** The month in a weekly contract's trading symbol, January to December. */
  private static final String WEEKLY_MONTHS = "123456789OND";

  private ChainWindow() {}

  /**
   * One series: its expiry and its contracts, sorted by strike, {@code CE} before {@code PE}.
   *
   * @param expiry the expiry date
   * @param contracts the contracts (unmodifiable)
   */
  public record Series(LocalDate expiry, List<ChainContract> contracts) {}

  /**
   * The distinct strikes (by {@code compareTo}: {@code 24000.00} equals {@code 24000}; the first
   * one seen after sorting stands for equal values), ascending.
   *
   * @param strikes strikes in any order, repeats allowed
   * @return the listed strikes (unmodifiable)
   */
  public static List<BigDecimal> listedStrikes(Collection<BigDecimal> strikes) {
    List<BigDecimal> sorted = new ArrayList<>(strikes);
    sorted.sort(Comparator.naturalOrder());
    List<BigDecimal> out = new ArrayList<>();
    for (BigDecimal strike : sorted) {
      if (out.isEmpty() || out.get(out.size() - 1).compareTo(strike) != 0) {
        out.add(strike);
      }
    }
    return Collections.unmodifiableList(out);
  }

  /**
   * The index of the listed strike nearest {@code price}; equally near: the lower.
   *
   * @param listed listed strikes, ascending and distinct ({@link #listedStrikes})
   * @param price the price
   * @return the index, {@code -1} when {@code listed} is empty
   */
  public static int nearestIndex(List<BigDecimal> listed, BigDecimal price) {
    int best = -1;
    BigDecimal bestDistance = null;
    for (int i = 0; i < listed.size(); i++) {
      BigDecimal distance = listed.get(i).subtract(price).abs();
      // Ascending order and a strict comparison keep the lower of two equally near strikes.
      if (bestDistance == null || distance.compareTo(bestDistance) < 0) {
        best = i;
        bestDistance = distance;
      }
    }
    return best;
  }

  /**
   * The window around {@code centre}: the pivot is the listed strike nearest it (equally near: the
   * lower); the window is the {@code count} listed strikes at or below the pivot (pivot included)
   * and the {@code count} listed strikes above it, fewer at the edges, ascending. A gap in the
   * listed strikes is one step.
   *
   * @param strikes strikes in any order, repeats allowed
   * @param centre the price to centre on
   * @param count listed strikes per side, at least 1
   * @return the window (unmodifiable), empty when there is no strike
   * @throws IllegalArgumentException when {@code count < 1}
   */
  public static List<BigDecimal> selectWindow(
      List<BigDecimal> strikes, BigDecimal centre, int count) {
    if (count < 1) {
      throw new IllegalArgumentException("count must be at least 1, got " + count);
    }
    List<BigDecimal> listed = listedStrikes(strikes);
    int pivot = nearestIndex(listed, centre);
    if (pivot < 0) {
      return List.of();
    }
    int from = Math.max(0, pivot - count + 1);
    int to = (int) Math.min(listed.size(), (long) pivot + count + 1);
    return List.copyOf(listed.subList(from, to));
  }

  /**
   * The new pivot for an automatic recentre: the listed strike nearest {@code price} (equally near:
   * the lower) when it is at least 2 listed strikes from {@code centre} (the current pivot), else
   * {@code null}.
   *
   * @param strikes strikes in any order, repeats allowed
   * @param centre the current pivot
   * @param price the underlying's price
   * @return the target strike, or {@code null} for no recentre
   */
  public static @Nullable BigDecimal recenterTarget(
      List<BigDecimal> strikes, BigDecimal centre, BigDecimal price) {
    List<BigDecimal> listed = listedStrikes(strikes);
    int from = nearestIndex(listed, centre);
    int to = nearestIndex(listed, price);
    if (from < 0 || Math.abs(to - from) < RECENTER_STEPS) {
      return null;
    }
    return listed.get(to);
  }

  /** A usable row: its expiry and contract. */
  private record Dated(LocalDate expiry, ChainContract contract) {}

  /**
   * The option contracts of one series: the option rows of {@code exchange} whose {@code Symbol}
   * equals {@code symbol} (trimmed, any case), or on BFO whose common name does ({@link
   * #resolveSymbol}), and whose {@code Expiry} is {@code expiry}, sorted by strike, {@code CE}
   * before {@code PE}. {@code expiry == null} takes the nearest listed expiry whose expiry instant
   * (§10.2, the exchange close in IST) is after {@code now}. Rows with an unparsable {@code Expiry}
   * or strike, an {@code OptionType} other than CE/PE or a blank {@code Token} are left out.
   *
   * @param index the script master's index
   * @param exchange the exchange (trimmed, any case)
   * @param symbol the underlying {@code Symbol} (trimmed, any case)
   * @param expiry the expiry date, or {@code null} for the nearest unexpired one
   * @param now the current instant
   * @return the series
   * @throws IllegalArgumentException when no contract matches; the message names the symbol,
   *     exchange and expiry and lists up to five similar option {@code Symbol}s of that exchange
   */
  public static Series seriesContracts(
      RowCache.Index index,
      String exchange,
      String symbol,
      @Nullable LocalDate expiry,
      Instant now) {
    String exch = upper(exchange);
    String sym = upper(symbol);
    List<Dated> series = new ArrayList<>();
    String filedUnder = resolveSymbol(index, exch, sym);
    for (Map<String, String> row : index.optionSeries(filedUnder, exch)) {
      Dated dated = rowContract(row, exch);
      if (dated != null) {
        series.add(dated);
      }
    }
    LocalDate chosen = expiry;
    if (chosen == null) {
      TreeSet<LocalDate> open = new TreeSet<>();
      for (Dated d : series) {
        if (ExpiryInstants.instant(exch, d.expiry(), null).isAfter(now)) {
          open.add(d.expiry());
        }
      }
      chosen = open.isEmpty() ? null : open.first();
    }
    List<ChainContract> contracts = new ArrayList<>();
    for (Dated d : series) {
      if (d.expiry().equals(chosen)) {
        contracts.add(d.contract());
      }
    }
    if (chosen == null || contracts.isEmpty()) {
      String when = chosen == null ? "the nearest unexpired expiry" : chosen.toString();
      throw new IllegalArgumentException(noMatchMessage(index, exch, sym, when));
    }
    contracts.sort(
        Comparator.comparing(ChainContract::strike)
            .thenComparingInt(c -> c.optionType().equals("CE") ? 0 : 1));
    return new Series(chosen, Collections.unmodifiableList(contracts));
  }

  /**
   * The underlying's common name ({@code SENSEX}) read from a BFO option row, or {@code null}. BFO
   * files options under a code ({@code Symbol} {@code BSXOPT}); the name is the {@code
   * TradingSymbol} without its ending, built from the row's own expiry, strike (as filed, or
   * without the zeros that end its decimals: {@code 84000.00}) and type: {@code 26DEC84000CE}
   * (monthly) or {@code 26D2483700CE} (weekly: month {@code 1}-{@code 9}, {@code O}, {@code N},
   * {@code D} and a two-digit day).
   *
   * @param row a BFO option row
   * @return the common name, or {@code null}
   */
  public static @Nullable String commonName(Map<String, String> row) {
    String tradingsymbol = upper(cell(row, "TradingSymbol"));
    String optionType = upper(cell(row, "OptionType"));
    String column = OptionContracts.strikeColumn(row);
    String strike = column == null ? "" : upper(cell(row, column));
    LocalDate expiry = OptionContracts.parseExpiry(cell(row, "Expiry"));
    if (expiry == null || optionType.isEmpty() || strike.isEmpty()) {
      return null;
    }
    List<String> strikes =
        strike.contains(".") ? List.of(strike, withoutTrailingZeros(strike)) : List.of(strike);
    int month = expiry.getMonthValue() - 1;
    String monthly = MONTHS.get(month);
    String weekly = WEEKLY_MONTHS.charAt(month) + twoDigits(expiry.getDayOfMonth());
    for (String date : List.of(monthly, weekly)) {
      for (String text : strikes) {
        String ending = twoDigits(expiry.getYear() % 100) + date + text + optionType;
        if (tradingsymbol.endsWith(ending)) {
          String name = tradingsymbol.substring(0, tradingsymbol.length() - ending.length());
          return name.isEmpty() ? null : name;
        }
      }
    }
    return null;
  }

  /** {@code 84000.00} as {@code 84000}, {@code 302.50} as {@code 302.5}; for a decimal text. */
  private static String withoutTrailingZeros(String text) {
    int end = text.length();
    while (end > 0 && text.charAt(end - 1) == '0') {
      end--;
    }
    if (end > 0 && text.charAt(end - 1) == '.') {
      end--;
    }
    return text.substring(0, end);
  }

  private static String twoDigits(int value) {
    return value < 10 ? "0" + value : Integer.toString(value);
  }

  /** A BFO option {@code Symbol} and the common name of its first row that has one. */
  private record Named(String code, @Nullable String name) {

    String label() {
      return name == null ? code : name + " (" + code + ")";
    }

    int shared(String symbol) {
      return Math.max(sharedPrefix(symbol, code), name == null ? 0 : sharedPrefix(symbol, name));
    }
  }

  private static List<Named> bfoSymbols(RowCache.Index index) {
    List<Named> out = new ArrayList<>();
    for (Map.Entry<RowCache.FutureKey, List<Map<String, String>>> entry :
        index.optionSeries().entrySet()) {
      if (!entry.getKey().exchange().equals("BFO")) {
        continue;
      }
      String name = null;
      for (Map<String, String> row : entry.getValue()) {
        name = commonName(row);
        if (name != null) {
          break;
        }
      }
      out.add(new Named(entry.getKey().symbol(), name));
    }
    return out;
  }

  /** How many characters {@code a} and {@code b} share at their beginning. */
  private static int sharedPrefix(String a, String b) {
    int n = 0;
    while (n < a.length() && n < b.length() && a.charAt(n) == b.charAt(n)) {
      n++;
    }
    return n;
  }

  /**
   * The option {@code Symbol} filed on {@code exchange} for {@code symbol} (both trimmed, upper
   * case): {@code symbol} itself when option rows are filed under it, when {@code exchange} is not
   * BFO or when nothing matches; on BFO else the one {@code Symbol} whose common name it is.
   *
   * @throws IllegalArgumentException for a name shared by several, listing them
   */
  private static String resolveSymbol(RowCache.Index index, String exchange, String symbol) {
    if (!exchange.equals("BFO") || !index.optionSeries(symbol, exchange).isEmpty()) {
      return symbol;
    }
    List<String> codes =
        bfoSymbols(index).stream()
            .filter(s -> symbol.equals(s.name()))
            .map(Named::code)
            .sorted()
            .toList();
    if (codes.size() > 1) {
      throw new IllegalArgumentException(
          "symbol "
              + quoted(symbol)
              + " on "
              + exchange
              + " is the name of more than one underlying: "
              + String.join(", ", codes)
              + "; pass one of these instead");
    }
    return codes.isEmpty() ? symbol : codes.get(0);
  }

  /**
   * The option {@code Symbol}s a no-match message may list: on BFO, as {@code NAME (CODE)}, those
   * whose name or code shares a beginning with {@code symbol}, the longest first, then by text;
   * elsewhere those starting with its first letter, sorted.
   */
  private static List<String> similar(RowCache.Index index, String exchange, String symbol) {
    if (exchange.equals("BFO")) {
      return bfoSymbols(index).stream()
          .filter(s -> s.shared(symbol) > 0)
          .sorted(
              Comparator.comparingInt((Named s) -> -s.shared(symbol)).thenComparing(Named::label))
          .map(Named::label)
          .toList();
    }
    return index.optionSeries().keySet().stream()
        .filter(key -> key.exchange().equals(exchange))
        .map(RowCache.FutureKey::symbol)
        .filter(name -> !symbol.isEmpty() && name.startsWith(symbol.substring(0, 1)))
        .sorted()
        .toList();
  }

  private static @Nullable Dated rowContract(Map<String, String> row, String exchange) {
    LocalDate expiry = OptionContracts.parseExpiry(cell(row, "Expiry"));
    String optionType = upper(cell(row, "OptionType"));
    String column = OptionContracts.strikeColumn(row);
    BigDecimal strike = column == null ? null : OptionContracts.decimal(cell(row, column));
    String token = Whitespace.strip(cell(row, "Token"));
    if (expiry == null || strike == null || token.isEmpty()) {
      return null;
    }
    if (!optionType.equals("CE") && !optionType.equals("PE")) {
      return null;
    }
    return new Dated(
        expiry,
        new ChainContract(
            exchange, token, Whitespace.strip(cell(row, "TradingSymbol")), strike, optionType));
  }

  private static String noMatchMessage(
      RowCache.Index index, String exchange, String symbol, String expiry) {
    String first = symbol.isEmpty() ? "" : symbol.substring(0, 1);
    List<String> listed = similar(index, exchange, symbol).stream().limit(SIMILAR_LIMIT).toList();
    StringBuilder message =
        new StringBuilder("no option contracts for symbol ")
            .append(quoted(symbol))
            .append(" on ")
            .append(exchange)
            .append(" expiring ")
            .append(expiry);
    if (listed.isEmpty()) {
      message
          .append("; no option symbol of ")
          .append(exchange)
          .append(" starts with ")
          .append(quoted(first));
    } else {
      message
          .append("; option symbols of ")
          .append(exchange)
          .append(" starting with ")
          .append(quoted(first))
          .append(": ")
          .append(String.join(", ", listed));
    }
    return message.toString();
  }

  /** {@code text} in double quotes, as JavaScript's {@code JSON.stringify} writes a plain one. */
  private static String quoted(String text) {
    return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
  }

  private static String cell(Map<String, String> row, String key) {
    String value = row.get(key);
    return value == null ? "" : value;
  }

  private static String upper(String text) {
    return Whitespace.strip(text).toUpperCase(Locale.ROOT);
  }
}
