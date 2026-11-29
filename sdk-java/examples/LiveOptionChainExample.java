import in.tradesmartonline.sdk.analytics.ChainRow;
import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.errors.SubscriptionLimitException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.stream.LiveOptionChain;
import in.tradesmartonline.sdk.stream.StreamListener;
import in.tradesmartonline.sdk.stream.TradeSmartStream;
import in.tradesmartonline.sdk.testing.OfflineBroker;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Watches an option chain live on the stream, offline: no account, no keys, no network.
 *
 * <p>{@code stream.optionChain(...)} takes the series' contracts from the script master and their
 * prices, open interest, bid and ask from touchline ticks: building, reading, recentring and
 * closing a chain send no REST request. Use it instead of calling {@code optionChainSnapshot} in a
 * loop (that one-off read costs 1 + 4 x {@code count} requests, 101 at {@code count} 25).
 *
 * <p>This runs against {@link OfflineBroker}: a loopback stream server whose ticks the example
 * pushes itself with {@code broker.tick}. On your account, build the stream with {@code
 * TradeSmartStream.fromEnv(listener)} (log in first with {@code java -jar tradesmart-<version>.jar
 * login}), open the chain the same way, then read {@code rows()} / {@code snapshot()} as the
 * exchange's ticks arrive; there is no {@code broker.tick} and none of the waits below.
 *
 * <pre>java ... LiveOptionChainExample.java</pre>
 */
public class LiveOptionChainExample {

  static final String UNDERLYING = "NSE|26000"; // the index: instrument key "EXCH|TOKEN"

  public static void main(String[] args) throws InterruptedException {
    run(System.out);
  }

  /** Runs the example against the offline broker, printing to {@code out}; 0 when it worked. */
  static int run(PrintStream out) throws InterruptedException {
    LocalDate expiry = LocalDate.now(ZoneId.of("Asia/Kolkata")).plusDays(7);
    try (OfflineBroker broker = new OfflineBroker()) {
      addSeries(broker, expiry);
      try (TradeSmartStream stream = broker.stream(new StreamListener() {})) {
        stream.start();
        watch(stream, broker, out);
      } catch (SubscriptionLimitException e) { // over 1000 keys on the connection
        out.println("chain not opened, nothing subscribed: " + e.getMessage());
        return 1;
      } catch (TradeSmartException | IllegalArgumentException e) { // no such series, ...
        out.println("chain failed: " + e.getMessage());
        return 1;
      }
      // 0: a live chain never calls REST
      out.println("REST requests: " + broker.requests().size());
    }
    return 0;
  }

  /** Opens a chain, reads it, moves it, lets it follow the underlying, closes it. */
  static void watch(TradeSmartStream stream, OfflineBroker broker, PrintStream out)
      throws InterruptedException {
    AtomicInteger updates = new AtomicInteger();
    LiveOptionChain.Options options =
        LiveOptionChain.Options.builder()
            .strike(25000) // or no strike: centre on the underlying's first price
            .count(2) // 2 listed strikes at or below the centre, 2 above; CE and PE: 8 contracts
            .underlying(UNDERLYING)
            .autoRecenter(true)
            .onUpdate((chain, row) -> updates.incrementAndGet()) // keep it short
            .build();
    try (LiveOptionChain chain = stream.optionChain(Exchange.NFO, "NIFTY", options)) {
      List<BigDecimal> strikes = chain.strikes();
      out.println(
          chain.symbol()
              + " "
              + chain.expiry()
              + ": window "
              + plain(strikes.get(0))
              + ".."
              + plain(strikes.get(strikes.size() - 1)));
      // Each contract is acknowledged with its current values; ticks follow.
      waitFor(() -> chain.rows().stream().allMatch(r -> r.updatedAt() != null));

      pushUntil(
          () -> {
            broker.tick(
                "NFO",
                token(25000, "CE"),
                Map.of("lastPrice", "120", "oi", "150000", "bid", "119.5", "ask", "120.5"));
            broker.tick(
                "NFO",
                token(25000, "PE"),
                Map.of("lastPrice", "95", "oi", "210000", "bid", "94.5", "ask", "95.5"));
          },
          () -> lastPriceIs(chain, "CE", "120") && lastPriceIs(chain, "PE", "95"));
      for (ChainRow row : chain.rows()) {
        if (row.openInterest() != null && row.openInterest().signum() > 0) {
          out.println(show(row)); // the rows these ticks filled
        }
      }
      OptionChainSnapshot snapshot = chain.snapshot(); // the analytics work unchanged
      out.println(
          "pcr="
              + plain(snapshot.pcr())
              + " rows="
              + snapshot.rows().size()
              + " missing="
              + snapshot.missing().size());
      out.println("onUpdate calls: " + updates.get());

      chain.recenter(25300); // new contracts subscribed first, dropped ones after
      List<String> moved = new ArrayList<>();
      for (BigDecimal strike : chain.strikes()) {
        moved.add(plain(strike));
      }
      out.println("recentred on " + plain(chain.centre()) + ": " + moved);

      // 5 listed strikes from the centre: the chain follows (at most once per 5 s).
      pushUntil(
          () -> broker.tick("NSE", "26000", Map.of("lastPrice", "24790")),
          () -> new BigDecimal("24800").compareTo(orZero(chain.centre())) == 0);
      out.println("followed the underlying to " + plain(chain.centre()));
    } // close() releases every key the chain holds
  }

  static boolean lastPriceIs(LiveOptionChain chain, String type, String price) {
    for (ChainRow row : chain.rows()) {
      if (row.strike().compareTo(new BigDecimal("25000")) == 0
          && row.optionType().equals(type)
          && row.lastPrice() != null
          && row.lastPrice().compareTo(new BigDecimal(price)) == 0) {
        return true;
      }
    }
    return false;
  }

  /**
   * Pushes ticks until {@code condition} holds. The offline broker's stream reconnects after a
   * stall of about a second, and a tick pushed meanwhile is not replayed, so it is pushed again.
   */
  static void pushUntil(Runnable push, BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + 15_000_000_000L;
    while (true) {
      push.run();
      for (int i = 0; i < 50; i++) {
        if (condition.getAsBoolean()) {
          return;
        }
        Thread.sleep(10);
      }
      if (System.nanoTime() > deadline) {
        throw new IllegalStateException("timed out waiting for the stream");
      }
    }
  }

  /** Waits for something the stream delivers (ticks arrive on their own). */
  static void waitFor(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new IllegalStateException("timed out waiting for the stream");
      }
      Thread.sleep(10);
    }
  }

  static BigDecimal orZero(BigDecimal value) {
    return value == null ? BigDecimal.ZERO : value;
  }

  /** {@code 25000.00} is {@code 25000}, {@code 119.50} is {@code 119.5}, unknown is {@code -}. */
  static String plain(BigDecimal value) {
    return value == null ? "-" : value.stripTrailingZeros().toPlainString();
  }

  static String show(ChainRow row) {
    return plain(row.strike())
        + " "
        + row.optionType()
        + " last="
        + plain(row.lastPrice())
        + " oi="
        + plain(row.openInterest())
        + " bid="
        + plain(row.bid())
        + " ask="
        + plain(row.ask());
  }

  static String token(int strike, String type) {
    return String.valueOf(50000 + (strike - 24500) / 100 * 2 + (type.equals("PE") ? 1 : 0));
  }

  /** The NIFTY options of one expiry (24500 to 25500, every 100) and the index. */
  static void addSeries(OfflineBroker broker, LocalDate expiry) {
    String day = expiry.format(DateTimeFormatter.ofPattern("ddMMMyy", Locale.ROOT));
    for (int strike = 24500; strike <= 25500; strike += 100) {
      for (String type : List.of("CE", "PE")) {
        broker.addInstrument(
            OfflineBroker.Instrument.builder(
                    "NFO",
                    token(strike, type),
                    ("NIFTY" + day + type.charAt(0) + strike).toUpperCase(Locale.ROOT))
                .lotSize(75)
                .instrument("OPTIDX")
                .expiry(expiry)
                .strike(strike)
                .optionType(type)
                .underlying("NIFTY")
                .build());
      }
    }
    broker.addInstrument(
        OfflineBroker.Instrument.builder("NSE", "26000", "Nifty 50").instrument("INDEX").build());
  }
}
