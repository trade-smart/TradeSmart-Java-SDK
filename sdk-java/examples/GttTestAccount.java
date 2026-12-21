import in.tradesmartonline.sdk.Prices;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.GttAlertType;
import in.tradesmartonline.sdk.enums.GttValidity;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.models.Gtt;
import in.tradesmartonline.sdk.models.Quote;
import in.tradesmartonline.sdk.params.PlaceGttParams;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * FOR A TEST ACCOUNT ONLY. Places a GTT that buys one SBIN-EQ share when the last price falls below
 * half of today's price (far from the market, so it should not fire), lists the pending GTTs, and
 * cancels it. A GTT whose condition is already true fires at once and places a real order.
 *
 * <p>A dry run unless you pass {@code --place}. The GTT carries a unique tag: after an unknown
 * outcome find it in {@code pendingGtts()} and never place it again.
 *
 * <p>Try it in the sandbox first (TradeSmart's test environment, not your live account): run {@code
 * java -jar tradesmart-<version>.jar login --sandbox} once, then run this with {@code
 * TRADESMART_ENVIRONMENT=sandbox} set in the same shell (see docs/sandbox.md). The first line it
 * prints names the environment.
 *
 * <pre>java ... GttTestAccount.java [--place]</pre>
 */
public class GttTestAccount {
  private static final String TOKEN = "3045"; // SBIN-EQ on NSE
  private static final BigDecimal TICK = new BigDecimal("0.05");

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
      BigDecimal trigger =
          Prices.roundToTick(quote.lastPrice().multiply(new BigDecimal("0.50")), TICK);
      String tag = "gtt-" + UUID.randomUUID().toString().substring(0, 8);
      PlaceGttParams gtt =
          PlaceGttParams.builder()
              .exchange(Exchange.NSE)
              .tradingsymbol("SBIN-EQ")
              .alertType(GttAlertType.LTP_BELOW)
              .triggerValue(trigger)
              .quantity(1)
              .transactionType(TransactionType.BUY)
              .product(Product.CNC)
              .orderType(OrderType.LIMIT)
              .price(trigger)
              .tag(tag)
              .alertValidity(GttValidity.DAY) // ends with the trading day
              .build();
      if (!place) {
        System.out.println("Dry run: would place a GTT below " + trigger + " with tag " + tag);
        System.out.println("Pass --place to send it (a test account only).");
        return;
      }
      String alertId;
      try {
        alertId = client.placeGtt(gtt);
      } catch (OrderStatusUnknownException e) {
        System.err.println("Outcome unknown. Look for tag " + tag + " in pendingGtts().");
        return;
      }
      System.out.println("GTT placed: alert id " + alertId);
      for (Gtt pending : client.pendingGtts()) {
        System.out.println("  pending " + pending.alertId() + " " + pending.tag());
      }
      System.out.println("Cancelled: " + client.cancelGtt(alertId));
    }
  }
}
