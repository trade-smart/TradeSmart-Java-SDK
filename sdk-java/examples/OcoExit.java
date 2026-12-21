import in.tradesmartonline.sdk.Prices;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.GttValidity;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.models.Gtt;
import in.tradesmartonline.sdk.models.OcoSide;
import in.tradesmartonline.sdk.models.Quote;
import in.tradesmartonline.sdk.models.TriggeredGtt;
import in.tradesmartonline.sdk.params.OcoLeg;
import in.tradesmartonline.sdk.params.PlaceOcoParams;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * FOR A TEST ACCOUNT ONLY. Protects a long position of one RELIANCE-EQ share (CNC) with a SELL OCO:
 * a stop-loss at half of today's price and a target at twice it (far from the market, so neither
 * side should fire), reads the OCO back from {@code pendingGtts()}, and cancels it with {@code
 * cancelOco}. A trigger that is already crossed when the OCO is placed may fire at once and send a
 * real order. Both legs are LIMIT orders: MARKET legs may be refused for API orders.
 *
 * <p>A dry run unless you pass {@code --place}. The OCO carries a unique tag; after an unknown
 * outcome look for it in {@code pendingGtts()} (by its symbol, quantity and triggers: list rows may
 * not return the tag) and never place it again.
 *
 * <p>Try it in the sandbox first (TradeSmart's test environment, not your live account): run {@code
 * java -jar tradesmart-<version>.jar login --sandbox} once, then run this with {@code
 * TRADESMART_ENVIRONMENT=sandbox} set in the same shell (see docs/sandbox.md). The first line it
 * prints names the environment.
 *
 * <pre>java ... OcoExit.java [--place]</pre>
 */
public class OcoExit {
  private static final String TOKEN = "2885"; // RELIANCE-EQ on NSE
  private static final BigDecimal FALLBACK_TICK = new BigDecimal("0.05"); // NSE equity

  public static void main(String[] args) {
    boolean place = List.of(args).contains("--place");
    try (TradeSmart client = TradeSmart.fromEnv()) {
      // Before anything is sent: which account the order goes to.
      System.out.println(
          "Environment: " + client.apiEnvironment().wire() + " (REST " + client.config().baseUrl() + ")");
      Quote quote = client.quote(Exchange.NSE, TOKEN);
      if (quote.lastPrice() == null) {
        System.err.println("No last price; try again during market hours");
        return;
      }
      BigDecimal tick =
          quote.tickSize() != null && quote.tickSize().signum() > 0
              ? quote.tickSize()
              : FALLBACK_TICK;
      // A SELL OCO closes a long position: the stop-loss trigger is below the target trigger.
      BigDecimal stopLoss =
          Prices.roundToTick(quote.lastPrice().multiply(new BigDecimal("0.50")), tick);
      BigDecimal target = Prices.roundToTick(quote.lastPrice().multiply(new BigDecimal("2")), tick);
      String tag = "oco-" + UUID.randomUUID().toString().substring(0, 8);
      PlaceOcoParams oco =
          PlaceOcoParams.builder()
              .exchange(Exchange.NSE)
              .tradingsymbol("RELIANCE-EQ")
              .transactionType(TransactionType.SELL)
              .quantity(1)
              .product(Product.CNC)
              .stopLoss(
                  OcoLeg.builder()
                      .triggerValue(stopLoss)
                      .orderType(OrderType.LIMIT)
                      .price(stopLoss)
                      .build())
              .target(
                  OcoLeg.builder()
                      .triggerValue(target)
                      .orderType(OrderType.LIMIT)
                      .price(target)
                      .build())
              .tag(tag)
              .alertValidity(GttValidity.DAY) // ends with the trading day
              .build();
      if (!place) {
        System.out.println(
            "Dry run: would place a SELL OCO, stop-loss "
                + stopLoss
                + ", target "
                + target
                + ", tag "
                + tag);
        System.out.println("Pass --place to send it (a test account only).");
        return;
      }
      String alertId;
      try {
        alertId = client.placeOco(oco);
      } catch (OrderStatusUnknownException e) {
        System.err.println("Outcome unknown. Look for the OCO in pendingGtts() before acting.");
        return;
      }
      System.out.println("OCO placed: alert id " + alertId);
      try {
        for (Gtt row : client.pendingGtts()) {
          if (!alertId.equals(row.alertId()) || !row.isOco()) {
            continue;
          }
          OcoSide sl = row.stopLoss();
          OcoSide tp = row.target();
          System.out.println(
              "  stop-loss "
                  + (sl == null ? "?" : sl.triggerValue())
                  + ", target "
                  + (tp == null ? "?" : tp.triggerValue()));
        }
      } finally {
        cancel(client, alertId); // always, even when the read-back fails
      }
      for (TriggeredGtt row : client.triggeredGtts()) {
        if (alertId.equals(row.alertId())) {
          System.out.println("  now listed as " + row.stat()); // CANCELLED
        }
      }
    }
  }

  /** Cancels the OCO; an unknown outcome is reported, never retried. */
  private static void cancel(TradeSmart client, String alertId) {
    try {
      System.out.println("Cancelled: " + client.cancelOco(alertId));
    } catch (OrderStatusUnknownException e) {
      System.err.println("Cancel outcome unknown; check pendingGtts() before acting.");
    }
  }
}
