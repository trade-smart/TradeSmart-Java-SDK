# Option Greeks

Two ways to get implied volatility (IV), delta, gamma, theta, vega and rho:

| What | Where | Network |
| --- | --- | --- |
| `client.optionGreeks(exchange, tradingsymbol)`, `optionGreeks(exchange, tradingsymbol, OptionGreeksParams)` | `TradeSmart` and `AsyncTradeSmart` | reads the script master and quotes |
| `OptionPricing.black76`, `blackScholes`, `impliedVolatility`, `greeksFromPrice` | `in.tradesmartonline.sdk.greeks` | none: pure functions |

Neither places or changes an order.

> **The Greeks are estimates.** The SDK computes them with standard option-pricing models from the
> prices TradeSmart gives you. They are **not** exchange values, they can differ from the numbers
> other platforms show (a different rate, dividend, expiry time or future), and they must not be the
> only basis for a risk decision.

## `optionGreeks()`

Symbols below are placeholders; copy a real option trading symbol from `client.searchInstruments()`
or the script master.

```java
import in.tradesmartonline.sdk.greeks.OptionGreeks;

OptionGreeks g = client.optionGreeks(Exchange.NFO, "YOUR_NFO_OPTION_SYMBOL");
System.out.println(g.status() + " iv=" + g.iv() + " delta=" + g.delta() + " gamma=" + g.gamma());
System.out.println("theta=" + g.theta() + " vega=" + g.vega() + " rho=" + g.rho());
System.out.println(g.model() + " on " + g.underlyingTradingsymbol() + " at " + g.forward());
System.out.println("years to expiry: " + g.yearsToExpiry() + ", expiry " + g.expiry());
```

The result (`OptionGreeks`, a record) holds the Greeks and every input the SDK used (the option
price, the underlying price, `forward`, the rate, the dividend yield, the expiry instant and
`calculatedAt`), so a number can be explained. The SDK fetches what you do not supply: the script
master (kept on the client, one parsed copy per exchange, parsed again only when the file changes)
and at most two `quote()` calls (the option and its future). The exchange is an `Exchange` constant
or its code as a `String` in any case; the trading symbol may be in any case.

On `AsyncTradeSmart` the same call returns a `CompletableFuture<OptionGreeks>` and runs on the
client's own threads; cancelling the future stops the work.

### Rate, dividend yield and prices: `OptionGreeksParams`

| Setting | Default | Used by |
| --- | --- | --- |
| `rate(double)` | `0.065` (6.5 % a year), `OptionPricing.DEFAULT_RATE` | both models, and the carry below |
| `dividendYield(double)` | `0`, `OptionPricing.DEFAULT_DIVIDEND_YIELD` | the spot model (`spotPrice`) and the carry for a future of another expiry |
| `optionPrice(...)` | quoted | the option's price instead of its last traded price |
| `underlyingPrice(...)` | the selected future, quoted | Black-76 on this future's price |
| `spotPrice(...)` | not used | Black-Scholes-Merton on this spot price |
| `expiryTime(String)` | the exchange's close | the expiry time, `HH:MM` or `HH:MM:SS` in IST |

Both rates are annual, continuously compounded numbers (`0.065` is 6.5 %). Pass them on each call;
nothing is stored on the client. A price is a `BigDecimal`, decimal text, a `double`, a `long` or an
`int`; a NaN or infinite `double` counts as no price. `build()` does not validate: the call refuses a
non-finite rate or dividend yield, price text that is not a decimal number, and `spotPrice` together
with `underlyingPrice`, with an `IllegalArgumentException` naming the setting, before anything is
read or requested.

```java
import in.tradesmartonline.sdk.greeks.OptionGreeks;

OptionGreeksParams params =
    OptionGreeksParams.builder()
        .rate(0.07)
        .dividendYield(0.012)
        .spotPrice("24500") // Black-Scholes-Merton on this spot price
        .build();
OptionGreeks g = client.optionGreeks(Exchange.NFO, "YOUR_NFO_OPTION_SYMBOL", params);
System.out.println(g.model() + " " + g.iv());
```

### Which model and which underlying

- **Default: Black-76 on the underlying future.** The SDK finds the future in the script master and
  quotes it. It prefers the future with the same expiry as the option, else the nearest later one,
  else the nearest earlier one. On NFO, BFO, CDS and BCD a future of a different expiry is brought to
  the option's expiry with `forward = F × e^(−(rate − dividendYield) × (Tf − To))`; the result's
  `forward()` is that adjusted price and `sameExpiryFuture()` is `false`. **Set `dividendYield` for
  these options** (for an index option, the index's dividend yield; for a currency option, the
  foreign currency's interest rate), or pass `underlyingPrice` with your own forward for the
  option's expiry.
- **MCX: no carry.** An MCX option is on the future itself, so `forward()` is that future's quoted
  price.
- **`underlyingPrice`:** you give the future's price; no future is selected and no carry applied
  (`sameExpiryFuture()` is `null`).
- **`spotPrice`:** Black-Scholes-Merton on that spot price, with `dividendYield`.
- **`optionPrice`:** overrides the option's last traded price.

After the expiry instant the option itself is not quoted: the result is `status` `expired`, from
the underlying. If the future's quote is then refused for that contract, the result is `no_price`.

### Expiry time and units

Time to expiry runs to the exchange's closing instant on the expiry date, in IST: NFO and BFO 15:30,
CDS and BCD 12:30, MCX 23:30. Set `expiryTime("17:00")` to use another time, and for any exchange
not in that list. Time is calendar time in years of 365 days.

| Value | Unit |
| --- | --- |
| `iv` | a fraction (`0.18` is 18 %) |
| `theta` | price change per calendar day |
| `vega` | price change per 0.01 of volatility (one volatility point) |
| `rho` | price change per 0.01 of the rate (one percent) |
| `delta`, `gamma` | per unit move of the underlying price |

The Greeks are `Double` components: a value that cannot be computed is `null`, never `NaN` or an
infinity.

### `status`

`status()` is always set, and so is `yearsToExpiry()`. Check it before using the numbers.

| `status` | Meaning |
| --- | --- |
| `ok` | Normal result. |
| `near_expiry` | Under 30 minutes to expiry: valid but unstable. |
| `expired` | The expiry instant has passed. Not an error: `price` is the intrinsic value, `iv` is `null`, `delta` is the at-expiry delta and the other Greeks are `0`. |
| `price_at_or_below_intrinsic` | The price is at or below intrinsic value (within half a tick), or no volatility up to 500 % reproduces it. `iv` is `null`; the Greeks are the at-expiry ones. |
| `no_price` | The option or its underlying has no last price. Every value is `null`. Retry when the market is open, or pass `optionPrice` / `underlyingPrice`. |

### Errors

- `IllegalArgumentException` before anything is read or sent: an unknown exchange, a non-finite
  rate or dividend yield, price text that is not a decimal, an `expiryTime` that is not `HH:MM` or
  `HH:MM:SS`, or `spotPrice` with `underlyingPrice`.
- `IllegalArgumentException` after the script-master download: an option not in the script master,
  a malformed row, no underlying future, an exchange with no known close and no `expiryTime`, or a
  carry factor too large for a `double`.
- An `APIException` (or a subclass) when a quote fails, as for `quote()`. A quote with no last price
  is not an error: it gives `no_price`.

No message carries a price.

## Pure functions: `OptionPricing`

`in.tradesmartonline.sdk.greeks.OptionPricing` holds static functions on `double`: a Greeks result
is model mathematics, not a price on the wire, so this package is the one place in the SDK that uses
`double`. They make no request. What each refuses with an `IllegalArgumentException` that names the
parameter, and what it answers instead:

- `black76` and `blackScholes` refuse a forward or spot, strike or volatility that is not positive
  and finite.
- `impliedVolatility` refuses an underlying or strike that is not positive and finite, but answers
  `null` for an option price that is not positive or not finite.
- `greeksFromPrice` refuses a strike that is not positive and finite, but answers `no_price` for a
  missing (`null`), non-positive or non-finite option price or underlying (a non-finite tick size is
  refused).
- All of them refuse an unknown or `null` option type, and an unknown or `null` model where the
  function takes one (`black76` and the six-argument `blackScholes` take none); a rate, `years` or
  dividend yield (where the function takes one) that is not finite; and an absurd finite rate or
  dividend yield whose discount factor (`exp(-rate · years)`) overflows a `double`.

```java
import in.tradesmartonline.sdk.greeks.Greeks;
import in.tradesmartonline.sdk.greeks.OptionPricing;

// A call on a future at 24000, strike 24000, 30 days, 6.5 % rate, 18 % volatility.
Greeks g = OptionPricing.black76(24000, 24000, 30 / 365.0, 0.065, 0.18, "CE");
System.out.println(g.price() + " " + g.delta() + " " + g.status());

// The volatility that reproduces a traded price (null when there is none).
Double iv =
    OptionPricing.impliedVolatility(
        g.price() == null ? 0 : g.price(), 24000, 24000, 30 / 365.0, 0.065, "CE");
System.out.println(iv);

// Everything from a traded price, with the expiry-day rules and a status.
Greeks r =
    OptionPricing.greeksFromPrice(
        310.5, 24000.0, 24000, 30 / 365.0, 0.065, "CE", "black76", 0.0, 0.05);
System.out.println(r.status() + " " + r.iv());
```

| Function | Returns |
| --- | --- |
| `black76(forward, strike, years, rate, volatility, optionType)` | `Greeks`: price and Greeks on a future's price |
| `blackScholes(spot, strike, years, rate, volatility, optionType)`, `blackScholes(..., dividendYield)` | `Greeks`: Black-Scholes-Merton on spot, with a continuous dividend yield |
| `impliedVolatility(price, underlying, strike, years, rate, optionType)`, `impliedVolatility(..., model, dividendYield)` | `Double`: the volatility (0.01 % to 500 %), or `null` |
| `greeksFromPrice(price, underlying, strike, years, rate, optionType)`, `greeksFromPrice(..., model, dividendYield, tickSize)` | `Greeks` with the `status` rules of the table above; `price` and `underlying` are `Double` and may be `null` |

`optionType` is `CE`/`CALL` or `PE`/`PUT` and `model` is `black76` (the default) or `bsm`, in any
letter case. `years <= 0` gives the at-expiry result (`expired`). Inside the formulas the time to
expiry is floored at one minute (`OptionPricing.MIN_YEARS`); `yearsToExpiry()` reports the real
value.

To compute Greeks continuously from a live option chain and the stream's price of the future, see
[Live Greeks, buildup, PCR and max pain from the stream](analytics.md#live-greeks-buildup-pcr-and-max-pain-from-the-stream).

The numbers agree with the Python SDK's within the shared conformance vectors' tolerances. A
runnable program:
[`examples/GreeksExample.java`](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/examples/GreeksExample.java).
