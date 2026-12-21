# Deviations from the Python reference

Every TradeSmart SDK follows one shared behaviour contract, and the Python SDK is its reference
implementation. The Java SDK passes the same conformance vectors. Where Java's platform makes an
exact copy impossible or unsafe, it differs on purpose; this page lists every such difference with
its reason. None of them weakens the order-safety rules: an order is never sent twice, and an
unclear outcome is always reported.

## Connections and the HTTP client

- **Idle-connection settings are JVM-wide.** `keepaliveExpiry` and `maxKeepaliveConnections` are
  validated and kept, but the JDK's `HttpClient` takes its idle timeout and pool size from JVM-wide
  properties that a library must not set. Start the JVM with
  `-Djdk.httpclient.keepalive.timeout=50` to match the other SDKs
  ([Configuration](configuration.md#connections-and-the-jvm)). `maxConnections` is enforced per
  client, by the SDK.
- **Proxies.** Python's HTTP library reads `HTTPS_PROXY` from the environment. The Java SDK uses the
  JVM's proxy settings (`ProxySelector.getDefault()`: `-Dhttps.proxyHost`,
  `-Djava.net.useSystemProxies=true`); anything else goes through your own `HttpClient`. There is no
  proxy setting, because the contract has none.
- **Java-only warnings.** The Java SDK logs one WARN when a JVM debug property can print the access
  token, and when a URL setting is plain `http://` or `ws://` to a host that is not loopback; Python
  and JavaScript give neither warning ([Security](security.md)).
- **The JDK may retry a TCP connect** within the connect timeout. No request bytes are sent before a
  connection is open, so this never resends an order.
- **`jdk.httpclient.enableAllMethodRetry` refuses writes.** With that JVM property set, the JDK may
  resend any request, a `POST` too. The SDK then refuses every state-changing call with
  `ConfigurationException` before anything is sent (and logs one WARNING per JVM, at the first client);
  reads still work. Order safety beats convenience. Besides, a state-changing request's body can be
  read by the JDK once only, so any resend the SDK cannot see fails instead of sending the order
  again.
- **An injected `HttpClient`'s `Authenticator`** answering a `401`, or a proxy answering `407`, would
  make the JDK resend the request. For a state-changing call that resend fails and the call reports an
  unknown outcome (`OrderStatusUnknownException`) instead of sending the order twice.
- **An injected `HttpClient` that follows redirects is refused** (`ConfigurationException`): the JDK
  cannot turn redirects off per request.
- **A read timeout counts from the last bytes the JDK delivered.** If the JVM itself stalls (a long
  garbage-collection pause, a frozen container) for longer than `readTimeout`, a reply already
  waiting in the socket can be reported as a read timeout (`RequestTimeoutException`, possibly
  sent; for an order, `OrderStatusUnknownException`), never as "not sent" and never retried.
- **Closing on JDK 17.** `HttpClient.close()` exists from JDK 21. On JDK 17 the SDK drops the client
  at `close()`, and the JDK's selector thread (a daemon) ends when the client is garbage-collected.

## Script-master downloads

- **The JDK may send a download's `GET` more than once.** The contract makes a script-master
  download a single attempt, and the SDK never retries it: its request count (the one the
  conformance vectors check) is counted above the JDK. But the JDK's client re-sends a `GET` by
  itself when a connection fails before the response. Each download uses a fresh `HttpClient` with no
  pooled connection to keep this rare, and with your own injected `HttpClient` a stale pooled
  connection can trigger it. A download changes nothing on the server, so a repeated `GET` is
  harmless.
- **A slow connect may be reported as a read timeout.** For a download only, when `readTimeout` is
  shorter than `connectTimeout`, a connect that takes longer than `readTimeout` is reported as a read
  timeout (possibly sent) rather than a connect timeout (not sent). The exception type,
  `RequestTimeoutException`, is the same, and a download changes nothing.
- **The default cache folder** is `$XDG_CACHE_HOME/tradesmart` (else `~/.cache/tradesmart`) on Linux
  and macOS and `%LOCALAPPDATA%\tradesmart\Cache` on Windows, the same as the JavaScript SDK, so the
  files are shared with it.
- **A file that cannot be saved** throws `java.io.UncheckedIOException` (Python raises `OSError`).
- **An unknown exchange** throws `IllegalArgumentException` whose message does not repeat the value.
- **One download per file at a time.** Concurrent calls that find the same file stale wait for one
  download instead of each sending their own (the contract does not say; Python and JavaScript
  download once per caller).

## Size limits

The contract states no size limit; the Java SDK sets two, so that a damaged or hostile response
cannot exhaust the heap or the disk:

- **Response bodies: `maxResponseBytes`, 64 MiB by default** (REST calls and script-master downloads;
  the largest real responses are a few MB). A longer body is abandoned while it is read. On a
  state-changing call (an order, GTT or OCO write) the request may already have been executed, so the
  outcome is unknown: `OrderStatusUnknownException`, never resent. On a read it is a
  `NetworkException`, as any other failure while reading a body, but it is not retried: the same body
  would come again. Both messages name the setting and its value (`the response body exceeded
  max_response_bytes (67108864 bytes)`), never the body.
- **The script master's text file: 512 MiB unzipped** (an NFO file is tens of MB). A zip whose
  members unzip to more, counted together up to the member that is kept (members that are skipped
  are unzipped too, to reach the next one), is refused while it is unzipped with
  `ResponseParseException`; nothing is saved and the temporary file is removed.

## Prices, numbers and times

- **A `double` price is sent as its shortest round-trip text**, the same on every JDK (`101.1` is
  `101.1`; `0.1 + 0.2` is `0.30000000000000004`; use `Prices.roundToTick`). Python does the same with
  `repr`, with two differences: an integral `double` is sent without a fraction (`2000.0` is `2000`,
  Python `2000.0`), and `-0.0` is sent as `0`.
- **A `String` price** is sent as plain decimal text with its own digits, as Python writes the
  `Decimal` of the stripped text (`"2001.00"` is `2001.00`, `"1e2"` is `100`, `" 101.50 "` is
  `101.50`).
- **The decimal grammar is stricter** for `String` prices and for numbers in responses: ASCII digits
  only, no `_` separators, an exponent within ±1000 (the JavaScript SDK's grammar). Python's
  `Decimal` accepts more.
- **Analytics snapshot values** (`Analytics.buildupFromSnapshot`) are read in the same stricter
  grammar: a value with `_` separators, non-ASCII digits or an exponent beyond ±1000 counts as
  missing, where Python reads it. A `Double` value is read as its shortest decimal, as Python's
  `str(float)`.
- **`Retry-After`** (read on an HTTP 429 only) must be a plain decimal number of seconds in the same
  stricter grammar (ASCII digits, no `_`, surrounding whitespace ignored, sign kept); anything else,
  an HTTP date included, is ignored and the normal back-off applies. Python reads it with `float()`,
  which accepts a little more (`1_0`, non-ASCII digits).
- **A response number with an exponent beyond ±10 000** (for example `1e999999999`) stays its
  original text in `raw()`, `extra()`, error bodies and stream values (a `String`), and is never
  expanded; Python keeps it as a `Decimal`. A typed field refuses it as above
  ([Security](security.md#input-limits)).
- **`NaN` and `Infinity` in a response** are refused while reading the JSON (JSON does not allow
  them): a read throws `ResponseParseException`, a write reports an unknown outcome. Python's JSON
  reader accepts them.
- **`Prices.roundToTick` never returns a negative zero** (`BigDecimal` has none; Python writes
  `-0.00`).
- **IST timestamps in responses** are parsed more narrowly than Python's `strptime`: ASCII digits,
  exactly one space between date and time, no space-padded day. Text outside that shape is a field
  that does not parse, handled by the contract's field rules like any other (a lenient field becomes
  `null` with the text kept in `raw()`; otherwise `ResponseParseException`).
- **Model `equals` is scale-sensitive** on decimal components (`BigDecimal.equals`: `1.5` is not
  `1.50`), unlike Python's `Decimal`. Compare prices with `compareTo`.
- **Time inputs** are one type, `TimeInput`; a `LocalDateTime` (Java's naive datetime) is refused by
  the call on field `time`, not when `TimeInput.of` runs.
- **A list field the contract calls nullable is an empty list in Java.** Model lists are never `null`
  (and are unmodifiable): where Python gives `None` (the field is absent, or the list fails to parse,
  such as an OCO row's `oco_triggers` whose trigger value is not a number), Java gives `List.of()`.
  Nothing is lost: on such an OCO row `stopLoss()` and `target()` are `null` as in Python, and `raw()`
  keeps the wire value.

## Configuration

- **Settings are typed.** The builder cannot receive `2.0` for an integer setting.
  `ClientConfig.fromMap` takes untyped values and validates them as Python does, so no conformance
  case is skipped. One difference: an integer value beyond Java's `int` range is refused with the
  same message as a value below the minimum (`must be an integer >= 0`), although it is above it.
- **Exception messages name settings in snake_case** (`max_slices`, `order_rate_limit_per_minute`),
  the contract's names, not the builder's camelCase. Likewise the log hint after an unknown outcome
  names `orders()` and `pending_gtts()`.
- **`accessToken()` returns only an `AccessToken`.** When the token was set as text (a `String`,
  through `TradeSmart.Options.accessToken(String)` or `setAccessToken(String)`), `accessToken()`
  returns `null`: Java's typed accessor has one return type, and a plain token has no expiry to
  report. The token is still sent on every call. Set an `AccessToken` (or use `generateSession`)
  when you need it back.
- **The sandbox setting is `apiEnvironment`, not `environment`.** The contract's `environment`
  setting is `ClientConfig.Builder.apiEnvironment(ApiEnvironment)` and `ClientConfig.apiEnvironment()`
  (`null` is "not set"), because `ClientConfig.environment()` already names the process-environment
  seam used for `fromEnv`. The key of `ClientConfig.fromMap` is the contract's `environment`
  (a `String` `production` or `sandbox`, or an `ApiEnvironment`), and clients and streams expose
  `apiEnvironment()`. The sandbox's login command is `java -jar tradesmart-<version>.jar login
  --sandbox`.

## The saved login

- **The owner check** on Linux and macOS compares the file's owner with the JVM's `user.name`
  (Java has no `geteuid`); when that name cannot be resolved the owner check is skipped, the
  permission check still runs. On file systems without POSIX attributes (Windows) neither runs, as
  the contract allows.
- **Timestamps** in the token file with a UTC offset beyond ±18:00 are refused (`java.time`'s
  limit).
- **Paths.** The home folder comes from `HOME` (`USERPROFILE` on Windows), never from `user.home`; a
  leading `~` is that folder and `~otheruser` is not expanded. The default path is made absolute
  against the current directory.
- **Owner-only writes go further than Python:** the SDK's own existing default `tradesmart` folder loses its
  group and other bits on save (one INFO), any other folder open to group or others gets one WARN per run
  and is left unchanged, and on Windows (NTFS) the file gets an ACL for the user and owner only,
  with no inherited entries; a drive with neither gets one WARN
  ([Security](security.md#token-and-keys-files)). Python creates the folder `0700` and the file
  `0600` only.
- **A token containing a lone UTF-16 surrogate** is refused (it cannot be written as UTF-8); Python
  keeps it.

## Errors, interruption and orders

- **Interruption** is `java.util.concurrent.CancellationException`, not an SDK exception, and the
  interrupt flag stays set ([Threads and cancellation](threads-and-cancellation.md)). The order is
  never resent and its outcome line is `unknown`.
- **Sliced orders, interrupted:** no result object. On `TradeSmart` the `CancellationException`
  carries a suppressed `TradeSmartException` note with the order ids placed and the unsent quantity.
  An unknown slice throws a new `OrderStatusUnknownException` for the run, with a longer message
  naming the slices placed. `future.get(timeout)` never stops the slices; `cancel(true)` and
  `orTimeout` on the future returned by `placeSlicedOrder` (not on a stage derived from it) do.
- **Sliced orders, async timeout or cancel:** contract §5.7 and the Python reference attach the noted
  cancellation (order ids placed, unsent quantity) as the cause of the caller's timeout. On
  `AsyncTradeSmart`, `cancel(true)` or `orTimeout` completes the future at once with your own
  `CancellationException` or `TimeoutException`, which carries no order ids. The note goes only to the
  stopped run, and its WARN summary line gives counts and quantities only. A slice that was being sent
  at that moment may still be placed (`accepted` or `unknown`, never resent), so check `orders()`
  (every slice carries your `tag`) before sending anything again.
- **`OrderHistoryEntry` and `TriggeredGtt` are not subtypes** of `Order` and `Gtt` (Java records
  cannot extend each other); they carry the same components plus their own.
- **Every exception is unchecked**, named with Java's `Exception` suffix
  (`OrderStatusUnknownException` for `OrderStatusUnknownError`).

## Streams

- **`AsyncTradeSmartStream.messages()` is a `Flow.Publisher`** with one subscriber at a time, and it
  buffers only from the moment of subscription (messages received before are not replayed).
- **`onStateChange` runs on its own thread** (named `tradesmart-callbacks` too), not on the message
  thread.
- **Closing the async stream** gives a running `onMessage` and the state callbacks 2 seconds, then
  gives up on them and interrupts a still-running `onMessage` (Python cancels it at once). A running
  state-callback stage is abandoned, not cancelled; `close()` called from a state callback does not
  wait for the state callbacks.
- **Subscribe and unsubscribe never wait** for the server's acknowledgement (no 10-second limit): they
  send the request and return.
- **`runForever()` inside a callback** throws `IllegalStateException` (Python raises its SDK error).
- **After a callback throws an `Error`**, which stops the stream, `onDisconnect` is not delivered.
- **A stream message over `maxStreamMessageBytes`** (default 1 MiB, a Java-only setting) closes that
  connection with one WARN, and the stream reconnects; `reconnectMaxAttempts` such drops in a row
  with no healthy connection (one that held for 2 × the heartbeat) between them, 20 when it is
  unlimited, end the stream ([Security](security.md#input-limits)). Python leaves the
  limit to its WebSocket library (said to be 1 MiB by default; unverified), and the other SDKs do not
  count oversized drops apart.
- **Thread names:** the async stream's pool threads are all named `tradesmart-async`, without a
  number.

## Live option chains

The contract's rules for `stream.optionChain(...)` hold on both Java streams; these are the
differences ([Streaming: live option chains](streaming.md#live-option-chains)).

- **Argument errors are `IllegalArgumentException`**, the Java form of the contract's `ValueError`
  (an exchange without options, a blank symbol, a bad `count`, `autoRecenter` without an
  underlying, neither strike nor underlying, an underlying that is not one instrument key, a strike
  that is not a finite decimal, no matching contract, an expiry no longer listed at `recenter`). A
  `null` exchange, symbol or options is a `NullPointerException`. `AsyncTradeSmartStream` throws
  none of them: each comes back as the cause of a failed future.
- **No `TypeError` case for `onUpdate`.** Python's callbacks stream refuses an `async def`
  `on_update` with `TypeError` before anything is downloaded; in Java the types decide it:
  `onUpdate` takes a `BiConsumer` and the async options have a separate `onUpdateAsync` returning
  a `CompletionStage` (setting both is a `ConfigurationException`, as for
  `AsyncTradeSmartStream.Options`).
- **`TradeSmartStream`: `onUpdate` runs on the stream's callbacks thread**
  (`tradesmart-callbacks`), after your own `onTouchline` for the same tick, and its exceptions go
  to `onError`, as on Python's callbacks stream. The contract lists Java under "a single
  callback-style stream" (`onUpdate` in the receive path); Java has two streams, and its blocking
  one follows the callbacks-stream rule so that a chain's callback never runs beside your listener.
- **`AsyncTradeSmartStream`: `onUpdate` runs on a dedicated `tradesmart-chain-callbacks` thread**,
  not inline in the receive path, so a slow callback cannot delay reading, heartbeats or
  reconnects. The chain itself is still fed in the receive path. An `onUpdateAsync` is called on
  that thread and its stage is not waited for. Errors are logged at ERROR (the async stream has no
  `onError`), and a refused automatic window change at WARNING.
- **Chain updates are merged while waiting.** While the thread that runs `onUpdate` lags behind,
  the waiting updates of a contract are merged: `onUpdate` gets that contract's latest row once,
  not every tick. On `TradeSmartStream` this applies to contracts only chains hold (a contract you
  also hold follows your own keys, which merge as before:
  [Falling behind](streaming.md#falling-behind)); on `AsyncTradeSmartStream` it applies to every
  contract of the chain.
- **`AsyncLiveOptionChain` is not `AutoCloseable`**: its `close()` returns a
  `CompletableFuture<Void>`, like `AsyncTradeSmartStream.close()`. `LiveOptionChain` is
  `AutoCloseable` (try-with-resources).
- **Closing waits for running callbacks; it never cancels them.** The contract's close step 2 says
  running async callbacks are "cancelled where the language can". Java waits for a running
  `onUpdate` and for the stages `onUpdateAsync` returned, up to `CLOSE_TIMEOUT` (2 seconds), then
  gives up on them with one WARNING; a stage is never cancelled, even when it is a
  `CompletableFuture`.
- **`close()` called from a stage on another thread waits up to 2 seconds.** `close()` called on
  the `tradesmart-chain-callbacks` thread (inside `onUpdate`, or the synchronous part of
  `onUpdateAsync`) does not wait for that call. Called from a stage of `onUpdateAsync` running on
  another thread and joined there, the chain's `close()` (or the stream's `close()`) waits for that
  same stage, so it returns after 2 seconds with the "still running" WARNING. Workaround: inside a
  stage, call `close()` and return without joining its future; the stage then completes and the
  close finishes at once.
- **Dropping a stream's chains takes the engine lock briefly.** When the stream closes or ends, its
  chains' holdings are dropped without sending unsubscribes. The contract says this never waits for
  the send lock; Java takes the stream engine's lock for that step, which is only ever held for a
  short, bounded time (no network I/O is done under it), so the wait is brief.
- **The factory can fail when the chain closes itself.** If the chain's own `onUpdate` closes it
  before `optionChain(...)` has returned (an acknowledgement can arrive that fast), the factory
  throws (async: fails with) `TradeSmartException` "live option chain is closed", as Python's does.

## Option Greeks

- **`spotPrice` and `underlyingPrice` together** are refused (`IllegalArgumentException`) before
  the script master is downloaded; Python downloads it first and then refuses with the same error.
  No quote is requested either way.
- **Error messages never include a price value.** They name the parameter (`forward must be a
  positive finite number`); Python's add the value (`got <value>`). A rate, a dividend yield or a
  time that is not finite is still shown, as in Python.

## The offline broker

- **OCO alert types on the GTT path.** `PlaceGTTOrder` and `ModifyGTTOrder` with the alert type
  `LMT_BOS_O` or `LMT_SOB_O` are refused with `Not_Ok` "Invalid Input", where the Python and
  JavaScript brokers store them. Only raw `request()` can send that (the typed `placeGtt` has no OCO
  alert type); OCO orders go through `PlaceOCOOrder` (`placeOco`).
- **`close()` also closes the async streams it built** (`asyncStream(...)`), as it closes the
  blocking ones; Python leaves the async streams to the caller.
- **A broker never closed** keeps its private `tradesmart-offline-*` folder until the garbage
  collector runs its `Cleaner`, once nothing refers to the broker. The `Cleaner` does not run at JVM
  exit, so a short JVM can leave such folders in the temporary directory; Python removes them at
  exit. Close the broker (try-with-resources) ([Testing](testing.md#closing-the-broker)).
- **`close()` called from a blocking stream's own callback** leaves that stream not cleanly closed
  (it cannot finish stopping from its own callback thread); close the broker from another thread.

## Packaging

- **JPMS module** `in.tradesmartonline.sdk`: it `requires transitive java.net.http` (an
  `HttpClient` is part of the API, in `TradeSmart.Options`), `requires org.slf4j`, and
  `requires static transitive org.jspecify` (the nullness annotations: needed to compile against
  the SDK, not at run time). The jar also works on the class path.
- **The login command is the jar itself** (`Main-Class`), so `java -jar` runs it with no other jar;
  the Python and JavaScript SDKs install a command. The module declares `requires static
  jdk.httpserver` and `requires static java.logging` for the command's callback server only
  ([The login command](login.md#on-the-module-path)).
