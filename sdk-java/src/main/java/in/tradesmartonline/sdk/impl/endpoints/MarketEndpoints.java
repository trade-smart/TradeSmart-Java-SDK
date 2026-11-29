package in.tradesmartonline.sdk.impl.endpoints;

import in.tradesmartonline.sdk.TimeInput;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.impl.call.CallSpec;
import in.tradesmartonline.sdk.impl.call.Classifier;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.json.JsonParseException;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.models.ModelSupport;
import in.tradesmartonline.sdk.impl.models.Specs;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import in.tradesmartonline.sdk.impl.wire.PriceText;
import in.tradesmartonline.sdk.models.Candle;
import in.tradesmartonline.sdk.models.DailyCandle;
import in.tradesmartonline.sdk.models.OptionContract;
import in.tradesmartonline.sdk.models.Quote;
import in.tradesmartonline.sdk.models.ScripMatch;
import in.tradesmartonline.sdk.models.SecurityInfo;
import in.tradesmartonline.sdk.params.Expect;
import in.tradesmartonline.sdk.params.HistoricalDataParams;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The market data reads {@code SearchScrip}, {@code GetQuotes}, {@code GetSecurityInfo}, {@code
 * GetOptionChain}, {@code TPSeries} and {@code EODChartData} (sdk-behaviour.md §2.3, §4.3; Python
 * {@code endpoints/market.py}). Arguments are checked in Python's order: the exchange alone first,
 * then (option chain, historical data) the remaining fields together in one {@link
 * RequestValidationException}. Not API.
 */
public final class MarketEndpoints {

  private static final String SEARCH_SCRIP = "SearchScrip";
  private static final String GET_QUOTES = "GetQuotes";
  private static final String GET_SECURITY_INFO = "GetSecurityInfo";
  private static final String GET_OPTION_CHAIN = "GetOptionChain";
  private static final String TP_SERIES = "TPSeries";
  private static final String EOD_CHART_DATA = "EODChartData";

  /**
   * The largest {@code count} (strikes per side, wire {@code cnt}) {@code optionChain} and {@code
   * optionChainSnapshot} send (sdk-behaviour.md §2.3); a larger one is refused before any request.
   */
  public static final int MAX_OPTION_CHAIN_COUNT = 50;

  /** The {@code TPSeries} intervals in minutes, compared as text. */
  private static final Set<String> TPS_INTERVALS =
      Set.of("1", "3", "5", "10", "15", "30", "60", "120", "240");

  private MarketEndpoints() {}

  /**
   * {@code searchInstruments(text)}: {@code uid} and the text (wire key stext); rows from {@code
   * values}.
   *
   * @param core the client core
   * @param text the search text
   * @return the call
   * @throws RequestValidationException on the text field (stext) for {@code null}
   */
  public static CallSpec<List<ScripMatch>> searchInstruments(
      ClientCore core, @Nullable String text) {
    return Reads.read(
        SEARCH_SCRIP,
        Reads.payload("uid", core.clientId(), "stext", Reads.text(text, "stext")),
        Expect.OBJECT,
        true,
        Reads.values(core, SEARCH_SCRIP, Specs.SCRIP_MATCH));
  }

  /**
   * {@code quote(exchange, token)}: {@code uid}, {@code exch}, {@code token} (rate group {@code
   * quotes}).
   *
   * @param core the client core
   * @param exchange an {@code Exchange} or its code
   * @param token the instrument token
   * @return the call
   * @throws RequestValidationException on field {@code exch} or {@code token}
   */
  public static CallSpec<Quote> quote(
      ClientCore core, @Nullable Object exchange, @Nullable String token) {
    return Reads.read(
        GET_QUOTES,
        exchangeToken(core, exchange, token),
        Expect.OBJECT,
        false,
        Reads.object(core, GET_QUOTES, Specs.QUOTE));
  }

  /**
   * {@code securityInfo(exchange, token)}: as {@link #quote}.
   *
   * @param core the client core
   * @param exchange an {@code Exchange} or its code
   * @param token the instrument token
   * @return the call
   * @throws RequestValidationException on field {@code exch} or {@code token}
   */
  public static CallSpec<SecurityInfo> securityInfo(
      ClientCore core, @Nullable Object exchange, @Nullable String token) {
    return Reads.read(
        GET_SECURITY_INFO,
        exchangeToken(core, exchange, token),
        Expect.OBJECT,
        false,
        Reads.object(core, GET_SECURITY_INFO, Specs.SECURITY_INFO));
  }

  private static Map<String, String> exchangeToken(
      ClientCore core, @Nullable Object exchange, @Nullable String token) {
    String exch = Reads.exchange(exchange);
    return Reads.payload("uid", core.clientId(), "exch", exch, "token", Reads.text(token, "token"));
  }

  /**
   * {@code optionChain(exchange, tradingsymbol, strikePrice, count)}: {@code uid, exch, tsym,
   * strprc, cnt}; rows from {@code values}.
   *
   * @param core the client core
   * @param exchange an {@code Exchange} or its code
   * @param tradingsymbol the option's trading symbol
   * @param strikePrice a {@code BigDecimal}, decimal text, {@code Long} or {@code Double} ({@link
   *     PriceText}); blank text is no strike
   * @param count strikes per side, 1 to {@link #MAX_OPTION_CHAIN_COUNT}
   * @return the call
   * @throws RequestValidationException on field {@code exch}, or on every failing one of {@code
   *     tsym}, {@code strprc} and {@code cnt}
   */
  public static CallSpec<List<OptionContract>> optionChain(
      ClientCore core,
      @Nullable Object exchange,
      @Nullable String tradingsymbol,
      @Nullable Object strikePrice,
      int count) {
    String exch = Reads.exchange(exchange);
    List<RequestValidationException.FieldError> errors = new ArrayList<>();
    if (tradingsymbol == null) {
      errors.add(error("tsym", "string_type", "must be a string"));
    }
    String strike = null;
    if (strikePrice == null || (strikePrice instanceof String text && Whitespace.isBlank(text))) {
      errors.add(error("strprc", "missing", "Field required")); // Python: blank is not given
    } else {
      try {
        strike = PriceText.of(strikePrice, "strprc");
      } catch (RequestValidationException e) {
        errors.addAll(e.errors());
      }
    }
    if (count < 1) {
      errors.add(error("cnt", "greater_than_equal", "must be at least 1"));
    } else if (count > MAX_OPTION_CHAIN_COUNT) {
      errors.add(error("cnt", "less_than_equal", "must be at most " + MAX_OPTION_CHAIN_COUNT));
    }
    if (!errors.isEmpty() || tradingsymbol == null || strike == null) {
      throw new RequestValidationException(errors);
    }
    return Reads.read(
        GET_OPTION_CHAIN,
        Reads.payload(
            "uid",
            core.clientId(),
            "exch",
            exch,
            "tsym",
            tradingsymbol,
            "strprc",
            strike,
            "cnt",
            Integer.toString(count)),
        Expect.OBJECT,
        true,
        Reads.values(core, GET_OPTION_CHAIN, Specs.OPTION_CONTRACT));
  }

  /**
   * {@code historicalData(exchange, token, params)}: {@code uid, exch, token[, st, et, intrv]},
   * each optional key omitted when not set (rate group {@code tpseries}).
   *
   * @param core the client core
   * @param exchange an {@code Exchange} or its code
   * @param token the instrument token
   * @param params the window and interval
   * @return the call
   * @throws RequestValidationException on field {@code exch}, then {@code time}, then every failing
   *     one of {@code token} and {@code intrv}
   */
  public static CallSpec<List<Candle>> historicalData(
      ClientCore core,
      @Nullable Object exchange,
      @Nullable String token,
      HistoricalDataParams params) {
    String exch = Reads.exchange(exchange);
    TimeInput from = params.from();
    TimeInput to = params.to();
    String st = from == null ? null : Reads.epoch(from);
    String et = to == null ? null : Reads.epoch(to);
    String interval = params.interval();
    List<RequestValidationException.FieldError> errors = new ArrayList<>();
    if (token == null) {
      errors.add(error("token", "string_type", "must be a string"));
    }
    if (interval != null && !TPS_INTERVALS.contains(interval)) {
      errors.add(
          error(
              "intrv",
              "value_error",
              "interval must be one of 1, 3, 5, 10, 15, 30, 60, 120, 240" + " (minutes)"));
    }
    if (!errors.isEmpty() || token == null) {
      throw new RequestValidationException(errors);
    }
    Map<String, String> payload =
        Reads.payload("uid", core.clientId(), "exch", exch, "token", token);
    if (st != null) {
      payload.put("st", st);
    }
    if (et != null) {
      payload.put("et", et);
    }
    if (interval != null) {
      payload.put("intrv", interval);
    }
    return Reads.read(
        TP_SERIES, payload, Expect.LIST, true, Reads.list(core, TP_SERIES, Specs.CANDLE));
  }

  /**
   * {@code dailyHistory(exchange, tradingsymbol, from, to)}: {@code sym} = {@code EXCH:TSYM},
   * {@code from}, {@code to}; documented without {@code uid}.
   *
   * @param core the client core
   * @param exchange an {@code Exchange} or its code
   * @param tradingsymbol the trading symbol
   * @param from the first day
   * @param to the last day
   * @return the call
   * @throws RequestValidationException on field {@code exch}, {@code tsym} or {@code time}
   */
  public static CallSpec<List<DailyCandle>> dailyHistory(
      ClientCore core,
      @Nullable Object exchange,
      @Nullable String tradingsymbol,
      @Nullable TimeInput from,
      @Nullable TimeInput to) {
    String sym = Reads.exchange(exchange) + ":" + Reads.text(tradingsymbol, "tsym");
    return Reads.read(
        EOD_CHART_DATA,
        Reads.payload("sym", sym, "from", Reads.epoch(from), "to", Reads.epoch(to)),
        Expect.LIST,
        true,
        result -> dailyCandles(core, result));
  }

  /**
   * {@code EODChartData} rows: a list of JSON-encoded strings (objects are accepted as they are).
   */
  private static List<DailyCandle> dailyCandles(ClientCore core, Classifier.Classified result) {
    if (result instanceof Classifier.Empty) {
      return List.of();
    }
    Object body = Reads.body(result);
    if (!(body instanceof List<?> items)) {
      throw Reads.parseError(EOD_CHART_DATA, "expected a JSON list", body);
    }
    List<DailyCandle> rows = new ArrayList<>(items.size());
    for (Object item : items) {
      Object decoded = item;
      if (item instanceof String text) {
        try {
          decoded = JsonReader.parse(text);
        } catch (JsonParseException e) {
          throw Reads.parseError(EOD_CHART_DATA, "element is not valid JSON", item);
        }
      }
      if (!(decoded instanceof Map<?, ?>)) {
        throw Reads.parseError(EOD_CHART_DATA, "element is not a JSON object", item);
      }
      rows.add(ModelSupport.parse(Specs.DAILY_CANDLE, decoded, core.parseContext(EOD_CHART_DATA)));
    }
    return Collections.unmodifiableList(rows);
  }

  private static RequestValidationException.FieldError error(
      String field, String type, String message) {
    return new RequestValidationException.FieldError(List.of(field), message, type);
  }
}
