package in.tradesmartonline.sdk;

import in.tradesmartonline.sdk.analytics.BuildupReading;
import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.greeks.OptionGreeks;
import in.tradesmartonline.sdk.impl.call.CallSpec;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.call.ClientCores;
import in.tradesmartonline.sdk.impl.call.ClientFactories;
import in.tradesmartonline.sdk.impl.endpoints.DerivedEndpoints;
import in.tradesmartonline.sdk.impl.endpoints.GttEndpoints;
import in.tradesmartonline.sdk.impl.endpoints.MarketEndpoints;
import in.tradesmartonline.sdk.impl.endpoints.OcoEndpoints;
import in.tradesmartonline.sdk.impl.endpoints.OrderEndpoints;
import in.tradesmartonline.sdk.impl.endpoints.PortfolioEndpoints;
import in.tradesmartonline.sdk.impl.endpoints.UserEndpoints;
import in.tradesmartonline.sdk.impl.slicing.SlicedOrderRunner;
import in.tradesmartonline.sdk.models.Candle;
import in.tradesmartonline.sdk.models.DailyCandle;
import in.tradesmartonline.sdk.models.Gtt;
import in.tradesmartonline.sdk.models.Holding;
import in.tradesmartonline.sdk.models.Limits;
import in.tradesmartonline.sdk.models.OptionContract;
import in.tradesmartonline.sdk.models.Order;
import in.tradesmartonline.sdk.models.OrderHistoryEntry;
import in.tradesmartonline.sdk.models.OrderMargin;
import in.tradesmartonline.sdk.models.Position;
import in.tradesmartonline.sdk.models.Quote;
import in.tradesmartonline.sdk.models.ScripMatch;
import in.tradesmartonline.sdk.models.SecurityInfo;
import in.tradesmartonline.sdk.models.SlicedOrderResult;
import in.tradesmartonline.sdk.models.Trade;
import in.tradesmartonline.sdk.models.TriggeredGtt;
import in.tradesmartonline.sdk.models.UserDetails;
import in.tradesmartonline.sdk.params.DownloadInstrumentsParams;
import in.tradesmartonline.sdk.params.HistoricalDataParams;
import in.tradesmartonline.sdk.params.HoldingsParams;
import in.tradesmartonline.sdk.params.ModifyGttParams;
import in.tradesmartonline.sdk.params.ModifyOcoParams;
import in.tradesmartonline.sdk.params.ModifyOrderParams;
import in.tradesmartonline.sdk.params.OptionGreeksParams;
import in.tradesmartonline.sdk.params.OrderMarginParams;
import in.tradesmartonline.sdk.params.PlaceGttParams;
import in.tradesmartonline.sdk.params.PlaceOcoParams;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import in.tradesmartonline.sdk.params.PlaceSlicedOrderParams;
import in.tradesmartonline.sdk.params.RequestParams;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * The async client for the TradeSmart API V2 (sdk-behaviour.md §2): the methods of {@link
 * TradeSmart} with the same parameters, each I/O method returning a {@link CompletableFuture}.
 * Thread-safe; close it when done.
 *
 * <ul>
 *   <li>A future fails with the same exception the blocking call would throw, as its direct cause
 *       ({@code get()} throws {@code ExecutionException} whose cause is the SDK exception). An
 *       argument the call refuses fails the future too: no I/O method throws.
 *   <li>Futures are completed on the client's own daemon threads {@code tradesmart-async-N}, never
 *       on the HTTP client's. A plain dependent stage ({@code thenApply}) runs on that thread (or
 *       on the caller's, when the future is already complete); {@code ...Async()} without an
 *       executor runs on {@code ForkJoinPool.commonPool()}. Pass your own executor for blocking
 *       work in a stage.
 *   <li>{@code future.cancel(...)} before the request is handed to the HTTP client sends nothing;
 *       after that point the exchange is cancelled, an order call logs {@code unknown} (check
 *       {@code orders()}), and the request is never resent. Completing the future yourself (for
 *       example {@code orTimeout}) counts as a cancellation.
 * </ul>
 *
 * <p>Orders are never resent: see {@link TradeSmart} and {@link OrderStatusUnknownException}.
 *
 * @since 2.1.0
 */
public final class AsyncTradeSmart implements AutoCloseable {

  static {
    ClientCores.register(AsyncTradeSmart.class, client -> client.core); // the streams' fromClient
    ClientFactories.registerAsync(AsyncTradeSmart::new); // for the offline broker
  }

  private final ClientCore core;

  /**
   * A client with no token yet and the default configuration.
   *
   * @param clientId the client id
   * @throws ConfigurationException when {@code clientId} is empty
   */
  public AsyncTradeSmart(String clientId) {
    this(clientId, TradeSmart.Options.builder().build());
  }

  /**
   * A client with options (the same options as {@link TradeSmart}).
   *
   * @param clientId the client id
   * @param options the token, keys, configuration and HTTP client
   * @throws ConfigurationException when {@code clientId} is empty, the token cannot be sent in a
   *     header, or the injected HTTP client follows redirects
   */
  public AsyncTradeSmart(String clientId, TradeSmart.Options options) {
    this(clientId, options, ClientCore.Wiring.defaults());
  }

  /** A client wired to a test transport, clocks and loggers. */
  AsyncTradeSmart(String clientId, TradeSmart.Options options, ClientCore.Wiring wiring) {
    Objects.requireNonNull(options, "options");
    this.core =
        new ClientCore(
            clientId,
            options.accessToken(),
            options.appKey(),
            options.secretKey(),
            options.config(),
            options.httpClient(),
            true,
            wiring);
  }

  private AsyncTradeSmart(ClientCore core) {
    this.core = core;
  }

  /**
   * A client from the environment or the saved login, with the default configuration
   * (sdk-behaviour.md §6.4). The environment is {@code TRADESMART_ENVIRONMENT}, else production; in
   * the sandbox the {@code TRADESMART_SANDBOX_*} variables and {@code sandbox-token.json} are read
   * instead.
   *
   * @return the client
   * @throws ConfigurationException without a client id, or without a usable token and without an
   *     App Key
   * @throws AuthenticationException when the saved login has expired and there is no App Key
   */
  public static AsyncTradeSmart fromEnv() {
    return fromEnv(ClientConfig.defaults());
  }

  /**
   * A client from the environment (read through {@link ClientConfig#environment()}) or the saved
   * login (sdk-behaviour.md §6.4).
   *
   * @param config the configuration; an unset {@code apiEnvironment} takes {@code
   *     TRADESMART_ENVIRONMENT} (else production), and the sandbox reads its own variables and
   *     saved login
   * @return the client
   * @throws ConfigurationException without a client id, or without a usable token and without an
   *     App Key
   * @throws AuthenticationException when the saved login has expired and there is no App Key
   */
  public static AsyncTradeSmart fromEnv(ClientConfig config) {
    return new AsyncTradeSmart(ClientCore.fromEnv(config, true, ClientCore.Wiring.defaults()));
  }

  /** The shared core (tests and the client methods). */
  ClientCore core() {
    return core;
  }

  /**
   * The client id.
   *
   * @return the client id
   */
  public String clientId() {
    return core.clientId();
  }

  /**
   * The configuration.
   *
   * @return the configuration
   */
  public ClientConfig config() {
    return core.config();
  }

  /**
   * The environment this client talks to (§6.8).
   *
   * @return {@link ApiEnvironment#PRODUCTION} or {@link ApiEnvironment#SANDBOX}, never {@code null}
   * @since 2.3.0
   */
  public ApiEnvironment apiEnvironment() {
    return core.apiEnvironment();
  }

  /**
   * The token set as an {@link AccessToken}.
   *
   * @return the token, or {@code null} when there is none or it was set as text
   */
  public @Nullable AccessToken accessToken() {
    return core.accessToken();
  }

  /**
   * Replaces the token with text, as {@link TradeSmart#setAccessToken(String)}.
   *
   * @param token the token, or {@code null} for none (write {@code (String) null})
   * @throws ConfigurationException when the token is not visible ASCII; the old token stays
   */
  public void setAccessToken(@Nullable String token) {
    core.setAccessToken(token);
  }

  /**
   * Replaces the token, as {@link TradeSmart#setAccessToken(AccessToken)}.
   *
   * @param token the token
   * @throws ConfigurationException when its text is not visible ASCII; the old token stays
   */
  public void setAccessToken(AccessToken token) {
    core.setAccessToken(Objects.requireNonNull(token, "token"));
  }

  /**
   * The URL to open in a browser so the user can authorise the app (no I/O).
   *
   * @return {@code <authorize_url>?client_id=<app key>}
   * @throws ConfigurationException without an App Key
   */
  public String loginUrl() {
    return core.loginUrl();
  }

  /**
   * Exchanges a single-use authorisation code for an access token and stores it on the client, as
   * {@link TradeSmart#generateSession(String)}.
   *
   * @param code the code from the redirect
   * @return the token; the future fails as the blocking call would throw
   */
  public CompletableFuture<AccessToken> generateSession(String code) {
    CallSpec<AccessToken> spec;
    try {
      spec = core.sessionSpec(code);
    } catch (RuntimeException e) {
      return core.failed(e);
    }
    return core.engine().callAsync(spec, core::sessionFailure);
  }

  /**
   * Calls any endpoint, as {@link TradeSmart#request(String, Map, RequestParams)}.
   *
   * @param endpoint the endpoint name
   * @param payload wire keys to values
   * @param params whether the call is state-changing (required) and the expected shape
   * @return the parsed body; the future fails as the blocking call would throw (a refused argument
   *     included), or is cancelled as {@link CancellationException} says
   */
  public CompletableFuture<Object> request(
      String endpoint, Map<String, ?> payload, RequestParams params) {
    CallSpec<Object> spec;
    try {
      spec = core.requestSpec(endpoint, payload, params);
    } catch (RuntimeException e) {
      return core.failed(e);
    }
    return core.engine().callAsync(spec);
  }

  // ------------------------------------------------------------------ reads (§2.3)
  //
  // Each read is TradeSmart's with the same parameters; a refused argument fails the future with
  // the RequestValidationException the blocking call throws, and nothing is sent.

  /**
   * As {@link TradeSmart#profile()}.
   *
   * @return the user's details
   */
  public CompletableFuture<UserDetails> profile() {
    return run(() -> UserEndpoints.profile(core));
  }

  /**
   * As {@link TradeSmart#margins()}.
   *
   * @return the limits
   */
  public CompletableFuture<Limits> margins() {
    return run(() -> PortfolioEndpoints.margins(core));
  }

  /**
   * As {@link TradeSmart#positions()}.
   *
   * @return the positions
   */
  public CompletableFuture<List<Position>> positions() {
    return run(() -> PortfolioEndpoints.positions(core));
  }

  /**
   * As {@link TradeSmart#holdings()}.
   *
   * @return the CNC holdings
   */
  public CompletableFuture<List<Holding>> holdings() {
    return holdings(HoldingsParams.builder().build());
  }

  /**
   * As {@link TradeSmart#holdings(HoldingsParams)}.
   *
   * @param params the product
   * @return the holdings
   */
  public CompletableFuture<List<Holding>> holdings(HoldingsParams params) {
    return run(() -> PortfolioEndpoints.holdings(core, params));
  }

  /**
   * As {@link TradeSmart#orders()}.
   *
   * @return the orders
   */
  public CompletableFuture<List<Order>> orders() {
    return run(() -> OrderEndpoints.orders(core));
  }

  /**
   * As {@link TradeSmart#orderHistory(String)}.
   *
   * @param orderId the order id
   * @return the history entries
   */
  public CompletableFuture<List<OrderHistoryEntry>> orderHistory(String orderId) {
    return run(() -> OrderEndpoints.orderHistory(core, orderId));
  }

  /**
   * As {@link TradeSmart#trades()}.
   *
   * @return the fills
   */
  public CompletableFuture<List<Trade>> trades() {
    return run(() -> OrderEndpoints.trades(core));
  }

  // ------------------------------------------------------------------ order writes (§2.4)

  /**
   * As {@link TradeSmart#placeOrder(PlaceOrderParams)}. Never resent; cancelling the future after
   * the request was handed to the HTTP client logs {@code unknown}.
   *
   * @param params the order
   * @return the order id
   */
  public CompletableFuture<String> placeOrder(PlaceOrderParams params) {
    return run(() -> OrderEndpoints.placeOrder(core, params));
  }

  /**
   * As {@link TradeSmart#placeSlicedOrder(PlaceSlicedOrderParams)}, on one of the client's threads.
   * A refusal fails the future (nothing is sent). Cancelling the future stops further slices; a
   * slice already handed to the HTTP client logs {@code unknown} and is never resent.
   *
   * @param params the order and the slicing options
   * @return the result
   */
  public CompletableFuture<SlicedOrderResult> placeSlicedOrder(PlaceSlicedOrderParams params) {
    return blocking(() -> SlicedOrderRunner.run(core, params));
  }

  /**
   * As {@link TradeSmart#modifyOrder(String, ModifyOrderParams)}.
   *
   * @param orderId the order id (non-empty)
   * @param params the new order fields
   * @return the order id
   */
  public CompletableFuture<String> modifyOrder(String orderId, ModifyOrderParams params) {
    return run(() -> OrderEndpoints.modifyOrder(core, orderId, params));
  }

  /**
   * As {@link TradeSmart#cancelOrder(String)}.
   *
   * @param orderId the order id (non-empty)
   * @return {@code orderId}
   */
  public CompletableFuture<String> cancelOrder(String orderId) {
    return run(() -> OrderEndpoints.cancelOrder(core, orderId));
  }

  /**
   * As {@link TradeSmart#exitOrder(String, Product)}.
   *
   * @param orderId the order id (non-empty)
   * @param product {@code CO} or {@code BO}
   * @return {@code orderId}
   */
  public CompletableFuture<String> exitOrder(String orderId, Product product) {
    return run(() -> OrderEndpoints.exitOrder(core, orderId, product));
  }

  /**
   * As {@link TradeSmart#exitOrder(String, String)}.
   *
   * @param orderId the order id (non-empty)
   * @param product {@code "CO"}, {@code "BO"}, {@code "H"} or {@code "B"}
   * @return {@code orderId}
   */
  public CompletableFuture<String> exitOrder(String orderId, String product) {
    return run(() -> OrderEndpoints.exitOrder(core, orderId, product));
  }

  /**
   * As {@link TradeSmart#orderMargin(OrderMarginParams)}.
   *
   * @param params the order
   * @return the margin
   */
  public CompletableFuture<OrderMargin> orderMargin(OrderMarginParams params) {
    return run(() -> OrderEndpoints.orderMargin(core, params));
  }

  // ------------------------------------------------------------------ GTT writes (§2.8)

  /**
   * As {@link TradeSmart#placeGtt(PlaceGttParams)}.
   *
   * @param params the GTT
   * @return the alert id
   */
  public CompletableFuture<String> placeGtt(PlaceGttParams params) {
    return run(() -> GttEndpoints.placeGtt(core, params));
  }

  /**
   * As {@link TradeSmart#modifyGtt(String, ModifyGttParams)}.
   *
   * @param alertId the alert id (non-blank)
   * @param params the GTT's fields
   * @return the acknowledged alert id
   */
  public CompletableFuture<String> modifyGtt(String alertId, ModifyGttParams params) {
    return run(() -> GttEndpoints.modifyGtt(core, alertId, params));
  }

  /**
   * As {@link TradeSmart#cancelGtt(String)}.
   *
   * @param alertId the alert id (non-blank)
   * @return the acknowledged alert id
   */
  public CompletableFuture<String> cancelGtt(String alertId) {
    return run(() -> GttEndpoints.cancelGtt(core, alertId));
  }

  // ------------------------------------------------------------------ OCO writes (§2.9)

  /**
   * As {@link TradeSmart#placeOco(PlaceOcoParams)}.
   *
   * @param params the OCO
   * @return the alert id
   */
  public CompletableFuture<String> placeOco(PlaceOcoParams params) {
    return run(() -> OcoEndpoints.placeOco(core, params));
  }

  /**
   * As {@link TradeSmart#modifyOco(String, ModifyOcoParams)}.
   *
   * @param alertId the alert id (non-blank)
   * @param params the OCO's fields
   * @return the acknowledged alert id
   */
  public CompletableFuture<String> modifyOco(String alertId, ModifyOcoParams params) {
    return run(() -> OcoEndpoints.modifyOco(core, alertId, params));
  }

  /**
   * As {@link TradeSmart#cancelOco(String)}.
   *
   * @param alertId the alert id (non-blank)
   * @return the acknowledged alert id
   */
  public CompletableFuture<String> cancelOco(String alertId) {
    return run(() -> OcoEndpoints.cancelOco(core, alertId));
  }

  /**
   * As {@link TradeSmart#pendingGtts()}.
   *
   * @return the GTTs
   */
  public CompletableFuture<List<Gtt>> pendingGtts() {
    return run(() -> GttEndpoints.pendingGtts(core));
  }

  /**
   * As {@link TradeSmart#triggeredGtts()}.
   *
   * @return the GTTs
   */
  public CompletableFuture<List<TriggeredGtt>> triggeredGtts() {
    return run(() -> GttEndpoints.triggeredGtts(core));
  }

  /**
   * As {@link TradeSmart#gttAlertTypes()}.
   *
   * @return the alert families
   */
  public CompletableFuture<List<String>> gttAlertTypes() {
    return run(() -> GttEndpoints.gttAlertTypes(core));
  }

  /**
   * As {@link TradeSmart#searchInstruments(String)}.
   *
   * @param text the search text
   * @return the matches
   */
  public CompletableFuture<List<ScripMatch>> searchInstruments(String text) {
    return run(() -> MarketEndpoints.searchInstruments(core, text));
  }

  /**
   * As {@link TradeSmart#quote(Exchange, String)}.
   *
   * @param exchange the exchange
   * @param token the instrument token
   * @return the quote
   */
  public CompletableFuture<Quote> quote(Exchange exchange, String token) {
    return run(() -> MarketEndpoints.quote(core, exchange, token));
  }

  /**
   * As {@link TradeSmart#quote(String, String)}.
   *
   * @param exchange the exchange code in any case
   * @param token the instrument token
   * @return the quote
   */
  public CompletableFuture<Quote> quote(String exchange, String token) {
    return run(() -> MarketEndpoints.quote(core, exchange, token));
  }

  /**
   * As {@link TradeSmart#securityInfo(Exchange, String)}.
   *
   * @param exchange the exchange
   * @param token the instrument token
   * @return the details
   */
  public CompletableFuture<SecurityInfo> securityInfo(Exchange exchange, String token) {
    return run(() -> MarketEndpoints.securityInfo(core, exchange, token));
  }

  /**
   * As {@link TradeSmart#securityInfo(String, String)}.
   *
   * @param exchange the exchange code in any case
   * @param token the instrument token
   * @return the details
   */
  public CompletableFuture<SecurityInfo> securityInfo(String exchange, String token) {
    return run(() -> MarketEndpoints.securityInfo(core, exchange, token));
  }

  /**
   * As {@link TradeSmart#optionChain(Exchange, String, BigDecimal, int)}.
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the contracts
   */
  public CompletableFuture<List<OptionContract>> optionChain(
      Exchange exchange, String tradingsymbol, BigDecimal strikePrice, int count) {
    return run(
        () -> MarketEndpoints.optionChain(core, exchange, tradingsymbol, strikePrice, count));
  }

  /**
   * As {@link TradeSmart#optionChain(String, String, BigDecimal, int)}.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the contracts
   */
  public CompletableFuture<List<OptionContract>> optionChain(
      String exchange, String tradingsymbol, BigDecimal strikePrice, int count) {
    return run(
        () -> MarketEndpoints.optionChain(core, exchange, tradingsymbol, strikePrice, count));
  }

  /**
   * As {@link TradeSmart#optionChain(Exchange, String, String, int)}.
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike text
   * @param count strikes on each side, 1 to 50
   * @return the contracts
   */
  public CompletableFuture<List<OptionContract>> optionChain(
      Exchange exchange, String tradingsymbol, String strikePrice, int count) {
    return run(
        () -> MarketEndpoints.optionChain(core, exchange, tradingsymbol, strikePrice, count));
  }

  /**
   * As {@link TradeSmart#optionChain(String, String, String, int)}.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike text
   * @param count strikes on each side, 1 to 50
   * @return the contracts
   */
  public CompletableFuture<List<OptionContract>> optionChain(
      String exchange, String tradingsymbol, String strikePrice, int count) {
    return run(
        () -> MarketEndpoints.optionChain(core, exchange, tradingsymbol, strikePrice, count));
  }

  /**
   * As {@link TradeSmart#optionChain(Exchange, String, long, int)}.
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the contracts
   */
  public CompletableFuture<List<OptionContract>> optionChain(
      Exchange exchange, String tradingsymbol, long strikePrice, int count) {
    return run(
        () -> MarketEndpoints.optionChain(core, exchange, tradingsymbol, strikePrice, count));
  }

  /**
   * As {@link TradeSmart#optionChain(String, String, long, int)}.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the contracts
   */
  public CompletableFuture<List<OptionContract>> optionChain(
      String exchange, String tradingsymbol, long strikePrice, int count) {
    return run(
        () -> MarketEndpoints.optionChain(core, exchange, tradingsymbol, strikePrice, count));
  }

  /**
   * As {@link TradeSmart#optionChain(Exchange, String, double, int)}.
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the contracts
   */
  public CompletableFuture<List<OptionContract>> optionChain(
      Exchange exchange, String tradingsymbol, double strikePrice, int count) {
    return run(
        () -> MarketEndpoints.optionChain(core, exchange, tradingsymbol, strikePrice, count));
  }

  /**
   * As {@link TradeSmart#optionChain(String, String, double, int)}.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the contracts
   */
  public CompletableFuture<List<OptionContract>> optionChain(
      String exchange, String tradingsymbol, double strikePrice, int count) {
    return run(
        () -> MarketEndpoints.optionChain(core, exchange, tradingsymbol, strikePrice, count));
  }

  /**
   * As {@link TradeSmart#historicalData(Exchange, String)}.
   *
   * @param exchange the exchange
   * @param token the instrument token
   * @return the candles
   */
  public CompletableFuture<List<Candle>> historicalData(Exchange exchange, String token) {
    return historicalData(exchange, token, HistoricalDataParams.builder().build());
  }

  /**
   * As {@link TradeSmart#historicalData(String, String)}.
   *
   * @param exchange the exchange code in any case
   * @param token the instrument token
   * @return the candles
   */
  public CompletableFuture<List<Candle>> historicalData(String exchange, String token) {
    return historicalData(exchange, token, HistoricalDataParams.builder().build());
  }

  /**
   * As {@link TradeSmart#historicalData(Exchange, String, HistoricalDataParams)}.
   *
   * @param exchange the exchange
   * @param token the instrument token
   * @param params the window and interval
   * @return the candles
   */
  public CompletableFuture<List<Candle>> historicalData(
      Exchange exchange, String token, HistoricalDataParams params) {
    return run(() -> MarketEndpoints.historicalData(core, exchange, token, params));
  }

  /**
   * As {@link TradeSmart#historicalData(String, String, HistoricalDataParams)}.
   *
   * @param exchange the exchange code in any case
   * @param token the instrument token
   * @param params the window and interval
   * @return the candles
   */
  public CompletableFuture<List<Candle>> historicalData(
      String exchange, String token, HistoricalDataParams params) {
    return run(() -> MarketEndpoints.historicalData(core, exchange, token, params));
  }

  /**
   * As {@link TradeSmart#dailyHistory(Exchange, String, TimeInput, TimeInput)}.
   *
   * @param exchange the exchange
   * @param tradingsymbol the trading symbol
   * @param from the first day
   * @param to the last day
   * @return the candles
   */
  public CompletableFuture<List<DailyCandle>> dailyHistory(
      Exchange exchange, String tradingsymbol, TimeInput from, TimeInput to) {
    return run(() -> MarketEndpoints.dailyHistory(core, exchange, tradingsymbol, from, to));
  }

  /**
   * As {@link TradeSmart#dailyHistory(String, String, TimeInput, TimeInput)}.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol the trading symbol
   * @param from the first day
   * @param to the last day
   * @return the candles
   */
  public CompletableFuture<List<DailyCandle>> dailyHistory(
      String exchange, String tradingsymbol, TimeInput from, TimeInput to) {
    return run(() -> MarketEndpoints.dailyHistory(core, exchange, tradingsymbol, from, to));
  }

  // ------------------------------------------------------------------ option analytics (§10-11)
  //
  // optionGreeks and buildup run the blocking flow on the client's own threads (a refusal fails
  // the future, nothing is sent; cancelling the future stops the work, and a quote already handed
  // to the HTTP client is cancelled). optionChainSnapshot keeps at most 10 quotes in flight: the
  // first error that is not specific to one contract cancels the quotes still in flight and then
  // fails the future; completing the future from outside cancels the calls in flight.

  /**
   * As {@link TradeSmart#optionGreeks(Exchange, String)}, on one of the client's threads.
   *
   * @param exchange the exchange
   * @param tradingsymbol the option's trading symbol
   * @return the Greeks and every input used
   */
  public CompletableFuture<OptionGreeks> optionGreeks(Exchange exchange, String tradingsymbol) {
    return optionGreeks(exchange, tradingsymbol, OptionGreeksParams.builder().build());
  }

  /**
   * As {@link TradeSmart#optionGreeks(String, String)}, on one of the client's threads.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol the option's trading symbol
   * @return the Greeks and every input used
   */
  public CompletableFuture<OptionGreeks> optionGreeks(String exchange, String tradingsymbol) {
    return optionGreeks(exchange, tradingsymbol, OptionGreeksParams.builder().build());
  }

  /**
   * As {@link TradeSmart#optionGreeks(Exchange, String, OptionGreeksParams)}, on one of the
   * client's threads.
   *
   * @param exchange the exchange
   * @param tradingsymbol the option's trading symbol
   * @param params the rates, the prices to use instead of quotes, and the expiry time
   * @return the Greeks and every input used
   */
  public CompletableFuture<OptionGreeks> optionGreeks(
      Exchange exchange, String tradingsymbol, OptionGreeksParams params) {
    return blocking(() -> DerivedEndpoints.optionGreeks(core, exchange, tradingsymbol, params));
  }

  /**
   * As {@link TradeSmart#optionGreeks(String, String, OptionGreeksParams)}, on one of the client's
   * threads.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol the option's trading symbol
   * @param params the rates, the prices to use instead of quotes, and the expiry time
   * @return the Greeks and every input used
   */
  public CompletableFuture<OptionGreeks> optionGreeks(
      String exchange, String tradingsymbol, OptionGreeksParams params) {
    return blocking(() -> DerivedEndpoints.optionGreeks(core, exchange, tradingsymbol, params));
  }

  /**
   * As {@link TradeSmart#optionChainSnapshot(Exchange, String, BigDecimal)}.
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @return the snapshot
   */
  public CompletableFuture<OptionChainSnapshot> optionChainSnapshot(
      Exchange exchange, String tradingsymbol, BigDecimal strikePrice) {
    return optionChainSnapshot(
        exchange, tradingsymbol, strikePrice, DerivedEndpoints.DEFAULT_COUNT);
  }

  /**
   * As {@link TradeSmart#optionChainSnapshot(String, String, BigDecimal)}.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @return the snapshot
   */
  public CompletableFuture<OptionChainSnapshot> optionChainSnapshot(
      String exchange, String tradingsymbol, BigDecimal strikePrice) {
    return optionChainSnapshot(
        exchange, tradingsymbol, strikePrice, DerivedEndpoints.DEFAULT_COUNT);
  }

  /**
   * As {@link TradeSmart#optionChainSnapshot(Exchange, String, String)}.
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike text
   * @return the snapshot
   */
  public CompletableFuture<OptionChainSnapshot> optionChainSnapshot(
      Exchange exchange, String tradingsymbol, String strikePrice) {
    return optionChainSnapshot(
        exchange, tradingsymbol, strikePrice, DerivedEndpoints.DEFAULT_COUNT);
  }

  /**
   * As {@link TradeSmart#optionChainSnapshot(String, String, String)}.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike text
   * @return the snapshot
   */
  public CompletableFuture<OptionChainSnapshot> optionChainSnapshot(
      String exchange, String tradingsymbol, String strikePrice) {
    return optionChainSnapshot(
        exchange, tradingsymbol, strikePrice, DerivedEndpoints.DEFAULT_COUNT);
  }

  /**
   * As {@link TradeSmart#optionChainSnapshot(Exchange, String, BigDecimal, int)}, with at most 10
   * quotes in flight.
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the snapshot
   */
  public CompletableFuture<OptionChainSnapshot> optionChainSnapshot(
      Exchange exchange, String tradingsymbol, BigDecimal strikePrice, int count) {
    return DerivedEndpoints.optionChainSnapshotAsync(
        core, exchange, tradingsymbol, strikePrice, count);
  }

  /**
   * As {@link TradeSmart#optionChainSnapshot(String, String, BigDecimal, int)}, with at most 10
   * quotes in flight.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the snapshot
   */
  public CompletableFuture<OptionChainSnapshot> optionChainSnapshot(
      String exchange, String tradingsymbol, BigDecimal strikePrice, int count) {
    return DerivedEndpoints.optionChainSnapshotAsync(
        core, exchange, tradingsymbol, strikePrice, count);
  }

  /**
   * As {@link TradeSmart#optionChainSnapshot(Exchange, String, String, int)}, with at most 10
   * quotes in flight.
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike text
   * @param count strikes on each side, 1 to 50
   * @return the snapshot
   */
  public CompletableFuture<OptionChainSnapshot> optionChainSnapshot(
      Exchange exchange, String tradingsymbol, String strikePrice, int count) {
    return DerivedEndpoints.optionChainSnapshotAsync(
        core, exchange, tradingsymbol, strikePrice, count);
  }

  /**
   * As {@link TradeSmart#optionChainSnapshot(String, String, String, int)}, with at most 10 quotes
   * in flight.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike text
   * @param count strikes on each side, 1 to 50
   * @return the snapshot
   */
  public CompletableFuture<OptionChainSnapshot> optionChainSnapshot(
      String exchange, String tradingsymbol, String strikePrice, int count) {
    return DerivedEndpoints.optionChainSnapshotAsync(
        core, exchange, tradingsymbol, strikePrice, count);
  }

  /**
   * As {@link TradeSmart#optionChainSnapshot(Exchange, String, long)}.
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @return the snapshot
   */
  public CompletableFuture<OptionChainSnapshot> optionChainSnapshot(
      Exchange exchange, String tradingsymbol, long strikePrice) {
    return optionChainSnapshot(
        exchange, tradingsymbol, strikePrice, DerivedEndpoints.DEFAULT_COUNT);
  }

  /**
   * As {@link TradeSmart#optionChainSnapshot(String, String, long)}.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @return the snapshot
   */
  public CompletableFuture<OptionChainSnapshot> optionChainSnapshot(
      String exchange, String tradingsymbol, long strikePrice) {
    return optionChainSnapshot(
        exchange, tradingsymbol, strikePrice, DerivedEndpoints.DEFAULT_COUNT);
  }

  /**
   * As {@link TradeSmart#optionChainSnapshot(Exchange, String, double)}.
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @return the snapshot
   */
  public CompletableFuture<OptionChainSnapshot> optionChainSnapshot(
      Exchange exchange, String tradingsymbol, double strikePrice) {
    return optionChainSnapshot(
        exchange, tradingsymbol, strikePrice, DerivedEndpoints.DEFAULT_COUNT);
  }

  /**
   * As {@link TradeSmart#optionChainSnapshot(String, String, double)}.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @return the snapshot
   */
  public CompletableFuture<OptionChainSnapshot> optionChainSnapshot(
      String exchange, String tradingsymbol, double strikePrice) {
    return optionChainSnapshot(
        exchange, tradingsymbol, strikePrice, DerivedEndpoints.DEFAULT_COUNT);
  }

  /**
   * As {@link TradeSmart#optionChainSnapshot(Exchange, String, long, int)}, with at most 10 quotes
   * in flight.
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the snapshot
   */
  public CompletableFuture<OptionChainSnapshot> optionChainSnapshot(
      Exchange exchange, String tradingsymbol, long strikePrice, int count) {
    return DerivedEndpoints.optionChainSnapshotAsync(
        core, exchange, tradingsymbol, strikePrice, count);
  }

  /**
   * As {@link TradeSmart#optionChainSnapshot(String, String, long, int)}, with at most 10 quotes in
   * flight.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the snapshot
   */
  public CompletableFuture<OptionChainSnapshot> optionChainSnapshot(
      String exchange, String tradingsymbol, long strikePrice, int count) {
    return DerivedEndpoints.optionChainSnapshotAsync(
        core, exchange, tradingsymbol, strikePrice, count);
  }

  /**
   * As {@link TradeSmart#optionChainSnapshot(Exchange, String, double, int)}, with at most 10
   * quotes in flight.
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the snapshot
   */
  public CompletableFuture<OptionChainSnapshot> optionChainSnapshot(
      Exchange exchange, String tradingsymbol, double strikePrice, int count) {
    return DerivedEndpoints.optionChainSnapshotAsync(
        core, exchange, tradingsymbol, strikePrice, count);
  }

  /**
   * As {@link TradeSmart#optionChainSnapshot(String, String, double, int)}, with at most 10 quotes
   * in flight.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the snapshot
   */
  public CompletableFuture<OptionChainSnapshot> optionChainSnapshot(
      String exchange, String tradingsymbol, double strikePrice, int count) {
    return DerivedEndpoints.optionChainSnapshotAsync(
        core, exchange, tradingsymbol, strikePrice, count);
  }

  /**
   * As {@link TradeSmart#buildup(Exchange, String)}, on one of the client's threads.
   *
   * @param exchange the exchange
   * @param token the instrument token
   * @return the reading
   */
  public CompletableFuture<BuildupReading> buildup(Exchange exchange, String token) {
    return blocking(() -> DerivedEndpoints.buildup(core, exchange, token));
  }

  /**
   * As {@link TradeSmart#buildup(String, String)}, on one of the client's threads.
   *
   * @param exchange the exchange code in any case
   * @param token the instrument token
   * @return the reading
   */
  public CompletableFuture<BuildupReading> buildup(String exchange, String token) {
    return blocking(() -> DerivedEndpoints.buildup(core, exchange, token));
  }

  // ------------------------------------------------------------------ instruments (§8)
  //
  // The download, the file work and the parse run on the client's own threads. Cancelling the
  // future interrupts that work: before the request is handed over nothing is sent.

  /**
   * As {@link TradeSmart#instruments(Exchange)}.
   *
   * @param exchange the exchange
   * @return the rows
   */
  public CompletableFuture<List<Map<String, String>>> instruments(Exchange exchange) {
    return blocking(() -> core.scriptMaster().instruments(exchange));
  }

  /**
   * As {@link TradeSmart#instruments(String)}.
   *
   * @param exchange the exchange code in any case
   * @return the rows
   */
  public CompletableFuture<List<Map<String, String>>> instruments(String exchange) {
    return blocking(() -> core.scriptMaster().instruments(exchange));
  }

  /**
   * As {@link TradeSmart#downloadInstruments(Exchange)}.
   *
   * @param exchange the exchange
   * @return the file's path
   */
  public CompletableFuture<Path> downloadInstruments(Exchange exchange) {
    return downloadInstruments(exchange, DownloadInstrumentsParams.builder().build());
  }

  /**
   * As {@link TradeSmart#downloadInstruments(String)}.
   *
   * @param exchange the exchange code in any case
   * @return the file's path
   */
  public CompletableFuture<Path> downloadInstruments(String exchange) {
    return downloadInstruments(exchange, DownloadInstrumentsParams.builder().build());
  }

  /**
   * As {@link TradeSmart#downloadInstruments(Exchange, DownloadInstrumentsParams)}.
   *
   * @param exchange the exchange
   * @param params the folder and {@code force}
   * @return the file's path
   */
  public CompletableFuture<Path> downloadInstruments(
      Exchange exchange, DownloadInstrumentsParams params) {
    return blocking(
        () ->
            core.scriptMaster()
                .download(
                    exchange, Objects.requireNonNull(params, "params").destDir(), params.force()));
  }

  /**
   * As {@link TradeSmart#downloadInstruments(String, DownloadInstrumentsParams)}.
   *
   * @param exchange the exchange code in any case
   * @param params the folder and {@code force}
   * @return the file's path
   */
  public CompletableFuture<Path> downloadInstruments(
      String exchange, DownloadInstrumentsParams params) {
    return blocking(
        () ->
            core.scriptMaster()
                .download(
                    exchange, Objects.requireNonNull(params, "params").destDir(), params.force()));
  }

  /**
   * Runs blocking work (files, downloads, a sliced order) on one of the client's threads.
   * Completing the future by anything other than the work itself (a cancel, {@code orTimeout},
   * {@code completeExceptionally}: a caller's timeout) interrupts that thread while the work runs
   * (the transport then sends nothing, or stops waiting; a sliced order sends no further slice);
   * the interrupt never outlives the work, so the pooled thread is left clean. See {@link
   * BlockingFuture} for why the interrupt comes before the completion.
   */
  private <T> CompletableFuture<T> blocking(Supplier<T> work) {
    BlockingFuture<T> future = new BlockingFuture<>();
    core.dispatch(
        () -> {
          if (!future.start()) {
            return; // stopped or completed before it started: nothing is done
          }
          T value;
          try {
            value = work.get();
          } catch (
              Throwable e) { // also a sneaky-thrown checked exception: always complete, release
            future.finishExceptionally(e);
            return;
          }
          future.finish(value);
        });
    return future;
  }

  /**
   * The future of {@link #blocking}: every completion from outside (a cancel, {@code orTimeout},
   * {@code completeOnTimeout}, {@code complete}, {@code completeExceptionally}, {@code
   * completeAsync}, an obtrude) first interrupts the thread running the work, then completes.
   *
   * <p>The order matters for a sliced order (sdk-behaviour.md §5.7): a completion is visible
   * ({@code isDone()}, a caller's {@code get()} returns) before the future's dependent stages run,
   * and those run in an order the SDK does not control (a caller's own later stage runs first and
   * may take any time). An interrupt sent from a dependent stage could therefore arrive after the
   * caller already saw the timeout, while further slices were being sent. Here the interrupt is set
   * before the completion: every slice whose pre-send interrupt check ({@code CallEngine}, {@code
   * RateLimiter}) runs after the caller could see the completion is not sent. A slice already past
   * that check when the completion happens is in flight at the time of the timeout (the "handed
   * over: unknown, never resent" case of docs/threads-and-cancellation.md).
   */
  private static final class BlockingFuture<T> extends CompletableFuture<T> {

    private final ReentrantLock lock = new ReentrantLock();

    /** The thread running the work, while it runs. Guarded by {@link #lock}. */
    private @Nullable Thread runner;

    /** Completed or asked to complete from outside. Guarded by {@link #lock}. */
    private boolean stopped;

    /** Whether {@link #stopFromOutside} interrupted {@link #runner}. Guarded by {@link #lock}. */
    private boolean interruptSent;

    /**
     * Whether the runner's interrupt flag was set when the work started (a caller's thread running
     * the work inline after {@code close()}). Guarded by {@link #lock}.
     */
    private boolean flagAtStart;

    /** Marks the work as running on this thread, unless the future was stopped or completed. */
    boolean start() {
      lock.lock();
      try {
        if (stopped || isDone()) {
          return false;
        }
        runner = Thread.currentThread();
        flagAtStart = Thread.currentThread().isInterrupted();
        return true;
      } finally {
        lock.unlock();
      }
    }

    /** The work's own result: no interrupt, and an interrupt the SDK sent is cleared first. */
    void finish(T value) {
      release();
      super.complete(value);
    }

    /** The work's own failure: no interrupt, and an interrupt the SDK sent is cleared first. */
    void finishExceptionally(Throwable error) {
      release();
      super.completeExceptionally(error);
    }

    /** The work has ended: no later outside completion interrupts this thread. */
    private void release() {
      lock.lock();
      try {
        runner = null;
        // An outside completion's interrupt ends with the work. On an SDK thread every flag is the
        // SDK's; on a caller's thread (inline after close()) only the one this future sent.
        if (ClientCore.onAsyncThread() || (interruptSent && !flagAtStart)) {
          Thread.interrupted();
        }
      } finally {
        lock.unlock();
      }
    }

    /** A completion from outside: interrupts the work's thread before the completion is visible. */
    private void stopFromOutside() {
      lock.lock();
      try {
        stopped = true;
        if (runner != null) {
          runner.interrupt();
          interruptSent = true;
        }
      } finally {
        lock.unlock();
      }
    }

    @Override
    public boolean complete(T value) {
      stopFromOutside();
      return super.complete(value);
    }

    @Override
    public boolean completeExceptionally(Throwable ex) {
      stopFromOutside();
      return super.completeExceptionally(ex);
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
      stopFromOutside();
      return super.cancel(mayInterruptIfRunning);
    }

    @Override
    public void obtrudeValue(T value) {
      stopFromOutside();
      super.obtrudeValue(value);
    }

    @Override
    public void obtrudeException(Throwable ex) {
      stopFromOutside();
      super.obtrudeException(ex);
    }

    @Override
    public CompletableFuture<T> completeAsync(Supplier<? extends T> supplier, Executor executor) {
      return super.completeAsync(
          () -> {
            try {
              return supplier.get();
            } finally {
              stopFromOutside(); // also when the supplier throws: the interrupt comes first
            }
          },
          executor);
    }
  }

  /**
   * Builds the call (a refused argument fails the future: nothing is sent and no outcome line is
   * logged) and runs it; the returned future is the call's own, so cancelling it reaches the call.
   */
  private <T> CompletableFuture<T> run(Supplier<CallSpec<T>> build) {
    CallSpec<T> spec;
    try {
      spec = build.get();
    } catch (RuntimeException e) {
      return core.failed(e);
    }
    return core.engine().callAsync(spec);
  }

  /**
   * Closes the client on one of its own threads.
   *
   * @return a future completed once the client is closed
   */
  public CompletableFuture<Void> closeAsync() {
    return core.closeAsync();
  }

  /**
   * Releases the connections and threads, waiting for them (blocking; see {@link #closeAsync()}).
   * Calls waiting for the rate limiter fail as closed; every later call fails with {@code
   * ConfigurationException("client is closed; create a new client")} and sends nothing; an order
   * call logs {@code not_sent}. An injected HTTP client is not closed. Idempotent.
   */
  @Override
  public void close() {
    core.close();
  }

  /**
   * {@return {@code AsyncTradeSmart(client_id=<id>, environment=<environment>)}; never a token or
   * key}
   */
  @Override
  public String toString() {
    return "AsyncTradeSmart(client_id="
        + core.clientId()
        + ", environment="
        + core.apiEnvironment().wire()
        + ")";
  }
}
