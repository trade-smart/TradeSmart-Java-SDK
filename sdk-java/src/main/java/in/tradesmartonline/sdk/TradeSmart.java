package in.tradesmartonline.sdk;

import in.tradesmartonline.sdk.analytics.BuildupReading;
import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.greeks.OptionGreeks;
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
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import org.jspecify.annotations.Nullable;

/**
 * The blocking client for the TradeSmart API V2 (sdk-behaviour.md §2). Thread-safe: one client may
 * be shared by every thread of an application, and its rate limits and connections are shared with
 * it. Close it when done ({@code try (var client = new TradeSmart(...)) {...}}).
 *
 * <pre>{@code
 * try (TradeSmart client = TradeSmart.fromEnv()) {
 *   Limits limits = client.margins();
 *   LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata")); // a trading day is an IST day
 *   List<Candle> candles = client.historicalData("NSE", "2885",
 *       HistoricalDataParams.builder().from(TimeInput.of(today)).interval(5).build());
 * }
 * }</pre>
 *
 * <p><b>Orders are never resent.</b> {@code PlaceOrder}, {@code ModifyOrder}, {@code CancelOrder},
 * the GTT and OCO writes and every other state-changing call are sent at most once. When the server
 * may have executed one but the SDK cannot tell (a timeout after sending, an unreadable reply), the
 * call throws {@link OrderStatusUnknownException}: check {@code orders()} (or {@code
 * pendingGtts()}) before acting.
 *
 * <p><b>Interruption</b> (docs/threads-and-cancellation.md): a thread interrupted before its
 * request is handed to the HTTP client (for example while it waits for the order rate limit) sends
 * nothing; one interrupted after that point may have sent it, which the order log records as {@code
 * unknown}. Either way the call throws {@link CancellationException} and the thread's interrupt
 * flag stays set.
 *
 * @since 2.1.0
 */
public final class TradeSmart implements AutoCloseable {

  static {
    ClientCores.register(TradeSmart.class, client -> client.core); // for the streams' fromClient
    ClientFactories.registerSync(TradeSmart::new); // for the offline broker
  }

  private final ClientCore core;

  /**
   * A client with no token yet (set one with {@link #setAccessToken(String)} or {@link
   * #generateSession(String)}) and the default configuration.
   *
   * @param clientId the client id
   * @throws ConfigurationException when {@code clientId} is empty
   */
  public TradeSmart(String clientId) {
    this(clientId, Options.builder().build());
  }

  /**
   * A client with options.
   *
   * @param clientId the client id
   * @param options the token, keys, configuration and HTTP client
   * @throws ConfigurationException when {@code clientId} is empty, the token cannot be sent in a
   *     header (not visible ASCII), or the injected HTTP client follows redirects
   */
  public TradeSmart(String clientId, Options options) {
    this(clientId, options, ClientCore.Wiring.defaults());
  }

  /** A client wired to a test transport, clocks and loggers. */
  TradeSmart(String clientId, Options options, ClientCore.Wiring wiring) {
    Objects.requireNonNull(options, "options");
    this.core =
        new ClientCore(
            clientId,
            options.accessToken(),
            options.appKey(),
            options.secretKey(),
            options.config(),
            options.httpClient(),
            false,
            wiring);
  }

  /** A client around {@code core} ({@code fromEnv}, and tests with their own wiring). */
  TradeSmart(ClientCore core) {
    this.core = core;
  }

  /**
   * A client from the {@code TRADESMART_*} environment variables or the saved login, with the
   * default configuration (sdk-behaviour.md §6.4). The environment is {@code
   * TRADESMART_ENVIRONMENT}, else production; in the sandbox the {@code TRADESMART_SANDBOX_*}
   * variables and {@code sandbox-token.json} are read instead.
   *
   * @return the client
   * @throws ConfigurationException without a client id, or without a usable token and without
   *     {@code TRADESMART_APP_KEY} (the message names the login command)
   * @throws AuthenticationException when the saved login has expired and there is no App Key
   */
  public static TradeSmart fromEnv() {
    return fromEnv(ClientConfig.defaults());
  }

  /**
   * A client from the environment (read through {@link ClientConfig#environment()}) or the saved
   * login (sdk-behaviour.md §6.4). With an App Key but no usable token the client is built, and its
   * first authenticated call names the reason.
   *
   * @param config the configuration; an unset {@code apiEnvironment} takes {@code
   *     TRADESMART_ENVIRONMENT} (else production), and the sandbox reads its own variables and
   *     saved login
   * @return the client
   * @throws ConfigurationException without a client id, or without a usable token and without an
   *     App Key
   * @throws AuthenticationException when the saved login has expired and there is no App Key
   */
  public static TradeSmart fromEnv(ClientConfig config) {
    return new TradeSmart(ClientCore.fromEnv(config, false, ClientCore.Wiring.defaults()));
  }

  /** The shared core (tests and the client methods). */
  ClientCore core() {
    return core;
  }

  /**
   * The client id.
   *
   * @return the client id ({@code uid} and {@code actid} on the wire)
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
   * The token set as an {@link AccessToken} (by {@link #generateSession}, {@link
   * #setAccessToken(AccessToken)}, the options or the saved login).
   *
   * @return the token, or {@code null} when there is none or it was set as text
   */
  public @Nullable AccessToken accessToken() {
    return core.accessToken();
  }

  /**
   * Replaces the token with text (sdk-behaviour.md §6.3): stripped of surrounding whitespace; a
   * blank one means no token. A text token is not checked for expiry.
   *
   * @param token the token, or {@code null} for none (write {@code (String) null}: a bare {@code
   *     null} is ambiguous between the two overloads)
   * @throws ConfigurationException when the token is not visible ASCII (the value is never shown);
   *     the old token stays
   */
  public void setAccessToken(@Nullable String token) {
    core.setAccessToken(token);
  }

  /**
   * Replaces the token (sdk-behaviour.md §6.3). With {@code check_token_expiry} on, an expired
   * token makes every authenticated call fail with {@link AuthenticationException} before anything
   * is sent.
   *
   * @param token the token
   * @throws ConfigurationException when its text is not visible ASCII; the old token stays
   */
  public void setAccessToken(AccessToken token) {
    core.setAccessToken(Objects.requireNonNull(token, "token"));
  }

  /**
   * The URL to open in a browser so the user can authorise the app (sdk-behaviour.md §6.1).
   *
   * @return {@code <authorize_url>?client_id=<app key>}
   * @throws ConfigurationException without an App Key
   */
  public String loginUrl() {
    return core.loginUrl();
  }

  /**
   * Exchanges a single-use authorisation code for an access token ({@code GenAcsTok}: no {@code
   * Authorization} header, never retried) and stores it on the client (sdk-behaviour.md §6.1,
   * §6.3).
   *
   * @param code the code from the redirect
   * @return the token
   * @throws ConfigurationException without both keys or with an empty code (nothing is sent)
   * @throws AuthenticationException when the server refused the code, or when the outcome is
   *     unknown or the reply unreadable (the code is spent: restart the login)
   * @throws in.tradesmartonline.sdk.errors.NetworkException when no connection could be made (the
   *     code was not used; also {@code RequestTimeoutException} for a connect timeout)
   */
  public AccessToken generateSession(String code) {
    return core.generateSession(code);
  }

  /**
   * Calls any endpoint (sdk-behaviour.md §2.5). The name is trimmed of whitespace and slashes and
   * must then be ASCII letters; a name the safety rules know takes its documented spelling ({@code
   * "placeorder"} is the never-retried {@code PlaceOrder}), any other is sent as given. {@code uid}
   * is appended when absent. The call is always authenticated, and a {@code Not_Ok} "no data" reply
   * is an error, never an empty list.
   *
   * <p>Use a {@code LinkedHashMap} when the key order matters: it is sent in the map's order. A
   * value may also be a nested {@code Map} (string keys) or {@code List} of values, at any depth
   * (the OCO bodies, §2.9); its keys and items keep their order.
   *
   * @param endpoint the endpoint name, such as {@code "Limits"}
   * @param payload wire keys to values: {@code String}, {@code BigDecimal} (plain text), {@code
   *     Long}/{@code Integer}, {@code Boolean} ({@code Yes}/{@code No}), or a {@code Map}/{@code
   *     List} of them
   * @param params whether the call is state-changing (required) and the expected shape
   * @return the parsed body: an unmodifiable {@code Map<String, Object>} or {@code List<Object>},
   *     with JSON numbers as exact {@code BigDecimal}s
   * @throws IllegalArgumentException when {@code stateChanging} is not set, or a value at any depth
   *     is {@code null}, a {@code double}/{@code float} or another type (nothing is sent)
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException when a string at any depth
   *     holds a lone surrogate (one entry per top-level key), or a {@code BigDecimal}'s exponent is
   *     beyond ±1000 (nothing is sent)
   * @throws ConfigurationException for a name that is not ASCII letters, or a closed client
   * @throws OrderStatusUnknownException when a state-changing call may have been executed
   * @throws CancellationException when the thread is interrupted
   */
  public Object request(String endpoint, Map<String, ?> payload, RequestParams params) {
    return core.engine().call(core.requestSpec(endpoint, payload, params));
  }

  // ------------------------------------------------------------------ reads (§2.3)
  //
  // Every read is retried on the failures §5.1 lists. An argument a read refuses is a
  // RequestValidationException naming the wire key (exch, prd, token, time, ...) and nothing is
  // sent. A list read returns an unmodifiable list, empty for the "no data" reply (§4.3).

  /**
   * The user's details ({@code UserDetails}: {@code uid}).
   *
   * @return the details
   */
  public UserDetails profile() {
    return core.engine().call(UserEndpoints.profile(core));
  }

  /**
   * The funds and margins ({@code Limits}: {@code uid}, {@code actid}).
   *
   * @return the limits
   */
  public Limits margins() {
    return core.engine().call(PortfolioEndpoints.margins(core));
  }

  /**
   * The open positions ({@code PositionBook}: {@code uid}, {@code actid}).
   *
   * @return the positions
   */
  public List<Position> positions() {
    return core.engine().call(PortfolioEndpoints.positions(core));
  }

  /**
   * The CNC holdings ({@code Holdings}: {@code uid}, {@code actid}, {@code prd=C}).
   *
   * @return the holdings
   */
  public List<Holding> holdings() {
    return holdings(HoldingsParams.builder().build());
  }

  /**
   * The holdings of a product ({@code Holdings}: {@code uid}, {@code actid}, {@code prd}).
   *
   * @param params the product (default {@code CNC})
   * @return the holdings
   * @throws RequestValidationException on {@code prd} for a product that is not one of {@code
   *     Product}'s members
   */
  public List<Holding> holdings(HoldingsParams params) {
    return core.engine().call(PortfolioEndpoints.holdings(core, params));
  }

  /**
   * The order book ({@code OrderBook}: {@code uid} only).
   *
   * @return the orders
   */
  public List<Order> orders() {
    return core.engine().call(OrderEndpoints.orders(core));
  }

  /**
   * One order's history ({@code SingleOrdHist}: {@code uid}, {@code norenordno}).
   *
   * @param orderId the order id, sent as given
   * @return the history entries
   */
  public List<OrderHistoryEntry> orderHistory(String orderId) {
    return core.engine().call(OrderEndpoints.orderHistory(core, orderId));
  }

  /**
   * The trade book ({@code TradeBook}: {@code uid}, {@code actid}).
   *
   * @return the fills
   */
  public List<Trade> trades() {
    return core.engine().call(OrderEndpoints.trades(core));
  }

  // ------------------------------------------------------------------ order writes (§2.4)

  /**
   * Places an order ({@code PlaceOrder}) and returns its order id, the acknowledgement's {@code
   * norenordno} as received. Never resent. An acknowledgement is not an execution: confirm with
   * {@link #orderHistory(String)}.
   *
   * <p>The per-call {@code algoId} overrides {@link ClientConfig#algoId()}; with neither set no
   * {@code algo_id} is sent.
   *
   * @param params the order
   * @return the order id
   * @throws RequestValidationException when a parameter is invalid (the entries name the wire
   *     keys); nothing is sent
   * @throws OrderStatusUnknownException when the server may have placed the order but the SDK
   *     cannot tell: check {@link #orders()} before placing it again
   */
  public String placeOrder(PlaceOrderParams params) {
    return core.engine().call(OrderEndpoints.placeOrder(core, params));
  }

  /**
   * Places an order larger than the exchange freeze limit as slices, one {@code PlaceOrder} after
   * another (sdk-behaviour.md §5.7). The slice size comes from the script master's lot size and
   * {@code securityInfo()}'s freeze quantity ({@code frzqty}), lowered by {@code maxSliceQuantity};
   * a quantity within one slice goes out as one order. Every other option is sent unchanged on
   * every slice through the {@link #placeOrder(PlaceOrderParams)} path: its validation, the outcome
   * line, the order rate limit; never retried.
   *
   * <p>Sending stops at the first failure: a definite one is returned as a result with {@code
   * complete() == false} and its {@code error()}; an unknown outcome is thrown as {@link
   * OrderStatusUnknownException} with {@link OrderStatusUnknownException#slicedResult()} (check
   * {@link #orders()} before sending anything again). An interrupt stops further slices: the {@code
   * CancellationException} passes through with a suppressed note listing the order ids placed and
   * the unsent quantity.
   *
   * @param params the order and the slicing options
   * @return the result
   * @throws IllegalArgumentException before any order, when the contract is not in the script
   *     master, the lot sizes differ, the quantity is not a whole number of lots, more than {@code
   *     maxSlices} slices are needed, and the other refusals of §5.7
   * @throws ConfigurationException before any order, when the client-side order rate limit would
   *     always stop the slices part-way
   * @throws in.tradesmartonline.sdk.errors.RateLimitException before any order, when the current
   *     minute has no room for every slice
   * @throws RequestValidationException before any order, when {@code placeOrder} refuses the
   *     arguments
   * @throws OrderStatusUnknownException when a slice's outcome is unknown
   */
  public SlicedOrderResult placeSlicedOrder(PlaceSlicedOrderParams params) {
    return SlicedOrderRunner.run(core, params);
  }

  /**
   * Modifies an open order ({@code ModifyOrder}) and returns its order id: the acknowledgement's
   * {@code norenordno}, else its {@code result}, else {@code orderId}. Never resent.
   *
   * @param orderId the order id (non-empty)
   * @param params the new order fields
   * @return the order id
   * @throws RequestValidationException when a parameter is invalid; nothing is sent
   * @throws OrderStatusUnknownException when the outcome is ambiguous: check {@link #orders()}
   */
  public String modifyOrder(String orderId, ModifyOrderParams params) {
    return core.engine().call(OrderEndpoints.modifyOrder(core, orderId, params));
  }

  /**
   * Cancels an open order ({@code CancelOrder}: {@code uid}, {@code norenordno}) and returns {@code
   * orderId}. Never resent. {@code Ok} means the request was accepted, not that the order is
   * cancelled.
   *
   * @param orderId the order id (non-empty)
   * @return {@code orderId}
   * @throws RequestValidationException on {@code norenordno}; nothing is sent
   * @throws OrderStatusUnknownException when the outcome is ambiguous: check {@link #orders()}
   */
  public String cancelOrder(String orderId) {
    return core.engine().call(OrderEndpoints.cancelOrder(core, orderId));
  }

  /**
   * Exits a cover or bracket order ({@code ExitSNOOrder}) and returns {@code orderId}. Never
   * resent.
   *
   * @param orderId the order id (non-empty)
   * @param product {@code CO} or {@code BO}
   * @return {@code orderId}
   * @throws RequestValidationException when a parameter is invalid; nothing is sent
   * @throws OrderStatusUnknownException when the outcome is ambiguous: check {@link #orders()}
   */
  public String exitOrder(String orderId, Product product) {
    return core.engine().call(OrderEndpoints.exitOrder(core, orderId, product));
  }

  /**
   * As {@link #exitOrder(String, Product)}, the product by its name or wire code, in any case.
   *
   * @param orderId the order id (non-empty)
   * @param product {@code "CO"}, {@code "BO"}, {@code "H"} or {@code "B"}
   * @return {@code orderId}
   * @throws RequestValidationException when a parameter is invalid; nothing is sent
   * @throws OrderStatusUnknownException when the outcome is ambiguous: check {@link #orders()}
   */
  public String exitOrder(String orderId, String product) {
    return core.engine().call(OrderEndpoints.exitOrder(core, orderId, product));
  }

  /**
   * The margin an order would need ({@code GetOrderMargin}; a read: nothing is placed).
   *
   * @param params the order
   * @return the margin
   * @throws RequestValidationException when a parameter is invalid; nothing is sent
   */
  public OrderMargin orderMargin(OrderMarginParams params) {
    return core.engine().call(OrderEndpoints.orderMargin(core, params));
  }

  // ------------------------------------------------------------------ GTT writes (§2.8)

  /**
   * Places a GTT ({@code PlaceGTTOrder}) and returns its alert id. Never resent. A GTT whose
   * condition is already true when it is placed fires at once (a real order). The OCO alert types
   * are refused: use {@link #placeOco(PlaceOcoParams)} / {@link #modifyOco(String,
   * ModifyOcoParams)}.
   *
   * @param params the GTT ({@code tag} is required: it finds the GTT in {@link #pendingGtts()}
   *     after an {@link OrderStatusUnknownException})
   * @return the alert id ({@code al_id})
   * @throws RequestValidationException when a parameter is invalid; nothing is sent
   * @throws OrderStatusUnknownException when the outcome is ambiguous: check {@link #pendingGtts()}
   *     before placing it again
   */
  public String placeGtt(PlaceGttParams params) {
    return core.engine().call(GttEndpoints.placeGtt(core, params));
  }

  /**
   * Modifies a pending GTT ({@code ModifyGTTOrder}; every field is sent again, {@code validity} and
   * {@code alertValidity} included: neither has a default here) and returns the alert id the server
   * acknowledged, as sent; it may differ from {@code alertId} (then one DEBUG line on the {@code
   * tradesmart} logger says so). Never resent.
   *
   * @param alertId the alert id (non-blank)
   * @param params the GTT's fields
   * @return the acknowledged alert id
   * @throws RequestValidationException when a parameter is invalid; nothing is sent
   * @throws OrderStatusUnknownException when the outcome is ambiguous: check {@link #pendingGtts()}
   */
  public String modifyGtt(String alertId, ModifyGttParams params) {
    return core.engine().call(GttEndpoints.modifyGtt(core, alertId, params));
  }

  /**
   * Cancels a pending GTT ({@code CancelGTTOrder}: {@code uid}, {@code al_id}) and returns the
   * alert id the server acknowledged, as sent (it may differ from {@code alertId}). Never resent.
   *
   * @param alertId the alert id (non-blank)
   * @return the acknowledged alert id
   * @throws RequestValidationException on {@code al_id}; nothing is sent
   * @throws OrderStatusUnknownException when the outcome is ambiguous: check {@link #pendingGtts()}
   */
  public String cancelGtt(String alertId) {
    return core.engine().call(GttEndpoints.cancelGtt(core, alertId));
  }

  // ------------------------------------------------------------------ OCO writes (§2.9)

  /**
   * Places an OCO ({@code PlaceOCOOrder}: a stop-loss and a target waiting on the server, the one
   * whose trigger is reached first is sent and the other cancelled) and returns its alert id. Never
   * resent. A trigger that is already crossed when the OCO is placed may fire at once (a real
   * order); the SDK does not check the triggers against the market. It is listed by {@link
   * #pendingGtts()} ({@code isOco()}, {@code stopLoss()}, {@code target()}).
   *
   * @param params the OCO (a BUY closes a short: stop-loss trigger above the target trigger; a SELL
   *     closes a long: below it)
   * @return the alert id ({@code al_id})
   * @throws RequestValidationException when a parameter is invalid; nothing is sent
   * @throws OrderStatusUnknownException when the outcome is ambiguous: check {@link #pendingGtts()}
   *     before placing it again
   */
  public String placeOco(PlaceOcoParams params) {
    return core.engine().call(OcoEndpoints.placeOco(core, params));
  }

  /**
   * Modifies a pending OCO ({@code ModifyOCOOrder}; the whole OCO is sent again, {@code validity}
   * and {@code alertValidity} included: neither has a default here) and returns the alert id the
   * server acknowledged, as sent; it may differ from {@code alertId} (then one DEBUG line on the
   * {@code tradesmart} logger says so). Never resent.
   *
   * @param alertId the alert id (non-blank)
   * @param params the OCO's fields
   * @return the acknowledged alert id
   * @throws RequestValidationException when a parameter is invalid; nothing is sent
   * @throws in.tradesmartonline.sdk.errors.OrderRejectedException when the server answers {@code
   *     Invalid Oi} (no such pending OCO)
   * @throws OrderStatusUnknownException when the outcome is ambiguous: check {@link #pendingGtts()}
   */
  public String modifyOco(String alertId, ModifyOcoParams params) {
    return core.engine().call(OcoEndpoints.modifyOco(core, alertId, params));
  }

  /**
   * Cancels a pending OCO ({@code CancelOCOOrder}: {@code uid}, {@code al_id}) and returns the
   * alert id the server acknowledged, as sent (it may differ from {@code alertId}). Never resent. A
   * cancelled OCO is listed by {@link #triggeredGtts()} with the row {@code stat} {@code
   * CANCELLED}.
   *
   * @param alertId the alert id (non-blank)
   * @return the acknowledged alert id
   * @throws RequestValidationException on {@code al_id}; nothing is sent
   * @throws in.tradesmartonline.sdk.errors.OrderRejectedException when the server answers {@code
   *     Invalid Oi} (no such pending OCO)
   * @throws OrderStatusUnknownException when the outcome is ambiguous: check {@link #pendingGtts()}
   */
  public String cancelOco(String alertId) {
    return core.engine().call(OcoEndpoints.cancelOco(core, alertId));
  }

  /**
   * The GTTs waiting for their trigger, OCO rows included ({@code GetPendingGTTOrder}: {@code
   * uid}).
   *
   * @return the GTTs
   */
  public List<Gtt> pendingGtts() {
    return core.engine().call(GttEndpoints.pendingGtts(core));
  }

  /**
   * The GTTs that fired or were cancelled ({@code GetTrgOi}: {@code uid}, {@code actid}).
   *
   * @return the GTTs
   */
  public List<TriggeredGtt> triggeredGtts() {
    return core.engine().call(GttEndpoints.triggeredGtts(core));
  }

  /**
   * The GTT alert families enabled for the account, such as {@code LTP} ({@code GetEnabledGTTs}:
   * {@code uid}), in the server's order.
   *
   * @return the {@code ai_ts[].ai_t} values
   */
  public List<String> gttAlertTypes() {
    return core.engine().call(GttEndpoints.gttAlertTypes(core));
  }

  /**
   * Searches instruments by name or symbol ({@code SearchScrip}); no match is an empty list.
   *
   * @param text the search text
   * @return the matches
   */
  public List<ScripMatch> searchInstruments(String text) {
    return core.engine().call(MarketEndpoints.searchInstruments(core, text));
  }

  /**
   * A market quote ({@code GetQuotes}: {@code uid}, {@code exch}, {@code token}).
   *
   * @param exchange the exchange
   * @param token the instrument token, such as {@code "2885"}
   * @return the quote
   * @throws RequestValidationException on {@code exch} for an unknown exchange
   */
  public Quote quote(Exchange exchange, String token) {
    return core.engine().call(MarketEndpoints.quote(core, exchange, token));
  }

  /**
   * A market quote, as {@link #quote(Exchange, String)}.
   *
   * @param exchange the exchange code in any case, such as {@code "NSE"}
   * @param token the instrument token
   * @return the quote
   * @throws RequestValidationException on {@code exch} for an unknown exchange
   */
  public Quote quote(String exchange, String token) {
    return core.engine().call(MarketEndpoints.quote(core, exchange, token));
  }

  /**
   * An instrument's details ({@code GetSecurityInfo}: {@code uid}, {@code exch}, {@code token}).
   *
   * @param exchange the exchange
   * @param token the instrument token
   * @return the details
   * @throws RequestValidationException on {@code exch} for an unknown exchange
   */
  public SecurityInfo securityInfo(Exchange exchange, String token) {
    return core.engine().call(MarketEndpoints.securityInfo(core, exchange, token));
  }

  /**
   * An instrument's details, as {@link #securityInfo(Exchange, String)}.
   *
   * @param exchange the exchange code in any case
   * @param token the instrument token
   * @return the details
   * @throws RequestValidationException on {@code exch} for an unknown exchange
   */
  public SecurityInfo securityInfo(String exchange, String token) {
    return core.engine().call(MarketEndpoints.securityInfo(core, exchange, token));
  }

  /**
   * The option chain around a strike ({@code GetOptionChain}: {@code uid, exch, tsym, strprc,
   * cnt}).
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike, sent as its plain text
   * @param count strikes on each side, 1 to 50
   * @return the contracts
   * @throws RequestValidationException on {@code exch}, or on each failing one of {@code tsym},
   *     {@code strprc} and {@code cnt}
   */
  public List<OptionContract> optionChain(
      Exchange exchange, String tradingsymbol, BigDecimal strikePrice, int count) {
    return core.engine()
        .call(MarketEndpoints.optionChain(core, exchange, tradingsymbol, strikePrice, count));
  }

  /**
   * The option chain, as {@link #optionChain(Exchange, String, BigDecimal, int)}.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the contracts
   */
  public List<OptionContract> optionChain(
      String exchange, String tradingsymbol, BigDecimal strikePrice, int count) {
    return core.engine()
        .call(MarketEndpoints.optionChain(core, exchange, tradingsymbol, strikePrice, count));
  }

  /**
   * The option chain with the strike as decimal text, sent with its own digits ({@code "24000"}).
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike text
   * @param count strikes on each side, 1 to 50
   * @return the contracts
   */
  public List<OptionContract> optionChain(
      Exchange exchange, String tradingsymbol, String strikePrice, int count) {
    return core.engine()
        .call(MarketEndpoints.optionChain(core, exchange, tradingsymbol, strikePrice, count));
  }

  /**
   * The option chain with the strike as decimal text.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike text
   * @param count strikes on each side, 1 to 50
   * @return the contracts
   */
  public List<OptionContract> optionChain(
      String exchange, String tradingsymbol, String strikePrice, int count) {
    return core.engine()
        .call(MarketEndpoints.optionChain(core, exchange, tradingsymbol, strikePrice, count));
  }

  /**
   * The option chain with a whole-number strike ({@code 24000} is sent as {@code "24000"}).
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the contracts
   */
  public List<OptionContract> optionChain(
      Exchange exchange, String tradingsymbol, long strikePrice, int count) {
    return core.engine()
        .call(MarketEndpoints.optionChain(core, exchange, tradingsymbol, strikePrice, count));
  }

  /**
   * The option chain with a whole-number strike.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the contracts
   */
  public List<OptionContract> optionChain(
      String exchange, String tradingsymbol, long strikePrice, int count) {
    return core.engine()
        .call(MarketEndpoints.optionChain(core, exchange, tradingsymbol, strikePrice, count));
  }

  /**
   * The option chain with a {@code double} strike, sent as its shortest round-trip text ({@code
   * 24000.5} is {@code "24000.5"}); NaN and infinities are refused on {@code strprc}.
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the contracts
   */
  public List<OptionContract> optionChain(
      Exchange exchange, String tradingsymbol, double strikePrice, int count) {
    return core.engine()
        .call(MarketEndpoints.optionChain(core, exchange, tradingsymbol, strikePrice, count));
  }

  /**
   * The option chain with a {@code double} strike.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the contracts
   */
  public List<OptionContract> optionChain(
      String exchange, String tradingsymbol, double strikePrice, int count) {
    return core.engine()
        .call(MarketEndpoints.optionChain(core, exchange, tradingsymbol, strikePrice, count));
  }

  /**
   * Intraday candles, newest first ({@code TPSeries}: {@code uid, exch, token}); the server's
   * default window and interval.
   *
   * @param exchange the exchange
   * @param token the instrument token
   * @return the candles
   */
  public List<Candle> historicalData(Exchange exchange, String token) {
    return historicalData(exchange, token, HistoricalDataParams.builder().build());
  }

  /**
   * Intraday candles, as {@link #historicalData(Exchange, String)}.
   *
   * @param exchange the exchange code in any case
   * @param token the instrument token
   * @return the candles
   */
  public List<Candle> historicalData(String exchange, String token) {
    return historicalData(exchange, token, HistoricalDataParams.builder().build());
  }

  /**
   * Intraday candles of a window ({@code TPSeries}: {@code uid, exch, token[, st, et, intrv]}).
   * Windows the docs allow: NSE/BSE 360 days, MCX 70 days, NFO/BFO/CDS/BCD 65 days.
   *
   * @param exchange the exchange
   * @param token the instrument token
   * @param params the window start and end and the interval in minutes
   * @return the candles
   * @throws RequestValidationException on {@code exch}, {@code time}, {@code token} or {@code
   *     intrv}
   */
  public List<Candle> historicalData(Exchange exchange, String token, HistoricalDataParams params) {
    return core.engine().call(MarketEndpoints.historicalData(core, exchange, token, params));
  }

  /**
   * Intraday candles of a window, as {@link #historicalData(Exchange, String,
   * HistoricalDataParams)}.
   *
   * @param exchange the exchange code in any case
   * @param token the instrument token
   * @param params the window and interval
   * @return the candles
   */
  public List<Candle> historicalData(String exchange, String token, HistoricalDataParams params) {
    return core.engine().call(MarketEndpoints.historicalData(core, exchange, token, params));
  }

  /**
   * Daily candles ({@code EODChartData}: {@code sym=EXCH:TSYM}, {@code from}, {@code to}; no {@code
   * uid}).
   *
   * @param exchange the exchange
   * @param tradingsymbol the trading symbol, such as {@code "RELIANCE-EQ"}
   * @param from the first day
   * @param to the last day
   * @return the candles
   * @throws RequestValidationException on {@code exch}, {@code tsym} or {@code time}
   */
  public List<DailyCandle> dailyHistory(
      Exchange exchange, String tradingsymbol, TimeInput from, TimeInput to) {
    return core.engine()
        .call(MarketEndpoints.dailyHistory(core, exchange, tradingsymbol, from, to));
  }

  /**
   * Daily candles, as {@link #dailyHistory(Exchange, String, TimeInput, TimeInput)}.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol the trading symbol
   * @param from the first day
   * @param to the last day
   * @return the candles
   */
  public List<DailyCandle> dailyHistory(
      String exchange, String tradingsymbol, TimeInput from, TimeInput to) {
    return core.engine()
        .call(MarketEndpoints.dailyHistory(core, exchange, tradingsymbol, from, to));
  }

  // ------------------------------------------------------------------ option analytics (§10-11)
  //
  // Estimates computed by the SDK from quotes, the option chain, intraday candles and the script
  // master (the greeks and analytics packages).

  /**
   * Implied volatility and Greeks of an option with the default options (sdk-behaviour.md §10.7):
   * Black-76 on the underlying future selected from the script master, the rate {@code 0.065} and
   * no dividend yield; both prices are fetched with {@code quote()}.
   *
   * @param exchange the exchange
   * @param tradingsymbol the option's trading symbol (any case)
   * @return the Greeks and every input used
   * @throws IllegalArgumentException for an exchange that is not one of {@code Exchange}'s members
   *     (nothing sent); for an option not in the script master, a malformed row or no underlying
   *     future (after the download)
   * @throws in.tradesmartonline.sdk.errors.APIException when a {@code GetQuotes} fails (except as
   *     described under {@link #optionGreeks(Exchange, String, OptionGreeksParams)})
   */
  public OptionGreeks optionGreeks(Exchange exchange, String tradingsymbol) {
    return optionGreeks(exchange, tradingsymbol, OptionGreeksParams.builder().build());
  }

  /**
   * Implied volatility and Greeks with the default options, as {@link #optionGreeks(Exchange,
   * String)}.
   *
   * @param exchange the exchange code in any case, such as {@code "NFO"}
   * @param tradingsymbol the option's trading symbol (any case)
   * @return the Greeks and every input used
   * @throws IllegalArgumentException for an unknown exchange (nothing sent); for an option not in
   *     the script master, a malformed row or no underlying future (after the download)
   * @throws in.tradesmartonline.sdk.errors.APIException when a {@code GetQuotes} fails (except as
   *     described under {@link #optionGreeks(Exchange, String, OptionGreeksParams)})
   */
  public OptionGreeks optionGreeks(String exchange, String tradingsymbol) {
    return optionGreeks(exchange, tradingsymbol, OptionGreeksParams.builder().build());
  }

  /**
   * Implied volatility and Greeks of an option (estimates; sdk-behaviour.md §10.7, the {@code
   * greeks} package).
   *
   * <p>Black-76 on the underlying future (selected from the script master: the same expiry, else
   * the nearest later, else the nearest earlier), or on {@code underlyingPrice} as the future's
   * price; Black-Scholes-Merton with {@code dividendYield} when {@code spotPrice} is given. A
   * selected future of another expiry is brought to the option's expiry (not on MCX) as {@code F ·
   * e^(−(rate − dividendYield)·(Tf − To))}: pass the index's dividend yield, or for a currency
   * option the foreign interest rate. Prices not given are fetched with {@code quote()}, at most
   * two calls; a quote with no last price gives {@code status "no_price"} (no exception).
   *
   * <p>After the expiry instant the option itself is not quoted: the result is {@code status
   * "expired"} from the underlying, and if the future's quote is then refused for that contract
   * ({@code Not_Ok}, not found, an unreadable reply) the result is {@code "no_price"}. The parsed
   * script master is kept per client and exchange and parsed again only when the file changes.
   *
   * @param exchange the exchange
   * @param tradingsymbol the option's trading symbol (any case)
   * @param params the rates, the prices to use instead of quotes, and the expiry time
   * @return the Greeks and every input used
   * @throws IllegalArgumentException before anything is read or sent: a non-finite rate or dividend
   *     yield, price text that is not a decimal, an {@code expiryTime} that is not {@code HH:MM} or
   *     {@code HH:MM:SS}, an unknown exchange, or {@code spotPrice} with {@code underlyingPrice};
   *     after the script-master download: an unknown or malformed option, no underlying future, an
   *     exchange without a close and no {@code expiryTime}, or a carry factor that overflows
   * @throws in.tradesmartonline.sdk.errors.APIException when a {@code GetQuotes} fails
   */
  public OptionGreeks optionGreeks(
      Exchange exchange, String tradingsymbol, OptionGreeksParams params) {
    return DerivedEndpoints.optionGreeks(core, exchange, tradingsymbol, params);
  }

  /**
   * Implied volatility and Greeks, as {@link #optionGreeks(Exchange, String, OptionGreeksParams)}.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol the option's trading symbol (any case)
   * @param params the rates, the prices to use instead of quotes, and the expiry time
   * @return the Greeks and every input used
   * @throws IllegalArgumentException as {@link #optionGreeks(Exchange, String,
   *     OptionGreeksParams)}: before anything is read or sent for a bad rate, yield, price text or
   *     {@code expiryTime}, an unknown exchange, or a spot and an underlying price together; after
   *     the script-master download for an unknown or malformed option, no underlying future, no
   *     known close and no {@code expiryTime}, or a carry factor that overflows
   * @throws in.tradesmartonline.sdk.errors.APIException when a {@code GetQuotes} fails
   */
  public OptionGreeks optionGreeks(
      String exchange, String tradingsymbol, OptionGreeksParams params) {
    return DerivedEndpoints.optionGreeks(core, exchange, tradingsymbol, params);
  }

  /**
   * A chain snapshot of 25 strikes on each side, as {@link #optionChainSnapshot(Exchange, String,
   * BigDecimal, int)}.
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike, sent as its plain text
   * @return the snapshot
   */
  public OptionChainSnapshot optionChainSnapshot(
      Exchange exchange, String tradingsymbol, BigDecimal strikePrice) {
    return optionChainSnapshot(
        exchange, tradingsymbol, strikePrice, DerivedEndpoints.DEFAULT_COUNT);
  }

  /**
   * A chain snapshot of 25 strikes on each side.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @return the snapshot
   */
  public OptionChainSnapshot optionChainSnapshot(
      String exchange, String tradingsymbol, BigDecimal strikePrice) {
    return optionChainSnapshot(
        exchange, tradingsymbol, strikePrice, DerivedEndpoints.DEFAULT_COUNT);
  }

  /**
   * A chain snapshot of 25 strikes on each side, the strike as decimal text sent with its own
   * digits ({@code "24000"}).
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike text
   * @return the snapshot
   */
  public OptionChainSnapshot optionChainSnapshot(
      Exchange exchange, String tradingsymbol, String strikePrice) {
    return optionChainSnapshot(
        exchange, tradingsymbol, strikePrice, DerivedEndpoints.DEFAULT_COUNT);
  }

  /**
   * A chain snapshot of 25 strikes on each side, the strike as decimal text.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike text
   * @return the snapshot
   */
  public OptionChainSnapshot optionChainSnapshot(
      String exchange, String tradingsymbol, String strikePrice) {
    return optionChainSnapshot(
        exchange, tradingsymbol, strikePrice, DerivedEndpoints.DEFAULT_COUNT);
  }

  /**
   * The option chain plus one quote per contract, one after another (sdk-behaviour.md §11.4). A
   * contract whose quote fails for that contract alone (exactly {@code APIException}: a {@code
   * Not_Ok}; {@code NotFoundException}; {@code ResponseParseException}), or that has no token, no
   * strike or an option type other than CE/PE, is listed in {@code missing()}; every other error
   * (session, rate limit, server, configuration, validation, network) is thrown. Rows are sorted by
   * strike, then CE before PE; {@code pcr()} and {@code maxPain()} work on them.
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike, sent as its plain text
   * @param count strikes on each side, 1 to 50
   * @return the snapshot
   * @throws IllegalArgumentException for an exchange that is not one of {@code Exchange}'s members
   *     (such as {@code Exchange.of("XYZ")}); nothing is sent
   * @throws RequestValidationException as {@code optionChain} refuses its arguments; nothing is
   *     sent
   */
  public OptionChainSnapshot optionChainSnapshot(
      Exchange exchange, String tradingsymbol, BigDecimal strikePrice, int count) {
    return DerivedEndpoints.optionChainSnapshot(core, exchange, tradingsymbol, strikePrice, count);
  }

  /**
   * The option chain plus one quote per contract, as {@link #optionChainSnapshot(Exchange, String,
   * BigDecimal, int)}.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the snapshot
   * @throws IllegalArgumentException for an unknown exchange; nothing is sent
   */
  public OptionChainSnapshot optionChainSnapshot(
      String exchange, String tradingsymbol, BigDecimal strikePrice, int count) {
    return DerivedEndpoints.optionChainSnapshot(core, exchange, tradingsymbol, strikePrice, count);
  }

  /**
   * The option chain plus one quote per contract, the strike as decimal text.
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike text
   * @param count strikes on each side, 1 to 50
   * @return the snapshot
   * @throws IllegalArgumentException for an exchange that is not one of {@code Exchange}'s members;
   *     nothing is sent
   * @throws RequestValidationException as {@code optionChain} refuses its arguments, text that is
   *     not a decimal on {@code strprc}; nothing is sent
   */
  public OptionChainSnapshot optionChainSnapshot(
      Exchange exchange, String tradingsymbol, String strikePrice, int count) {
    return DerivedEndpoints.optionChainSnapshot(core, exchange, tradingsymbol, strikePrice, count);
  }

  /**
   * The option chain plus one quote per contract, the strike as decimal text.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike text
   * @param count strikes on each side, 1 to 50
   * @return the snapshot
   * @throws IllegalArgumentException for an unknown exchange; nothing is sent
   */
  public OptionChainSnapshot optionChainSnapshot(
      String exchange, String tradingsymbol, String strikePrice, int count) {
    return DerivedEndpoints.optionChainSnapshot(core, exchange, tradingsymbol, strikePrice, count);
  }

  /**
   * A chain snapshot of 25 strikes on each side with a whole-number strike ({@code 24000} is sent
   * as {@code "24000"}).
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @return the snapshot
   */
  public OptionChainSnapshot optionChainSnapshot(
      Exchange exchange, String tradingsymbol, long strikePrice) {
    return optionChainSnapshot(
        exchange, tradingsymbol, strikePrice, DerivedEndpoints.DEFAULT_COUNT);
  }

  /**
   * A chain snapshot of 25 strikes on each side with a whole-number strike.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @return the snapshot
   */
  public OptionChainSnapshot optionChainSnapshot(
      String exchange, String tradingsymbol, long strikePrice) {
    return optionChainSnapshot(
        exchange, tradingsymbol, strikePrice, DerivedEndpoints.DEFAULT_COUNT);
  }

  /**
   * A chain snapshot of 25 strikes on each side with a {@code double} strike, sent as its shortest
   * round-trip text ({@code 24000.5} is {@code "24000.5"}); NaN and infinities are refused on
   * {@code strprc}.
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @return the snapshot
   */
  public OptionChainSnapshot optionChainSnapshot(
      Exchange exchange, String tradingsymbol, double strikePrice) {
    return optionChainSnapshot(
        exchange, tradingsymbol, strikePrice, DerivedEndpoints.DEFAULT_COUNT);
  }

  /**
   * A chain snapshot of 25 strikes on each side with a {@code double} strike.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @return the snapshot
   */
  public OptionChainSnapshot optionChainSnapshot(
      String exchange, String tradingsymbol, double strikePrice) {
    return optionChainSnapshot(
        exchange, tradingsymbol, strikePrice, DerivedEndpoints.DEFAULT_COUNT);
  }

  /**
   * The option chain plus one quote per contract, with a whole-number strike ({@code 24000} is sent
   * as {@code "24000"}).
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the snapshot
   * @throws IllegalArgumentException for an exchange that is not one of {@code Exchange}'s members;
   *     nothing is sent
   * @throws RequestValidationException as {@code optionChain} refuses its arguments; nothing is
   *     sent
   */
  public OptionChainSnapshot optionChainSnapshot(
      Exchange exchange, String tradingsymbol, long strikePrice, int count) {
    return DerivedEndpoints.optionChainSnapshot(core, exchange, tradingsymbol, strikePrice, count);
  }

  /**
   * The option chain plus one quote per contract, with a whole-number strike.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the snapshot
   * @throws IllegalArgumentException for an unknown exchange; nothing is sent
   */
  public OptionChainSnapshot optionChainSnapshot(
      String exchange, String tradingsymbol, long strikePrice, int count) {
    return DerivedEndpoints.optionChainSnapshot(core, exchange, tradingsymbol, strikePrice, count);
  }

  /**
   * The option chain plus one quote per contract, with a {@code double} strike sent as its shortest
   * round-trip text ({@code 24000.5} is {@code "24000.5"}).
   *
   * @param exchange the exchange
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the snapshot
   * @throws IllegalArgumentException for an exchange that is not one of {@code Exchange}'s members;
   *     nothing is sent
   * @throws RequestValidationException as {@code optionChain} refuses its arguments, a NaN or
   *     infinite strike on {@code strprc}; nothing is sent
   */
  public OptionChainSnapshot optionChainSnapshot(
      Exchange exchange, String tradingsymbol, double strikePrice, int count) {
    return DerivedEndpoints.optionChainSnapshot(core, exchange, tradingsymbol, strikePrice, count);
  }

  /**
   * The option chain plus one quote per contract, with a {@code double} strike.
   *
   * @param exchange the exchange code in any case
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side, 1 to 50
   * @return the snapshot
   * @throws IllegalArgumentException for an unknown exchange; nothing is sent
   */
  public OptionChainSnapshot optionChainSnapshot(
      String exchange, String tradingsymbol, double strikePrice, int count) {
    return DerivedEndpoints.optionChainSnapshot(core, exchange, tradingsymbol, strikePrice, count);
  }

  /**
   * Buildup (sdk-behaviour.md §11.3): the price change since the previous close ({@code lp − c} of
   * one {@code quote()}) and the open-interest change since today's open (the sum of {@code intoi}
   * over today's 1-minute candles from 00:00 IST to now); basis {@code since_open}. REST has no
   * previous-day open interest; the stream's {@code poi} gives the full-day view ({@code
   * Analytics.buildupFromSnapshot}).
   *
   * @param exchange the exchange
   * @param token the instrument token
   * @return the reading; a missing piece is {@code null} (state {@code NEUTRAL})
   * @throws RequestValidationException on {@code exch} or {@code token}; nothing is sent
   */
  public BuildupReading buildup(Exchange exchange, String token) {
    return DerivedEndpoints.buildup(core, exchange, token);
  }

  /**
   * Buildup, as {@link #buildup(Exchange, String)}.
   *
   * @param exchange the exchange code in any case
   * @param token the instrument token
   * @return the reading
   */
  public BuildupReading buildup(String exchange, String token) {
    return DerivedEndpoints.buildup(core, exchange, token);
  }

  // ------------------------------------------------------------------ instruments (§8)
  //
  // The script master: a GET of the exchange's zip (no Authorization header, never retried, never
  // redirected), saved as <folder>/<EXCH>_symbols.txt and reused until TradeSmart's next daily
  // refresh (07:00 IST); an older file is re-checked at most every script_master_recheck_minutes.

  /**
   * The script-master rows of an exchange (sdk-behaviour.md §8): the file is downloaded at most
   * once per daily refresh (into {@code instruments_dir}, else the user cache folder) and parsed
   * afresh on every call. Rows are keyed by the file's own header cells (no column name is assumed;
   * each observed file ends with an empty column, key {@code ""}); every value is a trimmed string.
   *
   * @param exchange the exchange
   * @return the rows, in file order: unmodifiable maps in an unmodifiable list
   * @throws IllegalArgumentException for an exchange that is not one of {@code Exchange}'s members
   * @throws in.tradesmartonline.sdk.errors.ResponseParseException when the download is not a zip
   *     with a {@code .txt} file, was redirected, or the file is not a valid script master
   */
  public List<Map<String, String>> instruments(Exchange exchange) {
    return core.scriptMaster().instruments(exchange);
  }

  /**
   * The script-master rows, as {@link #instruments(Exchange)}.
   *
   * @param exchange the exchange code in any case, such as {@code "NFO"}
   * @return the rows
   * @throws IllegalArgumentException for an unknown exchange
   */
  public List<Map<String, String>> instruments(String exchange) {
    return core.scriptMaster().instruments(exchange);
  }

  /**
   * Downloads {@code <EXCH>_symbols.txt} into {@code instruments_dir} (else the user cache folder)
   * unless the saved file is fresh (sdk-behaviour.md §8.1, §8.2).
   *
   * @param exchange the exchange
   * @return the file's path
   * @throws IllegalArgumentException for an exchange that is not one of {@code Exchange}'s members
   */
  public Path downloadInstruments(Exchange exchange) {
    return downloadInstruments(exchange, DownloadInstrumentsParams.builder().build());
  }

  /**
   * Downloads the script master, as {@link #downloadInstruments(Exchange)}.
   *
   * @param exchange the exchange code in any case
   * @return the file's path
   */
  public Path downloadInstruments(String exchange) {
    return downloadInstruments(exchange, DownloadInstrumentsParams.builder().build());
  }

  /**
   * Downloads {@code <EXCH>_symbols.txt} into {@code params.destDir()} (else {@code
   * instruments_dir}, else the user cache folder) unless the saved file is fresh or {@code
   * params.force()} is set (sdk-behaviour.md §8.1, §8.2). A failed re-check of a saved file (a
   * network error, a timeout or a 5xx) keeps that file and logs one WARNING.
   *
   * @param exchange the exchange
   * @param params the folder and {@code force}
   * @return the file's path
   * @throws IllegalArgumentException for an exchange that is not one of {@code Exchange}'s members
   * @throws in.tradesmartonline.sdk.errors.ResponseParseException when the response is not a zip
   *     with a {@code .txt} file, or was redirected
   */
  public Path downloadInstruments(Exchange exchange, DownloadInstrumentsParams params) {
    Objects.requireNonNull(params, "params");
    return core.scriptMaster().download(exchange, params.destDir(), params.force());
  }

  /**
   * Downloads the script master, as {@link #downloadInstruments(Exchange,
   * DownloadInstrumentsParams)}.
   *
   * @param exchange the exchange code in any case
   * @param params the folder and {@code force}
   * @return the file's path
   */
  public Path downloadInstruments(String exchange, DownloadInstrumentsParams params) {
    Objects.requireNonNull(params, "params");
    return core.scriptMaster().download(exchange, params.destDir(), params.force());
  }

  /**
   * Releases the connections and threads. Every later call throws {@code
   * ConfigurationException("client is closed; create a new client")} and sends nothing; an order
   * call logs {@code not_sent}. An injected HTTP client is not closed. Idempotent.
   */
  @Override
  public void close() {
    core.close();
  }

  /**
   * {@return {@code TradeSmart(client_id=<id>, environment=<environment>)}; never a token or key}
   */
  @Override
  public String toString() {
    return "TradeSmart(client_id="
        + core.clientId()
        + ", environment="
        + core.apiEnvironment().wire()
        + ")";
  }

  /**
   * The options of {@link TradeSmart#TradeSmart(String, Options)} and {@code AsyncTradeSmart}.
   * Immutable; {@link Builder#build()} does not validate (the client does, when it is created).
   */
  public static final class Options {

    private final @Nullable Object accessToken;
    private final @Nullable String appKey;
    private final @Nullable String secretKey;
    private final @Nullable ClientConfig config;
    private final @Nullable HttpClient httpClient;

    private Options(Builder builder) {
      this.accessToken = builder.accessToken;
      this.appKey = builder.appKey;
      this.secretKey = builder.secretKey;
      this.config = builder.config;
      this.httpClient = builder.httpClient;
    }

    /**
     * A new builder.
     *
     * @return the builder
     */
    public static Builder builder() {
      return new Builder();
    }

    @Nullable Object accessToken() {
      return accessToken;
    }

    @Nullable String appKey() {
      return appKey;
    }

    @Nullable String secretKey() {
      return secretKey;
    }

    @Nullable ClientConfig config() {
      return config;
    }

    @Nullable HttpClient httpClient() {
      return httpClient;
    }

    /** {@return the option names that are set; never a value} */
    @Override
    public String toString() {
      return "TradeSmart.Options[accessToken="
          + (accessToken == null ? "unset" : "***")
          + ", appKey="
          + (appKey == null ? "unset" : "***")
          + ", secretKey="
          + (secretKey == null ? "unset" : "***")
          + ", config="
          + (config == null ? "default" : "set")
          + ", httpClient="
          + (httpClient == null ? "own" : "injected")
          + "]";
    }

    /** Builds {@link Options}. */
    public static final class Builder {

      private @Nullable Object accessToken;
      private @Nullable String appKey;
      private @Nullable String secretKey;
      private @Nullable ClientConfig config;
      private @Nullable HttpClient httpClient;

      private Builder() {}

      /**
       * Sets the token as text: stripped when the client is created; a blank one means none.
       *
       * @param token the token, or {@code null} for none (write {@code (String) null}: a bare
       *     {@code null} is ambiguous between the two overloads)
       * @return this builder
       */
      public Builder accessToken(@Nullable String token) {
        this.accessToken = token;
        return this;
      }

      /**
       * Sets the token (its expiry is checked before every authenticated call).
       *
       * @param token the token (to set none, leave it unset or pass {@code (String) null})
       * @return this builder
       */
      public Builder accessToken(AccessToken token) {
        this.accessToken = Objects.requireNonNull(token, "token");
        return this;
      }

      /**
       * Sets the App Key (the API Dashboard's App ID) for {@code loginUrl} and {@code
       * generateSession}.
       *
       * @param value the App Key, or {@code null}
       * @return this builder
       */
      public Builder appKey(@Nullable String value) {
        this.appKey = value;
        return this;
      }

      /**
       * Sets the Secret Key for {@code generateSession}.
       *
       * @param value the Secret Key, or {@code null}
       * @return this builder
       */
      public Builder secretKey(@Nullable String value) {
        this.secretKey = value;
        return this;
      }

      /**
       * Sets the configuration.
       *
       * @param value the configuration, or {@code null} for {@link ClientConfig#defaults()}
       * @return this builder
       */
      public Builder config(@Nullable ClientConfig value) {
        this.config = value;
        return this;
      }

      /**
       * Sets a caller-built HTTP client (proxies, custom TLS): used as it is and never closed by
       * the SDK. It must not follow redirects ({@code Redirect.NEVER}), else the client refuses it.
       *
       * @param value the HTTP client, or {@code null} for the client's own
       * @return this builder
       */
      public Builder httpClient(@Nullable HttpClient value) {
        this.httpClient = value;
        return this;
      }

      /**
       * Builds the options; nothing is validated here.
       *
       * @return the options
       */
      public Options build() {
        return new Options(this);
      }
    }
  }
}
