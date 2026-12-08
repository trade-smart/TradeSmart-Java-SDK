# Errors and troubleshooting

Every exception the SDK throws for a TradeSmart problem is a `TradeSmartException`, in the package
`in.tradesmartonline.sdk.errors`. **Every one is unchecked** (`TradeSmartException extends
RuntimeException`): no method of the SDK declares a checked exception. Catch the class you can
handle; catch the more specific classes first.

```text
TradeSmartException
├── ConfigurationException          bad settings, no token, a closed client, a bad request() name
├── RequestValidationException      a parameter failed a client-side check (errors())
├── SubscriptionLimitException      more than 1,000 stream subscriptions
├── TransportException
│   ├── NetworkException            the connection could not be opened or was lost
│   └── RequestTimeoutException     a timeout
├── OrderStatusUnknownException     a write may or may not have been executed
├── ResponseParseException          the body was not the expected JSON, or a record would not parse
└── APIException                    the API answered with an error
    ├── AuthenticationException     missing, invalid or expired credentials
    ├── RateLimitException          server 429 or the SDK's own limiter (retryAfter())
    ├── NotFoundException           HTTP 404
    ├── ServerException             HTTP 5xx on a read
    └── OrderRejectedException      Not_Ok on a write: the request was not accepted
        └── PriceBandException      ... because the price is outside the LPP range or a circuit limit
```

Three standard Java exceptions also appear:

- **`java.util.concurrent.CancellationException`**: your thread was interrupted, or you cancelled
  the future. It is not an SDK exception, and the interrupt flag stays set
  ([Threads and cancellation](threads-and-cancellation.md)).
- **`IllegalArgumentException`**: a programming error rather than a data problem, such as an
  exchange the script master does not know, a `request()` payload value of an unsupported type, or
  an impossible sliced order. Nothing is sent.
- **`java.io.UncheckedIOException`**: a script-master file could not be saved.

On `AsyncTradeSmart` the future fails with the same exception, as its direct cause:
`future.join()` throws `CompletionException` and `future.get()` throws `ExecutionException`, each
with the SDK exception as `getCause()`. An argument the call refuses fails the future too; no async
method throws it directly.

## Handling errors

```java
try {
  System.out.println(client.margins().cash());
} catch (RequestValidationException e) {
  for (RequestValidationException.FieldError issue : e.errors()) {
    System.err.println(issue.loc() + " " + issue.type() + " " + issue.msg());
  }
} catch (AuthenticationException e) {
  System.err.println("Log in again"); // caught before APIException: it is a subclass
} catch (RateLimitException e) {
  System.err.println("Wait " + e.retryAfter());
} catch (PriceBandException e) {
  System.err.println("Price outside the band: " + e.emsg()); // re-price before sending again
} catch (OrderRejectedException e) {
  System.err.println(e.emsg()); // a definite refusal of a write
} catch (OrderStatusUnknownException e) {
  System.err.println(e.endpoint() + " " + e.httpStatus()); // do not resend: see Orders
} catch (APIException e) {
  System.err.println(e.endpoint() + " " + e.httpStatus() + " " + e.emsg());
} catch (TransportException e) {
  System.err.println("Network problem: " + e.getMessage());
} catch (TradeSmartException e) {
  System.err.println(e.getMessage());
}
```

## What each exception carries

| Exception | Accessors |
| --- | --- |
| `RequestValidationException` | `errors()`: a list of `FieldError(loc, msg, type)`; `loc` is the wire key (`[qty]`); `msg` never holds the value |
| `APIException` and subclasses | `endpoint()`, `httpStatus()` (`null` for the SDK's own checks), `emsg()`, `requestTime()`, `raw()` |
| `RateLimitException` | the `APIException` accessors and `retryAfter()` (a `Duration`, or `null`) |
| `OrderStatusUnknownException` | `endpoint()`, `httpStatus()`, `body()` (redacted, at most 2,000 characters), `slicedResult()` |
| `ResponseParseException` | `endpoint()`, `httpStatus()`, `body()` (redacted) |

Exceptions on the REST path chain no cause (`getCause()` is `null`): a cause could hold raw values
or request headers. Messages and `toString()` are redacted.

### Reading `APIException.raw()`

`raw()` is the response body as received, redacted: a `Map` or `List` of plain Java values. **JSON
numbers in it are exact `BigDecimal` values**, never `double`s, so a quantity of
`9007199254740993` or a price of `101.10` keeps every digit (a number too large for `BigDecimal`
stays its text).

### What is redacted

`getMessage()`, `toString()`, `raw()`, `body()` and every log line have secrets masked (tokens,
secret keys, checksums, codes): a server message that echoes one shows `***` instead. `emsg()` is
the server's message **as it was sent** (the behaviour contract's rule, as in the Python SDK), so do
not log it unfiltered if the server could echo a secret into it. Masking is by key name and
pattern; values you put into your own messages under other names are not masked.

## What counts as "unknown" on a write

A state-changing call throws `OrderStatusUnknownException` when the request may have reached
TradeSmart and no definitive answer came back: a timeout after sending, a dropped or reset
connection, a gateway error page, a body that cannot be read, a body that is not JSON (including one
containing `NaN` or `Infinity`, which JSON does not allow), a success that lacks the documented
`stat` word, and a TLS failure other than a certificate check after the connection opened. An interrupt or a cancelled future after
the request was handed to the HTTP client throws `CancellationException` instead, logs `unknown`
with a WARNING and never resends; handle it like `OrderStatusUnknownException` (check `orders()`, a
GTT or OCO: `pendingGtts()`, before sending anything again). A certificate failure, a refused connection, a connect timeout or no
free connection provably sent nothing and throw `NetworkException` or `RequestTimeoutException`
instead. For a **read**, a body with `NaN` or `Infinity` is a `ResponseParseException`.

The SDK never retries a write, whatever the failure. See
[Orders: recovery](orders.md#recovery-tag-every-order-never-resend-blindly).

## Troubleshooting

### Login and access

| Symptom | Cause and fix |
| --- | --- |
| `ConfigurationException` naming a login, from `fromEnv()` | No usable saved login: never logged in, a login for another client id, or an unsafe token file (on Linux and macOS it must be owned and readable only by you). The message says which. Log in again |
| `ConfigurationException: TRADESMART_ACCESS_TOKEN is set but TRADESMART_CLIENT_ID is not` | A token from the environment is never paired with the saved login's client id. Set both, or unset the token to use the saved login |
| `ConfigurationException` about a closed client | The client was closed; nothing was sent. Create a new client |
| `ConfigurationException` about `jdk.httpclient.enableAllMethodRetry` | That JVM property lets the JDK resend any request, an order too, so the SDK refuses every state-changing call while it is set. Remove the property |
| `AuthenticationException: No usable access token` or `Access token expired` | TradeSmart tokens end at the next 06:00 IST. Log in again and create a new client. If the machine's clock is wrong, fix it (`checkTokenExpiry(false)` lets the server decide) |
| `AuthenticationException` on every call although the token is fresh | Compare the machine's public IP with the **Primary** and **Secondary Static IP** of your app on the API Dashboard |
| `GenAcsTok` failed, "the authorisation code is single-use" | The one-time code was used, expired, or its outcome is unknown. Restart the login: a code never works twice |

### Orders

| Symptom | Cause and fix |
| --- | --- |
| `RequestValidationException` | The order broke a rule; nothing was sent. `errors()` lists the wire keys. See [validation](orders.md#validation-before-sending) |
| `OrderRejectedException` | TradeSmart or the exchange refused the request; read `emsg()` (insufficient funds, price outside the band, market closed, MARKET not allowed for API orders). Retrying will not help |
| `PriceBandException` | An `OrderRejectedException` whose `emsg()` is an observed price-band text (an LPP range or a circuit limit) on `placeOrder`, `modifyOrder`, `exitOrder` or `PlaceMultiOrder`. Nothing was placed; send again only with a price inside the band. A GTT, OCO, iceberg or cancel refusal with such a text stays a plain `OrderRejectedException` |
| `OrderStatusUnknownException` | The request may or may not have reached the exchange. **Do not resend.** Find the order by its tag in `orders()` (a GTT or OCO write: in `pendingGtts()`) |
| `OrderRejectedException` `Invalid Oi` on `modifyGtt`, `cancelGtt`, `modifyOco` or `cancelOco` | The alert was already cancelled or no longer exists. Read `pendingGtts()` and `triggeredGtts()` for its current state |
| `RateLimitException` with `httpStatus()` `null` | The SDK's own limiter: an order would have waited more than 1 s, or `rateLimitMode` is `"raise"`. Nothing was sent; wait `retryAfter()` |
| The order is `REJECTED` although `placeOrder()` returned an id | `placeOrder()` only confirms that TradeSmart accepted the request; the exchange or risk checks can still reject it. Read `rejectReason()` |
| A symbol such as `M&M-EQ` | Pass it unescaped; the SDK encodes `&`, `+` and `%` |

### Market data

| Symptom | Cause and fix |
| --- | --- |
| Candles miss today | `TimeInput.of(LocalDate)` means 00:00 IST, so a date ends at midnight. Pass `TimeInput.of(Instant.now())` to include today |
| `RequestValidationException` for the field `time` | A `LocalDateTime` (no offset) or another kind of time. Use an `Instant`, `OffsetDateTime`, `ZonedDateTime`, `LocalDate` or epoch seconds |
| `IllegalArgumentException` about an exchange | Use `NSE`, `BSE`, `NFO`, `BFO`, `CDS`, `BCD` or `MCX` |
| `ResponseParseException` about the script master | The cached instrument file is damaged. Delete the file named in the message and call `instruments()` again |

### Streaming

| Symptom | Cause and fix |
| --- | --- |
| `AuthenticationException` from `start()` or `connect()` | Wrong client id or an expired token. Terminal: log in again and create a new stream |
| `NetworkException: reconnect attempts exhausted` | The connection kept failing. Check connectivity and the static IP; raise `reconnectMaxAttempts` |
| A WARNING about falling behind | Your callbacks are slower than the feed; price updates are being merged (order updates never are) |
| `SubscriptionLimitException` | More than 1,000 touchline and depth subscriptions on one stream. Unsubscribe some |
| `IllegalStateException` from `runForever()` | It was called inside a stream callback; call it from your own thread |

### Unexpected data

A `ResponseParseException` means TradeSmart sent something the SDK would not guess at: `body()`
holds the redacted response. Please report it with the body.
