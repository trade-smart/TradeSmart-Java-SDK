# Streaming

Live prices (touchline and depth), order updates and position updates over TradeSmart's WebSocket.
The SDK has two stream classes, the two calling styles of the shared behaviour contract:

| Class | Style | Use it when |
| --- | --- | --- |
| `TradeSmartStream` | Blocking: `start()` returns once connected; a `StreamListener` receives everything | Plain Java programs and services; the simplest choice |
| `AsyncTradeSmartStream` | `CompletableFuture` methods; an `onMessage` callback, a `Flow.Publisher` or a blocking iterator | Code built on `CompletableFuture` or reactive streams |

Both connect, authenticate, send heartbeats, reconnect with back-off and resubscribe by themselves,
and both are single-use: create a new stream after `close()`. The snippets use the imports of the
[guide's introduction](README.md#about-the-code-on-these-pages).

## `TradeSmartStream` with a listener

```java
StreamListener listener =
    new StreamListener() {
      @Override
      public void onTouchline(StreamMessage message) {
        if (message instanceof TouchlineFeed feed) {
          System.out.println(feed.tradingsymbol() + " " + feed.lastPrice());
        }
      }

      @Override
      public void onOrderUpdate(OrderUpdate update) {
        System.out.println(update.orderId() + " " + update.status());
      }

      @Override
      public void onReconnect() {
        // Updates sent while the stream was down are not replayed: read the order book again.
      }

      @Override
      public void onError(Throwable error) {
        System.err.println("stream error: " + error);
      }
    };
try (TradeSmartStream stream = TradeSmartStream.fromEnv(listener)) {
  stream.start(); // returns once CONNECTED, or throws
  stream.subscribeTouchline(List.of("NSE|22", new ScripKey("NSE", "2885")));
  stream.subscribeOrders();
  stream.runForever(); // blocks until the stream is closed or fails for good
}
```

- `start()` waits at most `2 × wsAuthTimeout + 5` seconds by default (`start(Duration)` sets another
  limit), then throws `RequestTimeoutException` and stops the stream. An expired token or a refused
  login is `AuthenticationException`.
- **Callbacks** run one at a time on one daemon thread, `tradesmart-callbacks`, in arrival order:
  `onMessage` first, then the callback for the message's type (`onTouchline`, `onDepth`,
  `onOrderUpdate`, `onPosition`). A slow callback never delays reading, heartbeats or reconnects.
- A callback that **throws an exception** is logged and passed to `onError`; the stream continues
  (an exception from `onError` itself is only logged). A callback that throws an **`Error`** stops
  the stream; after such a fatal error `onDisconnect` is not delivered.
- `stop()` (and `close()`) waits up to 5 seconds (`stop(Duration)`); from the moment it is called no
  further message reaches your callbacks. Inside a callback it only requests the shutdown and
  returns at once. `runForever()` inside a callback throws `IllegalStateException`.
- The subscribe and unsubscribe methods work from any thread, inside callbacks too. They send the
  request and return; they never wait for the server's acknowledgement.
- `fromClient(client, listener)` builds a stream from an existing client's id, token and
  configuration; the constructors take a client id and a token (a `String` or an `AccessToken`).

## `AsyncTradeSmartStream`

```java
AsyncTradeSmartStream stream =
    AsyncTradeSmartStream.fromEnv(
        AsyncTradeSmartStream.Options.builder()
            .onMessage(message -> System.out.println(message))
            .onStateChange(state -> System.out.println("state " + state))
            .build());
stream.connect().thenCompose(v -> stream.subscribeTouchline("NSE|22")).join();
Thread.sleep(30_000);
stream.close().join();
```

- The options name each callback twice: `onMessage(Consumer)` or `onMessageAsync(Function<...,
  CompletionStage<?>>)`, `onStateChange` or `onStateChangeAsync`. Separate names keep a lambda such
  as `m -> send(m)` unambiguous; setting both forms of one callback is a `ConfigurationException`.
- `onMessage` runs on the `tradesmart-callbacks` thread, one message at a time; the stage an
  `onMessageAsync` callback returns is awaited before the next message. A callback that throws, or a
  stage that fails, is logged at ERROR and delivery continues.
- `onStateChange` runs one at a time **on its own daemon thread** (also named
  `tradesmart-callbacks`), in transition order, not on the message thread.
- The futures complete on the SDK's own daemon threads (`tradesmart-async`), never on the JDK's
  WebSocket threads. The subscription methods do not wait for the network: their futures are
  complete when returned.
- `close()` gives a running `onMessage` (or its stage) and the running state callbacks up to 2
  seconds each; then it gives up on them with one WARNING (a still-running `onMessage` thread is
  interrupted). Called from a state callback, it does not wait for the state callbacks.

### Iterating: `messages()` and `blockingIterator()`

`messages()` is a `java.util.concurrent.Flow.Publisher<StreamMessage>` (the Java form of Python's
`async for`). It allows **one subscriber at a time** (a second one gets
`onError(IllegalStateException)`), honours `request(n)`, and **buffers only from the moment of
subscription**: messages received before anyone subscribed are not replayed. After the stream ends
it signals `onComplete`, or `onError` with the terminal error. For simple programs,
`blockingIterator()` wraps it:

```java
AsyncTradeSmartStream stream =
    AsyncTradeSmartStream.fromEnv(AsyncTradeSmartStream.Options.defaults());
Iterator<StreamMessage> messages = stream.blockingIterator(); // subscribe before connecting
stream.connect().join();
stream.subscribeOrders().join();
while (messages.hasNext()) {
  StreamMessage message = messages.next();
  if (message instanceof OrderUpdate update) {
    System.out.println(update.orderId() + " " + update.status());
    stream.close(); // the iterator ends after the messages already received
  }
}
```

## Instruments, limits and snapshots

- An instrument is `"EXCH|TOKEN"` (such as `"NSE|22"`), a `ScripKey`, or a `List` of either.
  Anything else is a `RequestValidationException` and nothing is sent.
- One stream holds at most **1,000** touchline and depth subscriptions; beyond that the subscribe
  call throws `SubscriptionLimitException` and nothing is sent.
- `snapshot("NSE|22")` returns the latest merged wire fields of an instrument as an unmodifiable
  `Map<String, String>` (wire key to exact wire text), or `null` when the instrument has not been
  seen. `state()`, `reconnectCount()` and `heartbeatAcks()` report the stream's health.

**Use one stream per login.** TradeSmart keeps only the newest stream connection of a login: when a
second one opens, in the same program or in another, the server closes the first. Both streams then
reconnect and close each other again and again, and each misses updates meanwhile. Run one stream and
share its data. The 1,000 subscriptions are therefore in practice the limit of the whole login. The
sign is this WARN of the logger `tradesmart.stream`, repeated:

```text
WebSocket connection closed by the server (code 1000); reconnecting. If this repeats, another stream is probably using this login: TradeSmart keeps only the newest stream connection of a login
```

No log line appears until you set up logging ([Logging](logging.md)); without it, the sign is a reconnect
count (`reconnectCount()`) that keeps rising.

## Live option chains

`stream.optionChain(exchange, symbol, options)` watches one option series on the stream's own
connection. Its contracts come from the script master and its prices, open interest, bid and ask
from touchline ticks, so building, reading, recentring, reconnecting and closing a chain **send no
REST request** (the script-master file download is its only HTTP traffic). Use it instead of
calling `optionChainSnapshot` in a loop ([Option analytics](analytics.md#live-option-chain)).
`NIFTY` is the script master's `Symbol` of the series and `NSE|26000` a placeholder key for its
underlying index:

```java
import in.tradesmartonline.sdk.analytics.ChainRow;
import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;

try (TradeSmartStream stream = TradeSmartStream.fromEnv(new StreamListener() {})) {
  stream.start(); // a chain needs a running stream
  LiveOptionChain.Options options =
      LiveOptionChain.Options.builder()
          .strike(25000) // or no strike: centre on the underlying's first price
          .count(10) // listed strikes on each side, 1 to 50 (default 25)
          .underlying("NSE|26000")
          .autoRecenter(true) // follow the underlying
          .onUpdate((chain, row) -> System.out.println(row.strike() + " " + row.lastPrice()))
          .build();
  try (LiveOptionChain chain = stream.optionChain(Exchange.NFO, "NIFTY", options)) {
    for (ChainRow row : chain.rows()) { // sorted by strike, then CE before PE
      System.out.println(row.tradingsymbol() + " " + row.bid() + " " + row.ask());
    }
    OptionChainSnapshot snapshot = chain.snapshot(); // pcr() and maxPain() work as usual
    System.out.println(snapshot.pcr() + " " + chain.centre() + " " + chain.strikes());
    chain.recenter(25300);
  } // close() releases every key the chain holds
}
```

On `AsyncTradeSmartStream` the same call returns a `CompletableFuture<AsyncLiveOptionChain>`, with
`AsyncLiveOptionChain.Options`; its `recenter(...)` and `close()` return `CompletableFuture<Void>`
(it is not `AutoCloseable`):

```java
AsyncTradeSmartStream stream =
    AsyncTradeSmartStream.fromEnv(AsyncTradeSmartStream.Options.defaults());
stream.connect().join();
AsyncLiveOptionChain chain =
    stream
        .optionChain(
            Exchange.NFO,
            "NIFTY",
            AsyncLiveOptionChain.Options.builder()
                .underlying("NSE|26000") // no strike: centre on the underlying's first price
                .count(10)
                .onUpdate((c, row) -> System.out.println(row.strike() + " " + row.lastPrice()))
                .build())
        .join();
chain.recenter(25000).join();
chain.close().join();
stream.close().join();
```

**Options.** `LiveOptionChain.Options.builder()` (and `AsyncLiveOptionChain.Options.builder()`)
sets `expiry`, `strike`, `count`, `underlying`, `autoRecenter` and `onUpdate`:

- **Series.** `exchange` is one with options in the script master (`NFO`, `BFO`, `MCX`, `CDS`,
  `BCD`); `symbol` is the script master's `Symbol` as filed (`NIFTY`, `BANKNIFTY`; on BFO the common
  name, `SENSEX`, or the code in the file, `BSXOPT`), compared trimmed and ignoring case. `expiry` is a `LocalDate`; `null` (the
  default) takes the nearest expiry not yet past its close. `underlying` is one key, `"NSE|26000"`
  or a `ScripKey`, held for the chain's whole life.
- **Checks.** An exchange without options (not `NFO`, `BFO`, `MCX`, `CDS` or `BCD`), a blank
  symbol, a `count` outside 1 to 50, `autoRecenter(true)` without an underlying, neither a strike
  nor an underlying, an underlying that is not one instrument key, or a strike that is not a finite
  decimal is an `IllegalArgumentException` before anything is downloaded; no matching contract is
  an `IllegalArgumentException` before anything is subscribed. A `null` exchange, symbol or options
  is a `NullPointerException`. On `AsyncTradeSmartStream` none of these is thrown: every one of
  them (the `IllegalArgumentException`s and the `NullPointerException`) comes back as the cause of
  a failed future. On the async options, setting both `onUpdate` and `onUpdateAsync` is a
  `ConfigurationException` at `build()`.
- **When the chain is ready.** The blocking `optionChain(...)` needs a started stream (before
  `start()` or after `stop()` it throws `TradeSmartException`) and returns once the contracts are
  read and the first window is subscribed. The async factory works before `connect()` too (the keys
  are subscribed on connect, as for `subscribeTouchline`). A script-master download error fails the
  call; nothing is subscribed and the stream stays usable.

**Window.** The centre is `strike`, or with no strike the underlying's price: its known price when
you or another chain already hold the underlying (the first window is then in place when
`optionChain` returns), else the price of its first acknowledgement or tick (until then `rows()` is
empty and no contract is subscribed). `centre()` is the listed strike nearest to it (ties to the
lower), `null` until known. The window is the `count` listed strikes at or below the centre and the
`count` above it, each with CE and PE: **4 × `count` contracts, at most 200**, plus the underlying
key. Strikes are counted in listed steps, and the window is shorter at the edge of the listed range.

**Rows.** `rows()` returns `ChainRow`s (sorted by strike, then CE before PE) with `lastPrice`,
`openInterest`, `volume`, `close`, `bid`, `ask`, `previousOpenInterest` and `updatedAt`, taken
from the stream's latest merged values: a row starts with the subscription acknowledgement's values
and changes with every tick. `updatedAt` is when the last touchline message (acknowledgement or
tick) for that contract arrived while the chain held it, `null` until the first. A contract that
you or another chain already held when this chain took it is not subscribed again (no new
acknowledgement), so its `updatedAt` stays `null` until its next tick; its values are there at once.
`snapshot()` returns an `OptionChainSnapshot` of the current values (contracts with no value yet
are in `missing()`), so `pcr()` and `maxPain()` work as for `optionChainSnapshot`. `exchange()`,
`symbol()`, `expiry()`, `centre()`, `strikes()` and `isClosed()` read the chain; a closed chain
still reads its last values.

**Updates and threads.**

- `TradeSmartStream`: `onUpdate(chain, row)` runs on the `tradesmart-callbacks` thread like every
  listener method, after your own `onTouchline` when the same tick also reaches you. An exception
  in it is logged and passed to `onError`; an `Error` stops the stream. While the callbacks lag
  behind, the waiting updates of a contract only the chains hold are merged: only its latest row is
  passed on.
- `AsyncTradeSmartStream`: the chain is fed as ticks are read, whether or not you consume messages.
  `onUpdate` runs on the stream's `tradesmart-chain-callbacks` daemon thread, one call at a time;
  an `onUpdateAsync` (returning a `CompletionStage`) is called there and its stage is not waited
  for, so a slow stage never holds up the next update. While that thread lags behind, the waiting
  updates of a contract merge to its latest row. An exception or a failed stage is logged at ERROR
  on `tradesmart.stream`.
- Keep `onUpdate` short. `recenter` and `close` work inside it.

**Recentre.** `recenter(strike)` (a `BigDecimal`, decimal text or a `long`) first re-reads the
script master, so strikes listed since the chain was opened are used, then subscribes the new
contracts first and releases the dropped ones after; contracts in both windows keep their values.
An expiry no longer listed is an `IllegalArgumentException` and a download failure its own error;
either way the chain is unchanged. With `autoRecenter(true)` the chain recentres on its own when the
listed strike nearest the underlying's price is **2 listed strikes or more** from the centre, **at
most once every 5 seconds**, tried only on an underlying tick. Automatic recentres never download
the script master; they use the list read last. They run on one more daemon thread,
`tradesmart-chains`, started when first needed (the first automatic window change).

**Holders and tick routing.**

- **Keys have holders.** Each touchline key is held by you (your `subscribeTouchline`) and/or by
  any number of chains. TradeSmart is sent a subscribe only for a key no one held, and an
  unsubscribe only when its last holder lets go. So your `unsubscribeTouchline` never cuts a key a
  chain still holds, and closing a chain never cuts a key you (or another chain) still hold. Your
  `subscribeTouchline` still sends every key you give, held or not, so you get a fresh
  acknowledgement as before.
- **Tick routing.** A chain's keys never reach your callbacks (`onTouchline`, `onMessage`,
  `messages()`) unless you subscribed them yourself; their ticks feed the chains alone. Keys you hold
  reach you as before, and so do late ticks for keys no one holds any more. `snapshot(key)` has the
  latest values of every key, whoever holds it. The unsubscribe acknowledgement (`UnsubscribeAck`)
  that a chain's release causes still reaches you.

**Limits.** The 1,000-subscription limit counts every key once, however many holders it has: the
same contract in two chains, or in a chain and your own subscriptions, counts once. Opening a chain
or calling `recenter()` beyond the limit throws `SubscriptionLimitException` (on the async stream, a
failed future) and changes nothing. A window change the chain makes on its own (the first window of
a chain with no strike, an automatic recentre) is never thrown into the stream: the chain keeps its
old window and the next try waits 5 seconds; on `TradeSmartStream` the refusal is logged at WARNING
and the `SubscriptionLimitException` goes to `onError`; on `AsyncTradeSmartStream` it is logged at
WARNING only.

**Reconnect.** After a reconnect every held key is subscribed again once, chains' keys included;
rows keep their last values and their old `updatedAt` until the new acknowledgements arrive.

**Close.** `close()` stops the chain's updates at once and, after a window change in progress,
releases every key it holds (a `recenter` that had not moved the window yet fails with
`TradeSmartException`). It is idempotent; the async `close()` returns the same outcome to every
caller and gives running callbacks and stages up to 2 seconds, then gives up on them with one
WARNING. Closing (or stopping) the stream closes its chains without sending unsubscribes (the
connection is closing anyway). The Java-specific details of the threads and of closing from inside a
callback are in [Deviations](deviations.md#live-option-chains).

**Known limitation.** A chain with no strike whose underlying key you (or another chain) already
hold, but whose subscription TradeSmart has not acknowledged yet, can centre on an older cached
price of that key. The next automatic recentre corrects it, or call `recenter()`.

A runnable program that needs no account:
[`examples/LiveOptionChainExample.java`](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/examples/LiveOptionChainExample.java)
(on the offline broker). On the [offline broker](testing.md#the-brokers-stream), open chains on
`broker.stream(listener)` or `broker.asyncStream(options)`: a stream built with
`TradeSmartStream.fromClient(broker.client(), listener)` cannot reach the broker's script master.

A chain carries prices, not Greeks; to compute IV and Greeks from its rows and the stream's price
of the future, with each row's buildup and the chain's PCR and max pain, see
[Live Greeks, buildup, PCR and max pain from the stream](analytics.md#live-greeks-buildup-pcr-and-max-pain-from-the-stream).

## Message types

Every message is a record implementing the sealed interface `StreamMessage`:

| Wire `t` | Record | Delivered to (`TradeSmartStream`) |
| --- | --- | --- |
| `tk`, `tf` | `TouchlineAck`, `TouchlineFeed` | `onTouchline` |
| `dk`, `df` | `DepthAck`, `DepthFeed` | `onDepth` |
| `om` | `OrderUpdate` | `onOrderUpdate` |
| `pk`, `pm` | `PositionAck`, `PositionUpdate` | `onPosition` |
| `uk`, `udk`, `uok`, `upk` | `UnsubscribeAck` | `onMessage` |
| any other | `UnknownMessage` (the raw fields kept) | `onMessage` |

`DepthAck` and `DepthFeed` carry the five levels, `uc()`/`lc()` and `ue()`/`le()`, the upper/lower
LPP (limit price protection) band (F&O only; not in the API docs, observed live 2026-11-28).

The connect and heartbeat replies (`ConnectAck`, `HeartbeatAck`) are handled by the stream itself.
On Java 21 or newer a `switch` with record patterns over `StreamMessage` is checked for
completeness by the compiler; on Java 17 use `instanceof` patterns as above. A feed message carries
only the fields that changed: `null` means "not sent this time", and `snapshot(key)` holds the
merged latest values.

## Falling behind

While your callbacks (or the `messages()` subscriber) lag behind by `streamBacklogLimit` messages
(1,000) or more, touchline and depth updates of the same instrument are merged, the latest value of
each field winning, and a WARNING says so. Order and position updates are never merged, dropped or
reordered. Do the minimum in a callback (update state, hand work to a queue).

## States

`StreamState` is `DISCONNECTED`, `CONNECTING`, `AUTHENTICATING`, `CONNECTED`, `RECONNECTING` or
`CLOSED`. A lost connection is retried up to `reconnectMaxAttempts` (20) times with a growing delay
(`reconnectBackoffBase` 1 s to `reconnectBackoffCap` 60 s), then the stream fails with
`NetworkException` (`onError`, or the publisher's `onError`). An expired token ends the stream with
`AuthenticationException`: log in again and create a new stream.
