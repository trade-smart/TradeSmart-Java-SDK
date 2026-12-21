import in.tradesmartonline.sdk.Prices;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.errors.OrderRejectedException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.models.Order;
import in.tradesmartonline.sdk.models.OrderHistoryEntry;
import in.tradesmartonline.sdk.models.Quote;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * FOR A TEST ACCOUNT ONLY. Places one LIMIT buy of one SBIN-EQ share at a price 20% below the last
 * price (far from the market, so it should rest unfilled), reads its history, and cancels it.
 *
 * <p>A dry run unless you pass {@code --place}: without it nothing is sent but the quote. Never
 * MARKET: TradeSmart refuses MARKET orders from the API. The order carries a unique tag, so after
 * an unknown outcome it is found in {@code orders()} instead of being placed again.
 *
 * <p>Try it in the sandbox first (TradeSmart's test environment, not your live account): run {@code
 * java -jar tradesmart-<version>.jar login --sandbox} once, then run this with {@code
 * TRADESMART_ENVIRONMENT=sandbox} set in the same shell (see docs/sandbox.md). The first line it
 * prints names the environment.
 *
 * <pre>java ... PlaceAndCancelTestAccount.java [--place]</pre>
 */
public class PlaceAndCancelTestAccount {
  private static final String TOKEN = "3045"; // SBIN-EQ on NSE
  private static final BigDecimal TICK = new BigDecimal("0.05");

  public static void main(String[] args) throws InterruptedException {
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
      BigDecimal limit =
          Prices.roundToTick(quote.lastPrice().multiply(new BigDecimal("0.80")), TICK);
      String tag = "example-" + UUID.randomUUID().toString().substring(0, 8);
      PlaceOrderParams order =
          PlaceOrderParams.builder()
              .exchange(Exchange.NSE)
              .tradingsymbol("SBIN-EQ")
              .quantity(1)
              .transactionType(TransactionType.BUY)
              .product(Product.CNC)
              .orderType(OrderType.LIMIT)
              .price(limit)
              .tag(tag)
              .build();
      if (!place) {
        System.out.println("Dry run: would buy 1 SBIN-EQ at " + limit + " with tag " + tag);
        System.out.println("Pass --place to send it (a test account only).");
        return;
      }

      String orderId;
      try {
        orderId = client.placeOrder(order);
      } catch (OrderRejectedException e) {
        System.err.println("Rejected: " + e.emsg());
        return;
      } catch (OrderStatusUnknownException e) {
        System.err.println("Outcome unknown. Look for tag " + tag + " in orders(); do not resend.");
        return;
      }
      System.out.println("Accepted: " + orderId);

      Thread.sleep(1000);
      for (OrderHistoryEntry entry : client.orderHistory(orderId)) {
        System.out.println("  " + entry.status() + " " + entry.rejectReason());
      }
      try {
        client.cancelOrder(orderId);
        System.out.println("Cancel accepted");
      } catch (OrderStatusUnknownException e) {
        System.err.println("Cancel outcome unknown: check orderHistory(" + orderId + ")");
      }
      for (Order o : client.orders()) {
        if (tag.equals(o.tag())) {
          System.out.println("Now " + o.status());
        }
      }
    }
  }
}
