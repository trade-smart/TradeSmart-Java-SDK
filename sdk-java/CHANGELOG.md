# Changelog

All notable changes to the TradeSmart SDK for Java (`in.tradesmartonline:tradesmart`) are documented
here. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project
uses [Semantic Versioning](https://semver.org/).

## [2.3.0] — 2026-12-21

Default `User-Agent`: `tradesmart-java/2.3.0`. A minor release: the sandbox switch, which lets the
same program run against TradeSmart's sandbox (its test environment) and against your live account.

### Added

- **`ClientConfig.Builder.apiEnvironment(ApiEnvironment)`** (`ApiEnvironment.PRODUCTION` or
  `SANDBOX`; not set, `null`, means production), the enum `ApiEnvironment`, the four constants
  `ClientConfig.SANDBOX_BASE_URL`, `SANDBOX_WS_URL`, `SANDBOX_AUTHORIZE_URL` and
  `SANDBOX_SCRIPT_MASTER_BASE_URL`, and the getters `apiEnvironment()` on `TradeSmart`,
  `AsyncTradeSmart`, `TradeSmartStream` and `AsyncTradeSmartStream`. In the sandbox every address left
  at its production default is replaced when the client or stream is built, and the production host,
  a non-ASCII host and a `%` or `\` in the host part (an encoded host) are refused in `baseUrl`,
  `wsUrl` and `authorizeUrl`. `toString()` of a client or stream shows the environment, and a sandbox
  client or stream logs one INFO line (`sandbox environment: REST host <host>`). Any
  other value of the config key `environment` is a `ConfigurationException`.
- **`TRADESMART_ENVIRONMENT`**, read by `fromEnv()` on the clients and streams and by the `login`, `token-path` and
  `logout` commands, nowhere else (`production` or
  `sandbox`; a bad value, or one that contradicts the config, is a `ConfigurationException`). The
  sandbox reads its own variables (`TRADESMART_SANDBOX_CLIENT_ID`, `TRADESMART_SANDBOX_ACCESS_TOKEN`,
  `TRADESMART_SANDBOX_APP_KEY`, `TRADESMART_SANDBOX_SECRET_KEY`, `TRADESMART_SANDBOX_TOKEN_FILE`) and
  its own saved login; neither environment reads the other's.
- **`java -jar tradesmart-2.3.0.jar login --sandbox`**, also `token-path --sandbox` and
  `logout --sandbox` (or `TRADESMART_ENVIRONMENT=sandbox`): the sandbox login page,
  `sandbox-token.json` (it holds `"environment": "sandbox"`) and `sandbox-credentials.json`. The
  command never saves over or removes a login of the other environment, and a client refuses a saved
  login of the other environment.
- The guide [The sandbox](docs/sandbox.md), the example `examples/SandboxCheck.java` and the
  conformance vectors `environment.json`.
- **Telling the environments apart.** When `TRADESMART_ENVIRONMENT` (not `--sandbox` or the
  config) chose the sandbox, the login command prints
  `(selected by TRADESMART_ENVIRONMENT=sandbox; unset it, or set it to production, for your live account)`
  after its first line (`logout` and `token-path` on stderr), and `fromEnv()` adds it to its
  errors (also the error of the first call when an App Key let `fromEnv()` build a client
  without a token). A production `fromEnv()` that finds no saved login but a sandbox one in the
  default folder says so. The sandbox login asks `Sandbox client id:`, `Sandbox app key:` and
  `Sandbox secret key:`, and names a production variable it ignores right before asking for that
  value (`TRADESMART_CLIENT_ID is ignored in the sandbox; set TRADESMART_SANDBOX_CLIENT_ID`); its
  saved line says when `fromEnv()` uses the file.
- A production client or stream with an address on the sandbox host (for example built from a
  sandbox client's `config().toBuilder()`, or with the sandbox URLs typed by hand) logs one WARN line
  per address on the `tradesmart` logger: `environment 'production' uses the sandbox host in
  base_url; for the sandbox set environment sandbox; for production build the client from a
  default config, not from a sandbox client's config`. Setting `apiEnvironment(ApiEnvironment.SANDBOX)`
  (and removing the URLs) ends it.
- The `login` service of `compose.yaml` passes `TRADESMART_ENVIRONMENT` and the sandbox client
  id, App Key, Secret Key and access token variables (not a token-file variable: a host path means
  nothing in the container).

### Changed

- **One stream per login is now documented, and the log says when it is the likely problem.** TradeSmart
  keeps only the newest stream connection of a login, so two streams of one login close each other in a
  loop. When the server closes a stream normally (code 1000), the warning now reads `WebSocket connection
  closed by the server (code 1000); reconnecting. If this repeats, another stream is probably using this
  login: ...` instead of `WebSocket connection lost; reconnecting`. Reconnecting itself is unchanged.
- **The live option chain takes common names on BFO.** `stream.optionChain(Exchange.BFO, "SENSEX",
  options)` now opens the options the exchange files under `BSXOPT`; so do `BANKEX`, `SENSEX50` and
  the BSE stock names. The codes work as before. When nothing matches on BFO, the error lists the
  closest names with their codes (`SENSEX (BSXOPT)`).
- `config()` of a client or stream holds the resolved configuration (its `apiEnvironment` set);
  `ClientConfig.defaults()` itself leaves it unset.
- For production users: `toString()` of a client or stream now also shows the environment;
  `ClientConfig.toString()` (and its equality) gains the setting `environment`, and
  `ClientConfig.fromMap` accepts the key `environment`; `config()` of a client built from a
  configuration that leaves the environment unset reports `ApiEnvironment.PRODUCTION`, so it no longer
  equals the configuration passed in; `fromEnv()` throws a `ConfigurationException` when
  `TRADESMART_ENVIRONMENT` holds anything but `production` or `sandbox` (blank is unset), instead of
  ignoring it; and the `login` and `logout` commands first read the existing token file's environment:
  they refuse to save over, or remove, a sandbox login, naming the logout command that removes
  it. On Windows a printed command whose path is quoted for PowerShell only is followed by
  `(PowerShell)`, in these refusals and in the forget-keys hints too.
- An `AuthenticationException` from the server (and a refused `generateSession`) ends with the
  client's environment and REST host, for example
  `(this client: production, v2api.tradesmartonline.in)`; a stream's authentication reject with
  `(this stream: <environment>, <WebSocket host>)`. An async stream built from a client with
  another environment in its config is refused with a message ending `leave apiEnvironment unset in
  the stream's config (or pass no config) and the stream takes the client's`.
- `historicalData` (`TPSeries`) calls are now limited client-side to 500 per minute (was 1000); the
  per-second limit (100) and the quote limits are unchanged.

## [2.2.0] — 2026-12-08

Default `User-Agent`: `tradesmart-java/2.2.0`. A minor release: the client-side order rate limit
follows TradeSmart's new limit of 600 order calls per user per minute, modifications and
cancellations included.

### Added

- **`PriceBandException`** (a subclass of `OrderRejectedException`) for a price-band refusal: a
  `Not_Ok` on `placeOrder`, `PlaceMultiOrder`, `modifyOrder` or `exitOrder` whose `emsg` holds an
  observed LPP-range or circuit-limit text. It keeps every field of `OrderRejectedException`, so
  existing `catch` blocks are unchanged; GTT, OCO, iceberg and cancel refusals stay plain
  `OrderRejectedException`. In `placeSlicedOrder` a price-band slice is recorded in the result's
  `error()` as before. **`Rejections.kind(text)`** classifies any refusal text (an order's
  `rejectReason()`) the same way: `"price_band"` or `null`, ASCII letter case ignored. The
  live-order driver still reports the subtype as `OrderRejectedError`.

### Changed

- **`orderRateLimitPerMinute` defaults to 600** (was 200). TradeSmart now allows 600 order calls per
  user per minute (the documented figure; production enforced 200 until TradeSmart's change of
  5 Dec 2026). The range is unchanged (1 to 600, never below `orderRateLimitPerSecond`); an account
  still on a lower limit can lower it, for example
  `ClientConfig.builder().orderRateLimitPerMinute(200)`.
- **`modifyOrder`, `cancelOrder` and `exitOrder` now count toward the order rate limit**, on both
  `TradeSmart` and `AsyncTradeSmart`, with `placeOrder` (every `placeSlicedOrder` slice) and
  `PlaceMultiOrder`, in both windows: 10 per second by default (`orderRateLimitPerSecond`) and 600
  per minute. TradeSmart counts modifications and cancellations in its limit too. `request()` with
  `ModifyOrder`, `CancelOrder` or `ExitSNOOrder` (any letter case) counts the same way. GTT, OCO and
  iceberg calls are still not counted.
- **A cancel can now wait or throw `RateLimitException`.** In a heavy burst a `cancelOrder` (or
  `modifyOrder`, `exitOrder`) waits up to `orderRateLimitMaxWait` (1 s) for a free slot, or throws
  `RateLimitException` (with `retryAfter()`) in `"raise"` mode or when the wait would be longer;
  nothing is sent then, so sending it again later is safe. Code that cancels in a hurry should catch
  it.
- `placeSlicedOrder`'s up-front check of the minute's room counts the modifies, cancels and exits
  already sent in the rolling 60 s.
- The rate limit message names the group `orders` instead of `place_order`, whatever the call:
  `client-side rate limit for orders (600 per minute)` or `(10 per second)`. Only the message text
  changes; the exception type and its accessors (`endpoint()`, `retryAfter()`, `httpStatus()`) do
  not.
- The offline broker's guide and Javadoc follow the 600.

### Security

Hardening from a security review of the SDK (the same fixes as the Python and JavaScript SDKs):

- **Log redaction (J1).** Keys are matched in any letter case with `_` and `-` removed, so
  `secretKey`, `appKey`, `refreshToken` and `secret-key` are hidden too (set: authorization,
  accesstoken, susertoken, refreshtoken, checksum, code, secretkey, appkey, password), in mapping
  keys and in `key=value` and `"key":"value"` text; the raw copies kept on models and stream
  snapshots mask the wider spellings as well.
- **Server text cleaned (J2).** Control and bidi characters in a message become spaces. The failure
  message `<endpoint> failed: <emsg>` (also the GenAcsTok failure) is cut at 2000 code points plus
  `…`, and the stream authentication-reject text at 500. Log lines are cleaned after redaction. The
  exception's `emsg()` stays the raw server text.
- **Login command output (J3).** The account name, user id and account-mismatch line are cleaned
  and cut at 500 code points; the `Login failed:` line is cleaned, not cut.
- **Login callback (J4).** It answers only when the `Host` header names `127.0.0.1`, `localhost`,
  `[::1]` or the listen host (port optional), else 400 `Bad request.`. A request with
  `Sec-Fetch-Mode` not `navigate` or `Sec-Fetch-Dest` not `document` is refused without using up the
  code.
- **Busy callback port (J5).** When something is already listening on the callback port, the
  command says so, does not open the browser, prints the URL and asks for the code. Other bind
  errors behave as before.
- **Script master time limit (J6).** A script-master download must finish within 5 minutes of the
  request, response headers and body together, on both clients. Past it the call throws
  `RequestTimeoutException`; a failed re-check keeps the saved file.

## [2.1.1] — 2026-11-29

### Fixed

- **`AsyncTradeSmartStream.messages()` no longer loses the first message of a subscriber that
  subscribes while the previous one is being cancelled.** When a `messages()` subscriber failed or
  cancelled, the SDK stopped buffering for it in two steps (detach, then drop what was waiting); a
  new subscriber that attached in between could have its first message dropped too. The two steps
  are now one, so a new subscriber gets every message offered after it subscribed. No API change.

## [2.1.0] — 2026-11-29

**TradeSmart SDK behaviour 2.0 — full.** Every item the shared behaviour contract marks as
required or recommended, OCO orders included, is implemented and passes the shared conformance
vectors and test fixtures. The version, 2.1.0, matches the Python and JavaScript
SDKs' release that adds OCO orders (behaviour level 2.0).

### Added

- `TradeSmart` (blocking) and `AsyncTradeSmart` (`CompletableFuture`) with every REST method of the
  contract: login (`loginUrl`, `generateSession`), account reads, orders (`placeOrder`,
  `modifyOrder`, `cancelOrder`, `exitOrder`, `orderMargin`), `placeSlicedOrder`, GTT orders
  (`placeGtt`, `modifyGtt`, `cancelGtt`, `pendingGtts`, `triggeredGtts`, `gttAlertTypes`), OCO
  orders (`placeOco`, `modifyOco`, `cancelOco`), market data (`searchInstruments`, `quote`,
  `securityInfo`, `optionChain`, `historicalData`, `dailyHistory`), the script master
  (`instruments`, `downloadInstruments`) and the low-level `request()` (nested `Map` / `List`
  values included).
- OCO (one cancels the other) orders: a target and a stop-loss held as one multi-day exit,
  `OcoLeg`, `PlaceOcoParams` and `ModifyOcoParams`, the side rule checked before sending, and the
  readers `isOco()`, `stopLoss()` and `target()` (an `OcoSide`) on `Gtt` and `TriggeredGtt` (the
  `OcoRow` interface). `cancelGtt` succeeds on `OI deleted`, and `Invalid Oi` on a GTT or OCO
  modify or cancel is an `OrderRejectedException`.
- Option Greeks and analytics on both clients: `optionGreeks` (`OptionGreeksParams`; Black-76 on
  the underlying future selected from the script master, or Black-Scholes-Merton on a spot price;
  the result `OptionGreeks` carries every input), `optionChainSnapshot` (an `OptionChainSnapshot`
  with `pcr()` and `maxPain()`) and `buildup` (a `BuildupReading`).
- The `greeks` package: `OptionPricing` (`black76`, `blackScholes`, `impliedVolatility`,
  `greeksFromPrice`; `double` in and out, a non-finite result is `null`, a `status` on every
  result). The `analytics` package: `Analytics` (`pcr`, `maxPain`, `classifyBuildup`,
  `buildupFromSnapshot`), exact `BigDecimal` arithmetic.
- The login command `java -jar tradesmart-2.1.0.jar [login|token-path|logout]`: a browser login
  with a local callback (or a pasted code), the account check, the saved login, and saved keys
  (`credentials.json`, owner-only, not encrypted; `--no-save-keys`, `logout --forget-keys`). It
  writes the same files as the Python and JavaScript login commands, byte for byte.
- `fromEnv()` with the shared saved login (the same file the Python and JavaScript SDKs write) and
  the `TRADESMART_*` environment variables.
- The offline broker `OfflineBroker` (the `testing` package): a local TradeSmart inside your test
  for the real clients and streams, REST in memory and the stream on a loopback WebSocket server,
  with order lifecycle controls, quotes and ticks, REST failure drills (`Drills`) and stream drills.
- Order safety as in every TradeSmart SDK: no automatic retry of a state-changing call, success only
  on the documented `stat` word, `OrderStatusUnknownException` for an ambiguous outcome, no redirects
  followed, client-side order rate limits, and one outcome log line per order call.
- `TradeSmartStream` (a `StreamListener`) and `AsyncTradeSmartStream` (callbacks, a
  `Flow.Publisher` and a blocking iterator) with heartbeats, reconnects, resubscription, the
  1,000-subscription limit, backlog merging and snapshots.
- Records for every model and open enums, generated from the shared model definitions; prices and
  money as `BigDecimal`, never `double`; a lossless JSON reader.
- `ClientConfig` (a typed builder and `fromMap`), `Prices.roundToTick`, `TimeInput`, `AccessToken`,
  `Secret`.
- Logging through SLF4J 2 with secrets masked; a JPMS module `in.tradesmartonline.sdk`; two runtime
  dependencies (`slf4j-api`, `jspecify`); Java 17 or newer.
- The user guide (including [Option Greeks](docs/greeks.md), [Option analytics](docs/analytics.md),
  [The login command](docs/login.md), [Deviations](docs/deviations.md) and
  [Threads and cancellation](docs/threads-and-cancellation.md)) and runnable examples, compiled by
  the test suite. Default `User-Agent`: `tradesmart-java/2.1.0`.
- **Live option chain** on both streams: `TradeSmartStream.optionChain(exchange, symbol, options)`
  returns a `LiveOptionChain` (`AutoCloseable`) and `AsyncTradeSmartStream.optionChain(...)` a
  `CompletableFuture<AsyncLiveOptionChain>`, with the options built by
  `LiveOptionChain.Options.builder()` / `AsyncLiveOptionChain.Options.builder()` (`expiry`,
  `strike`, `count` 1 to 50 (default 25), `underlying`, `autoRecenter`, `onUpdate`; async also
  `onUpdateAsync`). Contracts come from the script master, values from touchline ticks: building,
  reading, recentring and closing a chain send no REST request. `rows()`, `snapshot()` (an
  `OptionChainSnapshot`, so `pcr()` and `maxPain()` work), `recenter(strike)` and `close()`;
  `autoRecenter(true)` follows the underlying (2 listed strikes away, at most once per 5 s). The
  window is 4 × `count` contracts (at most 200) plus the underlying. Chains and your own
  subscriptions share keys as holders: your unsubscribe never cuts a chain's key, and a chain's
  keys never reach your callbacks unless you subscribed them. Bad arguments are
  `IllegalArgumentException`. On `TradeSmartStream` `onUpdate` runs on `tradesmart-callbacks` and
  its exceptions go to `onError`; on `AsyncTradeSmartStream` it runs on the new
  `tradesmart-chain-callbacks` thread and its errors are logged; automatic recentres run on
  `tradesmart-chains`. Guide: `docs/streaming.md` ("Live option chains") and `docs/analytics.md`;
  differences in `docs/deviations.md`; example `examples/LiveOptionChainExample.java` (runs on the
  offline broker).
- Streams built by `OfflineBroker` (`stream`, `asyncStream`) can open live chains on the broker's
  script master.
- `Quote.ulpp()` / `Quote.llpp()` and `DepthAck` / `DepthFeed` `ue()` / `le()`: the LPP (limit
  price protection) band, upper and lower. F&O contracts only; not in TradeSmart's API docs
  (observed live 2026-11-28); `null` when absent.
- **`@since 2.1.0`** in the Javadoc of every public type (the API baseline for later releases).
- **Two size limits in `ClientConfig`** (Java-only settings, with accessors and builder methods):
  `maxStreamMessageBytes` (default 1 MiB, `fromMap` name `max_stream_message_bytes`), the largest
  stream message, and `maxResponseBytes` (default 64 MiB, `fromMap` name `max_response_bytes`),
  the longest response body read (REST calls and script-master downloads). What happens past them:
  "Security" below, [Security](docs/security.md#input-limits) and
  [Deviations](docs/deviations.md#size-limits).
- **A CycloneDX SBOM is attached to every release** (`tradesmart-<version>-cyclonedx.json` and
  `-cyclonedx.xml`, classifier `cyclonedx`, signed like the jar).
- The build enforces a branch coverage floor (0.80) next to the line coverage floor (0.90).

### Changed

Against the earlier builds of 2.1.0 (none was published):

- **`ChainRow` has four new components**, `bid`, `ask`, `previousOpenInterest` and `updatedAt`
  (filled by live chains; `optionChainSnapshot()` leaves them `null`), so its canonical
  constructor now has 12 components.
- **`GetOptionChain` has a fixed client-side rate limit of 5 calls per second and 60 per minute**
  (group `option_chain`), set by TradeSmart to protect the service. It covers `optionChain()`, the
  chain lookup of `optionChainSnapshot()` and `request("GetOptionChain", ...)`, follows
  `rateLimitMode`, and is not a `ClientConfig` setting.
- **`count` above 50 is now refused client-side**: `optionChain()` and `optionChainSnapshot()`
  throw `RequestValidationException` for a `count` outside 1 to 50 and send nothing (before, a
  `count` above 50 was sent to the server).
- **`AsyncTradeSmart` waits on timers**: a call waiting for the client-side rate limit or for its
  retry back-off holds no thread (each client has one `tradesmart-timer-N` thread, from its first
  wait); before, every waiting call held a `tradesmart-async-N` thread. Cancelling or closing during
  such a wait still sends nothing. How long a call can take in all: `docs/timeouts.md`.
- A stream's heartbeat keeps ticking after an `Error` in one tick (one WARNING), and every reconnect
  restarts ticks that ended. `AsyncTradeSmart` calls made after `close()` no longer clear the
  caller's interrupt flag. Each response body is parsed once, also with DEBUG logging on.
- **The script master is parsed streaming**, into compact rows, and a stale file is downloaded once
  for concurrent callers (the others wait for that download and use its file); each call still
  gets a fresh list ([Instruments](docs/instruments.md)).
- `tradesmart-timer-N`, the async client's timer thread, also ends after 60 s with no wait pending
  (the next wait starts it again), so a client that is never closed does not keep it.

### Fixed

- **A live chain row is always one tick's values with that tick's `updatedAt`.** A `rows()`,
  `snapshot()` or `onUpdate` row read while a tick was being received could carry the new prices
  with the previous tick's `updatedAt` (or, on a key's first tick, prices with a `null`
  `updatedAt`). The chain now keeps each key's merged values and receive instant together; depth
  messages of a chain's key still update its values (not `updatedAt`).

### Security

Details: [Security](docs/security.md), [Timeouts](docs/timeouts.md) and
[Deviations: size limits](docs/deviations.md#size-limits).

- **WARN when a JVM debug property can print the access token:** `jdk.httpclient.HttpClient.log`
  with `headers`, `content`, `frames` or `all`, `javax.net.debug` (any value),
  `jdk.internal.httpclient.debug` and `jdk.internal.httpclient.websocket.debug` set to `true`. One
  WARN per JVM and property on `tradesmart.transport`, naming the property, never its value; the
  SDK never changes the properties.
- **WARN for a plaintext URL:** a `baseUrl`, `wsUrl`, `authorizeUrl` or `scriptMasterBaseUrl` that
  is `http://` or `ws://` to a host that is not loopback logs one WARN per setting and URL on
  `tradesmart.transport` when the configuration is built, naming the setting, never the URL.
  Plaintext URLs are still accepted.
- **Stream messages over `maxStreamMessageBytes`** (UTF-8 bytes, all fragments together) close
  that connection with one WARN on `tradesmart.stream`, and the stream reconnects. A connection that
  held for 2 × `heartbeatInterval` is healthy, however it ended, and refills the reconnect budget
  as usual; `reconnectMaxAttempts` oversized drops in a row with no healthy connection between
  them (20 when it is unlimited) end the stream with `reconnect attempts exhausted`, so oversized
  messages after healthy periods never end it.
- **Response bodies over `maxResponseBytes`** are abandoned while they are read. An order write
  then fails with `OrderStatusUnknownException` (it may have been executed; never resent), a read
  with `NetworkException`, not retried. Both messages name `max_response_bytes` and its value,
  never the body.
- **The script master's zip may unzip to at most 512 MiB**, all the members read counted together
  (the skipped ones too); past it the call fails with `ResponseParseException` and nothing is
  saved.
- **JSON numbers whose written exponent is outside ±10 000** stay their original text (a `String`
  in `raw()`, `extra()`, error bodies and stream values) and are never expanded; a typed field
  refuses them with the usual parse error. No number whose plain text is over 65 536 characters is
  written as JSON.
- **Token and keys files:** on Linux and macOS the save drops the group and other bits of the SDK's
  own default folder (`$XDG_CONFIG_HOME/tradesmart` or `~/.config/tradesmart`, as resolved without
  `TRADESMART_TOKEN_FILE`) when it already exists, belongs to you and is not a symbolic link, with
  one INFO on `tradesmart`; any other folder open to group or others is never changed and gets one
  WARN. On Windows (NTFS) `token.json` and `credentials.json` get an owner-only ACL (the user
  running the SDK and the file's owner, no inherited entries). A drive with neither POSIX
  permissions nor ACLs gets one WARN.
