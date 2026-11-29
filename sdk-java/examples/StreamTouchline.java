import in.tradesmartonline.sdk.models.OrderUpdate;
import in.tradesmartonline.sdk.models.StreamMessage;
import in.tradesmartonline.sdk.models.TouchlineFeed;
import in.tradesmartonline.sdk.stream.StreamListener;
import in.tradesmartonline.sdk.stream.TradeSmartStream;
import java.time.Duration;
import java.util.List;

/**
 * Streams live prices and order updates for 60 seconds (read-only).
 *
 * <pre>java ... StreamTouchline.java [EXCH|TOKEN ...]   (default NSE|22)</pre>
 */
public class StreamTouchline {
  public static void main(String[] args) throws InterruptedException {
    StreamListener listener =
        new StreamListener() {
          @Override
          public void onTouchline(StreamMessage message) {
            if (message instanceof TouchlineFeed feed && feed.lastPrice() != null) {
              System.out.println(feed.exchange() + "|" + feed.token() + " " + feed.lastPrice());
            }
          }

          @Override
          public void onOrderUpdate(OrderUpdate update) {
            System.out.println("order " + update.orderId() + " " + update.status());
          }

          @Override
          public void onReconnect() {
            System.out.println("reconnected: read orders() again, updates are not replayed");
          }

          @Override
          public void onError(Throwable error) {
            System.err.println("stream error: " + error);
          }
        };
    List<String> instruments = args.length > 0 ? List.of(args) : List.of("NSE|22");
    try (TradeSmartStream stream = TradeSmartStream.fromEnv(listener)) {
      stream.start(); // returns once connected
      stream.subscribeTouchline(instruments);
      stream.subscribeOrders();
      Thread.sleep(Duration.ofSeconds(60).toMillis());
    } // close() stops the stream
  }
}
