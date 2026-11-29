package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.impl.instruments.RowCache;
import in.tradesmartonline.sdk.impl.options.ChainContract;
import in.tradesmartonline.sdk.impl.options.ChainWindow;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The live option chain's pure parts (sdk-behaviour.md §9.9): the series contracts from the
 * script-master index, the nearest unexpired expiry, the no-match message, and the window's count
 * check. The window and recentre rules themselves are {@code ChainWindowVectorsTest}.
 */
class ChainWindowTest {

  private static final String NFO_HEADER =
      "Exchange,Token,LotSize,Symbol,TradingSymbol,Expiry,Instrument,OptionType,StrikePrice,TickSize,\n";

  /** Two NIFTY expiries, out of order; the first expiry's rows shuffled. */
  private static final String NFO =
      NFO_HEADER
          + "NFO,11,75,NIFTY,NIFTY01DEC26P24100,01-DEC-2026,OPTIDX,PE,24100,0.05,\n"
          + "NFO,1,75,NIFTY,NIFTY24NOV26P24100,24-NOV-2026,OPTIDX,PE,24100,0.05,\n"
          + "NFO,2,75,NIFTY,NIFTY24NOV26C24100,24-NOV-2026,OPTIDX,CE,24100,0.05,\n"
          + "NFO,3,75,NIFTY,NIFTY24NOV26P24000,24-NOV-2026,OPTIDX,PE,24000,0.05,\n"
          + "NFO,4,75,NIFTY,NIFTY24NOV26C24000,24-NOV-2026,OPTIDX,CE,24000,0.05,\n"
          + "NFO,12,75,NIFTY,NIFTY01DEC26C24100,01-DEC-2026,OPTIDX,CE,24100,0.05,\n"
          + "NFO,20,75,NIFTY,NIFTY24NOV26F,24-NOV-2026,FUTIDX,XX,0,0.05,\n"
          + "NFO,30,75,NIFTYNXT50,NIFTYNXT5024NOV26C70000,24-NOV-2026,OPTIDX,CE,70000,0.05,\n"
          + "NFO,40,75,BANKNIFTY,BANKNIFTY24NOV26C50000,24-NOV-2026,OPTIDX,CE,50000,0.05,\n";

  private static final String BFO =
      "Exchange,Token,LotSize,Symbol,TradingSymbol,Expiry,Instrument,OptionType,Strike,TickSize,\n"
          + "BFO,7,20,BSXOPT,SENSEX26N2685000PE,26-NOV-2026,OPTIDX,PE,85000.00,0.05,\n"
          + "BFO,6,20,BSXOPT,SENSEX26N2685000CE,26-NOV-2026,OPTIDX,CE,85000.00,0.05,\n"
          + "BFO,8,20,BSXOPT,SENSEX26N2684900CE,26-NOV-2026,OPTIDX,CE,84900,0.05,\n"
          + "BFO,9,15,BANKEX,BANKEX26N2660000CE,26-NOV-2026,OPTIDX,CE,60000,0.05,\n";

  private static final ZoneOffset IST = ZoneOffset.ofHoursMinutes(5, 30);

  @TempDir Path dir;

  private RowCache.Index index(String exchange, String text) throws Exception {
    Path file = dir.resolve(exchange + "_symbols.txt");
    Files.writeString(file, text, StandardCharsets.UTF_8);
    return new RowCache().get(exchange, file);
  }

  private static Instant ist(int month, int day, int hour, int minute, int second) {
    return OffsetDateTime.of(2026, month, day, hour, minute, second, 0, IST).toInstant();
  }

  private static List<String> tokens(ChainWindow.Series series) {
    return series.contracts().stream().map(ChainContract::token).toList();
  }

  @Test
  void nearestUnexpiredExpiryIsChosen() throws Exception {
    RowCache.Index index = index("NFO", NFO);

    ChainWindow.Series before =
        ChainWindow.seriesContracts(index, "NFO", "NIFTY", null, ist(11, 24, 15, 29, 59));
    assertThat(before.expiry()).isEqualTo(LocalDate.of(2026, 11, 24));
    assertThat(tokens(before)).containsExactly("4", "3", "2", "1"); // strike, then CE before PE
    ChainContract first = before.contracts().get(0);
    assertThat(first.exchange()).isEqualTo("NFO");
    assertThat(first.tradingsymbol()).isEqualTo("NIFTY24NOV26C24000");
    assertThat(first.strike()).isEqualByComparingTo("24000");
    assertThat(first.optionType()).isEqualTo("CE");
    assertThat(first.key()).isEqualTo("NFO|4");

    ChainWindow.Series after =
        ChainWindow.seriesContracts(index, "NFO", "NIFTY", null, ist(11, 24, 15, 30, 1));
    assertThat(after.expiry()).isEqualTo(LocalDate.of(2026, 12, 1));
    assertThat(tokens(after)).containsExactly("12", "11");
  }

  @Test
  void expiryOnItsCloseIsExpired() throws Exception {
    ChainWindow.Series series =
        ChainWindow.seriesContracts(
            index("NFO", NFO), "NFO", "NIFTY", null, ist(11, 24, 15, 30, 0));
    assertThat(series.expiry()).isEqualTo(LocalDate.of(2026, 12, 1));
  }

  @Test
  void anExplicitExpiryIsTakenEvenWhenPast() throws Exception {
    ChainWindow.Series series =
        ChainWindow.seriesContracts(
            index("NFO", NFO), "NFO", "NIFTY", LocalDate.of(2026, 11, 24), ist(11, 30, 9, 0, 0));
    assertThat(tokens(series)).containsExactly("4", "3", "2", "1");
  }

  @Test
  void unknownSymbolListsSimilarSymbols() throws Exception {
    RowCache.Index bfo = index("BFO", BFO);
    Instant now = ist(11, 20, 9, 0, 0);
    assertThatThrownBy(() -> ChainWindow.seriesContracts(bfo, "BFO", "SENSEX", null, now))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "no option contracts for symbol \"SENSEX\" on BFO expiring the nearest unexpired"
                + " expiry; no option symbol of BFO starts with \"S\"; on BFO the SENSEX options"
                + " are filed under Symbol BSXOPT");

    RowCache.Index nfo = index("NFO", NFO);
    assertThatThrownBy(
            () -> ChainWindow.seriesContracts(nfo, "nfo", "nifti", LocalDate.of(2026, 11, 24), now))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "no option contracts for symbol \"NIFTI\" on NFO expiring 2026-11-24; option symbols"
                + " of NFO starting with \"N\": NIFTY, NIFTYNXT50");
    // A listed symbol with no contract on that expiry: the same message, the symbol among them.
    assertThatThrownBy(
            () -> ChainWindow.seriesContracts(nfo, "NFO", "NIFTY", LocalDate.of(2026, 11, 25), now))
        .hasMessage(
            "no option contracts for symbol \"NIFTY\" on NFO expiring 2026-11-25; option symbols"
                + " of NFO starting with \"N\": NIFTY, NIFTYNXT50");
    // BSXOPT itself gets no BFO hint.
    assertThatThrownBy(
            () ->
                ChainWindow.seriesContracts(bfo, "BFO", "BSXOPT", LocalDate.of(2026, 11, 27), now))
        .hasMessage(
            "no option contracts for symbol \"BSXOPT\" on BFO expiring 2026-11-27; option symbols"
                + " of BFO starting with \"B\": BANKEX, BSXOPT");
  }

  @Test
  void bfoStrikeComesFromTheStrikeColumn() throws Exception {
    ChainWindow.Series series =
        ChainWindow.seriesContracts(index("BFO", BFO), "BFO", "BSXOPT", null, ist(11, 20, 9, 0, 0));
    assertThat(series.expiry()).isEqualTo(LocalDate.of(2026, 11, 26));
    assertThat(tokens(series)).containsExactly("8", "6", "7");
    assertThat(series.contracts())
        .extracting(ChainContract::strike)
        .usingElementComparator(BigDecimal::compareTo)
        .containsExactly(new BigDecimal("84900"), new BigDecimal("85000"), new BigDecimal("85000"));
  }

  @Test
  void unparsableRowsAreSkipped() throws Exception {
    String text =
        NFO_HEADER
            + "NFO,1,75,NIFTY,A,24-NOV-2026,OPTIDX,CE,24000,0.05,\n"
            + "NFO,2,75,NIFTY,B,31-NOV-2026,OPTIDX,CE,24000,0.05,\n" // no such date
            + "NFO,3,75,NIFTY,C,soon,OPTIDX,CE,24000,0.05,\n"
            + "NFO,4,75,NIFTY,D,24-NOV-2026,OPTIDX,CE,x,0.05,\n"
            + "NFO,5,75,NIFTY,E,24-NOV-2026,OPTIDX,FUT,24000,0.05,\n"
            + "NFO, ,75,NIFTY,F,24-NOV-2026,OPTIDX,PE,24000,0.05,\n"
            + "NFO,7,75,NIFTY,G,24-NOV-2026,OPTIDX,pe,24000,0.05,\n";
    ChainWindow.Series series =
        ChainWindow.seriesContracts(index("NFO", text), "NFO", "NIFTY", null, ist(11, 20, 9, 0, 0));
    assertThat(tokens(series)).containsExactly("1", "7");
    assertThat(series.contracts().get(1).optionType()).isEqualTo("PE");
  }

  @Test
  void symbolMatchIsTrimmedAndCaseInsensitive() throws Exception {
    ChainWindow.Series series =
        ChainWindow.seriesContracts(
            index("NFO", NFO), " nfo ", " nifty ", null, ist(11, 20, 9, 0, 0));
    assertThat(tokens(series)).containsExactly("4", "3", "2", "1");
    assertThat(series.contracts().get(0).key()).isEqualTo("NFO|4");
  }

  @Test
  void countZeroIsRefused() {
    List<BigDecimal> strikes = List.of(new BigDecimal("100"), new BigDecimal("110"));
    assertThatThrownBy(() -> ChainWindow.selectWindow(strikes, new BigDecimal("100"), 0))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("count");
  }

  @Test
  void listedStrikesAndNearestIndex() {
    List<BigDecimal> listed =
        ChainWindow.listedStrikes(
            List.of(new BigDecimal("110"), new BigDecimal("100.0"), new BigDecimal("100")));
    assertThat(listed)
        .usingElementComparator(BigDecimal::compareTo)
        .containsExactly(new BigDecimal("100"), new BigDecimal("110"));
    assertThat(ChainWindow.nearestIndex(listed, new BigDecimal("105"))).isZero();
    assertThat(ChainWindow.nearestIndex(listed, new BigDecimal("105.01"))).isEqualTo(1);
    assertThat(ChainWindow.selectWindow(List.of(), BigDecimal.ONE, 1)).isEmpty();
    assertThat(ChainWindow.recenterTarget(List.of(), BigDecimal.ONE, BigDecimal.TEN)).isNull();
  }
}
