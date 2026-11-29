import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.analytics.Analytics;
import in.tradesmartonline.sdk.analytics.BuildupReading;
import in.tradesmartonline.sdk.analytics.ChainRow;
import in.tradesmartonline.sdk.analytics.MaxPain;
import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;
import in.tradesmartonline.sdk.enums.Buildup;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * Option analytics (read-only): the pure functions on rows you hold, then a real chain snapshot
 * with PCR and max pain, and the buildup of an instrument, when you give them. Indicators, not
 * signals to trade.
 *
 * <pre>java ... AnalyticsExample.java [EXCHANGE TRADINGSYMBOL STRIKE [TOKEN]]
 *   for example NFO, an option's trading symbol, 24000 and an instrument token</pre>
 */
public class AnalyticsExample {
  public static void main(String[] args) {
    // 1. Pure functions: two rows at one strike.
    List<ChainRow> rows =
        List.of(
            new ChainRow(
                new BigDecimal("100"),
                "CE",
                "X100CE",
                "1",
                null,
                new BigDecimal("200"),
                new BigDecimal("5"),
                null,
                null,
                null,
                null,
                null),
            new ChainRow(
                new BigDecimal("100"),
                "PE",
                "X100PE",
                "2",
                null,
                new BigDecimal("300"),
                new BigDecimal("7"),
                null,
                null,
                null,
                null,
                null));
    System.out.println("PCR " + Analytics.pcr(rows)); // 1.5
    MaxPain pain = Analytics.maxPain(rows);
    System.out.println("max pain " + (pain == null ? "n/a" : pain.strike().toPlainString()));
    System.out.println(
        "price up, OI up: " + (Analytics.classifyBuildup(1.5, 200) == Buildup.LONG_BUILDUP));
    BuildupReading fromStream =
        Analytics.buildupFromSnapshot(
            Map.of("lp", "101.5", "c", "100", "oi", "1200", "poi", "1000")); // stream snapshot keys
    System.out.println("from a stream snapshot: " + fromStream.state());

    // 2. A real chain snapshot and buildup, when you give them.
    if (args.length < 3) {
      System.out.println("Pass an exchange, an option trading symbol and a strike for a snapshot.");
      return;
    }
    try (TradeSmart client = TradeSmart.fromEnv()) {
      OptionChainSnapshot snapshot = client.optionChainSnapshot(args[0], args[1], args[2], 10);
      System.out.println(
          snapshot.rows().size() + " contracts at " + snapshot.fetchedAt() + "; unquoted: "
              + snapshot.missing());
      System.out.println("PCR by open interest " + snapshot.pcr());
      System.out.println("PCR by volume " + snapshot.pcr("volume"));
      MaxPain chainPain = snapshot.maxPain();
      if (chainPain != null) {
        System.out.println("max pain strike " + chainPain.strike().toPlainString());
      }
      if (args.length > 3) {
        BuildupReading reading = client.buildup(args[0], args[3]);
        System.out.println(
            "buildup "
                + reading.state()
                + " (price change "
                + reading.priceChange()
                + ", OI change "
                + reading.oiChange()
                + ", "
                + reading.basis()
                + ")");
      }
    }
  }
}
