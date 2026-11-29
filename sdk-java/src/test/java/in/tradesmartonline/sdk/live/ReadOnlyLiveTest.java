package in.tradesmartonline.sdk.live;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.TimeInput;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.errors.NotFoundException;
import in.tradesmartonline.sdk.models.Order;
import in.tradesmartonline.sdk.models.Quote;
import in.tradesmartonline.sdk.models.ScripMatch;
import in.tradesmartonline.sdk.models.StreamMessage;
import in.tradesmartonline.sdk.models.TouchlineFeed;
import in.tradesmartonline.sdk.params.HistoricalDataParams;
import in.tradesmartonline.sdk.stream.AsyncTradeSmartStream;
import in.tradesmartonline.sdk.stream.StreamListener;
import in.tradesmartonline.sdk.stream.TradeSmartStream;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Read-only smoke tests against the real service (sdk-behaviour.md §14).
 *
 * <p>Opt-in: tagged {@code live} (left out of every default run), skipped unless {@code
 * TRADESMART_LIVE_TESTS=1}, and refused when JUnit runs in parallel or outside the live profile
 * ({@link LiveGate}). The owner starts it after logging in with the Python CLI (the saved login is
 * shared):
 *
 * <pre>
 * docker compose run --rm -e TRADESMART_LIVE_TESTS=1 live ./mvnw -o test -Plive
 * </pre>
 *
 * <p>Both clients come from {@code fromEnv()}; every read goes through the blocking client and then
 * the async one. Only read methods are used ({@code LiveScanTest} enforces it). A closed market, an
 * empty account or a missing contract skips a test with the reason; it never fails one. What was
 * observed (shapes and latencies, ids only as {@code *_matches}) goes to the git-ignored {@code
 * .live-results/readonly.jsonl} ({@link LiveRecorder}), never into the output.
 */
@Tag("live")
@ExtendWith(LiveGate.class)
class ReadOnlyLiveTest {

  private static final String SUITE = "readonly";
  private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
  private static final Duration STREAM_WAIT = Duration.ofSeconds(10);
  private static final long ASYNC_WAIT_SECONDS = 120;

  private static @Nullable TradeSmart sync;
  private static @Nullable AsyncTradeSmart async;
  private static List<String> ownIds = List.of();

  @BeforeAll
  static void clients() {
    sync = TradeSmart.fromEnv(); // after LiveGate: a skipped run needs no credentials
    async = AsyncTradeSmart.fromEnv();
    ownIds = List.of(sync.clientId());
  }

  @AfterAll
  static void closeClients() {
    if (sync != null) {
      sync.close();
    }
    if (async != null) {
      async.close();
    }
  }

  private static TradeSmart sync() {
    return java.util.Objects.requireNonNull(sync, "the blocking client");
  }

  private static AsyncTradeSmart async() {
    return java.util.Objects.requireNonNull(async, "the async client");
  }

  // --- helpers -----------------------------------------------------------------------------------

  /** Runs {@code call}, records its latency and the result's shape, and returns the result. */
  private static <T> T observe(String test, Callable<T> call) throws Exception {
    long start = System.nanoTime();
    T result = call.call();
    long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    LiveRecorder.record(
        SUITE, test, Map.of("ms", ms, "shape", LiveRecorder.shapeOf(result, ownIds)), ownIds);
    return result;
  }

  /** The future's value; its failure's cause is thrown as is. */
  private static <T> T await(CompletableFuture<T> future) throws Exception {
    try {
      return future.get(ASYNC_WAIT_SECONDS, TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      throw cause instanceof Exception ex ? ex : e;
    }
  }

  /**
   * The same read through the blocking client, then the async one; returns the blocking result. "No
   * data" ({@link NotFoundException}) is an account or market condition: the test is skipped.
   */
  private static <T> T both(
      String test, Callable<T> blocking, Supplier<CompletableFuture<T>> nonBlocking)
      throws Exception {
    try {
      T result = observe(test + ":sync", blocking);
      observe(test + ":async", () -> await(nonBlocking.get()));
      return result;
    } catch (NotFoundException e) {
      return Assumptions.abort(test + ": no data (" + e.getClass().getSimpleName() + ")");
    }
  }

  /** An NSE equity match for INFY with a token, or the test is skipped. */
  private static ScripMatch infyEquity() throws Exception {
    List<ScripMatch> matches =
        both(
            "searchInstruments",
            () -> sync().searchInstruments("INFY"),
            () -> async().searchInstruments("INFY"));
    for (ScripMatch match : matches) {
      String symbol = match.tradingsymbol();
      if ("NSE".equals(match.exchange())
          && symbol != null
          && symbol.endsWith("-EQ")
          && match.token() != null) {
        return match;
      }
    }
    return Assumptions.abort("no NSE -EQ match for INFY in the search results");
  }

  private static String token(ScripMatch match) {
    return java.util.Objects.requireNonNull(match.token(), "token");
  }

  // --- account -----------------------------------------------------------------------------------

  @Test
  void profile() throws Exception {
    assertThat(both("profile", () -> sync().profile(), () -> async().profile()).stat())
        .isEqualTo("Ok");
  }

  @Test
  void margins() throws Exception {
    assertThat(both("margins", () -> sync().margins(), () -> async().margins()).stat())
        .isEqualTo("Ok");
  }

  @Test
  void positions() throws Exception {
    assertThat(both("positions", () -> sync().positions(), () -> async().positions())).isNotNull();
  }

  @Test
  void holdings() throws Exception {
    assertThat(both("holdings", () -> sync().holdings(), () -> async().holdings())).isNotNull();
  }

  @Test
  void ordersAndTheHistoryOfTheFirstOrder() throws Exception {
    List<Order> orders = both("orders", () -> sync().orders(), () -> async().orders());
    String orderId = orders.isEmpty() ? null : orders.get(0).orderId();
    Assumptions.assumeTrue(orderId != null, "the order book is empty: no order history to read");
    String id = java.util.Objects.requireNonNull(orderId);
    assertThat(both("orderHistory", () -> sync().orderHistory(id), () -> async().orderHistory(id)))
        .isNotNull();
  }

  @Test
  void trades() throws Exception {
    assertThat(both("trades", () -> sync().trades(), () -> async().trades())).isNotNull();
  }

  @Test
  void pendingAndTriggeredGttsAndTheAlertTypes() throws Exception {
    assertThat(both("pendingGtts", () -> sync().pendingGtts(), () -> async().pendingGtts()))
        .isNotNull();
    assertThat(both("triggeredGtts", () -> sync().triggeredGtts(), () -> async().triggeredGtts()))
        .isNotNull();
    assertThat(both("gttAlertTypes", () -> sync().gttAlertTypes(), () -> async().gttAlertTypes()))
        .isNotNull();
  }

  // --- market data -------------------------------------------------------------------------------

  @Test
  void searchAndQuote() throws Exception {
    String token = token(infyEquity());
    Quote quote =
        both(
            "quote",
            () -> sync().quote(Exchange.NSE, token),
            () -> async().quote(Exchange.NSE, token));
    assertThat(quote.stat()).isEqualTo("Ok");
  }

  @Test
  void securityInfo() throws Exception {
    String token = token(infyEquity());
    assertThat(
            both(
                    "securityInfo",
                    () -> sync().securityInfo(Exchange.NSE, token),
                    () -> async().securityInfo(Exchange.NSE, token))
                .stat())
        .isEqualTo("Ok");
  }

  @Test
  void intradayAndDailyHistory() throws Exception {
    ScripMatch match = infyEquity();
    String token = token(match);
    String symbol = java.util.Objects.requireNonNull(match.tradingsymbol());
    LocalDate today = LocalDate.now(IST); // a trading day is an IST day
    TimeInput from = TimeInput.of(today.minusDays(10));
    TimeInput to = TimeInput.of(Instant.now());
    HistoricalDataParams params =
        HistoricalDataParams.builder().from(from).to(to).interval(5).build();
    assertThat(
            both(
                "historicalData",
                () -> sync().historicalData(Exchange.NSE, token, params),
                () -> async().historicalData(Exchange.NSE, token, params)))
        .isNotNull();
    assertThat(
            both(
                "dailyHistory",
                () -> sync().dailyHistory(Exchange.NSE, symbol, from, to),
                () -> async().dailyHistory(Exchange.NSE, symbol, from, to)))
        .isNotNull();
  }

  @Test
  void optionChainAroundANiftyOption() throws Exception {
    // The contract comes from the NFO script master (the nearest NIFTY expiry, a middle strike),
    // not from a search whose results need not hold an option.
    List<Map<String, String>> rows =
        both(
            "instruments:NFO",
            () -> sync().instruments(Exchange.NFO),
            () -> async().instruments(Exchange.NFO));
    Optional<Map<String, String>> option = LiveLookups.niftyOption(rows, LocalDate.now(IST));
    Assumptions.assumeTrue(option.isPresent(), "no current NIFTY option in the NFO script master");
    Map<String, String> found = option.orElseThrow();
    String symbol = java.util.Objects.requireNonNull(found.get("TradingSymbol")).strip();
    BigDecimal at =
        new BigDecimal(java.util.Objects.requireNonNull(found.get("StrikePrice")).strip());
    assertThat(
            both(
                "optionChain",
                () -> sync().optionChain(Exchange.NFO, symbol, at, 2),
                () -> async().optionChain(Exchange.NFO, symbol, at, 2)))
        .isNotNull();
  }

  // --- instruments -------------------------------------------------------------------------------

  @Test
  void theNseScriptMasterDownloadsAndHasTheColumnsTheSdkReadsUp() throws Exception {
    Path file = observe("downloadInstruments:NSE", () -> sync().downloadInstruments(Exchange.NSE));
    // Both reads use the file just downloaded (it is fresh until the next 07:00 IST).
    List<Map<String, String>> rows =
        both(
            "instruments:NSE",
            () -> sync().instruments(Exchange.NSE),
            () -> async().instruments(Exchange.NSE));
    List<String> columns = rows.isEmpty() ? List.of() : List.copyOf(rows.get(0).keySet());
    LiveRecorder.record(
        SUITE,
        "script_master:NSE",
        Map.of(
            "file",
            String.valueOf(file.getFileName()),
            "rows",
            (long) rows.size(),
            "columns",
            columns),
        ownIds);
    assertThat(rows).isNotEmpty();
    assertThat(columns).contains("Token", "TradingSymbol");
  }

  // --- streams -----------------------------------------------------------------------------------

  @Test
  void aTouchlineTickThroughTheBlockingStream() throws Exception {
    String key = "NSE|" + token(infyEquity());
    AtomicInteger ticks = new AtomicInteger();
    AtomicReference<@Nullable Throwable> error = new AtomicReference<>();
    long start = System.nanoTime();
    @Nullable Map<String, String> snapshot;
    try (TradeSmartStream stream =
        TradeSmartStream.fromEnv(
            new StreamListener() {
              @Override
              public void onTouchline(StreamMessage message) {
                if (message instanceof TouchlineFeed) {
                  ticks.incrementAndGet(); // a feed update; the subscription ack is not a tick
                }
              }

              @Override
              public void onError(Throwable e) {
                error.compareAndSet(null, e);
              }
            })) {
      stream.start();
      stream.subscribeTouchline(key);
      waitForTicks(ticks, error);
      snapshot = stream.snapshot(key);
    }
    finishStreamTest("stream_touchline:sync", start, ticks, error, snapshot);
  }

  @Test
  void aTouchlineTickThroughTheAsyncStream() throws Exception {
    String key = "NSE|" + token(infyEquity());
    AtomicInteger ticks = new AtomicInteger();
    AtomicReference<@Nullable Throwable> error = new AtomicReference<>();
    long start = System.nanoTime();
    AsyncTradeSmartStream stream =
        AsyncTradeSmartStream.fromEnv(
            AsyncTradeSmartStream.Options.builder()
                .onMessage(
                    message -> {
                      if (message instanceof TouchlineFeed) {
                        ticks.incrementAndGet();
                      }
                    })
                .build());
    @Nullable Map<String, String> snapshot;
    try {
      await(stream.connect());
      await(stream.subscribeTouchline(key));
      waitForTicks(ticks, error);
      snapshot = stream.snapshot(key);
    } finally {
      await(stream.close());
    }
    finishStreamTest("stream_touchline:async", start, ticks, error, snapshot);
  }

  private static void waitForTicks(AtomicInteger ticks, AtomicReference<@Nullable Throwable> error)
      throws InterruptedException {
    long deadline = System.nanoTime() + STREAM_WAIT.toNanos();
    while (ticks.get() == 0 && error.get() == null && System.nanoTime() < deadline) {
      Thread.sleep(200);
    }
  }

  private static void finishStreamTest(
      String test,
      long start,
      AtomicInteger ticks,
      AtomicReference<@Nullable Throwable> error,
      @Nullable Map<String, String> snapshot) {
    long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    LiveRecorder.record(
        SUITE,
        test,
        Map.of(
            "ms",
            ms,
            "ticks",
            (long) ticks.get(),
            "snapshot",
            LiveRecorder.shapeOf(snapshot, ownIds)),
        ownIds);
    Throwable failed = error.get();
    assertThat(failed).as("stream error").isNull();
    Assumptions.assumeTrue(
        ticks.get() > 0,
        "no touchline tick within " + STREAM_WAIT.toSeconds() + " s (market closed?)");
  }
}
