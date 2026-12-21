# Reference

Every public type and method of the TradeSmart SDK for Java, in one page. The Javadoc of each type
has the details. Names follow the shared behaviour contract in Java's style: `place_order` is
`placeOrder`, `order_id` is `orderId`, and record accessors have no `get` prefix (`order.orderId()`).

## Packages

| Package | What is in it |
| --- | --- |
| `in.tradesmartonline.sdk` | `TradeSmart`, `AsyncTradeSmart`, `ClientConfig`, `ApiEnvironment`, `AccessToken`, `Secret`, `TimeInput`, `Prices`, `Version` |
| `in.tradesmartonline.sdk.params` | One parameters class with a builder per method that has options; `Expect` |
| `in.tradesmartonline.sdk.models` | The response records and the sealed `StreamMessage` |
| `in.tradesmartonline.sdk.enums` | The open enums (`Exchange`, `OrderType`, ...) and `Buildup` |
| `in.tradesmartonline.sdk.errors` | `TradeSmartException` and its subclasses |
| `in.tradesmartonline.sdk.stream` | `TradeSmartStream`, `AsyncTradeSmartStream`, `StreamListener`, `StreamState`, `ScripKey`, `LiveOptionChain`, `AsyncLiveOptionChain` |
| `in.tradesmartonline.sdk.greeks` | `OptionPricing` (static functions on `double`), the records `Greeks` and `OptionGreeks` |
| `in.tradesmartonline.sdk.analytics` | `Analytics` (static functions on `BigDecimal`), `OptionChainSnapshot`, `ChainRow`, `MaxPain`, `BuildupReading`, `ChainAnalytics` |
| `in.tradesmartonline.sdk.testing` | `OfflineBroker` (with `OfflineBroker.Instrument`), `Drills`, `Drill`, `OfflineOrder`, `OfflineRequest` |

Packages named `impl` and the login command's `cli` package are not API (the JPMS module does not
export them).

## Clients

`TradeSmart` (blocking) and `AsyncTradeSmart` (each I/O method returns `CompletableFuture<T>` of the
same `T`) have the same methods. Both are thread-safe and `AutoCloseable`; `close()` is idempotent,
and after it every call throws `ConfigurationException("client is closed; create a new client")`
and sends nothing. `AsyncTradeSmart` also has `closeAsync()`.

| Creating | |
| --- | --- |
| `TradeSmart.fromEnv()`, `fromEnv(ClientConfig)` | From the `TRADESMART_*` variables or the saved login ([Configuration](configuration.md#environment-variables-and-the-saved-login)) |
| `new TradeSmart(clientId)`, `new TradeSmart(clientId, TradeSmart.Options)` | `Options.builder()`: `accessToken(String or AccessToken)`, `appKey`, `secretKey`, `config`, `httpClient` |
| `apiEnvironment()` | `ApiEnvironment.PRODUCTION` or `SANDBOX`, the environment the client was built for ([The sandbox](sandbox.md)); the same getter is on `AsyncTradeSmart`, `TradeSmartStream` and `AsyncTradeSmartStream` |
| `clientId()`, `config()`, `accessToken()`, `setAccessToken(String or AccessToken)` | `accessToken()` is `null` when there is no token or the token was set as text (a `String`): only an `AccessToken` is returned |

| Login | Returns |
| --- | --- |
| `loginUrl()` | The TradeSmart login page URL for your App Key |
| `generateSession(code)` | `AccessToken`, also stored on the client (never retried) |

| Account and orders (reads) | Returns |
| --- | --- |
| `profile()` | `UserDetails` |
| `margins()` | `Limits` |
| `positions()` | `List<Position>` |
| `holdings()`, `holdings(HoldingsParams)` | `List<Holding>` |
| `orders()` | `List<Order>` (the order book, one row per order) |
| `orderHistory(orderId)` | `List<OrderHistoryEntry>` |
| `trades()` | `List<Trade>` |
| `orderMargin(OrderMarginParams)` | `OrderMargin` |
| `pendingGtts()` | `List<Gtt>` |
| `triggeredGtts()` | `List<TriggeredGtt>` |
| `gttAlertTypes()` | `List<String>` |

| Orders (state-changing, never retried) | Returns |
| --- | --- |
| `placeOrder(PlaceOrderParams)` | the order id (`String`) |
| `placeSlicedOrder(PlaceSlicedOrderParams)` | `SlicedOrderResult` |
| `modifyOrder(orderId, ModifyOrderParams)` | the order id |
| `cancelOrder(orderId)` | the order id |
| `exitOrder(orderId, Product or String)` | the order id |
| `placeGtt(PlaceGttParams)` | the alert id (`String`) |
| `modifyGtt(alertId, ModifyGttParams)` | the acknowledged alert id (`String`) |
| `cancelGtt(alertId)` | the acknowledged alert id (`String`) |
| `placeOco(PlaceOcoParams)` | the alert id (`String`) |
| `modifyOco(alertId, ModifyOcoParams)` | the acknowledged alert id (`String`) |
| `cancelOco(alertId)` | the acknowledged alert id (`String`) |

| Market data (reads) | Returns |
| --- | --- |
| `searchInstruments(text)` | `List<ScripMatch>` |
| `quote(exchange, token)` | `Quote` |
| `securityInfo(exchange, token)` | `SecurityInfo` |
| `optionChain(exchange, tradingsymbol, strikePrice, count)` (`count` 1 to 50) | `List<OptionContract>` |
| `historicalData(exchange, token)`, `historicalData(exchange, token, HistoricalDataParams)` | `List<Candle>` |
| `dailyHistory(exchange, tradingsymbol, TimeInput from, TimeInput to)` | `List<DailyCandle>` |
| `instruments(exchange)` | `List<Map<String, String>>` (script-master rows) |
| `downloadInstruments(exchange)`, `downloadInstruments(exchange, DownloadInstrumentsParams)` | `Path` |

| Option analytics (reads; estimates and indicators) | Returns |
| --- | --- |
| `optionGreeks(exchange, tradingsymbol)`, `optionGreeks(exchange, tradingsymbol, OptionGreeksParams)` | `OptionGreeks` ([Option Greeks](greeks.md)) |
| `optionChainSnapshot(exchange, tradingsymbol, strikePrice)`, `optionChainSnapshot(exchange, tradingsymbol, strikePrice, count)` | `OptionChainSnapshot` (`rows()`, `missing()`, `pcr()`, `maxPain()`; [Option analytics](analytics.md)) |
| `buildup(exchange, token)` | `BuildupReading` |

`exchange` is an `Exchange` constant or the code as a `String` in any case. The option-chain strike
and the chain-snapshot strike are a `BigDecimal`, `String`, `long` or `double`. Every returned list
is unmodifiable and never `null`.

### Low-level request

`request(endpoint, payload, RequestParams)` calls any endpoint by name, for the ones without a typed
method (such as `PlaceMultiOrder`), with the same transport, rate limits, retry rules and error
handling:

```java
Object body =
    client.request(
        "Limits",
        Map.of(), // the SDK adds uid
        RequestParams.builder().stateChanging(false).build());
System.out.println(body); // a Map<String, Object> (or a List with .expect(Expect.LIST))
```

- `stateChanging` is required: `true` makes the call a write (sent at most once, never retried, an
  ambiguous outcome is `OrderStatusUnknownException`). A name the safety rules know (`PlaceOrder`,
  the GTT and OCO writes, ...) is a write whatever you pass. Without `stateChanging` the call throws
  `IllegalArgumentException` before sending.
- Payload values may be `String`, `BigDecimal` (sent as plain text), `Long`/`Integer`, `Boolean`
  (`Yes`/`No`), an SDK enum (`Exchange.NSE`, `Product.CNC`, ..., sent as its wire code), or a nested
  `Map`/`List` of them. A `null`, a `double`/`float` or any other type is an `IllegalArgumentException`
  before anything is sent.
- The result is the parsed body: an unmodifiable `Map<String, Object>` or `List<Object>`, JSON
  numbers as exact `BigDecimal`s.

## Helpers

| Helper | What it does |
| --- | --- |
| `Prices.roundToTick(price, tickSize)` | Rounds to the nearest tick (half away from zero); `BigDecimal`, `double` or `String` arguments; returns a `BigDecimal` |
| `TimeInput.of(Instant / OffsetDateTime / ZonedDateTime / LocalDate)`, `TimeInput.ofEpochSecond(long)` | A request time ([Instruments](instruments.md#candles)) |
| `AccessToken` | A token and its expiry (`expiresAt()`, the next 06:00 IST; `isExpired()`); `AccessToken.of(token, issuedAt)`; token values are `Secret`s |
| `Secret` | A masked value: `toString()` is `***`, `reveal()` returns it, `equals` in constant time |
| `Version.VERSION` | `"2.3.0"` |
| `ClientConfig` | [Configuration](configuration.md) |
| `ApiEnvironment` | `PRODUCTION`, `SANDBOX`; `wire()` (the text `production` or `sandbox`), `ofWire(text)`. Set with `ClientConfig.Builder.apiEnvironment(...)`, read with `ClientConfig.apiEnvironment()` (`null` is not set) |
| `ClientConfig.SANDBOX_BASE_URL`, `SANDBOX_WS_URL`, `SANDBOX_AUTHORIZE_URL`, `SANDBOX_SCRIPT_MASTER_BASE_URL` | The addresses a sandbox client uses ([The sandbox](sandbox.md)); never set them by hand |

## Parameters classes

Each is immutable, built with `X.builder()...build()`; `build()` does not validate (the call does,
before anything is sent).

| Class | For | Required |
| --- | --- | --- |
| `PlaceOrderParams` | `placeOrder` | `exchange`, `tradingsymbol`, `quantity`, `transactionType`, `product`, `orderType`; `price` for `LIMIT`/`SL` |
| `PlaceSlicedOrderParams` | `placeSlicedOrder` | as `PlaceOrderParams`, plus `maxSliceQuantity`, `maxSlices` (25) |
| `ModifyOrderParams` | `modifyOrder` | the whole order again |
| `OrderMarginParams` | `orderMargin` | as an order, plus `orderId`, `snoNumber` |
| `PlaceGttParams` | `placeGtt` | `exchange`, `tradingsymbol`, `alertType`, `triggerValue`, `quantity`, `transactionType`, `product`, `orderType`, `tag`; `price` except `MARKET`/`SL_M` |
| `ModifyGttParams` | `modifyGtt` | as `PlaceGttParams`, plus `validity` and `alertValidity` (no defaults) |
| `PlaceOcoParams` | `placeOco` | `exchange`, `tradingsymbol`, `transactionType`, `quantity`, `product`, `stopLoss`, `target` (each an `OcoLeg`); `validity` (`DAY`) and `alertValidity` (`GTT`) default |
| `ModifyOcoParams` | `modifyOco` | as `PlaceOcoParams`, plus `validity` and `alertValidity` (no defaults) |
| `OcoLeg` | a leg of the two above | `triggerValue` (> 0); `price` except `MARKET`/`SL_M`; `orderType` (`LIMIT` default); `triggerPrice` for `SL`/`SL_M` only |
| `OptionGreeksParams` | `optionGreeks` | none: `rate`, `dividendYield`, `optionPrice`, `underlyingPrice` or `spotPrice` (not both), `expiryTime` |
| `HistoricalDataParams` | `historicalData` | none: `from`, `to`, `interval` |
| `HoldingsParams` | `holdings` | `product` |
| `DownloadInstrumentsParams` | `downloadInstruments` | none: `destDir`, `force` |
| `RequestParams` | `request` | `stateChanging`; `expect` (`Expect.OBJECT` or `LIST`) |

## Enums

The wire enums are **open enums**: final classes with constants (`Exchange.NSE`), `of(String)` that
never fails (an unknown value is kept, `isKnown()` false), `wire()`, `name()`, and equality by wire
value. Compare them with `equals`.

| Enum | Constants |
| --- | --- |
| `Exchange` | `NSE`, `BSE`, `NFO`, `BFO`, `CDS`, `BCD`, `MCX` |
| `TransactionType` | `BUY`, `SELL` |
| `Product` | `CNC`, `MIS`, `NRML`, `CO`, `BO`, `MTF` |
| `OrderType` | `LIMIT` (`LMT`), `MARKET` (`MKT`), `SL` (`SL-LMT`), `SL_M` (`SL-MKT`) |
| `Validity` | `DAY`, `IOC`, `EOS` |
| `OrderStatus` | `PENDING`, `OPEN`, `TRIGGER_PENDING`, `COMPLETE`, `CANCELED`, `REJECTED` |
| `GttAlertType` | `LTP_ABOVE`, `LTP_BELOW`, `CHANGE_PERCENT_ABOVE`, `CHANGE_PERCENT_BELOW`, `ATP_ABOVE`, `ATP_BELOW`, `OI_ABOVE`, `OI_BELOW`, `TOI_ABOVE`, `TOI_BELOW`, `HIGH_52W_ABOVE`, `HIGH_52W_BELOW`, `VOLUME_ABOVE`, `OCO_BUY`, `OCO_SELL` |
| `GttValidity` | `DAY`, `GTT` |

`StreamState` and `Buildup` are ordinary Java `enum`s.

## Models

Every response model is a **record** in `in.tradesmartonline.sdk.models`, generated from the shared
model definitions: camelCase components, `null` (annotated `@Nullable`) for a value TradeSmart did
not send, `BigDecimal` for prices, money and volumes, `Long` for quantities, `String` for ids and
tokens, `OffsetDateTime` for times. Each also has `raw()` (the wire object as received, redacted,
in wire order) and `extra()` (the wire keys the record does not name).

| Records |
| --- |
| `UserDetails`, `ProductInfo`, `Limits`, `Position`, `Holding`, `HoldingInstrument`, `Order`, `OrderHistoryEntry`, `Trade`, `OrderMargin`, `SlicedOrderResult` |
| `Gtt`, `TriggeredGtt` (both `OcoRow`: `isOco()`, `stopLoss()`, `target()`), `OcoLegRow`, `OcoTrigger`, `OcoSide` (`leg()`, `triggerValue()`) |
| `ScripMatch`, `Quote`, `SecurityInfo`, `OptionContract`, `Candle`, `DailyCandle` |
| Stream (`StreamMessage`): `ConnectAck`, `TouchlineAck`, `TouchlineFeed`, `DepthAck`, `DepthFeed`, `OrderUpdate`, `PositionAck`, `PositionUpdate`, `UnsubscribeAck`, `HeartbeatAck`, `UnknownMessage` |

## Exceptions

See [Errors](errors.md) for the tree and what each carries. Every SDK exception is unchecked.

## Streams

See [Streaming](streaming.md). `TradeSmartStream`: `fromEnv(listener)`, `fromEnv(config, listener)`,
`fromClient(client, listener)`, constructors with a client id and token; `start()`, `start(Duration)`,
`stop()`, `stop(Duration)`, `close()`, `runForever()`, `subscribeTouchline`, `unsubscribeTouchline`,
`subscribeDepth`, `unsubscribeDepth`, `subscribeOrders`, `unsubscribeOrders`, `subscribePositions`,
`unsubscribePositions`, `state()`, `reconnectCount()`, `heartbeatAcks()`, `snapshot(key)`,
`optionChain(exchange, symbol)`, `optionChain(exchange, symbol, LiveOptionChain.Options)`.
`AsyncTradeSmartStream`: the same with `connect()` and `close()` returning `CompletableFuture<Void>`,
plus `messages()` and `blockingIterator()`; options through `AsyncTradeSmartStream.Options`;
`optionChain(...)` takes `AsyncLiveOptionChain.Options` and returns
`CompletableFuture<AsyncLiveOptionChain>`.

Live option chains ([Streaming: live option chains](streaming.md#live-option-chains)):

| Type | Members |
| --- | --- |
| `LiveOptionChain` (`AutoCloseable`) | `exchange()`, `symbol()`, `expiry()`, `centre()`, `strikes()`, `isClosed()`, `rows()` (`List<ChainRow>`), `snapshot()` (`OptionChainSnapshot`), `recenter(BigDecimal \| String \| long)`, `close()` |
| `AsyncLiveOptionChain` (not `AutoCloseable`) | the same reads; `recenter(...)` and `close()` return `CompletableFuture<Void>` |
| `LiveOptionChain.Options`, `AsyncLiveOptionChain.Options` | `builder()`, `defaults()`; the builder's `expiry(LocalDate)`, `strike(BigDecimal \| String \| long)`, `count(int)` (1 to 50, default 25), `underlying(String \| ScripKey)`, `autoRecenter(boolean)`, `onUpdate(BiConsumer<chain, ChainRow>)`; async also `onUpdateAsync(BiFunction<chain, ChainRow, CompletionStage<?>>)`; `build()` |

`ChainRow` has twelve components: `strike`, `optionType`, `tradingsymbol`, `token`, `lastPrice`,
`openInterest`, `volume`, `close`, `bid`, `ask`, `previousOpenInterest`, `updatedAt`
(an `OffsetDateTime`; the last four are filled by live chains only).

## Greeks and analytics functions

| Class | Functions |
| --- | --- |
| `greeks.OptionPricing` | `black76`, `blackScholes`, `impliedVolatility`, `greeksFromPrice`; `DEFAULT_RATE` (0.065), `DEFAULT_DIVIDEND_YIELD` (0), `MIN_YEARS`, `NEAR_EXPIRY_YEARS`. `double` in and out; a non-finite result is `null` |
| `analytics.Analytics` | `pcr(rows)`, `pcr(rows, by)`, `maxPain(rows)`, `classifyBuildup(priceChange, oiChange)`, `buildupFromSnapshot(snapshot)`; `BigDecimal` values, 28 significant digits |

Both throw `IllegalArgumentException` for invalid input. Pages: [Option Greeks](greeks.md),
[Option analytics](analytics.md).

## The offline broker

`testing.OfflineBroker` (`AutoCloseable`): `new OfflineBroker()`, `new OfflineBroker(clientId)`;
`client()`, `client(ClientConfig)`, `asyncClient()`, `asyncClient(ClientConfig)`, `stream(listener)`,
`asyncStream(options)`; `addInstrument`, `setQuote`, `tick`, `setCandles`, `setFunds`,
`setHoldings`, `setPositions`, `setUser`, `setReply`; `accept`, `reject`, `fill`, `cancel`,
`trigger`, `triggerGtt`; `failNext(endpoint, Drill)` with `Drills.reject`, `timeoutAfterSend`,
`connectError`, `rateLimit`, `serverError`, `badBody`, `sessionExpired`; `dropStream`,
`refuseStreamLogin`, `silenceStream`, `resumeStream`; `orders()`, `requests()`, `clientId()`,
`defaultPlace`, `defaultRejectMessage`, `instrumentsDir()`, `close()`. See [Testing](testing.md).

## The login command

`java -jar tradesmart-2.3.0.jar [login|token-path|logout] [options]`: `--token-file`, `--client-id`,
`--app-key`, `--port`, `--listen-host`, `--no-browser`, `--no-save-keys`, `--forget-keys`, `--sandbox`. Exit
codes `0`, `1` (failed or cancelled), `2` (usage or configuration). See
[The login command](login.md).
