# Option analytics

Read-only helpers for option traders. None of them places or changes an order.

| Method | What you get |
| --- | --- |
| `stream.optionChain(exchange, symbol, options)` | A [live option chain](#live-option-chain) on `TradeSmartStream` or `AsyncTradeSmartStream`: rows, PCR and max pain kept current by ticks, with no REST requests |
| `client.optionChainSnapshot(exchange, tradingsymbol, strikePrice)`, `optionChainSnapshot(..., count)` | Quotes for the contracts around a strike, with PCR and max pain |
| `client.buildup(exchange, token)` | Long or short buildup, unwinding or covering, from price and open-interest changes |
| `Analytics.pcr`, `maxPain`, `classifyBuildup`, `buildupFromSnapshot` in `in.tradesmartonline.sdk.analytics` | The same arithmetic as static functions, on data you already hold |

Every value is exact: the put-call ratio, payouts, strikes and changes are `BigDecimal`, never
`double`. Division and every sum, product and difference use 28 significant digits, rounded
half-even, as the Python SDK does, so the results match it digit for digit.

> Max pain, PCR and buildup are indicators, not signals to trade.

## Live option chain

To **watch** an option chain, open it on the stream. Its contracts come from the script master and
its prices, open interest, bid and ask from touchline ticks, so building, reading, recentring,
reconnecting and closing a chain **send no REST request**. Its `snapshot()` is an
`OptionChainSnapshot`, so PCR and max pain below work on it unchanged. `NIFTY` is the script
master's `Symbol` of the series and `NSE|26000` a placeholder key for its underlying index:

```java
import in.tradesmartonline.sdk.analytics.MaxPain;
import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;

try (TradeSmartStream stream = TradeSmartStream.fromEnv(new StreamListener() {})) {
  stream.start();
  LiveOptionChain.Options options =
      LiveOptionChain.Options.builder().underlying("NSE|26000").count(10).autoRecenter(true).build();
  try (LiveOptionChain chain = stream.optionChain(Exchange.NFO, "NIFTY", options)) {
    Thread.sleep(5_000); // ticks arrive on their own
    OptionChainSnapshot snapshot = chain.snapshot();
    MaxPain pain = snapshot.maxPain();
    System.out.println("PCR " + snapshot.pcr() + ", max pain " + (pain == null ? "-" : pain.strike()));
  }
}
```

The window is `count` listed strikes on each side of the centre (1 to 50, default 25), CE and PE:
4 × `count` contracts, at most 200, plus the underlying. The options, the window, the rows'
`bid`, `ask`, `previousOpenInterest` and `updatedAt`, recentring (`recenter`, `autoRecenter`),
`onUpdate`, the subscription limit and closing are in
[Streaming: live option chains](streaming.md#live-option-chains). A runnable program that needs no
account is
[`examples/LiveOptionChainExample.java`](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/examples/LiveOptionChainExample.java).

### Live Greeks, buildup, PCR and max pain from the stream

A live chain carries prices, not Greeks: compute them yourself with
`OptionPricing.greeksFromPrice(...)` (in `in.tradesmartonline.sdk.greeks`) from the chain's rows
and the stream's price of the underlying future. The same loop can classify each row's buildup
with `Analytics.classifyBuildup(priceChange, oiChange)` from the row's own fields (price change
`lastPrice() - close()`, OI change `openInterest() - previousOpenInterest()`: both against the
previous day, the basis of `Analytics.buildupFromSnapshot`), and read the chain-wide PCR and max
pain from `chain.snapshot()`. Nothing here sends a REST request. `client.optionGreeks()` makes the
Greeks choices for you on each call; here they are yours:

- **Underlying.** Black-76 needs the **future with the chain's expiry** (for a weekly series
  without one, bring a later future to the chain's expiry with the carry formula in
  [Which model and which underlying](greeks.md#which-model-and-which-underlying)). Subscribe it on
  the stream with `subscribeTouchline`; the index or spot price is not the forward.
- **Expiry instant.** `chain.expiry()` is a `LocalDate`; use the exchange's close on that date in
  IST (NFO and BFO 15:30, CDS and BCD 12:30, MCX 23:30;
  [Expiry time and units](greeks.md#expiry-time-and-units)), not midnight.
- **Option price.** The last price can be old in a quiet strike; the mid of bid and ask (when both
  are known) is often the better input. Pass the tick size (the script master's `TickSize`) so a
  price within half a tick of intrinsic gives `price_at_or_below_intrinsic`.
- **Types.** A row's numbers are `BigDecimal` (`lastPrice()`, `bid()` and `ask()` may be `null`)
  and `stream.snapshot(key)` holds wire text (`"lp"` is the last price, a `String`), while
  `greeksFromPrice` takes `Double` prices (`null` gives `no_price`, as does a price of `0`) and
  `double` strike, years and rate, and returns `Double` Greeks (`null` when not computable).
- **Rate.** `0.065` below (`OptionPricing.DEFAULT_RATE`); use your own (see
  [Rate, dividend yield and prices](greeks.md#rate-dividend-yield-and-prices-optiongreeksparams)).
- **Statuses.** Check `status()` as for `optionGreeks()` ([`status`](greeks.md#status)): `no_price`
  and `price_at_or_below_intrinsic` (no IV) are normal for deep in-the-money or stale strikes.
- **Window only.** PCR and max pain cover only the chain's window (4 × `count` contracts), not the
  whole series.
- **Cost.** Each call solves for the IV. A chain of `count(25)` is 100 contracts and a busy one
  ticks many times a second, so recompute on a timer (below) rather than in `onUpdate` for every
  tick.

*Illustrative — the blocking stream; `NFO|YOUR_FUTURE_TOKEN` stands for the future of the chain's
expiry (its token from the script master), `NSE|26000` for the index:*

```java
import in.tradesmartonline.sdk.analytics.Analytics;
import in.tradesmartonline.sdk.analytics.ChainRow;
import in.tradesmartonline.sdk.analytics.MaxPain;
import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;
import in.tradesmartonline.sdk.greeks.Greeks;
import in.tradesmartonline.sdk.greeks.OptionPricing;

String future = "NFO|YOUR_FUTURE_TOKEN"; // the future with the chain's expiry
double rate = 0.065; // your rate
double tickSize = 0.05; // the options' TickSize from the script master
try (TradeSmartStream stream = TradeSmartStream.fromEnv(new StreamListener() {})) {
  stream.start();
  stream.subscribeTouchline(future);
  LiveOptionChain.Options options =
      LiveOptionChain.Options.builder().underlying("NSE|26000").count(10).build();
  try (LiveOptionChain chain = stream.optionChain(Exchange.NFO, "NIFTY", options)) {
    Instant close = // NFO close on the expiry date, in IST
        chain.expiry().atTime(15, 30).atZone(ZoneId.of("Asia/Kolkata")).toInstant();
    while (true) {
      Map<String, String> tick = stream.snapshot(future); // wire fields, null until the first tick
      String lp = tick == null ? null : tick.get("lp");
      Double underlying = lp == null ? null : Double.valueOf(lp); // null -> "no_price"
      double years =
          Duration.between(Instant.now(), close).toMillis() / (365.0 * 24 * 3600 * 1000);
      for (ChainRow row : chain.rows()) {
        BigDecimal price = row.lastPrice(); // the mid of bid and ask when both are known
        if (row.bid() != null && row.ask() != null && row.bid().signum() > 0
            && row.ask().signum() > 0) {
          price = row.bid().add(row.ask()).divide(BigDecimal.valueOf(2));
        }
        Greeks g =
            OptionPricing.greeksFromPrice(
                price == null ? null : price.doubleValue(),
                underlying,
                row.strike().doubleValue(),
                years,
                rate,
                row.optionType(),
                "black76",
                0.0, // dividend yield: used by "bsm" only
                tickSize);
        // Buildup against the previous day; a missing value gives null and NEUTRAL.
        BigDecimal priceChange =
            row.lastPrice() == null || row.close() == null
                ? null
                : row.lastPrice().subtract(row.close());
        BigDecimal oiChange =
            row.openInterest() == null || row.previousOpenInterest() == null
                ? null
                : row.openInterest().subtract(row.previousOpenInterest());
        Buildup buildup = Analytics.classifyBuildup(priceChange, oiChange);
        System.out.println(
            row.strike() + " " + row.optionType() + " " + g.status() + " " + g.iv() + " "
                + g.delta() + " " + g.theta() + " " + buildup);
      }
      OptionChainSnapshot snapshot = chain.snapshot(); // the chain's window only
      MaxPain pain = snapshot.maxPain(); // null when no row has open interest
      System.out.println(
          "PCR " + snapshot.pcr() + ", max pain " + (pain == null ? "-" : pain.strike()));
      Thread.sleep(1_000); // recompute once a second, not on every tick
    }
  }
}
```

The same works on `AsyncTradeSmartStream`: `subscribeTouchline(future)` and
`optionChain(...)` return futures (`join()` them, or chain on them), the chain is an
`AsyncLiveOptionChain` closed with `close()`, and a `ScheduledExecutorService` takes the place of
the loop. To react to a tick instead, read the row in `onUpdate((chain, row) -> ...)` and
recompute only that row, at most every so often per contract.

## Chain snapshot, PCR and max pain

`optionChainSnapshot` is the one-off read. It calls `optionChain()` and then one `quote()` per
contract: **1 + 4 × `count` requests**, one `GetOptionChain` and up to 4 × `count` `GetQuotes`
(**101 requests at the default `count` 25**). The SDK limits `GetOptionChain` to 5 calls a second
and 60 a minute and the quotes to 100 a second and 1,000 a minute, to protect the service. Keep
`count` small and never poll it in a loop: to watch a chain use the
[live option chain](#live-option-chain). The quotes go one after another on `TradeSmart`, at most 10
in flight on `AsyncTradeSmart`. `count` is the number of strikes on each side of the strike price
(1 to 50, default 25; outside that, `RequestValidationException` and nothing is sent). The strike
is a `BigDecimal`, decimal text sent with its own digits (`"24000"`), a `long` (`24000` is sent as `"24000"`) or a `double` (its
shortest text; NaN and infinities are refused), as for `optionChain`. Symbols below are
placeholders.

```java
import in.tradesmartonline.sdk.analytics.ChainRow;
import in.tradesmartonline.sdk.analytics.MaxPain;
import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;

OptionChainSnapshot snapshot =
    client.optionChainSnapshot(Exchange.NFO, "YOUR_NFO_OPTION_SYMBOL", "24000", 10);
System.out.println(snapshot.rows().size() + " contracts; unquoted: " + snapshot.missing());
for (ChainRow row : snapshot.rows()) {
  System.out.println(row.strike() + " " + row.optionType() + " oi=" + row.openInterest());
}

System.out.println("PCR by open interest: " + snapshot.pcr());
System.out.println("PCR by volume: " + snapshot.pcr("volume"));

MaxPain pain = snapshot.maxPain();
if (pain != null) {
  System.out.println("max pain strike: " + pain.strike().toPlainString());
  pain.payouts().forEach((strike, payout) -> System.out.println(strike + " " + payout));
}
```

- `rows()` are sorted by strike, then CE before PE. Each `ChainRow` has `strike()`, `optionType()`,
  `tradingsymbol()`, `token()`, and `lastPrice()`, `openInterest()`, `volume()`, `close()` (each a
  `BigDecimal` or `null`). A snapshot leaves `bid()`, `ask()`,
  `previousOpenInterest()` and `updatedAt()` `null` (a live chain fills them). `fetchedAt()` is
  when the snapshot was taken.
- A contract whose quote fails for that contract alone (`APIException` for a `Not_Ok` reply,
  `NotFoundException`, `ResponseParseException`), or that has no token, no strike or an option type
  other than CE or PE, is listed in `missing()`, not in `rows()`. Any other error (a lost session, a
  rate limit, the network) is thrown. Arguments `optionChain()` would refuse are refused before
  anything is sent.
- **PCR** (`pcr()`, `pcr("oi")`, `pcr("volume")`) is the sum of put over the sum of call open
  interest (or volume); `null` when the call total is zero. A missing value counts as zero; only the
  exact upper-case option types `CE` and `PE` count. Any other `by` is an
  `IllegalArgumentException`.
- **Max pain** (`maxPain()`) is the strike that minimises the total payout to option buyers; a tie
  goes to the lowest strike. `payouts()` maps each candidate strike to its total, in strike order
  (numerically equal strikes such as `24000` and `24000.00` are one key). `null` when no row has an
  open-interest value.

The record's `pcr()` and `maxPain()` call the same functions of `Analytics` on its `rows()`.

## Static functions: `Analytics`

```java
import in.tradesmartonline.sdk.analytics.Analytics;
import in.tradesmartonline.sdk.analytics.BuildupReading;
import in.tradesmartonline.sdk.analytics.ChainRow;

List<ChainRow> rows =
    List.of(
        new ChainRow(
            new BigDecimal("100"), "CE", "X100CE", "1", null,
            new BigDecimal("200"), new BigDecimal("5"), null,
            null, null, null, null),
        new ChainRow(
            new BigDecimal("100"), "PE", "X100PE", "2", null,
            new BigDecimal("300"), new BigDecimal("7"), null,
            null, null, null, null));

System.out.println(Analytics.pcr(rows)); // 1.5
System.out.println(Analytics.maxPain(rows).strike()); // 100

System.out.println(Analytics.classifyBuildup(1.5, 200) == Buildup.LONG_BUILDUP); // true

// From a stream snapshot() (wire keys lp, c, oi, poi)
BuildupReading reading =
    Analytics.buildupFromSnapshot(Map.of("lp", "101.5", "c", "100", "oi", "1200", "poi", "1000"));
System.out.println(reading.state() + " " + reading.priceChange() + " " + reading.oiChange());
```

| Function | Returns |
| --- | --- |
| `Analytics.pcr(rows)`, `pcr(rows, by)` | `BigDecimal` or `null` |
| `Analytics.maxPain(rows)` | `MaxPain` (`strike()`, `payouts()`) or `null` |
| `Analytics.classifyBuildup(priceChange, oiChange)` | `Buildup`; any `Number` (`BigDecimal`, `Double`, `Long`, ...) or `null` |
| `Analytics.buildupFromSnapshot(snapshot)` | `BuildupReading`, from a `Map` of wire keys (`lp`, `c`, `oi`, `poi`) |

## Buildup

`client.buildup(exchange, token)` makes two calls, `quote()` and `historicalData()` for today in IST
(1-minute candles from 00:00 IST to now), and classifies the move:

| Price change | Open-interest change | `state()` |
| --- | --- | --- |
| up | up | `LONG_BUILDUP` |
| up | down | `SHORT_COVERING` |
| down | up | `SHORT_BUILDUP` |
| down | down | `LONG_UNWINDING` |
| either change zero, missing or not finite | | `NEUTRAL` |

The result is a `BuildupReading` with `state()`, `priceChange()` (the last price minus the previous
close, `lp − c`), `oiChange()` (the sum of the day's minute-candle `intoi` values: the change since
the open) and `basis()` (`since_open`). REST has no previous-day open interest; for the full-day
view use the stream's `snapshot()` with `Analytics.buildupFromSnapshot`, whose basis is
`previous_close_and_previous_oi`. A missing piece is `null` and the state `NEUTRAL`.

```java
import in.tradesmartonline.sdk.analytics.BuildupReading;

BuildupReading reading = client.buildup(Exchange.NFO, "YOUR_TOKEN");
System.out.println(reading.state() + " " + reading.priceChange() + " " + reading.oiChange());
```

## Decimal inputs

Snapshot values are read with the same strict grammar as prices: ASCII digits, no `_` separators,
an exponent within ±1000. A value that does not parse counts as missing
([Deviations](deviations.md#prices-numbers-and-times)). A runnable program:
[`examples/AnalyticsExample.java`](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/examples/AnalyticsExample.java).
