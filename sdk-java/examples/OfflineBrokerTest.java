import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.analytics.ChainRow;
import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.OrderStatus;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.greeks.OptionGreeks;
import in.tradesmartonline.sdk.models.Quote;
import in.tradesmartonline.sdk.models.StreamMessage;
import in.tradesmartonline.sdk.models.TouchlineAck;
import in.tradesmartonline.sdk.models.TouchlineFeed;
import in.tradesmartonline.sdk.params.OptionGreeksParams;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import in.tradesmartonline.sdk.stream.LiveOptionChain;
import in.tradesmartonline.sdk.stream.StreamListener;
import in.tradesmartonline.sdk.stream.TradeSmartStream;
import in.tradesmartonline.sdk.testing.Drills;
import in.tradesmartonline.sdk.testing.OfflineBroker;
import in.tradesmartonline.sdk.testing.OfflineOrder;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Tests a strategy offline with the offline broker: no account, no keys, no network (a JUnit 5
 * test; copy it into your project's test folder). The strategy places a LIMIT buy when the price is
 * at or below 100. Nothing here touches a real account: the broker is local and the test decides
 * every price and fill.
 */
class OfflineBrokerTest {

  /** Your code: buy ACC-EQ when it is at or below 100. */
  static void myStrategy(TradeSmart client) {
    Quote quote = client.quote(Exchange.NSE, "22");
    BigDecimal last = quote.lastPrice();
    if (last != null && last.compareTo(new BigDecimal("100")) <= 0) {
      client.placeOrder(
          PlaceOrderParams.builder()
              .exchange(Exchange.NSE)
              .tradingsymbol("ACC-EQ")
              .quantity(10)
              .transactionType(TransactionType.BUY)
              .product(Product.MIS)
              .orderType(OrderType.LIMIT)
              .price("100")
              .tag("dip-buy-0001")
              .build());
    }
  }

  @Test
  void buysOnTheDipAndTheTestFillsTheOrder() {
    try (OfflineBroker broker = new OfflineBroker();
        TradeSmart client = broker.client()) {
      broker.addInstrument("NSE", "22", "ACC-EQ");
      broker.setQuote("NSE", "22", Map.of("lastPrice", "99.50"));

      myStrategy(client);
      assertEquals(1, broker.orders().size());
      OfflineOrder order = broker.orders().get(0);
      assertEquals("B", order.side());
      assertEquals(10, order.quantity());

      broker.fill(order.id(), "100");
      assertEquals(OrderStatus.COMPLETE, client.orders().get(0).status());
    }
  }

  @Test
  void doesNothingAboveTheLimit() {
    try (OfflineBroker broker = new OfflineBroker();
        TradeSmart client = broker.client()) {
      broker.addInstrument("NSE", "22", "ACC-EQ");
      broker.setQuote("NSE", "22", Map.of("lastPrice", "101"));
      myStrategy(client);
      assertEquals(0, broker.orders().size());
    }
  }

  /** A lost reply: the order IS booked, the call reports an unknown outcome, nothing is resent. */
  @Test
  void aLostReplyIsAnUnknownOutcomeAndTheOrderIsBookedOnce() {
    try (OfflineBroker broker = new OfflineBroker();
        TradeSmart client = broker.client(ClientConfig.builder().maxRetries(0).build())) {
      broker.addInstrument("NSE", "22", "ACC-EQ");
      broker.setQuote("NSE", "22", Map.of("lastPrice", "99.50"));
      broker.failNext("PlaceOrder", Drills.timeoutAfterSend());

      assertThrows(OrderStatusUnknownException.class, () -> myStrategy(client));
      assertEquals(1, broker.orders().size()); // look it up by its tag, never send it again
      assertEquals("dip-buy-0001", broker.orders().get(0).payload().get("remarks"));
    }
  }

  /** Options added to the broker feed optionGreeks and optionChainSnapshot. */
  @Test
  void greeksAndAChainSnapshotRunOffline() {
    LocalDate expiry = LocalDate.now(ZoneId.of("Asia/Kolkata")).plusDays(30);
    try (OfflineBroker broker = new OfflineBroker();
        TradeSmart client = broker.client()) {
      addOption(broker, "5001", "NIFTYTEST24000CE", expiry, "CE");
      addOption(broker, "5002", "NIFTYTEST24000PE", expiry, "PE");
      broker.setQuote("NFO", "5001", Map.of("lastPrice", "310.50", "oi", 1200));
      broker.setQuote("NFO", "5002", Map.of("lastPrice", "250.25", "oi", 1800));

      OptionGreeks g =
          client.optionGreeks(
              Exchange.NFO,
              "NIFTYTEST24000CE",
              OptionGreeksParams.builder().underlyingPrice("24000").build());
      assertEquals("ok", g.status());
      assertNotNull(g.iv());

      OptionChainSnapshot snapshot =
          client.optionChainSnapshot(Exchange.NFO, "NIFTYTEST24000CE", "24000", 1);
      assertEquals(2, snapshot.rows().size());
      assertEquals(0, new BigDecimal("1.5").compareTo(snapshot.pcr()));
    }
  }

  /**
   * A tick reaches a stream subscribed to the instrument. The stream comes from a broker client with
   * a 60 s heartbeat: with the broker's 0.5 s one, a stall of about a second on a busy machine makes
   * the stream reconnect, and a tick sent meanwhile is not replayed.
   */
  @Test
  void aTickReachesTheStream() throws InterruptedException {
    CountDownLatch subscribed = new CountDownLatch(1);
    CountDownLatch fed = new CountDownLatch(1);
    StreamListener listener =
        new StreamListener() {
          @Override
          public void onTouchline(StreamMessage message) {
            if (message instanceof TouchlineAck) {
              subscribed.countDown(); // the subscription's tk reply
            } else if (message instanceof TouchlineFeed) {
              fed.countDown(); // a tf update
            }
          }
        };
    try (OfflineBroker broker = new OfflineBroker();
        TradeSmart client = broker.client(ClientConfig.builder().heartbeatInterval(60).build());
        TradeSmartStream stream = TradeSmartStream.fromClient(client, listener)) {
      broker.addInstrument("NSE", "22", "ACC-EQ");
      stream.start();
      stream.subscribeTouchline("NSE|22");
      assertTrue(subscribed.await(5, TimeUnit.SECONDS));
      broker.tick("NSE", "22", Map.of("lastPrice", "99.90"));
      assertTrue(fed.await(5, TimeUnit.SECONDS));
    } // closes the stream, the client, then the broker
  }

  /**
   * A live option chain on a broker stream: its contracts come from the broker's script master and
   * its prices from ticks, with no REST call. The tick is pushed again until it arrives: a stream
   * from {@code broker.stream} has the broker's 0.5 s heartbeat, and a tick sent during a
   * reconnect is not replayed.
   */
  @Test
  void aLiveOptionChainRunsOffline() throws InterruptedException {
    LocalDate expiry = LocalDate.now(ZoneId.of("Asia/Kolkata")).plusDays(7);
    try (OfflineBroker broker = new OfflineBroker();
        TradeSmartStream stream = broker.stream(new StreamListener() {})) {
      for (int strike = 23900; strike <= 24100; strike += 50) {
        addOption(broker, "5" + strike + "1", "NIFTYTEST" + strike + "CE", expiry, "CE", strike);
        addOption(broker, "5" + strike + "2", "NIFTYTEST" + strike + "PE", expiry, "PE", strike);
      }
      stream.start();
      LiveOptionChain.Options options =
          LiveOptionChain.Options.builder().strike(24000).count(1).build();
      try (LiveOptionChain chain = stream.optionChain(Exchange.NFO, "NIFTY", options)) {
        assertEquals(2, chain.strikes().size());
        assertEquals(0, new BigDecimal("24000").compareTo(chain.strikes().get(0))); // 24000.00
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!lastPriceIs(chain, "5240001", "310.50")) {
          assertTrue(System.nanoTime() < deadline, "the tick reached the chain");
          broker.tick("NFO", "5240001", Map.of("lastPrice", "310.50"));
          Thread.sleep(200);
        }
        assertEquals(4, chain.snapshot().rows().size());
      }
      assertEquals(0, broker.requests().size()); // a live chain never calls REST
    }
  }

  private static boolean lastPriceIs(LiveOptionChain chain, String token, String price) {
    for (ChainRow row : chain.rows()) {
      if (row.token().equals(token)
          && row.lastPrice() != null
          && row.lastPrice().compareTo(new BigDecimal(price)) == 0) {
        return true;
      }
    }
    return false;
  }

  private static void addOption(
      OfflineBroker broker, String token, String symbol, LocalDate expiry, String type) {
    addOption(broker, token, symbol, expiry, type, 24000);
  }

  private static void addOption(
      OfflineBroker broker,
      String token,
      String symbol,
      LocalDate expiry,
      String type,
      int strike) {
    broker.addInstrument(
        OfflineBroker.Instrument.builder("NFO", token, symbol)
            .lotSize(75)
            .instrument("OPTIDX")
            .expiry(expiry)
            .strike(strike)
            .optionType(type)
            .underlying("NIFTY")
            .build());
  }
}
