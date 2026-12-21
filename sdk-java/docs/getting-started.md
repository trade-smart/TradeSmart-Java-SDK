# Your first order in 10 minutes

A step-by-step path with the TradeSmart SDK for Java: get API access, add the dependency, log in,
make a first call, find an instrument, and place, check, modify and cancel one order.

Trading involves real money. Every code block that places, modifies or cancels an order changes
your real account: run those only on the sandbox (or a test account), or with prices far from the
market as shown here. Blocks that only read are marked "read-only". Every Java block on this page is a complete
program: copy it into a `.java` file of its own name, and run it with `java -cp <the jars> Name.java`
(Java 17 runs a single source file directly) or from your build.

> **Try it in the sandbox first?** TradeSmart runs a sandbox, a test environment that is not your live
> account. Get sandbox access (it replaces step 1), log in with `java -jar tradesmart-2.3.0.jar login
> --sandbox` (instead of step 3), and build each client with
> `TradeSmart.fromEnv(ClientConfig.builder().apiEnvironment(ApiEnvironment.SANDBOX).build())`; the
> other steps then work unchanged. Check that `client.apiEnvironment()` prints `SANDBOX` before step 6.
> See [The sandbox](sandbox.md).

## 1. Get API access

No TradeSmart account yet? [Open one online](https://signup.tradesmartonline.in/?utm_source=JavaSDK&utm_medium=Organic&utm_campaign=SDK_Open_Demat&utm_content=getting_started&channel=Organic&platform=web) first.

You need a TradeSmart trading account and an **API application** that you create yourself on the
TradeSmart web platform. For personal use this is self-service, free and immediate. It is a one-time
step in your browser, not in code.

1. Log in at <https://web.tradesmartonline.in> with your user ID, password and two-factor code, then
   open the **API Dashboard** (profile menu, **Tools**, **API**, or <https://web.tradesmartonline.in/api>).
2. Fill in **Generate New API Key**: a **Name** for your app, the **Primary IP Address** (the public
   static IP of the machine that will run your code), an optional secondary IP, and the **Redirect
   URL**. For the command-line login on your own computer use `http://127.0.0.1:8080/callback`.
   Tick the API terms and press **Generate API Key**.
3. TradeSmart requires a registered static IP. A server with a fixed IP is best; home connections
   often change theirs. Requests from other IPs may be refused.
4. The dashboard then lists **App ID** and **Secret Key** under **Active Credentials**.

| Credential | What it is | Keep it |
| --- | --- | --- |
| **Client ID** | Your TradeSmart trading account id | Not secret |
| **App Key** | Identifies your app on the login page. The dashboard calls it "App ID"; the API and this SDK call it the App Key | Private: do not publish it |
| **Secret Key** | Proves that the token request comes from you | Secret: never share it, never put it in code |

If a key leaks, remove the app on the API Dashboard and create a new one.

## 2. Add the SDK

You need **Java 17 or newer** (17, 21, 25 and the current release are tested). Maven:

```xml
<dependency>
  <groupId>in.tradesmartonline</groupId>
  <artifactId>tradesmart</artifactId>
  <version>2.3.0</version>
</dependency>
```

Gradle: `implementation("in.tradesmartonline:tradesmart:2.3.0")`. The SDK depends on `org.slf4j:slf4j-api` (logging) and `org.jspecify:jspecify` (nullness
annotations, not needed at run time) and on nothing else. Kotlin users import the package as
`` `in`.tradesmartonline.sdk `` (`in` is a Kotlin keyword). Check the install:

```java
import in.tradesmartonline.sdk.Version;

public class CheckInstall {
  public static void main(String[] args) {
    System.out.println(Version.VERSION); // 2.3.0
  }
}
```

## 3. Log in once a day

TradeSmart access tokens are valid until the **next 06:00 IST**, so you log in once per trading
day, on the machine that will trade.

Log in with the SDK's own login command. The jar is the command; no other jar is needed:

```
java -jar tradesmart-2.3.0.jar login
```

It asks for your Client ID, App Key and Secret Key (the keys are not shown as you type; it also
reads `TRADESMART_CLIENT_ID`, `TRADESMART_APP_KEY` and `TRADESMART_SECRET_KEY`), opens the TradeSmart
login page in your browser and waits up to 120 s for the redirect to
`http://127.0.0.1:8080/callback`. If no browser opens, or with `--no-browser`, paste the `code` from
the address bar (or the whole URL) when asked. After a successful login it saves the App Key and
Secret Key you typed in `credentials.json` next to the token file (readable only by you, not
encrypted; `--no-save-keys` skips it), so the next day's login asks only for the browser step.
`java -jar tradesmart-2.3.0.jar logout` removes the saved login (add `--forget-keys` to remove the
saved keys too), and `token-path` prints where the login is saved. Exit codes: 0 success, 1 login
failed or cancelled, 2 usage or configuration error. Every option, Docker and the module path:
[The login command](login.md).

Every TradeSmart SDK's login command saves the same files, so a login made with any of them serves
every SDK:

| SDK | Login command |
| --- | --- |
| Python | `python -m tradesmart login` |
| JavaScript | `npx tradesmart login` |
| Java | `java -jar tradesmart-2.3.0.jar login` |
| .NET | `dnx TradeSmart.Tool login` |
| Go | `go run github.com/trade-smart/TradeSmart-Go-SDK/v2/cmd/tradesmart@v2.3.0 login` (or `tradesmart login` after `go install`) |
| Rust | `tradesmart login` (after `cargo install tradesmart-cli`) |

The token is saved in a file only your user can read (`%APPDATA%\tradesmart\token.json` on Windows,
`~/.config/tradesmart/token.json` on Linux and macOS, or the path in `TRADESMART_TOKEN_FILE`). The
Java SDK finds it with `TradeSmart.fromEnv()`. Other ways to supply credentials:

- Set `TRADESMART_CLIENT_ID` and `TRADESMART_ACCESS_TOKEN` in the environment (both are needed).
- Log in from your own code with the App Key, Secret Key and the one-time code
  ([Your own login flow](#your-own-login-flow)).

### Your own login flow

A web application that other people log into sends the browser to `loginUrl()`; TradeSmart then
redirects to your Redirect URL with a single-use `code`, which `generateSession()` exchanges for a
token (never retried; the code is spent after one try).

```java
import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.TradeSmart;

public class OwnLoginFlow {
  public static void main(String[] args) {
    TradeSmart.Options options =
        TradeSmart.Options.builder()
            .appKey("YOUR_APP_KEY")
            .secretKey(System.getenv("TRADESMART_SECRET_KEY"))
            .build();
    try (TradeSmart client = new TradeSmart("YOUR_CLIENT_ID", options)) {
      System.out.println("Open this address in a browser: " + client.loginUrl());
      // ... the user logs in; your Redirect URL handler receives ?code=... ...
      String code = "THE_CODE_FROM_THE_REDIRECT";
      AccessToken token = client.generateSession(code); // stored on the client; also returned
      System.out.println(token); // the token itself is masked: access_token=***
    }
  }
}
```

Tokens and keys are masked everywhere they could be printed (`toString()`, exception messages and
logs). Never commit them.

## 4. Your first call

Read-only:

```java
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.models.Limits;
import in.tradesmartonline.sdk.models.UserDetails;

public class FirstCall {
  public static void main(String[] args) {
    try (TradeSmart client = TradeSmart.fromEnv()) { // the saved login, or TRADESMART_* variables
      UserDetails profile = client.profile();
      System.out.println("Logged in as " + profile.uname() + " (" + profile.userId() + ")");
      Limits margins = client.margins();
      System.out.println("Cash: " + margins.cash());
    } // close() releases the connections and threads
  }
}
```

Prices and money are `BigDecimal` values, never `double`. Fields TradeSmart did not send are `null`
(annotated `@Nullable`), and lists are never `null`. `AsyncTradeSmart` has the same methods, each
returning a `CompletableFuture`.

## 5. Find an instrument

An instrument is identified by its exchange and its **token** (a string such as `"3045"`). Search by
text, or read the whole script master ([Instruments](instruments.md)). Read-only:

```java
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.models.Quote;
import in.tradesmartonline.sdk.models.ScripMatch;
import java.util.List;

public class FindInstrument {
  public static void main(String[] args) {
    try (TradeSmart client = TradeSmart.fromEnv()) {
      List<ScripMatch> matches = client.searchInstruments("SBIN");
      for (ScripMatch m : matches.subList(0, Math.min(5, matches.size()))) {
        System.out.println(m.exchange() + " " + m.tradingsymbol() + " token " + m.token());
      }
      for (ScripMatch m : matches) {
        if ("NSE".equals(m.exchange()) && "SBIN-EQ".equals(m.tradingsymbol()) && m.token() != null) {
          Quote quote = client.quote(Exchange.NSE, m.token());
          System.out.println("Last price " + quote.lastPrice() + ", tick " + m.tickSize());
          break;
        }
      }
    }
  }
}
```

## 6. Place your first order, safely

**This places a real order.** Use the sandbox (or a test account). The order below is a one-share LIMIT buy at a price
far below the market, so it should rest unfilled. TradeSmart does not accept MARKET orders from the
API. Prices must be on the instrument's tick grid: `Prices.roundToTick` rounds a price to it.

```java
import in.tradesmartonline.sdk.Prices;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.errors.OrderRejectedException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import java.math.BigDecimal;

public class FirstOrder {
  public static void main(String[] args) {
    try (TradeSmart client = TradeSmart.fromEnv()) {
      // A test account only, and a price far from the market.
      BigDecimal price = Prices.roundToTick(new BigDecimal("250.03"), new BigDecimal("0.05"));
      String tag = "first-order-0001"; // unique per order; sent as `remarks`, returned on the order
      PlaceOrderParams order =
          PlaceOrderParams.builder()
              .exchange(Exchange.NSE)
              .tradingsymbol("SBIN-EQ")
              .quantity(1)
              .transactionType(TransactionType.BUY)
              .product(Product.CNC)
              .orderType(OrderType.LIMIT)
              .price(price)
              .tag(tag)
              .build();
      try {
        String orderId = client.placeOrder(order);
        System.out.println("Accepted: order id " + orderId + " (accepted is not filled)");
      } catch (OrderRejectedException e) {
        System.err.println("Rejected: " + e.emsg()); // definite: nothing was placed
      } catch (OrderStatusUnknownException e) {
        // It may exist. Look for the tag in orders(); never send the order again.
        long found = client.orders().stream().filter(o -> tag.equals(o.tag())).count();
        System.err.println("Outcome unknown; orders with this tag: " + found);
      }
    }
  }
}
```

`placeOrder` returns the order id only when TradeSmart accepted the request. It is never retried,
and an unclear outcome (a timeout after sending, a dropped connection, an unreadable answer) throws
`OrderStatusUnknownException`: see [Orders](orders.md#recovery-tag-every-order-never-resend-blindly).
Every SDK exception is unchecked (`TradeSmartException extends RuntimeException`).

## 7. Check the status

The order's row in today's order book (`orders()`, one row per order) holds its current status:

```java
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.OrderStatus;
import in.tradesmartonline.sdk.models.Order;
import in.tradesmartonline.sdk.models.OrderHistoryEntry;
import java.util.List;

public class CheckStatus {
  private static final List<OrderStatus> FINAL =
      List.of(OrderStatus.COMPLETE, OrderStatus.CANCELED, OrderStatus.REJECTED);

  public static void main(String[] args) {
    try (TradeSmart client = TradeSmart.fromEnv()) {
      String orderId = "THE_ORDER_ID";
      Order row =
          client.orders().stream()
              .filter(o -> orderId.equals(o.orderId()))
              .findFirst()
              .orElse(null);
      if (row == null) {
        System.out.println("Not in the order book yet; look again in a moment");
      } else {
        boolean done = row.status() != null && FINAL.contains(row.status());
        System.out.println(row.status() + (done ? " (final)" : "") + ", filled " + row.filledQuantity());
      }
      for (OrderHistoryEntry entry : client.orderHistory(orderId)) {
        System.out.println("  history: " + entry.status() + " " + entry.rejectReason());
      }
    }
  }
}
```

## 8. Modify, then cancel

`modifyOrder` needs the order's exchange, symbol, quantity, price, type and product again. **This
changes a real order** (a test account only).

```java
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.params.ModifyOrderParams;

public class ModifyThenCancel {
  public static void main(String[] args) {
    try (TradeSmart client = TradeSmart.fromEnv()) {
      String orderId = "THE_ORDER_ID";
      client.modifyOrder(
          orderId,
          ModifyOrderParams.builder()
              .exchange(Exchange.NSE)
              .tradingsymbol("SBIN-EQ")
              .quantity(1)
              .price("250.10") // still far from the market
              .orderType(OrderType.LIMIT)
              .product(Product.CNC)
              .tag("first-order-0001")
              .build());
      client.cancelOrder(orderId); // cancel it by id
    }
  }
}
```

## 9. Watch order updates live

Instead of polling `orders()`, subscribe to order updates on the stream ([Streaming](streaming.md)):

```java
import in.tradesmartonline.sdk.models.OrderUpdate;
import in.tradesmartonline.sdk.stream.StreamListener;
import in.tradesmartonline.sdk.stream.TradeSmartStream;
import java.time.Duration;

public class WatchOrders {
  public static void main(String[] args) throws InterruptedException {
    StreamListener listener =
        new StreamListener() {
          @Override
          public void onOrderUpdate(OrderUpdate update) {
            System.out.println(update.orderId() + " " + update.status() + " " + update.tag());
          }
        };
    try (TradeSmartStream stream = TradeSmartStream.fromEnv(listener)) {
      stream.start(); // returns once connected
      stream.subscribeOrders();
      Thread.sleep(Duration.ofSeconds(30).toMillis());
    } // close() stops the stream
  }
}
```

In the sandbox, build the stream with `TradeSmartStream.fromClient(client, listener)` from your sandbox
client, or pass it the same config: a bare `fromEnv(listener)` gives a production stream unless
`TRADESMART_ENVIRONMENT=sandbox` is set where it runs. `stream.apiEnvironment()` tells you which.

## 10. If something goes wrong

| What you see | What it means and what to do |
| --- | --- |
| `ConfigurationException` mentioning a login | No saved login and no token in the environment: log in (step 3) |
| `AuthenticationException` | The token is missing, expired (tokens end at 06:00 IST) or refused: log in again |
| `RequestValidationException` | A parameter is wrong; nothing was sent. `errors()` lists the wire keys, never the values |
| `OrderRejectedException` | TradeSmart refused the order; `emsg()` says why. Definite: nothing was placed |
| `OrderStatusUnknownException` | The order may exist. Find it by its tag in `orders()`; do not resend |
| `NetworkException`, `RequestTimeoutException` before sending | Nothing was sent; reads are retried for you, a write may be tried again by you |
| `CancellationException` | Your thread was interrupted or your future cancelled ([Threads and cancellation](threads-and-cancellation.md)) |
| Refused from an IP address | The static IP registered on the API Dashboard differs from the machine's public IP |

More: [Errors](errors.md).

## Next steps

- [Orders](orders.md): every order call, validation, GTT, sliced orders, recovery.
- [Streaming](streaming.md): live prices and order updates.
- [Instruments](instruments.md): the script master.
- [Option Greeks](greeks.md) and [Option analytics](analytics.md): IV, Greeks, PCR, max pain, buildup.
- [Testing your code](testing.md): the offline broker, for strategy tests with no account or network.
- [Configuration](configuration.md): settings, environment variables, rate limits and retries.
- [Examples](https://github.com/trade-smart/TradeSmart-Java-SDK/tree/main/sdk-java/examples).
