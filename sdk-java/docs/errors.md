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
| `ConfigurationException` naming a login, from `fromEnv()` | No usable saved login: never logged in, a login for another client id, or an unsafe token file (on Linux and macOS it must be owned and readable only by you). The message says which. Log in again (a sandbox client: `java -jar tradesmart-2.3.0.jar login --sandbox`; see [Sandbox](#sandbox) below) |
| `ConfigurationException: TRADESMART_ACCESS_TOKEN is set but TRADESMART_CLIENT_ID is not` | A token from the environment is never paired with the saved login's client id. Set both, or unset the token to use the saved login |
| `ConfigurationException` about a closed client | The client was closed; nothing was sent. Create a new client |
| `ConfigurationException` about `jdk.httpclient.enableAllMethodRetry` | That JVM property lets the JDK resend any request, an order too, so the SDK refuses every state-changing call while it is set. Remove the property |
| `AuthenticationException: No usable access token` or `Access token expired` | TradeSmart tokens end at the next 06:00 IST. Log in again and create a new client. If the machine's clock is wrong, fix it (`checkTokenExpiry(false)` lets the server decide) |
| `AuthenticationException` on every call although the token is fresh | Compare the machine's public IP with the **Primary** and **Secondary Static IP** of your app on the API Dashboard. In the sandbox, register the IP on the sandbox App Key (created in the sandbox web terminal) |
| `GenAcsTok` failed, "the authorisation code is single-use" | The one-time code was used, expired, or its outcome is unknown. Restart the login: a code never works twice |

### Sandbox

See [The sandbox](sandbox.md) for the switch, the login and the files.

| Symptom | Cause and fix |
| --- | --- |
| `ConfigurationException: TRADESMART_ENVIRONMENT must be 'production' or 'sandbox'` | The variable holds another value (`uat`, `prod`, a typo). Set it to `sandbox` or `production`, or unset it (unset means production) |
| `ConfigurationException: TRADESMART_ENVIRONMENT=... conflicts with the config's environment '...'; remove one` | The config names one environment and the variable the other; nothing was sent. Usually a leftover `TRADESMART_ENVIRONMENT` in a profile, `.env` file or job: unset it, or remove the environment from the config |
| `ConfigurationException: environment must be 'production' or 'sandbox'` | `ClientConfig.fromMap` takes the key `environment` as exactly `production` or `sandbox` (lower case, no spaces); in code use `apiEnvironment(ApiEnvironment.SANDBOX)` |
| `ConfigurationException: environment 'sandbox' cannot use the production host in base_url` (or `ws_url`, `authorize_url`; also "a non-ASCII host" or "an encoded host") | A sandbox config holds an address set by hand. Remove `baseUrl`, `wsUrl` and `authorizeUrl` from the config: the switch fills in the sandbox addresses |
| `... the saved login at PATH is for production; log in with: java -jar tradesmart-2.3.0.jar login --sandbox` (or `is for the sandbox`) | The token file holds the other environment's login, for example `token.json` copied to `sandbox-token.json`, or a token-file variable pointing at the other file. Remove it with the logout of its own environment (`java -jar tradesmart-2.3.0.jar logout --token-file PATH` for a production login, add `--sandbox` for a sandbox one, with `TRADESMART_ENVIRONMENT` unset), or point the variable at the right file, then log in again |
| `PATH holds a production login; use another --token-file, or remove it with: java -jar tradesmart-2.3.0.jar logout --token-file PATH` (exit 2) or `PATH holds a sandbox login; not removed; remove it with: java -jar tradesmart-2.3.0.jar logout --sandbox --token-file PATH` (exit 1) | The login or logout command refused to overwrite or remove the other environment's login. Run the command it names (that environment's own logout removes the file), or use another `--token-file`. A command marked `(PowerShell)` works only in PowerShell (its path is quoted for PowerShell). When the message ends with `(unset TRADESMART_ENVIRONMENT first)`, the variable is set in this shell and keeps the named command from running: unset it first |
| A line `(selected by TRADESMART_ENVIRONMENT=sandbox; unset it, or set it to production, for your live account)` from the login, logout or token-path command, or at the end of a `fromEnv()` error | `TRADESMART_ENVIRONMENT=sandbox` is set where the command or program runs, so it uses the sandbox. Unset it (or set it to `production`) for your live account |
| `TRADESMART_CLIENT_ID is ignored in the sandbox; set TRADESMART_SANDBOX_CLIENT_ID` (also the App Key and Secret Key, each right before it is asked for) | A sandbox login reads only the `TRADESMART_SANDBOX_*` variables (and the saved sandbox keys), so it asks for the value. Set the sandbox variable, or pass `--client-id` / `--app-key`; after a login that saves the sandbox keys, the key lines do not come back |
| `... (a sandbox login exists at PATH; for the sandbox set environment sandbox or TRADESMART_ENVIRONMENT=sandbox)` (or `... set environment sandbox in the config)` when the config says `PRODUCTION`) | The program built a production client and the only saved login is the sandbox one. Build it with `ClientConfig.builder().apiEnvironment(ApiEnvironment.SANDBOX).build()`, or (when the config does not name the environment) set `TRADESMART_ENVIRONMENT=sandbox` where it runs; for production, run `java -jar tradesmart-2.3.0.jar login` |
| `AuthenticationException: ... (this client: sandbox, HOST)` or `... (this stream: production, HOST)` | The server refused the login; the note names the environment and host the client or stream used. If they are not the ones you meant, check `apiEnvironment` and `TRADESMART_ENVIRONMENT`; otherwise log in again for that environment |
| WARN `environment 'production' uses the sandbox host in base_url; for the sandbox set environment sandbox; for production build the client from a default config, not from a sandbox client's config` (or `ws_url`, `authorize_url`) | A production client has a sandbox address: built from a sandbox client's `config().toBuilder()`, or with sandbox addresses typed by hand. It sends your production login to the sandbox. For the sandbox, remove the addresses and set `apiEnvironment(ApiEnvironment.SANDBOX)`; for production, build it from a default `ClientConfig.builder()` |
| `--sandbox conflicts with TRADESMART_ENVIRONMENT=production; remove one` (exit 2) | Drop `--sandbox` or unset the variable |
| The login prints `SANDBOX: logging in to the TradeSmart sandbox (UAT)...` without `--sandbox` | `TRADESMART_ENVIRONMENT=sandbox` is set in this shell; the login, logout and token-path commands follow it. Unset it (or set it to `production`) for your live account |
| `ConfigurationException` naming `TRADESMART_SANDBOX_CLIENT_ID` although `TRADESMART_CLIENT_ID` is set | The client is a sandbox client, which reads only the `TRADESMART_SANDBOX_*` variables and `sandbox-token.json`. Run `java -jar tradesmart-2.3.0.jar login --sandbox`, or, if you meant production, unset `TRADESMART_ENVIRONMENT` |
| `ConfigurationException` naming `TRADESMART_CLIENT_ID` and `token.json` right after `java -jar tradesmart-2.3.0.jar login --sandbox` | The program built a production client (the message then ends with `(a sandbox login exists at ...)`). Build it with `ClientConfig.builder().apiEnvironment(ApiEnvironment.SANDBOX).build()`, or set `TRADESMART_ENVIRONMENT=sandbox` where it runs |
| A program reports production although you set `TRADESMART_ENVIRONMENT=sandbox` | The variable is not set where the program runs (another terminal, an IDE, a scheduled job), its name is misspelled, or the SDK is older than 2.3.0. Name the environment in the config instead |
| `APIException` on quotes in the sandbox saying a limit of 120 is exceeded | The sandbox allows fewer quote calls a minute than the SDK's own limiter. Slow down; see [How the sandbox differs](sandbox.md#how-the-sandbox-differs) |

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
| `NetworkException: reconnect attempts exhausted` | The connection kept failing. Check connectivity and the static IP; raise `reconnectMaxAttempts`. Also check that no other stream uses the same login |
| WARN `WebSocket connection closed by the server (code 1000) ...`, again and again | Another stream is probably using the same login, in this program or another one: TradeSmart keeps only the newest, so the two close each other. Keep one stream per login and share its data |
| A WARNING about falling behind | Your callbacks are slower than the feed; price updates are being merged (order updates never are) |
| `SubscriptionLimitException` | More than 1,000 touchline and depth subscriptions on one stream. Unsubscribe some |
| `IllegalStateException` from `runForever()` | It was called inside a stream callback; call it from your own thread |

### Unexpected data

A `ResponseParseException` means TradeSmart sent something the SDK would not guess at: `body()`
holds the redacted response. Please report it with the body.
