package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.live.LiveLookups;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * How the read-only live suite finds a NIFTY option in the NFO script master (no network): the
 * {@code OPTIDX} row of {@code NIFTY} with the nearest expiry on or after today, and among that
 * expiry's rows the strike closest to the median strike.
 */
class ReadOnlyLiveTestLookupTest {

  private static final LocalDate TODAY = LocalDate.of(2026, 11, 26);

  private static Map<String, String> row(
      String symbol, String tradingSymbol, String instrument, String expiry, String strike) {
    return Map.of(
        "Exchange",
        "NFO",
        "Token",
        String.valueOf(Math.abs(tradingSymbol.hashCode())),
        "LotSize",
        "65",
        "Symbol",
        symbol,
        "TradingSymbol",
        tradingSymbol,
        "Expiry",
        expiry,
        "Instrument",
        instrument,
        "OptionType",
        tradingSymbol.endsWith("PE") ? "PE" : tradingSymbol.endsWith("CE") ? "CE" : "",
        "StrikePrice",
        strike,
        "TickSize",
        "0.05");
  }

  private static String picked(List<Map<String, String>> rows) {
    Optional<Map<String, String>> found = LiveLookups.niftyOption(rows, TODAY);
    assertThat(found).isPresent();
    return found.orElseThrow().get("TradingSymbol");
  }

  @Test
  void picksTheNearestExpiryOnOrAfterTodayAndTheStrikeNearestTheMedian() {
    List<Map<String, String>> rows =
        List.of(
            row("NIFTY", "NIFTY19NOV24000CE", "OPTIDX", "19-NOV-2026", "24000.00"), // past
            row("NIFTY", "NIFTY26NOVFUT", "FUTIDX", "26-NOV-2026", ""),
            row("BANKNIFTY", "BANKNIFTY03DEC50000CE", "OPTIDX", "03-DEC-2026", "50000.00"),
            row("NIFTY", "NIFTY31DEC24000CE", "OPTIDX", "31-DEC-2026", "24000.00"),
            row("NIFTY", "NIFTY03DEC23000CE", "OPTIDX", "03-DEC-2026", "23000.00"),
            row("NIFTY", "NIFTY03DEC25000PE", "OPTIDX", "03-DEC-2026", "25000.00"),
            row("NIFTY", "NIFTY03DEC24000PE", "OPTIDX", "03-DEC-2026", "24000.00"),
            row("NIFTY", "NIFTY03DEC24000CE", "OPTIDX", "03-DEC-2026", "24000.00"));

    assertThat(picked(rows)).isEqualTo("NIFTY03DEC24000CE");
  }

  @Test
  void anExpiryOfTodayCountsAndTheMonthIsReadInAnyCase() {
    List<Map<String, String>> rows =
        List.of(
            row("NIFTY", "NIFTY03DEC24000CE", "OPTIDX", "03-DEC-2026", "24000.00"),
            row("NIFTY", "NIFTY26NOV24500PE", "OPTIDX", "26-Nov-2026", "24500.00"));

    assertThat(picked(rows)).isEqualTo("NIFTY26NOV24500PE");
  }

  @Test
  void anEvenNumberOfStrikesTakesTheLowerOfTheTwoNearestTheMedian() {
    List<Map<String, String>> rows = new ArrayList<>();
    for (String strike : List.of("23000", "24000", "25000", "26000")) {
      rows.add(row("NIFTY", "NIFTY03DEC" + strike + "CE", "OPTIDX", "03-DEC-2026", strike));
    }

    assertThat(picked(rows)).isEqualTo("NIFTY03DEC24000CE");
  }

  @Test
  void rowsWithoutAReadableExpiryOrStrikeAreSkipped() {
    List<Map<String, String>> rows =
        List.of(
            row("NIFTY", "NIFTYXXDEC24000CE", "OPTIDX", "not a date", "24000.00"),
            row("NIFTY", "NIFTY01DECXCE", "OPTIDX", "01-DEC-2026", "x"),
            row("NIFTY", "NIFTY03DEC24000CE", "OPTIDX", "03-DEC-2026", "24000.00"));

    assertThat(picked(rows)).isEqualTo("NIFTY03DEC24000CE");
  }

  @Test
  void noMatchingRowIsEmpty() {
    assertThat(LiveLookups.niftyOption(List.of(), TODAY)).isEmpty();
    assertThat(
            LiveLookups.niftyOption(
                List.of(
                    row("NIFTY", "NIFTY19NOV24000CE", "OPTIDX", "19-NOV-2026", "24000.00"),
                    row("NIFTY", "NIFTY26NOVFUT", "FUTIDX", "26-NOV-2026", ""),
                    row("FINNIFTY", "FINNIFTY03DEC24000CE", "OPTIDX", "03-DEC-2026", "24000")),
                TODAY))
        .isEmpty();
  }
}
