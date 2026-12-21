# Orders

Placing, modifying, cancelling and exiting orders with the TradeSmart SDK for Java; GTT (good till
triggered) and OCO (target and stop-loss) orders; how to read an order's status; and how to recover safely when the network fails at
the wrong moment. New to the SDK? Start with [Your first order in 10 minutes](getting-started.md).

Every code block on this page uses real SDK calls with placeholder values, and **running one that
places, modifies or cancels an order changes your real account**: run them on a test account only,
with prices far from the market. `client` is a `TradeSmart`; the imports are those listed in the
[guide's introduction](README.md#about-the-code-on-these-pages).

## The order calls

| Call | What it does | Returns |
| --- | --- | --- |
| `client.placeOrder(params)` | New order (`PlaceOrder`) | the order id |
| `client.modifyOrder(orderId, params)` | Change price, quantity, type or trigger of an open order (`ModifyOrder`) | the order id |
| `client.cancelOrder(orderId)` | Cancel an open order (`CancelOrder`) | the order id |
| `client.exitOrder(orderId, product)` | Exit a cover (`CO`) or bracket (`BO`) order (`ExitSNOOrder`) | the order id |
| `client.orderMargin(params)` | The margin an order would need (`GetOrderMargin`); a read, nothing is placed | an `OrderMargin` |
| `client.placeSlicedOrder(params)` | One large order as freeze-limit slices ([Sliced orders](#sliced-orders)) | a `SlicedOrderResult` |
| `client.placeGtt` / `modifyGtt` / `cancelGtt` | GTT orders ([GTT orders](#gtt-orders)) | the alert id (a `String`) |
| `client.placeOco` / `modifyOco` / `cancelOco` | OCO (target and stop-loss) orders ([OCO orders](#oco-orders)) | the alert id (a `String`) |

`AsyncTradeSmart` has the same calls, each returning a `CompletableFuture` of the same type.

**An acknowledgement is not an execution.** Each call returns once TradeSmart's order system has
_accepted the request_. Whether the order is open, filled, cancelled or rejected by the exchange is
confirmed with `client.orderHistory(orderId)`, `client.orders()` or live order updates on the
[stream](streaming.md).

Required values that identify the order (`orderId`) are positional; everything else goes into one
parameters object built with a builder (`PlaceOrderParams.builder()...build()`). A setter name the
SDK does not know does not compile, so a typo such as `triggerprice` cannot silently drop your stop
price. `build()` checks nothing: the call validates the values, before anything is sent. A parameters
object is immutable and can be reused.

### Place

```java
String orderId =
    client.placeOrder(
        PlaceOrderParams.builder()
            .exchange(Exchange.NSE)
            .tradingsymbol("SBIN-EQ")
            .quantity(1) // trade units (NFO: units, not lots)
            .transactionType(TransactionType.BUY)
            .product(Product.CNC)
            .orderType(OrderType.LIMIT)
            .price("250.05") // far from the market; see "Prices and quantities"
            .validity(Validity.DAY) // the default
            .tag("mystrat-0001") // unique per order; see Recovery
            .build());
System.out.println(orderId);
```

Enum setters take the constant (`Exchange.NSE`) or the word as text in any case (`"nse"`, `"cnc"`,
`"buy"`). Optional parameters: `triggerPrice`, `disclosedQuantity`, `amo`, `tag`, `bookLossPrice`,
`bookProfitPrice`, `trailPrice`, `marketProtection`, `algoId`.

### Modify

`modifyOrder` sends the whole order again. `price` is required for `LIMIT` and `SL`; a market type
without a price is sent with `0`.

```java
client.modifyOrder(
    "THE_ORDER_ID",
    ModifyOrderParams.builder()
        .exchange(Exchange.NSE)
        .tradingsymbol("SBIN-EQ")
        .quantity(2)
        .price("250.10")
        .orderType(OrderType.LIMIT)
        .product(Product.CNC)
        .build());
```

**A modify that returns is not a changed order.** `modifyOrder()` returns once TradeSmart
acknowledges the request (`stat: Ok`); the reply does not say whether the order changed. On the
production server a modify can be acknowledged and leave the order exactly as it was, with no
refusal in its order history (seen twice on 28 Nov 2026, a futures and an options order; one new
price was at the circuit limit); a modify can also be applied only in part (in the sandbox a change from
`LIMIT` to `SL-LMT` kept the type and stored the trigger). Confirm the change before relying on it:
compare each field you changed with the order's row in `client.orders()` (one row per order) or with
the order's update on the stream; `client.orderHistory(orderId)` may show no new entry, even
when part of the change was applied.

### Cancel and exit

```java
client.cancelOrder("THE_ORDER_ID");
client.exitOrder("THE_CO_OR_BO_ORDER_ID", Product.CO); // only for CO and BO orders
```

Order ids are `String`s, so ids such as `"00022"` keep their zeros.

### Price-band refusals

When `placeOrder`, `modifyOrder` or `exitOrder` (and `PlaceMultiOrder` through `request()`) is
refused because the price is outside the allowed band, the SDK throws `PriceBandException`, a
subclass of `OrderRejectedException`: code that catches `OrderRejectedException` still catches it.
TradeSmart sends no error code for this, so the SDK recognises the texts seen in its responses
(ASCII letter case ignored): the exchange's LPP band (`... out of the current LPP range`,
`... IS BEYOND LPP LIMIT`) and the circuit limits (`RED:RULE:{Check circuit limit ...}`,
`... BEYOND CIRCUIT LIMITS ...`). Any other refusal stays `OrderRejectedException`, and the GTT,
OCO and cancel calls never throw `PriceBandException`. Like every refusal it is definitive:
nothing was placed and nothing is retried. In `placeSlicedOrder` a price-band slice is recorded as
the result's `error()` and no further slice is sent.

```java
try {
  String orderId =
      client.placeOrder(
          PlaceOrderParams.builder()
              .exchange(Exchange.NFO)
              .tradingsymbol("NIFTY26DEC26000CE")
              .quantity(65)
              .transactionType(TransactionType.SELL)
              .product(Product.NRML)
              .orderType(OrderType.LIMIT)
              .price("0.10")
              .build());
} catch (PriceBandException e) { // LPP band or circuit limit: re-price before sending again
  System.err.println("price band: " + e.emsg());
} catch (OrderRejectedException e) { // any other refusal (margin, market closed, ...)
  System.err.println("rejected: " + e.emsg());
}
```

The same text can also arrive after the order was acknowledged, as the `rejectReason()` of a
`REJECTED` order in the book. `Rejections.kind(text)` classifies it: `"price_band"` for a
price-band text, else `null` (also for a `null` or empty text).

```java
for (Order order : client.orders()) {
  if (OrderStatus.REJECTED.equals(order.status())
      && Rejections.PRICE_BAND.equals(Rejections.kind(order.rejectReason()))) {
    System.out.println(order.orderId() + " refused for its price: " + order.rejectReason());
  }
}
```

### Cover and bracket orders

A cover order (`Product.CO`) needs `bookLossPrice`; a bracket order (`Product.BO`) needs
`bookLossPrice` and `bookProfitPrice`; `trailPrice` is optional on both.

### After-market orders (AMO)

Call `.amo(true)`. It is always sent (`Yes` or `No`).

### Margin before you order

```java
OrderMargin margin =
    client.orderMargin(
        OrderMarginParams.builder()
            .exchange(Exchange.NSE)
            .tradingsymbol("SBIN-EQ")
            .quantity(1)
            .price("500.05")
            .product(Product.CNC)
            .transactionType(TransactionType.BUY)
            .orderType(OrderType.LIMIT)
            .build());
System.out.println("Order margin " + margin.ordermargin());
```

## Prices and quantities

Every price setter (`price`, `triggerPrice`, `bookLossPrice`, `bookProfitPrice`, `trailPrice`,
`marketProtection`, a GTT's `triggerValue`) has four overloads. What reaches the wire:

| You pass | Sent as | Example |
| --- | --- | --- |
| `BigDecimal` | its plain text, trailing zeros kept, never scientific notation | `new BigDecimal("101.10")` is `101.10`; `new BigDecimal("1E+3")` is `1000` |
| `String` | its own digits, as plain decimal text (surrounding spaces dropped) | `"2001.00"` is `2001.00`; `"1e2"` is `100` |
| `long` (or `int`) | the integer's text | `2000` is `2000` |
| `double` | its **shortest round-trip text** | `101.1` is `101.1`; `2000.0` is `2000` |

- **A `double` is never sent as a binary expansion or in scientific notation**, and the text is the
  same on every JDK. But `0.1 + 0.2` is `0.30000000000000004`, which is not on any tick grid and will
  be refused: round computed prices with `Prices.roundToTick(price, tickSize)`, which returns a
  `BigDecimal` on the tick grid. `NaN` and the infinities are refused (`RequestValidationException`,
  type `finite_number`).
- **The text grammar is strict:** ASCII digits, an optional sign, fraction and exponent (within
  ±1000). A thousands separator (`"2_000"`, `"1,5"`), non-ASCII digits, `"NaN"` and `"Infinity"` are
  refused with `RequestValidationException` (type `decimal_parsing`) naming the field.
- Prices in responses are `BigDecimal`. `BigDecimal.equals` is scale-sensitive (`1.5` is not equal to
  `1.50`), and so is the `equals` of the model records: compare prices with `compareTo`.

`quantity` and `disclosedQuantity` are `long`.

```java
BigDecimal tick = new BigDecimal("0.05");
BigDecimal limit = Prices.roundToTick(new BigDecimal("1584.45").multiply(new BigDecimal("0.8")), tick);
PlaceOrderParams params =
    PlaceOrderParams.builder()
        .exchange("NSE")
        .tradingsymbol("INFY-EQ")
        .quantity(1)
        .transactionType("BUY")
        .product("CNC")
        .orderType("LMT")
        .price(limit) // 1267.55: 20% below, on the tick grid
        .tag("infy-0001")
        .build();
```

## Validation before sending

These mistakes throw **before anything is sent**: a `RequestValidationException` whose `errors()`
list the wire key and a reason, never the value.

| Rule | Applies to |
| --- | --- |
| `quantity` is at least 1; prices, trigger and leg prices are not negative | place, modify, margin |
| `LIMIT` and `SL` need `price` greater than 0 | place, modify |
| A market type without a price is sent with price `"0"` | place, modify |
| `SL` and `SL-M` need `triggerPrice` greater than 0; `triggerPrice` is allowed on those two only | place, modify |
| Cover order needs `bookLossPrice`; bracket order needs `bookLossPrice` and `bookProfitPrice` | place |
| `bookProfitPrice` only on bracket orders; `bookLossPrice` and `trailPrice` only on `CO` and `BO` | place, modify |
| `MTF` is not allowed on `MCX` | place |
| `disclosedQuantity` is between 0 and `quantity` | place |
| `exchange`, `product`, `transactionType`, `orderType`, `validity` are valid values | place, modify, margin |
| `orderId` is a non-empty string | modify, cancel, exit |
| The exit product is `CO` or `BO` | exit |

**MARKET orders are refused for API orders.** TradeSmart does not accept `MARKET` orders placed
through the API: `placeOrder` throws `OrderRejectedException` (a message such as
`MKT Order type not allowed for API order`) and nothing is placed. To buy or sell at the market,
send a `LIMIT` order at a price that trades now, rounded to the tick with `Prices.roundToTick`. The
SDK itself does not block `MARKET`, so your code keeps working unchanged if TradeSmart allows it
later. Symbols containing `&`, `+` or `%` (for example `M&M-EQ`) are encoded for you: pass them
unescaped.

## Order status lifecycle

Every order has a `status` (`OrderStatus`):

| Status | Meaning | Final? |
| --- | --- | --- |
| `PENDING` | Order accepted; awaiting further exchange events | no |
| `OPEN` | Open and working at the exchange | no |
| `TRIGGER_PENDING` | Waiting for its trigger (stop-loss orders) | no |
| `COMPLETE` | Fully executed | **yes** |
| `CANCELED` | Cancelled | **yes** |
| `REJECTED` | Rejected by risk checks or the exchange (`rejectReason()` says why) | **yes** |

Treat only `COMPLETE`, `CANCELED` and `REJECTED` as final, and do not rely on a particular sequence
of states. A partly executed order is not final: read `filledQuantity()` and `averagePrice()`.
`OrderStatus` is an **open enum**: a class with constants, not a Java `enum`, so a status word
TradeSmart adds later is kept (`isKnown()` is `false`, `wire()` holds the text) instead of failing.
Compare with `equals` (`OrderStatus.OPEN.equals(order.status())`); a `switch` needs `name()`.

`orderHistory(orderId)` returns one `OrderHistoryEntry` per state change (an empty list when
TradeSmart does not know the id yet). TradeSmart does not document their order. For the **current**
status read the order's row in `orders()`, which has exactly one row per order.

```java
List<OrderStatus> finalStates =
    List.of(OrderStatus.COMPLETE, OrderStatus.CANCELED, OrderStatus.REJECTED);
String orderId = "THE_ORDER_ID";
Order row = null;
for (int i = 0; i < 30; i++) {
  for (Order o : client.orders()) {
    if (orderId.equals(o.orderId())) {
      row = o;
    }
  }
  if (row != null && row.status() != null && finalStates.contains(row.status())) {
    break;
  }
  Thread.sleep(1000);
}
System.out.println(row == null ? "not found" : row.status());
```

For a running strategy prefer live order updates (`subscribeOrders()` on the [stream](streaming.md))
to polling.

## Recovery: tag every order, never resend blindly

The SDK **never retries** a `PlaceOrder`, `PlaceMultiOrder`, `ModifyOrder`, `CancelOrder`,
`ExitSNOOrder`, GTT write (`PlaceGTTOrder`, `ModifyGTTOrder`, `CancelGTTOrder`), OCO write
(`PlaceOCOOrder`, `ModifyOCOOrder`, `CancelOCOOrder`) or iceberg write
(`PlaceIceBergOrder`, `ModifyIceBergOrder`, `CancelIceBergOrder`) request, and never follows an HTTP
redirect. When a request may have reached TradeSmart but no definitive answer came back (a read
timeout, a connection dropped after sending, a gateway error page, an unreadable answer) the call
throws **`OrderStatusUnknownException`**. The order may exist.

An **interrupt or a cancelled future after the request was handed over** is not an SDK exception:
the call throws `java.util.concurrent.CancellationException`, logs the outcome `unknown` with a
WARNING, and never resends the order. Handle it exactly like `OrderStatusUnknownException`: check
`orders()` (a GTT or OCO: `pendingGtts()`) before sending anything again
([Threads and cancellation](threads-and-cancellation.md)).

A failure that provably happened _before_ sending (cannot connect, connect timeout, no free
connection) throws `NetworkException` or `RequestTimeoutException` instead: nothing was sent, so
trying again is safe.

**Tag every order.** Pass a short `tag` that is unique per order. It is sent as TradeSmart's
`remarks` field and comes back as `Order.tag()`, `OrderHistoryEntry.tag()` and `OrderUpdate.tag()`.

```java
String tag = "mystrat-" + UUID.randomUUID().toString().substring(0, 8);
String orderId = null;
try {
  orderId =
      client.placeOrder(
          PlaceOrderParams.builder()
              .exchange(Exchange.NSE)
              .tradingsymbol("SBIN-EQ")
              .quantity(1)
              .transactionType(TransactionType.BUY)
              .product(Product.CNC)
              .orderType(OrderType.LIMIT)
              .price("250.05")
              .tag(tag)
              .build());
} catch (OrderRejectedException e) {
  System.err.println("Rejected: " + e.emsg()); // definite: nothing to reconcile
} catch (OrderStatusUnknownException e) {
  for (int i = 0; i < 5 && orderId == null; i++) { // the order book can lag a little
    for (Order o : client.orders()) {
      if (tag.equals(o.tag())) {
        orderId = o.orderId();
      }
    }
    if (orderId == null) {
      Thread.sleep(2000);
    }
  }
  // Found: it exists, follow it and do NOT place it again. Not found: alert a human.
  System.err.println(orderId == null ? "Outcome unknown; " + tag + " not found yet" : "Found " + orderId);
}
```

Rules that keep you out of duplicate orders:

1. Never wrap an order call in your own retry loop (a client-side `RateLimitException` is the one
   safe resend: nothing was sent).
2. After `OrderStatusUnknownException` (or a `CancellationException` from an interrupt), look for
   the tag **before** deciding anything. Found: the order exists, follow it. Not found: look again a
   little later; place a new order only when you are sure the first one does not exist (and give it
   a **new** tag).
3. The same applies to modify and cancel: read `orderHistory()` to see whether the change happened.
4. After a stream reconnect, call `orders()` and `positions()`: updates sent while the stream was
   down are not replayed.

## Rate limits

TradeSmart documents `PlaceOrder` at 30 per second and 600 per minute, but most client accounts are
limited to **10 orders per second**; a higher rate needs an exchange-approved strategy with an algo
ID. The SDK enforces 10 per second by default, per client, so use one client per account and
process (a client is thread-safe: share it between threads).

TradeSmart also enforces a per-minute cap of **600 order calls per user**, and it counts
**modifications and cancellations too**. The SDK therefore counts `placeOrder`, `modifyOrder`,
`cancelOrder` and `exitOrder` (and every slice of `placeSlicedOrder`) together, in both the
per-second and the per-minute window: `orderRateLimitPerMinute` defaults to **600** per rolling 60
seconds. In the default `"wait"` mode an order call waits for a free slot for at most
`orderRateLimitMaxWait` (1 second); if it would have to wait longer it throws `RateLimitException`
and is **not sent**, so a stale order is never placed late. With `rateLimitMode("raise")` it throws
at once. `RateLimitException.retryAfter()` is a `Duration` (or `null`) and the message names the
window, for example `client-side rate limit for orders (600 per minute)` or `(10 per second)`. If
your account is still on a lower limit (the server refuses with "... exceeds Limit 200 for user"),
lower the setting, for example `ClientConfig.builder().orderRateLimitPerMinute(200)`. GTT, OCO and
iceberg calls are not counted.

**A cancel can wait or be refused.** Because cancels share the count, a `cancelOrder` (or
`modifyOrder`, `exitOrder`) in a heavy burst can wait up to `orderRateLimitMaxWait` or throw
`RateLimitException` without being sent. Code that cancels in a hurry, such as a risk exit, should
catch `RateLimitException` on a cancel and send it again after `retryAfter()`: nothing was sent, so
sending it again is safe. Details: [Configuration](configuration.md#rate-limits-and-retries).

### Algo ID

An exchange-approved algo ID is set once in the configuration and sent on every `PlaceOrder` and
`ModifyOrder`; a call can override it with its own `algoId`. A rate above 10 per second needs one.

```java
ClientConfig config =
    ClientConfig.builder().algoId("YOUR_ALGO_ID").orderRateLimitPerSecond(20).build();
try (TradeSmart algoClient = TradeSmart.fromEnv(config)) {
  System.out.println(algoClient.config().algoId());
}
```

## Sliced orders

An order larger than the exchange's freeze quantity must be sent in slices. `placeSlicedOrder` takes
every `placeOrder` parameter plus `maxSliceQuantity` and `maxSlices` (default 25). `quantity` is in
trade units, a whole multiple of the lot size, on every exchange. It reads the lot size from the
script master and the freeze quantity from `securityInfo()`, plans the slices and sends them one
after another through the `placeOrder` path (never retried, paced by the order rate limit); a
quantity within one slice goes out as one order.

```java
try {
  SlicedOrderResult result =
      client.placeSlicedOrder(
          PlaceSlicedOrderParams.builder()
              .exchange(Exchange.NFO)
              .tradingsymbol("NIFTY26NOVFUT")
              .quantity(3510)
              .transactionType(TransactionType.BUY)
              .product(Product.NRML)
              .orderType(OrderType.LIMIT)
              .price("10000.00") // a test account only: far below the market
              .tag("slices-0001")
              .build());
  System.out.println(result.complete() + " " + result.orderIds() + " " + result.unsentQuantity());
  if (result.error() != null) {
    System.err.println(result.error().getMessage()); // a definite stop
  }
} catch (OrderStatusUnknownException e) {
  // One slice is ambiguous: slicedResult() lists the slices placed before it.
  // Read orders() for the tag before sending anything again.
  SlicedOrderResult soFar = e.slicedResult();
  System.err.println(soFar == null ? "unknown" : soFar.orderIds().toString());
}
```

Problems that can be found before anything is sent throw first: `IllegalArgumentException` for the
contract, lot size, freeze quantity, quantity or slice limits; `RequestValidationException` for a bad
order parameter; `ConfigurationException` when the rate-limit settings would stop the order
part-way; `RateLimitException` when the current minute has no room for all the slices (the modifies, cancels
and exits of the last 60 seconds take room too). Messages name
settings by the contract's snake_case names (`max_slices`, `order_rate_limit_per_minute`).

Sending stops at the first failure. A definite one comes back as a result with `complete()` false and
`error()` set, with the slices placed so far; an ambiguous one throws `OrderStatusUnknownException`
carrying `slicedResult()` (a new exception for the run, whose message also names the slices placed).

**Interrupting a sliced order** stops further slices. On `TradeSmart` (`Thread.interrupt()` of the
calling thread) there is no result object: the `CancellationException` passes through with a
suppressed `TradeSmartException` note that lists the order ids placed and the unsent quantity.

On `AsyncTradeSmart`, `cancel(true)` or `orTimeout` on the future returned by `placeSlicedOrder`
(not on a stage derived from it) completes it at once with your own exception
(`CancellationException` or `TimeoutException`), which carries no order ids. The order-id note goes
only to the stopped run, and its WARN summary line gives counts and quantities only. A slice that was
being sent at that moment may still be placed (its outcome line is `accepted` or `unknown`; it is
never resent), so check `orders()` (every slice carries your `tag`) before sending anything again. A
sliced order holds one SDK thread for the whole run, and `future.get(timeout)` only stops _your_
wait, not the slices: use `cancel(true)` or `orTimeout` to stop them.

## GTT orders

A GTT (good till triggered) order is held on TradeSmart's server as an alert. When the value the
alert watches crosses the trigger value, the server places the order. **A GTT whose condition is
already true when it is placed fires at once** and places a real order, so check the last price
first.

| Call | What it does | Returns |
| --- | --- | --- |
| `placeGtt(params)` | Place a GTT (`PlaceGTTOrder`) | the alert id (`String`) |
| `modifyGtt(alertId, params)` | Replace a pending GTT (send every field again) | the acknowledged alert id (`String`) |
| `cancelGtt(alertId)` | Cancel a pending GTT | the acknowledged alert id (`String`) |
| `pendingGtts()` | GTTs waiting for their trigger | `List<Gtt>` |
| `triggeredGtts()` | GTTs that fired | `List<TriggeredGtt>` |
| `gttAlertTypes()` | The enabled alert families, such as `LTP` | `List<String>` |

```java
String alertId =
    client.placeGtt(
        PlaceGttParams.builder()
            .exchange(Exchange.NSE)
            .tradingsymbol("ITC-EQ")
            .alertType(GttAlertType.LTP_BELOW) // fires when the last price is below the trigger
            .triggerValue("200.00") // a test account only: far below the market
            .quantity(1)
            .transactionType(TransactionType.BUY)
            .product(Product.CNC)
            .orderType(OrderType.LIMIT)
            .price("200.00")
            .tag("gtt-0001") // required: finds the GTT again after an unknown outcome
            .alertValidity(GttValidity.GTT) // the default; DAY ends it with the trading day
            .build());
for (Gtt gtt : client.pendingGtts()) {
  System.out.println(gtt.alertId() + " " + gtt.tag());
}
client.cancelGtt(alertId);
```

The GTT writes return the alert id as a `String` (the server's `al_id`), the same as the Python SDK.
A `GTT`-validity alert lasts until it triggers or is cancelled, at most 365 days or the contract
expiry. The alert types are the `GttAlertType` constants (`LTP_ABOVE`, `LTP_BELOW`,
`CHANGE_PERCENT_ABOVE`, ...); a percentage-change trigger may be negative. A GTT order's product is
`CNC`, `NRML` or `CO`, on NSE, NFO, BSE, BFO or MCX. `validity` (the order's) defaults to `DAY` and
`alertValidity` (the GTT's own) to `GTT` on `placeGtt`; **`modifyGtt` has no defaults** for
either: pass both, or the call is refused before sending, so nothing changes by accident. After an
unknown outcome find the GTT by its tag in `pendingGtts()` and never place it again.

`cancelGtt` succeeds on the reply `OI deleted`; an `Invalid Oi` reply to `modifyGtt` or `cancelGtt`
(observed for an alert that no longer exists, or an already cancelled one) throws
`OrderRejectedException`, decided by that reply alone. On a GTT write, `Not_Ok` is
`OrderRejectedException` too; any other `stat` word, `Ok`, or a reply without an alert id is
`OrderStatusUnknownException`. The OCO alert types (`OCO_BUY`, `OCO_SELL`) are refused by `placeGtt`
and `modifyGtt` before sending: an OCO is placed, changed and cancelled with the OCO calls below.

## OCO orders

An OCO (one cancels the other) order is a **multi-day exit with a target and a stop-loss**, held on
TradeSmart's server as one alert. Two orders wait there against one instrument, each behind its own
trigger value. When the last price reaches one trigger, the server sends that side's order to the
exchange and cancels the other. Nothing reaches the exchange before then. Bracket orders are
intraday only; an OCO can stay for days.

**A trigger that is already crossed when the OCO is placed may fire at once** and send a real order.
The SDK does not read the last price and does not check the triggers against the market: check the
last price first.

| Call | What it does | Returns |
| --- | --- | --- |
| `placeOco(params)` | Place an OCO (`PlaceOCOOrder`) | the alert id (`String`) |
| `modifyOco(alertId, params)` | Replace a pending OCO (`ModifyOCOOrder`; send every field again) | the acknowledged alert id (`String`) |
| `cancelOco(alertId)` | Cancel a pending OCO (`CancelOCOOrder`) | the acknowledged alert id (`String`) |

`AsyncTradeSmart` has the same three calls, each returning a `CompletableFuture<String>`.

**Stop-loss and target.** `stopLoss` and `target` are an `OcoLeg` each, built with
`OcoLeg.builder()`:

- `triggerValue`: the OCO trigger of this side, a number greater than 0, sent as written.
- `orderType`: `LIMIT` (the default), `MARKET`, `SL` or `SL_M`. **A `MARKET` leg may be refused** by
  the exchange for API orders, as `MARKET` orders are ([Validation before sending](#validation-before-sending)):
  the SDK sends what it is given, so use `LIMIT` legs.
- `price`: required and greater than 0 for `LIMIT` and `SL`; sent as `0` when unset on `MARKET` and
  `SL_M`.
- `triggerPrice`: the stop trigger of the **order** the leg sends, required for `SL` and `SL_M` and
  refused for the others. It is not the OCO trigger value.

Both legs share one instrument, one side and one size (an OCO protects one position):
`exchange` (NSE, NFO, BSE, BFO or MCX), `tradingsymbol`, `transactionType`, `quantity` (trade units,
a whole multiple of the lot size) and `product` (`CNC`, `NRML` or `CO`). `tag` is optional: it is
sent as each leg's remarks, but whether the list rows return it is not documented, so match an OCO
by its alert id, or by its symbol, quantity and triggers.

**The side rule** (checked before sending). A BUY OCO closes a short position: the stop-loss trigger
must be above the target trigger. A SELL OCO closes a long position: the stop-loss trigger must be
below the target trigger. Equal triggers are refused (compared as numbers, so `1430.0` equals
`1430`). The SDK always sends the stop-loss as slot `x` and the target as slot `y`, as TradeSmart's
web terminal does, and never swaps them.

**Validity.** `validity` is the legs' order validity (`DAY`, `EOS` or `IOC`; default `DAY` on
`placeOco`). `alertValidity` is the OCO's own: `GTT` (the default on `placeOco`) keeps it until one
side triggers or it is cancelled, `DAY` ends it with the trading day. **`modifyOco` has no defaults**
for either: pass both, or the call is refused before sending, so a `DAY` OCO never turns into a
`GTT` one by accident.

```java
// Protect a long position of 10 ITC-EQ shares (a test account only: triggers far from the market).
String alertId =
    client.placeOco(
        PlaceOcoParams.builder()
            .exchange(Exchange.NSE)
            .tradingsymbol("ITC-EQ")
            .transactionType(TransactionType.SELL) // a SELL OCO exits a long position
            .quantity(10)
            .product(Product.CNC)
            .stopLoss(OcoLeg.builder().triggerValue("150.00").price("149.50").build()) // below
            .target(OcoLeg.builder().triggerValue("900.00").price("900.00").build()) // above
            .tag("oco-0001")
            .build());
System.out.println(alertId);
client.cancelOco(alertId);
```

**Never retried.** Like the GTT writes, the three OCO calls are never retried: each is sent exactly
once. A success needs the reply `OI created`, `OI replaced` or `OI deleted` with an alert id. An
`Invalid Oi` reply to `modifyOco` or `cancelOco` (observed for an alert that no longer exists, or an
already cancelled one) throws `OrderRejectedException`, decided by that reply alone; `Not_Ok` is
`OrderRejectedException` too (a definite refusal, its `emsg` says why). Any other `stat` word, `Ok`,
or a reply without an alert id is unknown, as is an ambiguous failure: the call throws
`OrderStatusUnknownException`, the OCO may exist (or the change may have happened), so **check
`pendingGtts()` before acting** and never place it again blindly.

```java
try {
  client.cancelOco("THE_ALERT_ID");
} catch (OrderRejectedException e) {
  // Invalid Oi or another refusal (Not_Ok): definite, nothing changed.
  System.err.println("Refused: " + e.getMessage());
} catch (OrderStatusUnknownException e) {
  // The cancel may have happened: read pendingGtts() before doing anything else.
  System.err.println("Outcome unknown; check pendingGtts()");
}
```

An interrupt or a cancelled future after the request was handed over throws
`CancellationException` and logs the outcome `unknown` with the WARNING
`PlaceOCOOrder: outcome unknown - check pending_gtts()` (`ModifyOCOOrder` / `CancelOCOOrder` for the
other two); handle it the same way ([Order logging](#order-logging)).

**Reading back.** An OCO is listed with the GTTs: `pendingGtts()` while it waits, `triggeredGtts()`
once it fired or was cancelled (a cancelled OCO is listed by `triggeredGtts()` with stat
`CANCELLED`). `Gtt` and `TriggeredGtt` both implement `OcoRow`: `isOco()` is true for the alert
types `OCO_BUY` and `OCO_SELL`, and `stopLoss()` and `target()` each give an `OcoSide` (the leg, an
`OcoLegRow`, and its `triggerValue()`), or `null` on a plain GTT row or an ambiguous one (equal
triggers, a missing leg or trigger). They decide by trigger value and the alert type, never by slot,
so an OCO placed from another front end in either slot order reads correctly. The raw legs and
triggers are `ocoFirst()`, `ocoSecond()` and `ocoTriggers()` (an empty list on a plain GTT row).

```java
for (Gtt gtt : client.pendingGtts()) {
  if (!gtt.isOco()) {
    continue;
  }
  OcoSide stopLoss = gtt.stopLoss();
  OcoSide target = gtt.target();
  if (stopLoss != null && target != null) {
    System.out.println(
        gtt.alertId() + " stop-loss " + stopLoss.triggerValue() + " target " + target.triggerValue());
  }
}
```

What a fired OCO looks like has not been observed yet (a question open with TradeSmart). `cancelGtt`
and `modifyGtt` are not for OCOs. A runnable version of this section is
[`examples/OcoExit.java`](../examples/OcoExit.java) (a test account only).

## Order logging

Each order call writes one INFO line to the `tradesmart.orders` logger ([Logging](logging.md)):

```text
PlaceOrder accepted order_id=26110700000001 in 42 ms
```

| Word | Meaning |
| --- | --- |
| `accepted` | TradeSmart acknowledged the request (not a fill; check `orders()`) |
| `rejected` | TradeSmart answered with an error |
| `unknown` | The outcome is unknown; also one WARNING line (`PlaceOrder: order status unknown; check orders() before acting`; a GTT or OCO write names `pending_gtts()`; after an interrupt or cancelled future: `PlaceOrder: outcome unknown - check orders()`, or `PlaceOCOOrder: outcome unknown - check pending_gtts()`) |
| `not_sent` | The request never reached TradeSmart: no or an expired token, the SDK's rate limit, a closed client, a connect failure |

Invalid parameters (`RequestValidationException`, `IllegalArgumentException`) are refused before an
order call starts and log no line, and neither does an interrupt before the request was handed over.
Prices, payloads and tokens are never logged.

## Multi-leg and basket orders

`PlaceMultiOrder` exists in the API, but TradeSmart has not documented its request and response
format, so the SDK has no typed method for it. It can be reached through the low-level `request()`
([Reference](reference.md#low-level-request)), which applies the same never-retry rule, rate limit
and error handling.
