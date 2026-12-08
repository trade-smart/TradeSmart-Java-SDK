# Instruments and market data

Identify an instrument, read the script master (every instrument of an exchange), and get quotes,
candles and option chains. All calls here are read-only. `client` is a `TradeSmart`; the imports are
those of the [guide's introduction](README.md#about-the-code-on-these-pages).

## Identify an instrument

An instrument has an **exchange** (`NSE`, `BSE`, `NFO`, `BFO`, `CDS`, `BCD`, `MCX`; the `Exchange`
constants, or the code as text in any case), a **trading symbol** (`SBIN-EQ`) and a **token** (a
string, `"3045"`). Orders use the trading symbol; quotes, candles and the stream use the token. **A
token is always a `String`**, never a number.

### Search

```java
for (ScripMatch m : client.searchInstruments("SBIN")) {
  System.out.println(
      m.exchange() + " " + m.tradingsymbol() + " " + m.token() + " " + m.tickSize() + " " + m.lotSize());
}
```

`searchInstruments(text)` returns an empty list when nothing matches. Each `ScripMatch` carries the
tick size (a `BigDecimal`) and lot size; use them to round prices with `Prices.roundToTick`.

## Script master

TradeSmart publishes one instrument file per exchange (the _script master_).

```java
List<Map<String, String>> rows = client.instruments(Exchange.NFO);
System.out.println(rows.isEmpty() ? "no rows" : rows.get(0).keySet()); // the file's own column names
Path file =
    client.downloadInstruments(
        Exchange.NFO, DownloadInstrumentsParams.builder().destDir("./data").build());
System.out.println(file); // ./data/NFO_symbols.txt
```

- **The column layout is not documented by TradeSmart**, so a row is an unmodifiable
  `Map<String, String>` keyed by the file's own header cells, every value a trimmed string. Look at
  the keys once and filter with ordinary stream operations.
- **Freshness.** `instruments(exchange)` downloads the file into a per-user cache folder
  (`$XDG_CACHE_HOME/tradesmart`, an absolute value only, else `~/.cache/tradesmart` on Linux and
  macOS; `%LOCALAPPDATA%\tradesmart\Cache` on Windows; set `instrumentsDir` in the configuration to
  use another folder, where a leading `~` is your home folder) and reuses it until TradeSmart's next
  daily refresh: a cached file is fresh if it was written at or after the most recent refresh time
  (`scriptMasterRefreshTime`, 07:00 IST by default). No request is made while the file is fresh. The
  files and folder are the same as the JavaScript SDK's, so the SDKs share them.
- **A file the server has not regenerated yet** (weekends, holidays, a late refresh) is not downloaded
  on every call: at most every `scriptMasterRecheckMinutes` (15) the SDK asks the server whether a
  newer file exists and keeps the cached file if not.
- **During a TradeSmart outage** such a re-check fails; the SDK returns the cached file and logs one
  WARNING per failed re-check. A first download, or `force(true)`, still throws.
- **A script-master download is a single attempt** as far as the SDK is concerned: it never retries
  it. The JDK's HTTP client may itself send the same `GET` a second time after a connection failure
  ([Deviations](deviations.md#script-master-downloads)); a download changes nothing on the server.
- **Timeouts.** The connect timeout covers opening the connection and `readTimeout` the wait for the
  response headers; then `readTimeout` is the longest pause **between two parts of the body**, not a
  limit on the whole download, so a large file on a slow line still completes. One overall limit
  applies as well: the download (headers and body together) must finish within 5 minutes of the
  request, else `RequestTimeoutException`; a failed re-check keeps the saved file.
- `downloadInstruments(exchange, params)` only downloads and returns the file's `Path`.
- A cached file that is not valid UTF-8 text or a valid script master (for example a damaged download)
  throws `ResponseParseException`; delete it and call again. A file that cannot be saved (a folder
  without write access) throws `java.io.UncheckedIOException`.
- An exchange that is not one of the `Exchange` constants is an `IllegalArgumentException` (its
  message does not repeat the value).
- The rows are parsed again on every `instruments()` call. Keep the list if you need it repeatedly,
  and build your symbol-to-token map once a day before the market opens, not inside your trading
  loop. On `AsyncTradeSmart`, `orTimeout` (or `cancel(true)`) on the returned future interrupts the
  download.
- **Several calls at once** (threads, or `instruments`, `optionGreeks` and `placeSlicedOrder`
  together) that find the file stale download it once: the others wait for that download and then
  use its file.
- **Size limits.** A download is read up to `maxResponseBytes` (64 MiB; a real file's zip is a few
  MB) and its text file may unzip to at most 512 MiB (the members unzipped to reach it count too).
  Past either limit the call fails
  (`NetworkException`, or `ResponseParseException` for the unzip limit) and nothing is saved. The
  file is unzipped and parsed streaming, so the client never holds the whole file's bytes or text.

## Quotes and security information

```java
Quote quote = client.quote(Exchange.NSE, "3045");
System.out.println(quote.lastPrice() + " " + quote.volume() + " " + quote.bp1());
SecurityInfo info = client.securityInfo(Exchange.NSE, "3045");
System.out.println(info.tickSize() + " " + info.lotSize() + " " + info.frzqty());
```

`quote()` returns the touchline and five levels of depth; every price is a `BigDecimal` and a value
TradeSmart did not send is `null`. `ulpp()`/`llpp()` are the upper/lower LPP (limit price
protection) band; F&O only; not in the API docs (observed live 2026-11-28). `securityInfo()` adds
limits, margins and the freeze quantity (`frzqty`). The quote calls are limited to 100 per second and 1,000 per minute by the SDK.

## Candles

```java
ZoneId ist = ZoneId.of("Asia/Kolkata");
List<Candle> candles =
    client.historicalData(
        Exchange.NSE,
        "3045",
        HistoricalDataParams.builder()
            .from(TimeInput.of(Instant.now().minus(Duration.ofHours(3))))
            .to(TimeInput.of(Instant.now()))
            .interval(5)
            .build());
for (Candle c : candles.subList(0, Math.min(3, candles.size()))) {
  System.out.println(c.time() + " " + c.into() + " " + c.inth() + " " + c.intc());
}
List<DailyCandle> daily =
    client.dailyHistory(
        Exchange.NSE,
        "SBIN-EQ",
        TimeInput.of(LocalDate.of(2026, 1, 1)),
        TimeInput.of(LocalDate.now(ist)));
System.out.println(daily.size());
```

- `historicalData(exchange, token, params)`: intraday candles, newest first; `interval` is in
  minutes: 1, 3, 5, 10, 15, 30, 60, 120 or 240 (TradeSmart's default is 1). `into`, `inth`, `intl`,
  `intc` and `intv` are open, high, low, close and volume. Without parameters the server's default
  window and interval apply.
- `dailyHistory(exchange, tradingsymbol, from, to)`: daily candles; both dates are required.
- **Time inputs** are a `TimeInput` (one type, not overloads): `TimeInput.of(...)` takes an
  `Instant`, an `OffsetDateTime` or a `ZonedDateTime` (an instant; a fraction of a second is
  dropped) or a `LocalDate`, which means **00:00 IST** that day; `TimeInput.ofEpochSecond(long)`
  takes whole epoch seconds. So `to(TimeInput.of(today))` ends at midnight and excludes today's
  session; pass `Instant.now()` to include it. Take "today" in IST
  (`LocalDate.now(ZoneId.of("Asia/Kolkata"))`): outside India the JVM's default zone can be on
  another day.
- A **`LocalDateTime` has no offset and is never guessed**: `TimeInput.of` accepts it, but the call
  that receives it throws `RequestValidationException` for the field `time` and sends nothing. The
  same holds for any other kind of `TemporalAccessor`.
- `TimeInput` equality compares the wrapped value: `TimeInput.of(instant)` and
  `TimeInput.ofEpochSecond(sameSecond)` are not `equals`.
- TradeSmart's history windows: NSE and BSE 360 days, MCX 70 days, NFO, BFO, CDS and BCD 65 days.
- Responses carry times as `OffsetDateTime`: epoch values at `+00:00`, TradeSmart's IST text at
  `+05:30`.

## Option chain

```java
// The symbol is a placeholder: take a real one from search or the script master.
List<OptionContract> chain = client.optionChain(Exchange.NFO, "YOUR_NFO_SYMBOL", 24000L, 5);
for (OptionContract c : chain) {
  System.out.println(c.tradingsymbol() + " " + c.optionType() + " " + c.strikePrice() + " " + c.token());
}
```

`optionChain(exchange, tradingsymbol, strikePrice, count)` returns `count` strikes on each side of
`strikePrice`. The strike may be a `BigDecimal`, a `String`, a `long` or a `double` (sent as in
[Orders: prices](orders.md#prices-and-quantities)). `count` must be 1 to 50: outside that it is a
`RequestValidationException` (field `cnt`) and nothing is sent. The SDK limits `GetOptionChain` to 5
calls a second and 60 a minute to protect the service
([Configuration](configuration.md#rate-limits-and-retries)); to watch a chain, open a
[live option chain](streaming.md#live-option-chains) on the stream instead, which sends no REST
request.

## Account reads

The account calls are reads too, retried on network failures like every read:

```java
UserDetails profile = client.profile();
Limits limits = client.margins();
List<Position> positions = client.positions();
List<Holding> holdings = client.holdings(HoldingsParams.builder().product(Product.CNC).build());
List<Order> orders = client.orders();
List<Trade> trades = client.trades();
System.out.println(profile.userId() + " " + limits.cash() + " " + positions.size() + " "
    + holdings.size() + " " + orders.size() + " " + trades.size());
```

A list read returns an empty list for TradeSmart's "no data" reply; every returned list is
unmodifiable.
