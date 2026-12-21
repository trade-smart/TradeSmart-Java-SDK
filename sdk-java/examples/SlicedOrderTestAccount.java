import in.tradesmartonline.sdk.Prices;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.models.Quote;
import in.tradesmartonline.sdk.models.SlicedOrderResult;
import in.tradesmartonline.sdk.params.PlaceSlicedOrderParams;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * FOR A TEST ACCOUNT ONLY. Places one large NFO futures LIMIT buy as freeze-limit slices, at a
 * price 30% below the last price (far from the market), then prints what was placed. Cancel the
 * resting slices yourself afterwards (their order ids are printed).
 *
 * <p>A dry run unless you pass {@code --place}. Pass the contract's trading symbol, token and
 * quantity in trade units (a whole number of lots; take them from the script master). Never
 * MARKET.
 *
 * <p>Try it in the sandbox first (TradeSmart's test environment, not your live account): run {@code
 * java -jar tradesmart-<version>.jar login --sandbox} once, then run this with {@code
 * TRADESMART_ENVIRONMENT=sandbox} set in the same shell (see docs/sandbox.md). The first line it
 * prints names the environment.
 *
 * <pre>java ... SlicedOrderTestAccount.java TRADINGSYMBOL TOKEN QUANTITY [--place]</pre>
 */
public class SlicedOrderTestAccount {
  public static void main(String[] args) {
    if (args.length < 3) {
      System.err.println("Usage: SlicedOrderTestAccount TRADINGSYMBOL TOKEN QUANTITY [--place]");
      return;
    }
    String symbol = args[0];
    String token = args[1];
    long quantity = Long.parseLong(args[2]);
    boolean place = List.of(args).contains("--place");
    try (TradeSmart client = TradeSmart.fromEnv()) {
      // Before anything is sent: which account the order goes to.
      System.out.println(
          "Environment: " + client.apiEnvironment().wire() + " (REST " + client.config().baseUrl() + ")");
      Quote quote = client.quote(Exchange.NFO, token);
      if (quote.lastPrice() == null || quote.tickSize() == null) {
        System.err.println("No last price; try again during market hours");
        return;
      }
      BigDecimal limit =
          Prices.roundToTick(quote.lastPrice().multiply(new BigDecimal("0.70")), quote.tickSize());
      String tag = "slices-" + UUID.randomUUID().toString().substring(0, 8);
      PlaceSlicedOrderParams order =
          PlaceSlicedOrderParams.builder()
              .exchange(Exchange.NFO)
              .tradingsymbol(symbol)
              .quantity(quantity)
              .transactionType(TransactionType.BUY)
              .product(Product.NRML)
              .orderType(OrderType.LIMIT)
              .price(limit)
              .tag(tag)
              .maxSlices(10)
              .build();
      if (!place) {
        System.out.println("Dry run: would buy " + quantity + " " + symbol + " at " + limit);
        System.out.println("Pass --place to send it (a test account only).");
        return;
      }
      try {
        SlicedOrderResult result = client.placeSlicedOrder(order);
        System.out.println("Slices " + result.sliceQuantities() + ", placed " + result.orderIds());
        if (!result.complete()) {
          System.err.println(
              "Stopped with " + result.unsentQuantity() + " unsent: " + result.error());
        }
      } catch (OrderStatusUnknownException e) {
        SlicedOrderResult soFar = e.slicedResult();
        System.err.println(
            "A slice's outcome is unknown. Look for tag " + tag + " in orders(); do not resend."
                + (soFar == null ? "" : " Placed before it: " + soFar.orderIds()));
      }
    }
  }
}
