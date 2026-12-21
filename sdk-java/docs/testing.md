# Testing your code

How to test a strategy or service that uses the SDK without a TradeSmart account, a network or an
open market, and how the SDK tests itself.

`in.tradesmartonline.sdk.testing.OfflineBroker` is a local TradeSmart that runs inside your test.
Your code uses the real `TradeSmart` and `AsyncTradeSmart` clients and the real streams; only the
server is local. You need no account, keys, network, static IP or open market. The broker never
decides a price or a fill: your test does. The later sections show simpler seams (your own
interface, your own local server) for cases the broker does not model.

## The offline broker

A complete JUnit 5 test (any test runner works the same way): set the market, create the client,
run your code, fill the order.

```java
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.OrderStatus;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.models.Quote;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import in.tradesmartonline.sdk.testing.OfflineBroker;
import in.tradesmartonline.sdk.testing.OfflineOrder;
import java.math.BigDecimal;
import java.util.Map;

class BuysOnTheDipTest {

  static void myStrategy(TradeSmart client) { // your code: buy ACC-EQ at or below 100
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
              .tag("dip-0001")
              .build());
    }
  }

  @org.junit.jupiter.api.Test
  void buysOnTheDip() {
    try (OfflineBroker broker = new OfflineBroker();
        TradeSmart client = broker.client()) { //       2. a real client, already logged in
      broker.addInstrument("NSE", "22", "ACC-EQ"); //    1. set the market
      broker.setQuote("NSE", "22", Map.of("lastPrice", "99.50"));
      myStrategy(client); //                             3. run your code
      OfflineOrder order = broker.orders().get(broker.orders().size() - 1); // 4. what it sent
      org.junit.jupiter.api.Assertions.assertEquals("B", order.side());
      org.junit.jupiter.api.Assertions.assertEquals(10, order.quantity());
      broker.fill(order.id(), "100"); //                 5. fill it
      org.junit.jupiter.api.Assertions.assertEquals(
          OrderStatus.COMPLETE, client.orders().get(0).status());
    }
  }
}
```

Nothing in the clients loads the `testing` package; only your test does. **Close the broker**
(try-with-resources, as above, or `close()`): it closes the streams it built, stops its stream server
and deletes its private script-master folder. A client or stream the broker built keeps it alive, so
a helper may return only `broker.client()`. A longer example with failure drills and the stream:
[`examples/OfflineBrokerTest.java`](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/examples/OfflineBrokerTest.java).

| Method | What it sets or does |
| --- | --- |
| `addInstrument(exchange, token, symbol)`, `addInstrument(OfflineBroker.Instrument)` | An instrument: search, `instruments()`, the script master, `securityInfo()`, option chains and Greeks all use it. `Instrument.builder(exchange, token, symbol)` sets `lotSize`, `tickSize`, `instrument`, `expiry`, `strike`, `optionType`, `underlying` and `extra(key, value)` |
| `setQuote(exchange, token, fields)` | `lastPrice`, `open`, `high`, `low`, `close`, `volume`, `oi`, `changePercent`, `bid`, `ask`, `bidQty`, `askQty` (or the API's own keys) |
| `tick(exchange, token, fields)` | Like `setQuote`, and pushes the change to subscribed streams |
| `setCandles(exchange, token, candles)` | The candles `historicalData()` and `dailyHistory()` return |
| `setFunds(wire)`, `setUser(wire)` | `margins()` and `profile()`, with the API's keys |
| `setHoldings(rows)`, `setPositions(rows)` | `holdings()` and the starting `positions()` |
| `setReply(endpoint, body)` | A fixed reply for one endpoint the broker does not model |
| `accept(id)`, `reject(id, message)`, `fill(id, price)`, `fill(id, price, quantity)`, `cancel(id)`, `trigger(id)` | Move an order through its lifecycle |
| `triggerGtt(alertId)` | Fire a pending GTT: its order is placed and the GTT becomes a triggered one |
| (no OCO triggering) | An OCO is placed, listed, modified and cancelled, but never fired: `triggerGtt` on an OCO throws `IllegalStateException`, as no fired OCO has been observed |
| `defaultPlace(mode)`, `defaultRejectMessage(message)` | How a new order is booked: `open` (default), `pending` or `reject` |
| `orders()`, `requests()`, `clientId()` | What your code sent: the orders (`OfflineOrder`, live views), every REST call (`OfflineRequest`, secrets masked) and the account id (`OFFLINE01` unless you pass one to the constructor) |
| `client()`, `client(ClientConfig)`, `asyncClient()`, `asyncClient(ClientConfig)` | Real clients, already logged in for 24 hours |
| `stream(listener)`, `asyncStream(options)` | Real streams wired to the broker (see below) |

`quote()` of an instrument with no `setQuote` is an `APIException` ("no data"); quote fields you do
not set are zero. A value that is not a number, or an unknown field name, throws an
`IllegalArgumentException`. Prices given to the broker (`fill`, `tickSize`, quote fields) are text,
a `BigDecimal` or a number.

Reads keep the production retry count with a 1 ms back-off, so a retried drill costs no real time;
orders are never retried. The client-side order rate limit (10 a second, 600 a minute, places,
modifies, cancels and exits counted together) still applies: a test that makes more than 600 order
calls a minute builds its client with `broker.client(ClientConfig.builder().orderRateLimitMaxWait(...).build())`.

### Failure drills

`broker.failNext(endpoint, drill)` arms one failure for the next call of that endpoint. It fires
once and at once (no test waits for a real timeout); drills armed for one endpoint fire in the order
they were armed. Build drills with `Drills`:

```java
import in.tradesmartonline.sdk.testing.Drills;
import in.tradesmartonline.sdk.testing.OfflineBroker;

try (OfflineBroker broker = new OfflineBroker();
    TradeSmart offline = broker.client(ClientConfig.builder().maxRetries(0).build())) {
  broker.addInstrument("NSE", "22", "ACC-EQ");
  broker.failNext("PlaceOrder", Drills.timeoutAfterSend()); // the order IS booked, the reply lost
  try {
    offline.placeOrder(
        PlaceOrderParams.builder()
            .exchange(Exchange.NSE)
            .tradingsymbol("ACC-EQ")
            .quantity(1)
            .transactionType(TransactionType.BUY)
            .product(Product.MIS)
            .orderType(OrderType.LIMIT)
            .price("100")
            .tag("test-0001")
            .build());
  } catch (OrderStatusUnknownException e) {
    System.out.println(broker.orders().size()); // 1: look the tag up, never resend
  }
}
```

| Drill | The next call of the endpoint |
| --- | --- |
| `Drills.reject(message)` | is answered `Not_Ok` with that `emsg` |
| `Drills.timeoutAfterSend()` | takes effect but the client gets a read timeout (an order: `OrderStatusUnknownException`) |
| `Drills.connectError()` | fails before anything is sent; nothing takes effect (`NetworkException`) |
| `Drills.rateLimit()`, `Drills.rateLimit(Duration retryAfter)` | is answered HTTP 429, with `Retry-After` when given |
| `Drills.serverError()`, `Drills.serverError(status, json)` | is an HTTP 5xx: an HTML page by default (an order: unknown outcome, a read: `ServerException`), a JSON `Not_Ok` with `json` true (an order: `OrderRejectedException`) |
| `Drills.badBody()` | gets a reply that is not JSON |
| `Drills.sessionExpired()` | is answered `Not_Ok` "Session Expired" with HTTP 401 (`AuthenticationException`) |

Pass `ClientConfig.builder().maxRetries(0).build()` to `client(...)` to see a read drill's error
instead of the SDK's own retry. A write is never retried.

### Greeks and analytics offline

Options added with `Instrument.builder(...)` (with `instrument`, `expiry`, `strike`, `optionType`
and `underlying`) feed the script master and option chains, so `optionGreeks`,
`optionChainSnapshot` and `buildup` run against the broker too; the example test does this. Adding
an instrument deletes that exchange's cached script master, so the next read gets the new list.

### The broker's stream

`broker.stream(listener)` gives a real `TradeSmartStream` (call `start()`), and
`broker.asyncStream(options)` a real `AsyncTradeSmartStream` (call `connect()`), both wired to the
broker's WebSocket server on `127.0.0.1` (a free port, started with the first client or stream).
Streams reconnect after about 1 ms and send a heartbeat every 0.5 s, so no reconnect waits in real
time.

[Live option chains](streaming.md#live-option-chains) work on these two streams: their contracts
come from the broker's script master (the options you added) and their values from `tick(...)`, and
`requests()` stays empty. Open chains on `broker.stream(listener)` or `broker.asyncStream(options)`:
a stream built with `TradeSmartStream.fromClient(broker.client(), listener)` cannot reach the
broker's script master. A tick pushed while the stream is reconnecting is not replayed, so a test
that waits for a value pushes the tick again until it arrives
([`examples/LiveOptionChainExample.java`](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/examples/LiveOptionChainExample.java)).

```java
import in.tradesmartonline.sdk.testing.OfflineBroker;

CountDownLatch subscribed = new CountDownLatch(1);
List<StreamMessage> ticks = new CopyOnWriteArrayList<>();
try (OfflineBroker broker = new OfflineBroker()) {
  broker.addInstrument("NSE", "22", "ACC-EQ");
  TradeSmartStream stream =
      broker.stream(
          new StreamListener() {
            @Override
            public void onTouchline(StreamMessage message) {
              if (message instanceof TouchlineAck) {
                subscribed.countDown(); // the subscription's tk reply
              } else {
                ticks.add(message); // tf updates
              }
            }
          });
  stream.start();
  stream.subscribeTouchline("NSE|22"); // sends the request and returns
  subscribed.await(5, TimeUnit.SECONDS);
  broker.tick("NSE", "22", Map.of("lastPrice", "99.90")); // a tf message reaches ticks
} // close() stops the stream too
```

`broker.tick(exchange, token, fields)` takes the fields of `setQuote` and sends a touchline (`tf`)
and a depth (`df`) message to the streams subscribed to that instrument. Order changes reach streams
subscribed with `subscribeOrders()` as `om` messages and fills reach `subscribePositions()` as `pm`
messages, in the order they happened. An order subscription has no reply (the API documents none):
to know it is active, subscribe to something with a reply after it, for example
`subscribePositions()`, and wait for its message.

On a loaded machine (a busy CI runner, a long GC pause) a stall of about 1 s makes a stream with
the broker's 0.5 s heartbeat detect silence and reconnect; order, position and tick messages sent
while it reconnects are not replayed, as on the real stream. For a test that waits for a
pushed message, build the stream from a broker client with a longer heartbeat:
`TradeSmartStream.fromClient(broker.client(ClientConfig.builder().heartbeatInterval(60).build()), listener)`
(an async stream: `AsyncTradeSmartStream.Options.builder().config(...)`). Any value other than the
30 s default works; the default is replaced by the broker's 0.5 s. `broker.close()` does not close
a stream built this way, so close it yourself (try-with-resources), as
[`examples/OfflineBrokerTest.java`](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/examples/OfflineBrokerTest.java)
does.

| Stream drill | What happens |
| --- | --- |
| `broker.dropStream()` | Cuts every stream connection; the real stream reconnects and subscribes again |
| `broker.refuseStreamLogin()` | The next stream login is refused (`AuthenticationException`) |
| `broker.silenceStream()` / `broker.resumeStream()` | Stops / restarts answering heartbeats; the stream notices the silence in about 1 s and reconnects |

**One stream per login is not enforced.** The broker keeps every stream open, where TradeSmart closes
the older stream of a login ([Streaming](streaming.md)). Use one stream in your code, even if two work in a test.

### Closing the broker

- `close()` closes every stream the broker built (waiting up to `OfflineBroker.CLOSE_TIMEOUT`, 5 s,
  in all), stops the stream server and deletes the private script-master folder. It is idempotent.
  Afterwards no client or stream can be built; a client built before keeps answering REST calls
  (they never leave the process), but its script-master folder is gone.
- Do not call `close()` from inside a callback of a TradeSmartStream the broker built (its
  listener's `onTouchline`, `onOrderUpdate`, ...): that stream cannot finish stopping from its own
  callback thread, so it is left not cleanly closed. Close the broker from your test's thread.
- A broker you never close is cleaned up once it and every client and stream built from it are
  unreachable and the garbage collector runs its `Cleaner`. The `Cleaner` does not run at JVM exit,
  so a short JVM that never closes its brokers can leave `tradesmart-offline-*` folders in the
  temporary directory. Close the broker (try-with-resources).
- Every thread the broker starts is a daemon, so it never keeps the JVM running.

### On the module path

The offline broker needs no extra module: its stream server is the SDK's own, on plain sockets.
Only the login command's callback server uses the JDK's `com.sun.net.httpserver`, which the SDK's
module declares `requires static jdk.httpserver`; running that command from the module path needs
`--add-modules jdk.httpserver` ([The login command](login.md#on-the-module-path)). A modular test
reads the broker with `requires in.tradesmartonline.sdk;` (the `testing` package is exported).

## Assumed shapes

The offline broker's replies use the API's documented field names and the reply shapes the SDK is
tested against. The details below are not confirmed by TradeSmart yet. The offline broker assumes
them, and this list will change when TradeSmart confirms them.

- Order history report types: `NewAck`, `New`, `Replaced`, `Fill`, `Canceled`, `Rejected`.
- A new order sends two order updates: `NewAck`, then `New`. `trigger()` sends `New`.
- An accepted stop-loss order is `TRIGGER_PENDING`. A partly filled order modified to `SL-LMT` is
  `TRIGGER_PENDING` too.
- Order history is newest first (as seen live). The trade book is in fill order, oldest first.
- `exitOrder()` (`ExitSNOOrder`) cancels the whole cover or bracket order. The offline broker models
  no stop-loss or target legs, so your test fills any square-off itself. Its error texts ("Order not
  found to Exit", "order is not a cover or bracket order", "order is not open to exit") are the
  offline broker's own.
- The body of an HTTP 429 (`Drills.rateLimit`) and of `Drills.serverError(status, true)` is a JSON
  `Not_Ok`; TradeSmart does not document these bodies. A 5xx without JSON is
  `OrderStatusUnknownException` on an order.
- Average prices have 2 decimals.
- Modifying an unknown order: "Order not found to Modify". Modifying to a quantity not above the
  filled quantity: "quantity must be more than the filled quantity N".
- Cancelling or modifying a closed order is refused at once. (Live, NSE first acknowledged such a
  cancel and then refused it in the order book.)
- An instrument with no `setQuote` answers `quote()` with the "no data" error.
- Holdings are a list with one record per row you set (missing amounts are zero); the API's shape
  for a non-empty holdings list is not confirmed.

## Keep the SDK behind your own interface

The simplest seam is your own: let your strategy depend on a small interface of the calls it needs,
implemented once with a `TradeSmart` client and replaced in tests by a fake.

```java
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import java.math.BigDecimal;
import java.util.concurrent.atomic.AtomicLong;

interface Broker {
  String buy(String symbol, long quantity, BigDecimal limit);
}

final class TradeSmartBroker implements Broker {
  private final TradeSmart client;
  private final AtomicLong orders = new AtomicLong(); // a unique tag per order

  TradeSmartBroker(TradeSmart client) {
    this.client = client;
  }

  @Override
  public String buy(String symbol, long quantity, BigDecimal limit) {
    return client.placeOrder(
        PlaceOrderParams.builder()
            .exchange(Exchange.NSE)
            .tradingsymbol(symbol)
            .quantity(quantity)
            .transactionType(TransactionType.BUY)
            .product(Product.CNC)
            .orderType(OrderType.LIMIT)
            .price(limit)
            .tag("strategy-" + symbol + "-" + orders.incrementAndGet())
            .build());
  }
}
```

The SDK's classes are `final` (the clients, the records), so mock your interface rather than the
SDK.

## A local HTTP server

To test the real client against replies you write yourself, point it at a server on your own
machine. Every REST call is a `POST {baseUrl}/{Endpoint}` with the form body `jData=<json>`; the
reply is JSON. The JDK's own `com.sun.net.httpserver` is enough:

```java
import com.sun.net.httpserver.HttpServer;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TradeSmart;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

public class LocalServerTest {
  public static void main(String[] args) throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/NorenWClientAPIv2/Limits",
        exchange -> {
          byte[] body = "{\"stat\":\"Ok\",\"cash\":\"100000.00\"}".getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
          }
        });
    server.start();
    try {
      ClientConfig config =
          ClientConfig.builder()
              .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/NorenWClientAPIv2")
              .build();
      TradeSmart.Options options =
          TradeSmart.Options.builder().accessToken("test-access-token").config(config).build();
      try (TradeSmart client = new TradeSmart("TEST123", options)) {
        System.out.println(client.margins().cash()); // 100000.00
      }
    } finally {
      server.stop(0);
    }
  }
}
```

Use synthetic values only (`TEST123`, `test-access-token`): never a real token or account id in a
test or fixture. A plain `String` token is never checked for expiry, so tests do not depend on the
clock.

## `fromEnv` in tests

`ClientConfig.builder().environment(...)` replaces the process environment that `fromEnv` reads, so a
test can set the `TRADESMART_*` variables without touching the real ones. Point
`TRADESMART_TOKEN_FILE` at a temporary folder so a test never reads your real saved login:

```java
Path folder = java.nio.file.Files.createTempDirectory("tradesmart-test");
Map<String, String> env =
    Map.of(
        "TRADESMART_CLIENT_ID", "TEST123",
        "TRADESMART_ACCESS_TOKEN", "test-access-token",
        "TRADESMART_TOKEN_FILE", folder.resolve("token.json").toString());
ClientConfig config = ClientConfig.builder().environment(env::get).build();
try (TradeSmart fromTestEnv = TradeSmart.fromEnv(config)) {
  System.out.println(fromTestEnv.clientId()); // TEST123
}
```

## Never place real orders in automated tests

Run order code against the offline broker, a fake or a local server. Live tests that place orders
belong only on a designated test account, behind their own opt-in, with LIMIT prices far from the
market, and never on a funded account.

## Offline broker or sandbox

The offline broker and TradeSmart's sandbox answer different questions: the broker is a local server
inside your test (no account, keys or network; fills and failures on demand), the sandbox is TradeSmart's
own test environment (an end-to-end check against its real systems; fills only against an opposite
order). Keep both: the broker for fast tests and failure drills, the sandbox for a final run. See
[The sandbox](sandbox.md#sandbox-or-offline-broker). A test that builds a client with `fromEnv()` should
also point `TRADESMART_SANDBOX_TOKEN_FILE` at an empty temporary folder (and leave `TRADESMART_ENVIRONMENT` unset), or build the
client explicitly.

## The SDK's own tests

The SDK runs its whole test suite in Docker (nothing is installed on your computer); see
[CONTRIBUTING.md](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/CONTRIBUTING.md).
The default run has no network except loopback, and points every saved-login and cache folder at an
empty temporary folder. It covers:

- every **conformance vector** of the shared behaviour contract (the same files the Python and
  JavaScript SDKs pass), loaded with the SDK's own JSON reader; a vector file without a test is a
  failure;
- **integration tests** against loopback HTTP and WebSocket servers and the offline broker, over
  every shared test fixture;
- the **documentation**: every Java block of `README.md` and `docs/` and every file in `examples/`
  is compiled against the SDK;
- **public text**: no file names another broker, private material or anything shaped like a token.

The live suite is opt-in and read-only (`TRADESMART_LIVE_TESTS=1`); a test scans it for
state-changing calls.
