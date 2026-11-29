package in.tradesmartonline.sdk.live;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * Lookups the read-only live suite runs on what it has read: pure functions, tested without a
 * network ({@code ReadOnlyLiveTestLookupTest}).
 */
public final class LiveLookups {

  /** The script master's {@code Expiry}: {@code DD-MON-YYYY}, the month in any case. */
  private static final DateTimeFormatter EXPIRY =
      new DateTimeFormatterBuilder()
          .parseCaseInsensitive()
          .appendPattern("dd-MMM-uuuu")
          .toFormatter(Locale.ENGLISH);

  private LiveLookups() {}

  /**
   * A NIFTY index option from the NFO script master rows: the {@code OPTIDX} rows of {@code Symbol}
   * {@code NIFTY} with a readable {@code Expiry} on or after {@code today} and a readable {@code
   * StrikePrice}; of those, the nearest expiry; of its rows, the strike closest to the median of
   * its distinct strikes (the lower one on a tie), then the first {@code TradingSymbol}.
   *
   * @param nfoRows the NFO script master's rows
   * @param today the trading day (IST)
   * @return the row, or empty when no row qualifies
   */
  public static Optional<Map<String, String>> niftyOption(
      List<Map<String, String>> nfoRows, LocalDate today) {
    TreeMap<LocalDate, List<Candidate>> byExpiry = new TreeMap<>();
    for (Map<String, String> row : nfoRows) {
      if (!"OPTIDX".equals(cell(row, "Instrument")) || !"NIFTY".equals(cell(row, "Symbol"))) {
        continue;
      }
      LocalDate expiry = date(cell(row, "Expiry"));
      BigDecimal strike = number(cell(row, "StrikePrice"));
      if (expiry == null || strike == null || expiry.isBefore(today)) {
        continue;
      }
      byExpiry.computeIfAbsent(expiry, d -> new ArrayList<>()).add(new Candidate(row, strike));
    }
    if (byExpiry.isEmpty()) {
      return Optional.empty();
    }
    List<Candidate> nearest = byExpiry.firstEntry().getValue();
    List<BigDecimal> strikes = nearest.stream().map(Candidate::strike).distinct().sorted().toList();
    int n = strikes.size();
    BigDecimal median =
        n % 2 == 1
            ? strikes.get(n / 2)
            : strikes.get(n / 2 - 1).add(strikes.get(n / 2)).divide(BigDecimal.valueOf(2));
    return nearest.stream()
        .min(
            Comparator.comparing((Candidate c) -> c.strike().subtract(median).abs())
                .thenComparing(Candidate::strike)
                .thenComparing(c -> cell(c.row(), "TradingSymbol")))
        .map(Candidate::row);
  }

  private record Candidate(Map<String, String> row, BigDecimal strike) {}

  private static String cell(Map<String, String> row, String column) {
    String value = row.get(column);
    return value == null ? "" : value.strip();
  }

  private static @Nullable LocalDate date(String text) {
    try {
      return LocalDate.parse(text, EXPIRY);
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  private static @Nullable BigDecimal number(String text) {
    try {
      return new BigDecimal(text).stripTrailingZeros();
    } catch (NumberFormatException e) {
      return null;
    }
  }
}
