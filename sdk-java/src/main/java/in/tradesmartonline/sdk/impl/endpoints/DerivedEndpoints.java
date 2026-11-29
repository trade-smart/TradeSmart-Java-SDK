package in.tradesmartonline.sdk.impl.endpoints;

import in.tradesmartonline.sdk.TimeInput;
import in.tradesmartonline.sdk.analytics.Analytics;
import in.tradesmartonline.sdk.analytics.BuildupReading;
import in.tradesmartonline.sdk.analytics.ChainRow;
import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;
import in.tradesmartonline.sdk.errors.APIException;
import in.tradesmartonline.sdk.errors.NotFoundException;
import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.greeks.OptionGreeks;
import in.tradesmartonline.sdk.impl.call.CallSpec;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.instruments.RowCache;
import in.tradesmartonline.sdk.impl.instruments.ScriptMaster;
import in.tradesmartonline.sdk.impl.options.ChainRows;
import in.tradesmartonline.sdk.impl.options.GreeksFlow;
import in.tradesmartonline.sdk.impl.types.FieldTypes;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import in.tradesmartonline.sdk.models.Candle;
import in.tradesmartonline.sdk.models.OptionContract;
import in.tradesmartonline.sdk.models.Quote;
import in.tradesmartonline.sdk.params.HistoricalDataParams;
import in.tradesmartonline.sdk.params.OptionGreeksParams;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.jspecify.annotations.Nullable;

/**
 * The derived reads {@code optionGreeks}, {@code optionChainSnapshot} and {@code buildup}
 * (sdk-behaviour.md §10.7, §11.3, §11.4; Python {@code client.py} with {@code
 * _option_contracts.py}). They combine the client's own {@code quote}, {@code optionChain} and
 * {@code historicalData} calls (each one through the call engine: its validation, rate limit and
 * retry rules) with the script master and the {@code greeks} and {@code analytics} functions. Both
 * clients delegate here. Not API.
 */
public final class DerivedEndpoints {

  /** The most quotes an async chain snapshot has in flight at once (§11.4). */
  public static final int MAX_QUOTES_IN_FLIGHT = 10;

  /** The default number of strikes on each side of a chain snapshot. */
  public static final int DEFAULT_COUNT = 25;

  private static final String SINCE_OPEN = "since_open";

  /** 28 significant digits, half-even: the Python SDK's default decimal context. */
  private static final MathContext CONTEXT = new MathContext(28, RoundingMode.HALF_EVEN);

  private DerivedEndpoints() {}

  // ------------------------------------------------------------------ optionGreeks (§10.7)

  /**
   * {@code optionGreeks(exchange, tradingsymbol, params)}: the checks, the script master, at most
   * two {@code GetQuotes} (the future unless its price was given, the option unless its price was
   * given or it has expired), then the Greeks. Blocking; the async client runs it on its own
   * thread.
   *
   * @param core the client core
   * @param exchange an {@code Exchange} or its code
   * @param tradingsymbol the option's trading symbol
   * @param params the options
   * @return the result
   * @throws IllegalArgumentException before any request for a bad rate, yield, price or {@code
   *     expiryTime}, an unknown exchange, or a spot and an underlying price together; after reading
   *     the script master for an unknown or malformed option, or no underlying future
   */
  public static OptionGreeks optionGreeks(
      ClientCore core,
      @Nullable Object exchange,
      @Nullable String tradingsymbol,
      OptionGreeksParams params) {
    Objects.requireNonNull(params, "params");
    GreeksFlow.checkInputs(params);
    String exch = ScriptMaster.exchangeCode(exchange);
    GreeksFlow.checkModel(params);
    RowCache.Index index = core.scriptMaster().index(exch);
    GreeksFlow.Plan plan = GreeksFlow.plan(index, exch, tradingsymbol, params);
    boolean expired = GreeksFlow.hasExpired(plan, params.expiryTime(), core.wallClock().instant());
    Object underlying = params.underlyingPrice();
    if (plan.future() != null) {
      try {
        underlying = quote(core, exch, plan.future().token()).lastPrice();
      } catch (TradeSmartException e) {
        if (!(expired && isContractQuoteFailure(e))) {
          throw e;
        }
        underlying = null;
      }
    }
    Object optionPrice = params.optionPrice();
    if (optionPrice == null && !expired) {
      optionPrice = quote(core, exch, plan.option().token()).lastPrice();
    }
    Object spot = params.spotPrice();
    return GreeksFlow.result(
        plan, optionPrice, spot != null ? spot : underlying, params, core.wallClock().instant());
  }

  private static Quote quote(ClientCore core, String exchange, String token) {
    return core.engine().call(MarketEndpoints.quote(core, exchange, token));
  }

  /**
   * Whether a quote failure concerns one contract only (§11.4): exactly {@link APIException} (a
   * {@code Not_Ok} for that contract, not a subclass), {@link NotFoundException} or {@link
   * ResponseParseException}. Every other error is not specific to one contract.
   *
   * @param error the failure
   * @return {@code true} for a contract-specific failure
   */
  public static boolean isContractQuoteFailure(Throwable error) {
    return error.getClass() == APIException.class
        || error instanceof NotFoundException
        || error instanceof ResponseParseException;
  }

  // ------------------------------------------------------------------ optionChainSnapshot (§11.4)

  /**
   * {@code optionChainSnapshot(exchange, tradingsymbol, strikePrice, count)} on the blocking
   * client: {@code GetOptionChain}, then one {@code GetQuotes} per contract with a token, one after
   * another.
   *
   * @param core the client core
   * @param exchange an {@code Exchange} or its code
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike, as {@code optionChain} takes it
   * @param count strikes on each side
   * @return the snapshot
   * @throws IllegalArgumentException for an unknown exchange
   */
  public static OptionChainSnapshot optionChainSnapshot(
      ClientCore core,
      @Nullable Object exchange,
      @Nullable String tradingsymbol,
      @Nullable Object strikePrice,
      int count) {
    String exch = ScriptMaster.exchangeCode(exchange);
    List<OptionContract> contracts =
        core.engine().call(chainSpec(core, exch, tradingsymbol, strikePrice, count));
    List<@Nullable Quote> quotes = new ArrayList<>(contracts.size());
    for (OptionContract contract : contracts) {
      quotes.add(quoteOrNull(core, exch, contract.token()));
    }
    return snapshot(core, exch, Objects.requireNonNull(tradingsymbol), contracts, quotes);
  }

  /**
   * The async snapshot: {@code GetOptionChain}, then the quotes with at most {@value
   * #MAX_QUOTES_IN_FLIGHT} in flight. The first error that is not contract-specific cancels the
   * quotes still in flight, starts no more, and then fails the future. Cancelling the returned
   * future cancels the chain call or the quotes in flight.
   *
   * @param core the client core (an async one)
   * @param exchange an {@code Exchange} or its code
   * @param tradingsymbol an option's trading symbol
   * @param strikePrice the strike
   * @param count strikes on each side
   * @return the future
   */
  @SuppressWarnings("FutureReturnValueIgnored") // the stages only bridge and clean up
  public static CompletableFuture<OptionChainSnapshot> optionChainSnapshotAsync(
      ClientCore core,
      @Nullable Object exchange,
      @Nullable String tradingsymbol,
      @Nullable Object strikePrice,
      int count) {
    String exch;
    CallSpec<List<OptionContract>> spec;
    try {
      exch = ScriptMaster.exchangeCode(exchange);
      spec = chainSpec(core, exch, tradingsymbol, strikePrice, count);
    } catch (RuntimeException e) {
      return core.failed(e);
    }
    String symbol = Objects.requireNonNull(tradingsymbol);
    SnapshotFanOut fan =
        new SnapshotFanOut(
            token -> core.engine().callAsync(MarketEndpoints.quote(core, exch, token)),
            (contracts, quotes) -> snapshot(core, exch, symbol, contracts, quotes));
    CompletableFuture<List<OptionContract>> chain = core.engine().callAsync(spec);
    // Completed from outside (cancel, orTimeout, complete): stop the chain call and the quotes.
    // After the fan-out's own completion both are no-ops.
    fan.result.whenComplete(
        (value, error) -> {
          chain.cancel(true);
          fan.stop(null);
        });
    chain.whenComplete(
        (contracts, error) -> {
          if (error != null) {
            fan.result.completeExceptionally(unwrap(error));
          } else {
            fan.start(contracts);
          }
        });
    return fan.result;
  }

  private static CallSpec<List<OptionContract>> chainSpec(
      ClientCore core,
      String exchange,
      @Nullable String tradingsymbol,
      @Nullable Object strikePrice,
      int count) {
    return MarketEndpoints.optionChain(core, exchange, tradingsymbol, strikePrice, count);
  }

  private static @Nullable Quote quoteOrNull(
      ClientCore core, String exchange, @Nullable String token) {
    if (token == null || token.isEmpty()) {
      return null;
    }
    try {
      return quote(core, exchange, token);
    } catch (TradeSmartException e) {
      if (isContractQuoteFailure(e)) {
        return null;
      }
      throw e;
    }
  }

  /**
   * The snapshot: a contract without a quote, a strike or an option type of CE/PE goes to {@code
   * missing}, named by its trading symbol, else its token, else {@code "<strike> <type>"} ({@code
   * ?} for an unknown part); rows sorted by strike, then CE before PE.
   */
  private static OptionChainSnapshot snapshot(
      ClientCore core,
      String exchange,
      String tradingsymbol,
      List<OptionContract> contracts,
      List<@Nullable Quote> quotes) {
    List<ChainRow> rows = new ArrayList<>();
    List<String> missing = new ArrayList<>();
    for (int i = 0; i < contracts.size(); i++) {
      OptionContract contract = contracts.get(i);
      Quote quote = quotes.get(i);
      String type = contract.optionType();
      String kind = type == null ? "" : Whitespace.strip(type).toUpperCase(Locale.ROOT);
      BigDecimal strike = contract.strikePrice();
      if (quote == null || strike == null || !(kind.equals("CE") || kind.equals("PE"))) {
        missing.add(
            ChainRows.missingName(contract.tradingsymbol(), contract.token(), strike, kind));
        continue;
      }
      rows.add(
          new ChainRow(
              strike,
              kind,
              orEmpty(contract.tradingsymbol()),
              orEmpty(contract.token()),
              quote.lastPrice(),
              quote.openInterest(),
              quote.volume(),
              quote.close(),
              null,
              null,
              null,
              null));
    }
    rows.sort(ChainRows.ORDER);
    return new OptionChainSnapshot(
        exchange,
        tradingsymbol,
        OffsetDateTime.ofInstant(core.wallClock().instant(), FieldTypes.IST),
        rows,
        missing);
  }

  private static String orEmpty(@Nullable String text) {
    return text == null ? "" : text;
  }

  static Throwable unwrap(Throwable error) {
    Throwable e = error;
    while (e instanceof CompletionException && e.getCause() != null) {
      e = e.getCause();
    }
    return e;
  }

  // ------------------------------------------------------------------ buildup (§11.3)

  /**
   * {@code buildup(exchange, token)}: one {@code GetQuotes}, then one {@code TPSeries} at interval
   * 1 from 00:00 IST today to now; price change {@code lp - c}, OI change the sum of {@code intoi},
   * basis {@code since_open}. Blocking; the async client runs it on its own thread.
   *
   * @param core the client core
   * @param exchange an {@code Exchange} or its code
   * @param token the instrument token
   * @return the reading
   */
  public static BuildupReading buildup(
      ClientCore core, @Nullable Object exchange, @Nullable String token) {
    Quote quote = core.engine().call(MarketEndpoints.quote(core, exchange, token));
    OffsetDateTime now = OffsetDateTime.ofInstant(core.wallClock().instant(), FieldTypes.IST);
    HistoricalDataParams window =
        HistoricalDataParams.builder()
            .from(TimeInput.of(now.truncatedTo(ChronoUnit.DAYS)))
            .to(TimeInput.of(now))
            .interval(1)
            .build();
    List<Candle> candles =
        core.engine().call(MarketEndpoints.historicalData(core, exchange, token, window));
    return reading(quote, candles);
  }

  private static BuildupReading reading(Quote quote, List<Candle> candles) {
    BigDecimal last = quote.lastPrice();
    BigDecimal close = quote.close();
    BigDecimal priceChange = last != null && close != null ? last.subtract(close, CONTEXT) : null;
    BigDecimal oiChange = null;
    for (Candle candle : candles) {
      BigDecimal change = candle.intoi();
      if (change != null) {
        oiChange = (oiChange == null ? BigDecimal.ZERO : oiChange).add(change, CONTEXT);
      }
    }
    return new BuildupReading(
        Analytics.classifyBuildup(priceChange, oiChange), priceChange, oiChange, SINCE_OPEN);
  }
}
