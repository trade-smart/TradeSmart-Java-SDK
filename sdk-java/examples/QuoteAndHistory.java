import in.tradesmartonline.sdk.TimeInput;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.models.Candle;
import in.tradesmartonline.sdk.models.DailyCandle;
import in.tradesmartonline.sdk.models.Quote;
import in.tradesmartonline.sdk.models.ScripMatch;
import in.tradesmartonline.sdk.params.HistoricalDataParams;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

/**
 * Finds an NSE instrument, reads its quote and its candles (read-only).
 *
 * <pre>java ... QuoteAndHistory.java [TRADINGSYMBOL]   (default SBIN-EQ)</pre>
 */
public class QuoteAndHistory {
  public static void main(String[] args) {
    String symbol = args.length > 0 ? args[0] : "SBIN-EQ";
    try (TradeSmart client = TradeSmart.fromEnv()) {
      ScripMatch match = null;
      for (ScripMatch m : client.searchInstruments(symbol.replace("-EQ", ""))) {
        if ("NSE".equals(m.exchange()) && symbol.equals(m.tradingsymbol())) {
          match = m;
        }
      }
      if (match == null || match.token() == null) {
        System.err.println(symbol + " not found on NSE");
        return;
      }
      String token = match.token();
      Quote quote = client.quote(Exchange.NSE, token);
      System.out.println(symbol + " last " + quote.lastPrice() + " (tick " + match.tickSize() + ")");

      List<Candle> candles =
          client.historicalData(
              Exchange.NSE,
              token,
              HistoricalDataParams.builder()
                  .from(TimeInput.of(Instant.now().minus(Duration.ofDays(1))))
                  .to(TimeInput.of(Instant.now()))
                  .interval(15)
                  .build());
      for (Candle c : candles.subList(0, Math.min(5, candles.size()))) {
        System.out.println(
            c.time() + " O " + c.into() + " H " + c.inth() + " L " + c.intl() + " C " + c.intc());
      }

      LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata")); // a trading day is an IST day
      List<DailyCandle> daily =
          client.dailyHistory(
              Exchange.NSE, symbol, TimeInput.of(today.minusDays(30)), TimeInput.of(today));
      System.out.println(daily.size() + " daily candles in the last 30 days");
    }
  }
}
