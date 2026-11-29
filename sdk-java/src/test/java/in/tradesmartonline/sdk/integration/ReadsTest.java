package in.tradesmartonline.sdk.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TimeInput;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.GttAlertType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.errors.APIException;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.models.Candle;
import in.tradesmartonline.sdk.models.DailyCandle;
import in.tradesmartonline.sdk.models.Gtt;
import in.tradesmartonline.sdk.models.Holding;
import in.tradesmartonline.sdk.models.OptionContract;
import in.tradesmartonline.sdk.models.Order;
import in.tradesmartonline.sdk.models.OrderHistoryEntry;
import in.tradesmartonline.sdk.models.Position;
import in.tradesmartonline.sdk.models.Quote;
import in.tradesmartonline.sdk.models.ScripMatch;
import in.tradesmartonline.sdk.models.Trade;
import in.tradesmartonline.sdk.models.TriggeredGtt;
import in.tradesmartonline.sdk.params.HistoricalDataParams;
import in.tradesmartonline.sdk.params.HoldingsParams;
import in.tradesmartonline.sdk.support.LoopbackServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The read methods end to end (§2.3, §4.3): both clients against a loopback server that answers
 * each endpoint with its {@code specifications/test-fixtures/*_success.json}; the "no data" reply
 * as an empty list; both clients give equal results.
 */
@Timeout(60)
class ReadsTest {

  private static final Path FIXTURES = Path.of("..", "specifications", "test-fixtures");

  private static final String NO_DATA =
      "{\"stat\":\"Not_Ok\",\"emsg\":\"Error Occurred : 5 \\\"no data\\\"\"}";

  /** The endpoint each fixture answers. */
  private static final Map<String, String> FIXTURE_OF =
      Map.ofEntries(
          Map.entry("UserDetails", "user_details_success.json"),
          Map.entry("Limits", "limits_success.json"),
          Map.entry("PositionBook", "position_book_success.json"),
          Map.entry("Holdings", "holdings_success.json"),
          Map.entry("OrderBook", "order_book_success.json"),
          Map.entry("SingleOrdHist", "single_ord_hist_success.json"),
          Map.entry("TradeBook", "trade_book_success.json"),
          Map.entry("GetPendingGTTOrder", "pending_gtts_success.json"),
          Map.entry("GetTrgOi", "triggered_gtts_success.json"),
          Map.entry("GetEnabledGTTs", "enabled_gtts_success.json"),
          Map.entry("SearchScrip", "search_scrip_success.json"),
          Map.entry("GetQuotes", "get_quotes_success.json"),
          Map.entry("GetSecurityInfo", "security_info_success.json"),
          Map.entry("GetOptionChain", "option_chain_success.json"),
          Map.entry("TPSeries", "tpseries_success.json"),
          Map.entry("EODChartData", "eod_chart_success.json"));

  /** What the server answers instead of the fixture ({@code null}: the fixture). */
  private volatile @Nullable String override;

  private LoopbackServer server;
  private TradeSmart sync;
  private AsyncTradeSmart async;

  @BeforeEach
  void start() throws IOException {
    server =
        new LoopbackServer(
            request -> {
              String body = override;
              if (body == null) {
                String endpoint = request.path().substring(request.path().lastIndexOf('/') + 1);
                body = fixture(FIXTURE_OF.get(endpoint));
              }
              return new LoopbackServer.Answer(200, body);
            });
    ClientConfig config = ClientConfig.builder().baseUrl(server.baseUrl()).build();
    TradeSmart.Options options =
        TradeSmart.Options.builder().accessToken("synthetic-token").config(config).build();
    sync = new TradeSmart("TEST123", options);
    async = new AsyncTradeSmart("TEST123", options);
  }

  @AfterEach
  void stop() {
    sync.close();
    async.close();
    server.close();
  }

  private static String fixture(String name) throws IOException {
    return Files.readString(FIXTURES.resolve(name), StandardCharsets.UTF_8);
  }

  /** Runs one read on both clients; asserts equal results and returns the blocking one. */
  private <T> T both(
      Function<TradeSmart, T> blocking, Function<AsyncTradeSmart, CompletableFuture<T>> future)
      throws Exception {
    T a = blocking.apply(sync);
    T b = future.apply(async).get(10, TimeUnit.SECONDS);
    assertThat(b).as("async equals sync").isEqualTo(a);
    return a;
  }

  @Test
  void profileAndMargins() throws Exception {
    assertThat(both(TradeSmart::profile, AsyncTradeSmart::profile).userId()).isEqualTo("TEST123");
    assertThat(both(TradeSmart::margins, AsyncTradeSmart::margins).cash())
        .isEqualByComparingTo("0");
  }

  @Test
  void portfolioAndOrderBooks() throws Exception {
    List<Position> positions = both(TradeSmart::positions, AsyncTradeSmart::positions);
    assertThat(positions).hasSize(1);
    assertThat(positions.get(0).product()).isEqualTo(Product.MIS);
    List<Holding> holdings = both(TradeSmart::holdings, AsyncTradeSmart::holdings);
    assertThat(holdings).hasSize(1);
    assertThat(holdings.get(0).instruments()).hasSize(1);
    List<Holding> nrml =
        both(
            c -> c.holdings(HoldingsParams.builder().product(Product.NRML).build()),
            c -> c.holdings(HoldingsParams.builder().product("nrml").build()));
    assertThat(nrml).isEqualTo(holdings);
    assertThat(server.seen.get(server.seen.size() - 1).body()).contains("\"prd\":\"M\"");

    List<Order> orders = both(TradeSmart::orders, AsyncTradeSmart::orders);
    assertThat(orders).hasSize(13);
    List<OrderHistoryEntry> history =
        both(c -> c.orderHistory("26062000004241"), c -> c.orderHistory("26062000004241"));
    assertThat(history).hasSize(2);
    List<Trade> trades = both(TradeSmart::trades, AsyncTradeSmart::trades);
    assertThat(trades).hasSize(2);
  }

  @Test
  void gttReads() throws Exception {
    List<Gtt> pending = both(TradeSmart::pendingGtts, AsyncTradeSmart::pendingGtts);
    assertThat(pending).hasSize(4);
    assertThat(pending.get(0).alertType()).isEqualTo(GttAlertType.LTP_BELOW);
    List<TriggeredGtt> triggered = both(TradeSmart::triggeredGtts, AsyncTradeSmart::triggeredGtts);
    assertThat(triggered).isNotEmpty();
    assertThat(both(TradeSmart::gttAlertTypes, AsyncTradeSmart::gttAlertTypes))
        .containsExactly("ATP", "LTP");
  }

  @Test
  void marketReads() throws Exception {
    List<ScripMatch> matches =
        both(c -> c.searchInstruments("TCS"), c -> c.searchInstruments("TCS"));
    assertThat(matches)
        .extracting(ScripMatch::tradingsymbol)
        .containsExactly("TCS", "TCS-EQ", "TCS30JUN26F");
    Quote quote = both(c -> c.quote(Exchange.NSE, "11536"), c -> c.quote("nse", "11536"));
    assertThat(quote.lastPrice()).isInstanceOf(BigDecimal.class);
    assertThat(quote.ulpp()).isEqualByComparingTo("20.65");
    assertThat(quote.llpp()).isEqualByComparingTo("0.05");
    assertThat(
            both(c -> c.securityInfo("NSE", "11536"), c -> c.securityInfo(Exchange.NSE, "11536"))
                .tradingsymbol())
        .isEqualTo("TCS-EQ");
    List<OptionContract> chain =
        both(
            c -> c.optionChain("NFO", "TCS30JUN26C2300", new BigDecimal("2300"), 2),
            c -> c.optionChain(Exchange.NFO, "TCS30JUN26C2300", 2300L, 2));
    assertThat(chain).hasSize(4);
    assertThat(server.seen.get(server.seen.size() - 1).body()).contains("\"strprc\":\"2300\"");

    List<Candle> candles =
        both(c -> c.historicalData("NSE", "22"), c -> c.historicalData(Exchange.NSE, "22"));
    assertThat(candles).hasSize(5);
    HistoricalDataParams window =
        HistoricalDataParams.builder()
            .from(TimeInput.of(LocalDate.of(2026, 11, 10)))
            .interval("5")
            .build();
    List<Candle> windowed =
        both(
            c -> c.historicalData("NSE", "22", window), c -> c.historicalData("NSE", "22", window));
    assertThat(windowed).isEqualTo(candles);
    List<DailyCandle> daily =
        both(
            c ->
                c.dailyHistory(
                    "NSE",
                    "RELIANCE-EQ",
                    TimeInput.of(LocalDate.of(2026, 11, 1)),
                    TimeInput.ofEpochSecond(1794249000L)),
            c ->
                c.dailyHistory(
                    Exchange.NSE,
                    "RELIANCE-EQ",
                    TimeInput.of(LocalDate.of(2026, 11, 1)),
                    TimeInput.ofEpochSecond(1794249000L)));
    assertThat(daily).hasSize(3);
    assertThat(daily.get(0).intc()).isEqualByComparingTo("573.30");
  }

  @Test
  void noDataIsAnEmptyListForEveryListRead() throws Exception {
    override = NO_DATA;
    List<Function<TradeSmart, List<?>>> reads =
        List.of(
            TradeSmart::positions,
            TradeSmart::holdings,
            TradeSmart::orders,
            c -> c.orderHistory("1"),
            TradeSmart::trades,
            TradeSmart::pendingGtts,
            TradeSmart::triggeredGtts,
            TradeSmart::gttAlertTypes,
            c -> c.searchInstruments("X"),
            c -> c.optionChain("NFO", "X", "1", 1),
            c -> c.historicalData("NSE", "22"),
            c ->
                c.dailyHistory("NSE", "X", TimeInput.ofEpochSecond(0), TimeInput.ofEpochSecond(1)));
    for (Function<TradeSmart, List<?>> read : reads) {
      assertThat(read.apply(sync)).isEmpty();
    }
    List<Function<AsyncTradeSmart, CompletableFuture<? extends List<?>>>> asyncReads =
        List.of(
            AsyncTradeSmart::positions,
            AsyncTradeSmart::holdings,
            AsyncTradeSmart::orders,
            c -> c.orderHistory("1"),
            AsyncTradeSmart::trades,
            AsyncTradeSmart::pendingGtts,
            AsyncTradeSmart::triggeredGtts,
            AsyncTradeSmart::gttAlertTypes,
            c -> c.searchInstruments("X"),
            c -> c.optionChain("NFO", "X", "1", 1),
            c -> c.historicalData("NSE", "22"),
            c ->
                c.dailyHistory("NSE", "X", TimeInput.ofEpochSecond(0), TimeInput.ofEpochSecond(1)));
    for (Function<AsyncTradeSmart, CompletableFuture<? extends List<?>>> read : asyncReads) {
      assertThat(read.apply(async).get(10, TimeUnit.SECONDS)).isEmpty();
    }
    // An object read does not allow the empty signal (§4.3).
    assertThatThrownBy(sync::profile).isInstanceOf(APIException.class);
  }

  @Test
  void aReturnedListIsUnmodifiable() {
    List<Order> orders = sync.orders();
    assertThatThrownBy(() -> orders.add(orders.get(0)))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void listItemsAndValuesRowsMustBeObjects() {
    override = "[\"x\"]";
    assertThatThrownBy(sync::orders)
        .isInstanceOf(ResponseParseException.class)
        .hasMessage("Could not parse OrderBook response (expected a JSON object)");
    override = "{\"stat\":\"Ok\",\"values\":[1]}";
    assertThatThrownBy(() -> sync.searchInstruments("X"))
        .isInstanceOf(ResponseParseException.class)
        .hasMessage("Could not parse SearchScrip response (expected a JSON object)");
    override = "{\"stat\":\"Ok\"}";
    assertThatThrownBy(() -> sync.optionChain("NFO", "X", "1", 1))
        .isInstanceOf(ResponseParseException.class)
        .hasMessage("GetOptionChain: response has no 'values' list");
    override = "[\"not json\"]";
    assertThatThrownBy(
            () ->
                sync.dailyHistory(
                    "NSE", "X", TimeInput.ofEpochSecond(0), TimeInput.ofEpochSecond(1)))
        .isInstanceOf(ResponseParseException.class)
        .hasMessage("EODChartData: element is not valid JSON");
    override = "[\"[1]\"]";
    assertThatThrownBy(
            () ->
                sync.dailyHistory(
                    "NSE", "X", TimeInput.ofEpochSecond(0), TimeInput.ofEpochSecond(1)))
        .isInstanceOf(ResponseParseException.class)
        .hasMessage("EODChartData: element is not a JSON object");
    override = "{\"stat\":\"Ok\",\"ai_ts\":[{\"ai_t\":1}]}";
    assertThatThrownBy(sync::gttAlertTypes)
        .isInstanceOf(ResponseParseException.class)
        .hasMessage("GetEnabledGTTs: ai_ts must be a list of objects with a text ai_t");
    override = "{\"stat\":\"Ok\"}";
    assertThat(sync.gttAlertTypes()).isEmpty();
  }

  @Test
  void invalidArgumentsSendNothingOnEitherClient() throws Exception {
    assertThatThrownBy(() -> sync.quote(Exchange.of("XYZ"), "1"))
        .isInstanceOfSatisfying(
            RequestValidationException.class,
            e -> assertThat(e.errors().get(0).loc()).containsExactly("exch"));
    assertThatThrownBy(
            () -> sync.holdings(HoldingsParams.builder().product(Product.of("X")).build()))
        .isInstanceOfSatisfying(
            RequestValidationException.class,
            e -> assertThat(e.errors().get(0).loc()).containsExactly("prd"));
    assertThatThrownBy(() -> sync.optionChain("NFO", "X", Double.NaN, 1))
        .isInstanceOfSatisfying(
            RequestValidationException.class,
            e -> assertThat(e.errors().get(0).loc()).containsExactly("strprc"));
    assertThatThrownBy(() -> sync.dailyHistory("NSE", "X", null, TimeInput.ofEpochSecond(1)))
        .isInstanceOfSatisfying(
            RequestValidationException.class,
            e -> assertThat(e.errors().get(0).loc()).containsExactly("time"));
    CompletableFuture<?> refused =
        async.historicalData("NSE", "22", HistoricalDataParams.builder().interval(7).build());
    assertThatThrownBy(() -> refused.get(10, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .cause()
        .isInstanceOfSatisfying(
            RequestValidationException.class,
            e -> assertThat(e.errors().get(0).loc()).containsExactly("intrv"));
    assertThat(server.seen).isEmpty();
  }
}
