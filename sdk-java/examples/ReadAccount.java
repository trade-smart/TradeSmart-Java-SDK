import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.models.Holding;
import in.tradesmartonline.sdk.models.Limits;
import in.tradesmartonline.sdk.models.Order;
import in.tradesmartonline.sdk.models.Position;
import in.tradesmartonline.sdk.models.Trade;
import in.tradesmartonline.sdk.models.UserDetails;
import java.util.List;

/**
 * Reads your account (read-only): profile, funds, positions, holdings, today's orders and trades.
 * Uses the saved login (log in with {@code java -jar tradesmart-2.3.0.jar login} or any TradeSmart
 * SDK's login command) or the TRADESMART_CLIENT_ID and TRADESMART_ACCESS_TOKEN variables.
 */
public class ReadAccount {
  public static void main(String[] args) {
    try (TradeSmart client = TradeSmart.fromEnv()) {
      UserDetails profile = client.profile();
      System.out.println("Account " + profile.userId() + " (" + profile.uname() + ")");

      Limits limits = client.margins();
      System.out.println("Cash " + limits.cash() + ", margin used " + limits.marginused());

      List<Position> positions = client.positions();
      for (Position p : positions) {
        System.out.println(
            "Position " + p.tradingsymbol() + " net " + p.netQuantity() + " P&L " + p.realizedPnl());
      }
      List<Holding> holdings = client.holdings();
      System.out.println(holdings.size() + " holdings");

      List<Order> orders = client.orders();
      for (Order o : orders) {
        System.out.println(
            "Order " + o.orderId() + " " + o.tradingsymbol() + " " + o.status() + " " + o.tag());
      }
      List<Trade> trades = client.trades();
      System.out.println(trades.size() + " trades today");
    }
  }
}
