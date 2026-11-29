package in.tradesmartonline.sdk.impl.testing;

import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.models.FieldSpec;
import in.tradesmartonline.sdk.impl.models.FieldType;
import in.tradesmartonline.sdk.impl.models.ModelSpec;
import in.tradesmartonline.sdk.impl.models.Specs;
import in.tradesmartonline.sdk.impl.types.Decimals;
import in.tradesmartonline.sdk.impl.wire.PriceText;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoField;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The offline broker's reply builders (sdk-behaviour.md §16 "Shapes"): pure functions returning
 * wire records with the documented field names, every key set including the keys of the matching
 * file in {@code specifications/test-fixtures/}. Prices and money are {@code BigDecimal} until they
 * become wire text, never a {@code double}. A wire record is a {@code LinkedHashMap} of text,
 * nested records and lists ({@link #wire()}). Not API.
 */
public final class Replies {

  /** India Standard Time; every time the broker shows is IST. */
  public static final ZoneOffset IST = ZoneOffset.ofHoursMinutes(5, 30);

  /** Product code to its display alias ({@code s_prdt_ali}). */
  public static final Map<String, String> PRODUCT_ALIAS =
      Map.of("C", "CNC", "I", "MIS", "M", "NRML", "H", "CO", "B", "BO", "F", "MTF");

  private static final Map<String, String> SEGMENT =
      Map.of(
          "NSE", "EQT", "BSE", "EQT", "NFO", "DER", "BFO", "DER", "CDS", "FX", "BCD", "FX", "MCX",
          "COM");

  /** The friendly {@code setQuote} names and their wire keys. */
  public static final Map<String, String> QUOTE_FIELDS =
      ordered(
          "lastPrice",
          "lp",
          "open",
          "o",
          "high",
          "h",
          "low",
          "l",
          "close",
          "c",
          "volume",
          "v",
          "oi",
          "oi",
          "changePercent",
          "pc",
          "bid",
          "bp1",
          "ask",
          "sp1",
          "bidQty",
          "bq1",
          "askQty",
          "sq1");

  /** The friendly {@code setCandles} names and their wire keys. */
  public static final Map<String, String> CANDLE_FIELDS =
      ordered(
          "open", "into", "high", "inth", "low", "intl", "close", "intc", "volume", "intv", "oi",
          "intoi", "vwap", "intvwap");

  private static final Set<FieldType.Scalar> NUMERIC =
      EnumSet.of(
          FieldType.Scalar.PRICE,
          FieldType.Scalar.STREAM_PRICE,
          FieldType.Scalar.VOLUME,
          FieldType.Scalar.QUANTITY,
          FieldType.Scalar.EPOCH_TIME);

  /** Quote wire keys a test may set, and whether each takes a number (from the SDK's models). */
  public static final Map<String, Boolean> QUOTE_WIRE = quoteWire();

  /** Candle wire keys a test may set ({@code time} is checked on its own). */
  public static final Map<String, Boolean> CANDLE_WIRE = candleWire();

  private static final List<String> DEPTH = sides("bp", "sp");
  private static final List<String> DEPTH_QTY = sides("bq", "sq", "bo", "so");

  private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");
  private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd-MM-yyyy");
  private static final DateTimeFormatter ID_DAY = DateTimeFormatter.ofPattern("yyMMdd");
  private static final DateTimeFormatter COMPACT = DateTimeFormatter.ofPattern("ddMMyyyyHHmmss");
  private static final String[] MONTHS = {
    "JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC"
  };

  /** Python's default decimal context, in which the reference shows a realised profit. */
  public static final MathContext REFERENCE = new MathContext(28, RoundingMode.HALF_EVEN);

  /** The context of running averages (never shown unrounded). */
  public static final MathContext AVERAGE = MathContext.DECIMAL128;

  private Replies() {}

  // ------------------------------------------------------------------ wire records and values

  /** {@return a new, empty wire record} */
  public static Map<String, @Nullable Object> wire() {
    return new LinkedHashMap<>();
  }

  private static Map<String, String> ordered(String... pairs) {
    Map<String, String> out = new LinkedHashMap<>();
    for (int i = 0; i < pairs.length; i += 2) {
      out.put(pairs[i], pairs[i + 1]);
    }
    return Collections.unmodifiableMap(out);
  }

  private static List<String> sides(String... prefixes) {
    List<String> out = new ArrayList<>();
    for (String prefix : prefixes) {
      for (int n = 1; n <= 5; n++) {
        out.add(prefix + n);
      }
    }
    return List.copyOf(out);
  }

  private static Map<String, Boolean> wireKeys(ModelSpec<?>... specs) {
    Map<String, Boolean> keys = new LinkedHashMap<>();
    for (ModelSpec<?> spec : specs) {
      for (FieldSpec field : spec.fields()) {
        boolean numeric = field.type() instanceof FieldType.Scalar s && NUMERIC.contains(s);
        List<String> names = new ArrayList<>(field.aliases());
        names.add(0, field.wire());
        for (String name : names) {
          keys.merge(name, numeric, Boolean::logicalOr);
        }
      }
    }
    return keys;
  }

  private static Map<String, Boolean> quoteWire() {
    Map<String, Boolean> keys = wireKeys(Specs.QUOTE, Specs.DEPTH_FEED);
    for (String identity : List.of("t", "e", "tk", "ssboe")) {
      keys.remove(identity);
    }
    keys.put("lut", true);
    keys.put("ft", true);
    for (String key : QUOTE_FIELDS.values()) {
      keys.put(key, true);
    }
    return Collections.unmodifiableMap(keys);
  }

  private static Map<String, Boolean> candleWire() {
    Map<String, Boolean> keys = wireKeys(Specs.CANDLE, Specs.DAILY_CANDLE);
    keys.put("ssboe", true);
    keys.remove("time");
    return Collections.unmodifiableMap(keys);
  }

  /**
   * A value as text: a string as is, a number or boolean by its plain text, and {@code fallback}
   * for {@code null} and anything else (a record, a list).
   *
   * @param value the value
   * @param fallback the text for a value that is not a scalar
   * @return the text
   */
  public static String text(@Nullable Object value, String fallback) {
    if (value instanceof String s) {
      return s;
    }
    if (value instanceof BigDecimal d) {
      return d.toPlainString();
    }
    if (value instanceof JsonNumber n) {
      return n.text();
    }
    if (value instanceof Integer
        || value instanceof Long
        || value instanceof Short
        || value instanceof Byte
        || value instanceof BigInteger
        || value instanceof Boolean) {
      return value.toString();
    }
    return fallback;
  }

  /** {@return {@link #text(Object, String)} with an empty fallback} */
  public static String text(@Nullable Object value) {
    return text(value, "");
  }

  /**
   * The value as a finite decimal, or {@code null} when it is not a number (text in the decimal
   * grammar, a JSON number, a {@code BigDecimal}, an integer type or a finite {@code double}).
   *
   * @param value the value
   * @return the number, or {@code null}
   */
  public static @Nullable BigDecimal toDecimal(@Nullable Object value) {
    try {
      if (value instanceof String s) {
        return Decimals.parse(s);
      }
      if (value instanceof JsonNumber n) {
        return Decimals.parse(n.text());
      }
    } catch (NumberFormatException e) {
      return null;
    }
    if (value instanceof BigDecimal d) {
      return d;
    }
    if (value instanceof BigInteger i) {
      return new BigDecimal(i);
    }
    if (value instanceof Integer
        || value instanceof Long
        || value instanceof Short
        || value instanceof Byte) {
      return BigDecimal.valueOf(((Number) value).longValue());
    }
    if (value instanceof Double || value instanceof Float) {
      Object converted = PriceText.fromDouble(((Number) value).doubleValue());
      return converted instanceof BigDecimal d ? d : null;
    }
    return null;
  }

  /**
   * A test-given value as wire text: numbers become plain decimal text, booleans {@code
   * true}/{@code false}; maps and lists are converted the same way at every depth.
   *
   * @param value the value
   * @return the wire value
   */
  public static @Nullable Object wireValue(@Nullable Object value) {
    if (value == null || value instanceof String) {
      return value;
    }
    if (value instanceof Map<?, ?> map) {
      Map<String, @Nullable Object> out = wire();
      for (Map.Entry<?, ?> e : map.entrySet()) {
        out.put(String.valueOf(e.getKey()), wireValue(e.getValue()));
      }
      return out;
    }
    if (value instanceof Collection<?> list) {
      List<@Nullable Object> out = new ArrayList<>();
      for (Object item : list) {
        out.add(wireValue(item));
      }
      return out;
    }
    if (value instanceof Boolean) {
      return value.toString();
    }
    BigDecimal number = toDecimal(value);
    if (number != null) {
      return number.toPlainString();
    }
    return String.valueOf(value); // a NaN stays visible (its field check refuses it)
  }

  /**
   * A test-given reply body as a JSON-writable value: maps, lists, text, booleans, {@code null},
   * whole numbers and decimals (a {@code double} becomes its shortest decimal).
   *
   * @param value the body or a part of it
   * @return the copy
   * @throws IllegalArgumentException for a non-finite {@code double} or another type
   */
  public static @Nullable Object jsonValue(@Nullable Object value) {
    if (value == null || value instanceof String || value instanceof Boolean) {
      return value;
    }
    if (value instanceof Map<?, ?> map) {
      Map<String, @Nullable Object> out = wire();
      for (Map.Entry<?, ?> e : map.entrySet()) {
        if (!(e.getKey() instanceof String key)) {
          throw new IllegalArgumentException("a reply's keys must be strings");
        }
        out.put(key, jsonValue(e.getValue()));
      }
      return out;
    }
    if (value instanceof Collection<?> list) {
      List<@Nullable Object> out = new ArrayList<>();
      for (Object item : list) {
        out.add(jsonValue(item));
      }
      return out;
    }
    if (value instanceof Integer
        || value instanceof Long
        || value instanceof Short
        || value instanceof Byte) {
      return ((Number) value).longValue();
    }
    BigDecimal number = value instanceof Number ? toDecimal(value) : null;
    if (number == null) {
      throw new IllegalArgumentException(
          "a reply holds only maps, lists, text, booleans, null and finite numbers, not a "
              + value.getClass().getSimpleName());
    }
    return number;
  }

  /**
   * A price with at least two decimals ({@code 101.5} becomes {@code 101.50}).
   *
   * @param value the price, or {@code null}
   * @param empty the text for {@code null}
   * @return the text
   */
  public static String priceText(@Nullable BigDecimal value, String empty) {
    if (value == null) {
      return empty;
    }
    BigDecimal stripped = value.stripTrailingZeros();
    if (stripped.scale() > 2) {
      return stripped.toPlainString();
    }
    return stripped.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
  }

  /** {@return {@link #priceText(BigDecimal, String)} with {@code 0.00} for {@code null}} */
  public static String priceText(@Nullable BigDecimal value) {
    return priceText(value, "0.00");
  }

  /**
   * An average price rounded half-up to two decimals, as the API shows averages.
   *
   * @param value the average, or {@code null}
   * @param empty the text for {@code null}
   * @return the text
   */
  public static String averageText(@Nullable BigDecimal value, String empty) {
    return value == null ? empty : value.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  /** {@return {@link #averageText(BigDecimal, String)} with {@code 0.00} for {@code null}} */
  public static String averageText(@Nullable BigDecimal value) {
    return averageText(value, "0.00");
  }

  // ------------------------------------------------------------------ times

  /** {@return the IST day ({@code YYMMDD}) of the synthetic order and alert ids} */
  public static String idDay(OffsetDateTime when) {
    return when.atZoneSameInstant(IST).format(ID_DAY);
  }

  /** {@return {@code HH:MM:SS dd-mm-YYYY} in IST ({@code request_time}, {@code norentm})} */
  public static String requestTime(OffsetDateTime when) {
    OffsetDateTime ist = when.withOffsetSameInstant(IST);
    return ist.format(CLOCK) + " " + ist.format(DAY);
  }

  /** {@return {@code dd-mm-YYYY HH:MM:SS} in IST ({@code fltm}, {@code exch_tm})} */
  public static String fillTime(OffsetDateTime when) {
    OffsetDateTime ist = when.withOffsetSameInstant(IST);
    return ist.format(DAY) + " " + ist.format(CLOCK);
  }

  /** {@return epoch seconds as text} */
  public static String epoch(OffsetDateTime when) {
    return Long.toString(when.toEpochSecond());
  }

  /** A stored alert's time ({@code norentm}); now when it has none. */
  private static OffsetDateTime stamp(@Nullable Object value) {
    return value instanceof OffsetDateTime time ? time : BrokerState.now();
  }

  private static String dmy(LocalDate day) {
    return String.format(
        Locale.ROOT,
        "%02d-%s-%04d",
        day.getDayOfMonth(),
        MONTHS[day.getMonthValue() - 1],
        day.getYear());
  }

  /**
   * Whether {@code value} is a time a candle may carry: an instant-bearing {@code java.time} value
   * (an {@code Instant}, {@code OffsetDateTime} or {@code ZonedDateTime}) or a {@code LocalDate}.
   *
   * @param value the value
   * @return true for a supported time
   */
  public static boolean isTime(@Nullable Object value) {
    return value instanceof LocalDate
        || (value instanceof TemporalAccessor t && t.isSupported(ChronoField.INSTANT_SECONDS));
  }

  private static OffsetDateTime instantOf(Object time) {
    if (time instanceof LocalDate day) {
      return day.atStartOfDay().atOffset(IST);
    }
    return Instant.from((TemporalAccessor) time).atOffset(IST);
  }

  private static LocalDate dayOf(Object time) {
    return time instanceof LocalDate day
        ? day
        : Instant.from((TemporalAccessor) time).atOffset(IST).toLocalDate();
  }

  // ------------------------------------------------------------------ instrument helpers

  private static String str(@Nullable Object value, String fallback) {
    return value instanceof String s ? s : fallback;
  }

  /** Instrument fields every record repeats, with defaults for an instrument never added. */
  private static Map<String, @Nullable Object> base(@Nullable Map<String, @Nullable Object> inst) {
    Map<String, @Nullable Object> i = inst == null ? Map.of() : inst;
    Map<String, @Nullable Object> out = wire();
    out.put("token", str(i.get("token"), ""));
    out.put("pp", str(i.get("pp"), "2"));
    out.put("ls", str(i.get("ls"), "1"));
    out.put("ti", str(i.get("ti"), "0.05"));
    out.put("instname", str(i.get("instname"), ""));
    out.put("symname", str(i.get("symname"), ""));
    out.put("cname", str(i.get("cname"), ""));
    out.put("dname", str(i.get("dname"), ""));
    out.put("mult", "1");
    out.put("prcftr", "1.000000");
    return out;
  }

  /** {@return the display alias of a product code} */
  public static String alias(String product) {
    return PRODUCT_ALIAS.getOrDefault(product, product);
  }

  /** {@return the segment of an exchange code, or empty} */
  public static String segment(String exchange) {
    return SEGMENT.getOrDefault(exchange, "");
  }

  // ------------------------------------------------------------------ instruments

  /**
   * An instrument as a {@code SearchScrip} match (also used for chains and the script master).
   *
   * @param exchange the exchange code
   * @param token the token
   * @param symbol the trading symbol
   * @param lotSize the lot size
   * @param tickSize the tick size
   * @param instrument the instrument type
   * @param expiry the expiry day, or {@code null}
   * @param strike the strike, or {@code null}
   * @param optionType {@code CE} or {@code PE}, or {@code null}
   * @param underlying the underlying symbol, or {@code null} for the symbol's first part
   * @param extra more wire keys
   * @return the row
   * @throws IllegalArgumentException when the tick size or strike is not a number
   */
  public static Map<String, @Nullable Object> instrumentRow(
      String exchange,
      String token,
      String symbol,
      long lotSize,
      Object tickSize,
      String instrument,
      @Nullable LocalDate expiry,
      @Nullable Object strike,
      @Nullable String optionType,
      @Nullable String underlying,
      Map<String, ?> extra) {
    BigDecimal tick = toDecimal(tickSize);
    if (tick == null) {
      throw new IllegalArgumentException("tickSize must be a number");
    }
    Map<String, @Nullable Object> row = wire();
    row.put("exch", exchange);
    row.put("token", token);
    row.put("tsym", symbol);
    row.put("cname", symbol);
    row.put("dname", symbol);
    row.put("instname", instrument);
    row.put("symname", underlying != null ? underlying : symbol.split("-", -1)[0]);
    row.put("seg", segment(exchange));
    row.put("pp", Integer.toString(Math.max(2, Math.max(0, tick.stripTrailingZeros().scale()))));
    row.put("ls", Long.toString(lotSize));
    row.put("ti", tick.stripTrailingZeros().toPlainString());
    if (optionType != null) {
      row.put("optt", optionType);
    } else if (instrument.toUpperCase(Locale.ROOT).startsWith("FUT")) {
      row.put("optt", "XX");
    }
    if (strike != null) {
      BigDecimal value = toDecimal(strike);
      if (value == null) {
        throw new IllegalArgumentException("strike must be a number");
      }
      row.put("strprc", priceText(value));
    }
    if (expiry != null) {
      row.put("exd", dmy(expiry));
    }
    for (Map.Entry<String, ?> e : extra.entrySet()) {
      row.put(e.getKey(), wireValue(e.getValue()));
    }
    return row;
  }

  /** {@return the {@code SearchScrip} reply} */
  public static Map<String, @Nullable Object> searchScrip(
      List<Map<String, @Nullable Object>> rows) {
    Map<String, @Nullable Object> reply = wire();
    reply.put("stat", "Ok");
    reply.put("values", copies(rows));
    return reply;
  }

  private static final List<String> CHAIN_KEYS =
      List.of(
          "exch",
          "token",
          "tsym",
          "optt",
          "pp",
          "ls",
          "ti",
          "strprc",
          "instname",
          "cname",
          "dname");

  /** {@return the {@code GetOptionChain} reply} */
  public static Map<String, @Nullable Object> optionChain(
      List<Map<String, @Nullable Object>> rows) {
    List<Map<String, @Nullable Object>> values = new ArrayList<>();
    for (Map<String, @Nullable Object> instrument : rows) {
      Map<String, @Nullable Object> row = wire();
      for (String key : CHAIN_KEYS) {
        row.put(key, instrument.get(key));
      }
      values.add(row);
    }
    Map<String, @Nullable Object> reply = wire();
    reply.put("stat", "Ok");
    reply.put("values", values);
    return reply;
  }

  /** {@return the {@code GetSecurityInfo} reply (values the test did not set are empty)} */
  public static Map<String, @Nullable Object> securityInfo(
      Map<String, @Nullable Object> instrument, OffsetDateTime when) {
    Map<String, @Nullable Object> reply = wire();
    reply.put("request_time", requestTime(when));
    reply.put("stat", "Ok");
    reply.put("isin", "");
    reply.put("issue_d", "");
    reply.put("listing_d", "");
    reply.put("uc", "");
    reply.put("lc", "");
    reply.put("prcftr_d", "(1 / 1 ) * (1 / 1)");
    reply.put("frzqty", "");
    reply.putAll(base(instrument));
    reply.putAll(instrument);
    return reply;
  }

  private static List<Map<String, @Nullable Object>> copies(
      List<Map<String, @Nullable Object>> rows) {
    List<Map<String, @Nullable Object>> out = new ArrayList<>();
    for (Map<String, @Nullable Object> row : rows) {
      out.add(new LinkedHashMap<>(row));
    }
    return out;
  }

  // ------------------------------------------------------------------ market data

  /**
   * The {@code GetQuotes} reply: the instrument, zero defaults, then the fields the test set.
   *
   * @param exchange the exchange code
   * @param token the token
   * @param instrument the instrument row, or {@code null}
   * @param fields the quote fields the test set (wire keys)
   * @param when now
   * @return the reply
   */
  public static Map<String, @Nullable Object> quote(
      String exchange,
      String token,
      @Nullable Map<String, @Nullable Object> instrument,
      Map<String, @Nullable Object> fields,
      OffsetDateTime when) {
    OffsetDateTime ist = when.withOffsetSameInstant(IST);
    Map<String, @Nullable Object> reply = wire();
    reply.put("request_time", requestTime(when));
    reply.put("stat", "Ok");
    reply.put("exch", exchange);
    reply.put("tsym", instrument == null ? "" : str(instrument.get("tsym"), ""));
    reply.put("seg", segment(exchange));
    reply.put("isin", "");
    reply.put("lut", epoch(when));
    reply.put("uc", "");
    reply.put("lc", "");
    reply.put("ulpp", "");
    reply.put("llpp", "");
    reply.put("wk52_h", "");
    reply.put("wk52_l", "");
    reply.put("toi", "0");
    reply.put("issuecap", "");
    reply.put("cutof_all", "false");
    reply.put("prcftr_d", "(1 / 1 ) * (1 / 1)");
    reply.put("ltq", "0");
    reply.put("ltt", ist.format(CLOCK));
    reply.put("ltd", ist.format(DAY));
    reply.put("tbq", "0");
    reply.put("tsq", "0");
    Map<String, @Nullable Object> shared = base(instrument);
    shared.remove("prcftr");
    shared.remove("dname");
    reply.putAll(shared);
    reply.put("token", token);
    for (String key : List.of("lp", "c", "h", "l", "ap", "o")) {
      reply.put(key, "0.00");
    }
    for (String key : DEPTH) {
      reply.put(key, "0.00");
    }
    for (String key : List.of("v", "oi")) {
      reply.put(key, "0");
    }
    for (String key : DEPTH_QTY) {
      reply.put(key, "0");
    }
    reply.putAll(fields);
    return reply;
  }

  /**
   * One {@code TPSeries} candle from friendly names or wire keys; {@code time} is an instant, a
   * {@code LocalDate} (00:00 IST) or text.
   *
   * @param candle the candle as the test set it
   * @return the row
   */
  public static Map<String, @Nullable Object> candleRow(Map<String, @Nullable Object> candle) {
    Map<String, @Nullable Object> row = wire();
    row.put("stat", "Ok");
    row.put("intvwap", "0.00");
    row.put("intv", "0");
    row.put("intoi", "0");
    for (Map.Entry<String, @Nullable Object> e : candle.entrySet()) {
      if (!e.getKey().equals("time")) {
        row.put(CANDLE_FIELDS.getOrDefault(e.getKey(), e.getKey()), wireValue(e.getValue()));
      }
    }
    Object stamp = candle.get("time");
    if (stamp != null && isTime(stamp)) {
      OffsetDateTime instant = instantOf(stamp);
      row.put("time", fillTime(instant));
      row.put("ssboe", epoch(instant));
    } else {
      row.put("time", stamp instanceof String s ? s : "");
      row.putIfAbsent("ssboe", "0");
    }
    row.putIfAbsent("v", row.get("intv"));
    row.putIfAbsent("oi", row.get("intoi"));
    return row;
  }

  /**
   * One {@code EODChartData} candle before encoding ({@code ssboe} is 00:00 UTC of the day).
   *
   * @param candle the candle as the test set it
   * @return the record
   */
  public static Map<String, @Nullable Object> eodRecord(Map<String, @Nullable Object> candle) {
    Map<String, @Nullable Object> row = wire();
    for (Map.Entry<String, @Nullable Object> e : candle.entrySet()) {
      if (!e.getKey().equals("time")) {
        row.put(CANDLE_FIELDS.getOrDefault(e.getKey(), e.getKey()), wireValue(e.getValue()));
      }
    }
    Object stamp = candle.get("time");
    if (stamp != null && isTime(stamp)) {
      LocalDate day = dayOf(stamp);
      row.put("time", dmy(day));
      row.put("ssboe", Long.toString(day.atStartOfDay().toEpochSecond(ZoneOffset.UTC)));
    } else {
      row.put("time", stamp instanceof String s ? s : "");
      row.putIfAbsent("ssboe", "0");
    }
    return row;
  }

  // ------------------------------------------------------------------ stream

  /**
   * The stream connect acknowledgement: {@code s="OK"} (as observed live) or {@code Not_Ok}.
   *
   * @param uid the user id of the connect frame
   * @param ok whether the login is accepted
   * @return the {@code ak} message
   */
  public static Map<String, @Nullable Object> connectAck(String uid, boolean ok) {
    Map<String, @Nullable Object> message = wire();
    message.put("t", "ak");
    message.put("uid", uid);
    message.put("s", ok ? "OK" : "Not_Ok");
    return message;
  }

  /**
   * The stream heartbeat acknowledgement.
   *
   * @param when now
   * @return the {@code hk} message
   */
  public static Map<String, @Nullable Object> heartbeatAck(OffsetDateTime when) {
    Map<String, @Nullable Object> message = wire();
    message.put("t", "hk");
    message.put("ft", epoch(when));
    return message;
  }

  /**
   * A subscription acknowledgement ({@code tk} or {@code dk}) with the current quote: the
   * instrument, zero defaults, then the quote fields the test set or ticked.
   *
   * @param kind {@code tk} or {@code dk}
   * @param exchange the exchange code
   * @param token the token
   * @param instrument the instrument row, or {@code null}
   * @param fields the quote fields (wire keys)
   * @param when now
   * @return the message
   */
  public static Map<String, @Nullable Object> snapshot(
      String kind,
      String exchange,
      String token,
      @Nullable Map<String, @Nullable Object> instrument,
      Map<String, @Nullable Object> fields,
      OffsetDateTime when) {
    Map<String, @Nullable Object> base = base(instrument);
    Map<String, @Nullable Object> message = wire();
    message.put("t", kind);
    message.put("e", exchange);
    message.put("tk", token);
    message.put("ts", instrument == null ? "" : str(instrument.get("tsym"), ""));
    message.put("pp", base.get("pp"));
    message.put("ti", base.get("ti"));
    message.put("ls", base.get("ls"));
    message.put("pc", "0.00");
    message.put("poi", "0");
    message.put("toi", "0");
    message.put("ft", epoch(when));
    for (String key : List.of("lp", "o", "h", "l", "c", "ap", "bp1", "sp1")) {
      message.put(key, "0.00");
    }
    for (String key : List.of("v", "oi", "bq1", "sq1")) {
      message.put(key, "0");
    }
    if (kind.equals("dk")) {
      for (String key : DEPTH) {
        message.putIfAbsent(key, "0.00");
      }
      for (String key : DEPTH_QTY) {
        message.putIfAbsent(key, "0");
      }
      for (String key : List.of("cp", "lc", "uc", "ue", "le", "52h", "52l")) {
        message.put(key, "0.00");
      }
      message.put("ltt", "");
      message.put("ltq", "0");
      message.put("tbq", "0");
      message.put("tsq", "0");
    }
    for (Map.Entry<String, @Nullable Object> e : fields.entrySet()) {
      if (!e.getKey().equals("tsym") && !e.getKey().equals("token")) {
        message.put(e.getKey(), e.getValue());
      }
    }
    message.put("t", kind);
    return message;
  }

  /**
   * A stream feed ({@code tf} or {@code df}): only the changed fields besides {@code t}, {@code e},
   * {@code tk} and {@code ft}.
   *
   * @param kind {@code tf} or {@code df}
   * @param exchange the exchange code
   * @param token the token
   * @param fields the changed quote fields (wire keys)
   * @param when now
   * @return the message
   */
  public static Map<String, @Nullable Object> feed(
      String kind,
      String exchange,
      String token,
      Map<String, @Nullable Object> fields,
      OffsetDateTime when) {
    Map<String, @Nullable Object> message = wire();
    message.put("t", kind);
    message.put("e", exchange);
    message.put("tk", token);
    message.putAll(fields); // quote wire keys only: never t, e or tk
    message.put("ft", epoch(when));
    return message;
  }

  // ------------------------------------------------------------------ account

  private static final List<String> LIMITS_ZERO =
      List.of(
          "cash",
          "payin",
          "payout",
          "brkcollamt",
          "unclearedcash",
          "aux_daycash",
          "aux_brkcollamt",
          "aux_unclearedcash",
          "daycash",
          "turnoverlmt",
          "pendordvallmt",
          "remarks_amt",
          "blk_amt",
          "cac_daycash");

  /** {@return the {@code Limits} reply: zero defaults, then the values the test set} */
  public static Map<String, @Nullable Object> limits(
      Map<String, @Nullable Object> funds, OffsetDateTime when) {
    Map<String, @Nullable Object> reply = wire();
    reply.put("request_time", requestTime(when));
    reply.put("stat", "Ok");
    reply.put("prfname", "OFFLINE");
    for (String key : LIMITS_ZERO) {
      reply.put(key, "0.00");
    }
    reply.put("remarks_text", "");
    reply.putAll(funds);
    return reply;
  }

  private static final List<String> HOLDING_ZERO =
      List.of(
          "holdqty",
          "dpqty",
          "npoadqty",
          "brkcolqty",
          "colqty",
          "benqty",
          "unplgdqty",
          "btstqty",
          "btstcolqty",
          "usedqty");

  /** {@return one {@code Holdings} record: zero defaults, then the test's wire fields} */
  public static Map<String, @Nullable Object> holdingRow(Map<String, @Nullable Object> row) {
    Map<String, @Nullable Object> record = wire();
    record.put("stat", "Ok");
    record.put("exch_tsym", new ArrayList<>());
    for (String key : HOLDING_ZERO) {
      record.put(key, "0");
    }
    record.put("upldprc", "0.00");
    for (Map.Entry<String, @Nullable Object> e : row.entrySet()) {
      record.put(e.getKey(), wireValue(e.getValue()));
    }
    return record;
  }

  /** {@return the {@code UserDetails} reply of the synthetic account, then the test's fields} */
  public static Map<String, @Nullable Object> userDetails(
      String clientId, Map<String, @Nullable Object> user, OffsetDateTime when) {
    List<String> exchanges = List.of("NSE", "NFO", "CDS", "MCX", "BSE", "BFO", "BCD");
    List<Map<String, @Nullable Object>> products = new ArrayList<>();
    for (String prd : List.of("C", "I", "M", "H", "B")) {
      Map<String, @Nullable Object> p = wire();
      p.put("prd", prd);
      p.put("s_prdt_ali", PRODUCT_ALIAS.get(prd));
      p.put("exch", exchanges);
      products.add(p);
    }
    Map<String, @Nullable Object> reply = wire();
    reply.put("request_time", requestTime(when));
    reply.put("uname", "Offline User");
    reply.put("m_num", "");
    reply.put("email", "offline.user@example.invalid");
    reply.put("access_type", List.of("API"));
    reply.put("exarr", exchanges);
    reply.put("prarr", products);
    reply.put("orarr", List.of("MKT", "LMT", "SL-LMT", "SL-MKT"));
    reply.put("brkname", "OFFLINE");
    reply.put("uid", clientId);
    reply.put("brnchid", "HO");
    reply.put("actid", clientId);
    reply.put("uprev", "INVESTOR");
    reply.put("stat", "Ok");
    reply.putAll(user);
    return reply;
  }

  // ------------------------------------------------------------------ orders

  /** {@return the {@code PlaceOrder} acknowledgement} */
  public static Map<String, @Nullable Object> placeAck(String orderId, OffsetDateTime when) {
    Map<String, @Nullable Object> reply = wire();
    reply.put("request_time", requestTime(when));
    reply.put("stat", "Ok");
    reply.put("norenordno", orderId);
    return reply;
  }

  /** {@return the {@code ModifyOrder} / {@code CancelOrder} acknowledgement (live shape)} */
  public static Map<String, @Nullable Object> orderAck(String orderId, OffsetDateTime when) {
    Map<String, @Nullable Object> reply = wire();
    reply.put("stat", "Ok");
    reply.put("request_time", requestTime(when));
    reply.put("result", orderId);
    return reply;
  }

  /** {@return the {@code ExitSNOOrder} acknowledgement (the documented success example)} */
  public static Map<String, @Nullable Object> exitAck(OffsetDateTime when) {
    Map<String, @Nullable Object> reply = wire();
    reply.put("request_time", requestTime(when));
    reply.put("stat", "Ok");
    reply.put("dmsg", "success");
    return reply;
  }

  /** {@return a {@code Not_Ok} reply} */
  public static Map<String, @Nullable Object> notOk(String message, OffsetDateTime when) {
    Map<String, @Nullable Object> reply = wire();
    reply.put("stat", "Not_Ok");
    reply.put("request_time", requestTime(when));
    reply.put("emsg", message);
    return reply;
  }

  /** {@return the synthetic exchange order number of an order} */
  public static String exchangeOrderId(BrokerState.OrderState order) {
    return "11" + order.id();
  }

  private static String payloadText(BrokerState.OrderState order, String key, String fallback) {
    Object value = order.payload().get(key);
    return value == null ? fallback : text(value);
  }

  private static boolean present(@Nullable Object value) {
    return value != null && !"".equals(value);
  }

  /**
   * One {@code OrderBook} record of the order as it is now; {@code when} is its last change.
   *
   * @param order the order
   * @param placed the {@code ordenttm} of its first row, or {@code null} for this first row
   * @param clientId the account
   * @param instrument the instrument row, or {@code null}
   * @param when the change time
   * @return the row
   */
  public static Map<String, @Nullable Object> orderRow(
      BrokerState.OrderState order,
      @Nullable Object placed,
      String clientId,
      @Nullable Map<String, @Nullable Object> instrument,
      OffsetDateTime when) {
    Map<String, @Nullable Object> payload = order.payload();
    String status = order.status();
    Map<String, @Nullable Object> row = wire();
    row.put("stat", "Ok");
    row.put("norenordno", order.id());
    row.put("kidid", "1");
    row.put("uid", clientId);
    row.put("actid", clientId);
    row.put("exch", order.exchange());
    row.put("tsym", order.symbol());
    row.put("rejby", status.equals("REJECTED") ? "RMS" : "");
    row.put("src_uid", "");
    row.put("qty", Long.toString(order.quantity()));
    row.put("ipaddr", "127.0.0.1");
    row.put("ordenttm", placed != null ? placed : epoch(when));
    row.put("trantype", order.side());
    row.put("prctyp", order.orderType());
    row.put("ret", payloadText(order, "ret", "DAY"));
    String reason = order.rejectReason();
    row.put("rejreason", reason == null ? "" : reason);
    row.put("ordersource", "API");
    row.put("prc", priceText(order.price()));
    row.put("dscqty", payloadText(order, "dscqty", "0"));
    row.put("rprc", "0.00");
    row.put("brnchid", "HO");
    row.put("C", "C");
    row.put("s_prdt_ali", alias(order.product()));
    row.put("prd", order.product());
    row.put("status", status);
    row.put("st_intrn", status);
    row.put("norentm", requestTime(when));
    row.put("remarks", payloadText(order, "remarks", ""));
    row.put("rqty", "0");
    row.put("ui_dev_code", clientId + "_API");
    row.putAll(base(instrument));
    for (String key : List.of("blprc", "bpprc", "trailprc")) {
      Object leg = payload.get(key); // bracket and cover order legs, only when sent
      if (present(leg)) {
        row.put(key, priceText(toDecimal(leg)));
      }
    }
    if (order.triggerPrice() != null) {
      row.put("trgprc", priceText(order.triggerPrice()));
    }
    if (!status.equals("PENDING") && !status.equals("REJECTED")) {
      row.put("exchordid", exchangeOrderId(order));
    }
    if (order.filledQuantity() > 0) {
      row.put("fillshares", Long.toString(order.filledQuantity()));
      row.put("avgprc", averageText(order.averagePrice()));
    }
    Object addOrdId = payload.get("add_ord_id");
    if (present(addOrdId)) {
      row.put("add_ord_id", text(addOrdId)); // placed by a triggered GTT: the alert id
    }
    if (status.equals("CANCELED")) {
      row.put("cancelqty", Long.toString(order.quantity() - order.filledQuantity()));
    }
    return row;
  }

  /** {@return one {@code SingleOrdHist} record: the order row plus the report type} */
  public static Map<String, @Nullable Object> historyRow(
      BrokerState.OrderState order,
      @Nullable Object placed,
      String clientId,
      @Nullable Map<String, @Nullable Object> instrument,
      OffsetDateTime when,
      String report) {
    Map<String, @Nullable Object> row = orderRow(order, placed, clientId, instrument, when);
    row.put("rpt", report);
    row.put("pan", "");
    row.put("introp_exch", segment(order.exchange()));
    return row;
  }

  private static final Set<String> HISTORY_ONLY = Set.of("rpt", "pan", "introp_exch");

  /** {@return the {@code OrderBook} record: the latest history row without history-only keys} */
  public static Map<String, @Nullable Object> orderBookRow(Map<String, @Nullable Object> latest) {
    Map<String, @Nullable Object> row = wire();
    for (Map.Entry<String, @Nullable Object> e : latest.entrySet()) {
      if (!HISTORY_ONLY.contains(e.getKey())) {
        row.put(e.getKey(), e.getValue());
      }
    }
    return row;
  }

  /**
   * One {@code TradeBook} record for one fill.
   *
   * @param order the order after the fill
   * @param clientId the account
   * @param instrument the instrument row, or {@code null}
   * @param when the fill time
   * @param fillId the fill id
   * @param quantity the quantity of this fill
   * @param price the price of this fill
   * @return the row
   */
  public static Map<String, @Nullable Object> tradeRow(
      BrokerState.OrderState order,
      String clientId,
      @Nullable Map<String, @Nullable Object> instrument,
      OffsetDateTime when,
      String fillId,
      long quantity,
      BigDecimal price) {
    Map<String, @Nullable Object> shared = base(instrument);
    Map<String, @Nullable Object> row = wire();
    row.put("stat", "Ok");
    row.put("uid", clientId);
    row.put("actid", clientId);
    row.put("exch", order.exchange());
    row.put("tsym", order.symbol());
    row.put("norenordno", order.id());
    row.put("qty", Long.toString(order.quantity()));
    row.put("prd", order.product());
    row.put("s_prdt_ali", alias(order.product()));
    row.put("trantype", order.side());
    row.put("prctyp", order.orderType());
    row.put("fillshares", Long.toString(order.filledQuantity()));
    row.put("avgprc", averageText(order.averagePrice()));
    row.put("exchordid", exchangeOrderId(order));
    row.put("remarks", payloadText(order, "remarks", ""));
    row.put("ret", payloadText(order, "ret", "DAY"));
    row.put("cstFrm", "C");
    row.put("fltm", fillTime(when));
    row.put("flid", fillId);
    row.put("flqty", Long.toString(quantity));
    row.put("flprc", priceText(price));
    row.put("ordersource", "API");
    row.put("norentm", requestTime(when));
    row.put("exch_tm", fillTime(when));
    row.put("prc", priceText(order.price()));
    for (String key : List.of("token", "pp", "ti", "ls", "mult")) {
      row.put(key, shared.get(key));
    }
    return row;
  }

  /**
   * A fill as the stream message carries it.
   *
   * @param id the fill id
   * @param quantity the quantity
   * @param price the price
   */
  public record Fill(String id, long quantity, BigDecimal price) {}

  /**
   * The stream {@code om} message for a change of the order.
   *
   * @param order the order after the change
   * @param clientId the account
   * @param when the change time
   * @param report the report type ({@code NewAck}, {@code New}, {@code Fill}, ...)
   * @param fill the fill, or {@code null}
   * @return the message
   */
  public static Map<String, @Nullable Object> orderUpdate(
      BrokerState.OrderState order,
      String clientId,
      OffsetDateTime when,
      String report,
      @Nullable Fill fill) {
    String status = order.status();
    String reason = order.rejectReason();
    Map<String, @Nullable Object> m = wire();
    m.put("t", "om");
    m.put("norenordno", order.id());
    m.put("uid", clientId);
    m.put("actid", clientId);
    m.put("exch", order.exchange());
    m.put("tsym", order.symbol());
    m.put("qty", Long.toString(order.quantity()));
    m.put("prc", priceText(order.price()));
    m.put("pcode", order.product());
    m.put("status", status);
    m.put("reporttype", report);
    m.put("trantype", order.side());
    m.put("prctyp", order.orderType());
    m.put("ret", payloadText(order, "ret", "DAY"));
    m.put("fillshares", Long.toString(order.filledQuantity()));
    m.put("avgprc", averageText(order.averagePrice(), ""));
    m.put("fltm", fill == null ? "" : fillTime(when));
    m.put("flid", fill == null ? "" : fill.id());
    m.put("flqty", fill == null ? "" : Long.toString(fill.quantity()));
    m.put("flprc", fill == null ? "" : priceText(fill.price(), ""));
    m.put("rejreason", reason == null ? "" : reason);
    m.put(
        "exchordid",
        status.equals("PENDING") || status.equals("REJECTED") ? "" : exchangeOrderId(order));
    m.put(
        "cancelqty",
        status.equals("CANCELED") ? Long.toString(order.quantity() - order.filledQuantity()) : "0");
    m.put("remarks", payloadText(order, "remarks", ""));
    m.put("dscqty", payloadText(order, "dscqty", "0"));
    m.put("trgprc", priceText(order.triggerPrice()));
    m.put("exch_tm", fillTime(when));
    m.put("amo", "No");
    m.put("tm", epoch(when));
    m.put(
        "ntm",
        BigInteger.valueOf(when.toInstant().toEpochMilli())
            .multiply(BigInteger.valueOf(1_000_000))
            .toString());
    return m;
  }

  // ------------------------------------------------------------------ positions

  /** The position quantity keys. */
  public static final List<String> POSITION_QTY =
      List.of(
          "netqty",
          "daybuyqty",
          "daysellqty",
          "cfbuyqty",
          "cfsellqty",
          "openbuyqty",
          "opensellqty");

  /** The position amount keys. */
  public static final List<String> POSITION_AMOUNT =
      List.of(
          "netavgprc",
          "dayavgprc",
          "daybuyavgprc",
          "daysellavgprc",
          "daybuyamt",
          "daysellamt",
          "cforgavgprc",
          "cfbuyavgprc",
          "cfsellavgprc",
          "cfbuyamt",
          "cfsellamt",
          "totbuyamt",
          "totsellamt",
          "totbuyavgprc",
          "totsellavgprc",
          "lp",
          "rpnl",
          "bep",
          "openbuyamt",
          "opensellamt",
          "openbuyavgprc",
          "opensellavgprc",
          "upldprc",
          "netupldprc");

  /** {@return a flat {@code PositionBook} record (all quantities and amounts zero)} */
  public static Map<String, @Nullable Object> positionRow(
      String clientId,
      String exchange,
      String token,
      String symbol,
      String product,
      @Nullable Map<String, @Nullable Object> instrument) {
    Map<String, @Nullable Object> shared = base(instrument);
    Map<String, @Nullable Object> row = wire();
    row.put("stat", "Ok");
    row.put("exch", exchange);
    row.put("tsym", symbol);
    row.put("token", token.isEmpty() ? shared.get("token") : token);
    row.put("uid", clientId);
    row.put("actid", clientId);
    row.put("prd", product);
    row.put("s_prdt_ali", alias(product));
    for (String key : POSITION_QTY) {
      row.put(key, "0");
    }
    for (String key : POSITION_AMOUNT) {
      row.put(key, "0.00");
    }
    for (String key : List.of("mult", "pp", "prcftr", "ti", "ls", "instname", "dname", "cname")) {
      row.put(key, shared.get(key));
    }
    return row;
  }

  private static final List<String> POSITION_UPDATE_KEYS =
      List.of(
          "exch",
          "token",
          "tsym",
          "uid",
          "actid",
          "prd",
          "daybuyqty",
          "daysellqty",
          "daybuyamt",
          "daysellamt",
          "cfbuyqty",
          "cfsellqty",
          "cfbuyamt",
          "cfsellamt",
          "openbuyqty",
          "opensellqty",
          "openbuyamt",
          "opensellamt",
          "rpnl",
          "netqty",
          "totbuyamt",
          "totsellamt",
          "totbuyavgprc",
          "totsellavgprc");

  /** {@return the stream {@code pm} message for a position record} */
  public static Map<String, @Nullable Object> positionUpdate(Map<String, @Nullable Object> row) {
    Map<String, @Nullable Object> m = wire();
    m.put("t", "pm");
    for (String key : POSITION_UPDATE_KEYS) {
      m.put(key, row.get(key));
    }
    m.put("buyavgprc", row.get("totbuyavgprc"));
    m.put("sellavgprc", row.get("totsellavgprc"));
    Map<String, @Nullable Object> child = wire();
    child.put("exch", row.get("exch"));
    child.put("tsym", row.get("tsym"));
    child.put("netqty", row.get("netqty"));
    m.put("child_orders", List.of(child));
    return m;
  }

  // ------------------------------------------------------------------ GTT and OCO

  /** {@return the alert families {@code GetEnabledGTTs} answers (the documented example)} */
  public static List<String> gttAlertFamilies() {
    return List.of("ATP", "LTP");
  }

  /** {@return a GTT or OCO write acknowledgement: {@code request_time}, the word, {@code al_id}} */
  public static Map<String, @Nullable Object> gttAck(
      String word, String alertId, OffsetDateTime when) {
    Map<String, @Nullable Object> reply = wire();
    reply.put("request_time", requestTime(when));
    reply.put("stat", word);
    reply.put("al_id", alertId);
    return reply;
  }

  private static BigDecimal decimalOf(@Nullable Object value) {
    BigDecimal number = toDecimal(value);
    return number == null ? BigDecimal.ZERO : number;
  }

  private static long whole(@Nullable Object value) {
    return decimalOf(value).setScale(0, RoundingMode.DOWN).longValueExact();
  }

  /** {@return one {@code GetPendingGTTOrder} GTT record (documented keys; {@code qty} a number)} */
  public static Map<String, @Nullable Object> gttRow(
      Map<String, @Nullable Object> gtt,
      String clientId,
      @Nullable Map<String, @Nullable Object> instrument) {
    Map<String, @Nullable Object> shared = base(instrument);
    String product = text(gtt.get("prd"));
    Map<String, @Nullable Object> row = wire();
    row.put("stat", "Ok");
    row.put("ai_t", gtt.get("ai_t"));
    row.put("al_id", gtt.get("al_id"));
    row.put("tsym", gtt.get("tsym"));
    row.put("exch", gtt.get("exch"));
    row.put("token", shared.get("token"));
    row.put("remarks", gtt.get("remarks"));
    row.put("validity", gtt.get("validity"));
    row.put("pp", shared.get("pp"));
    row.put("ls", shared.get("ls"));
    row.put("actid", clientId);
    row.put("trantype", gtt.get("trantype"));
    row.put("prctyp", gtt.get("prctyp"));
    row.put("qty", whole(gtt.get("qty")));
    row.put("prc", priceText(decimalOf(gtt.get("prc"))));
    row.put("prd", product);
    row.put("s_prdt_ali", alias(product));
    row.put("ret", gtt.get("ret"));
    row.put("ordersource", "API");
    row.put("d", priceText(decimalOf(gtt.get("d"))));
    Object trigger = gtt.get("trgprc");
    if (!text(trigger).isBlank()) {
      row.put("trgprc", priceText(decimalOf(trigger)));
    }
    return row;
  }

  /** {@return one {@code GetTrgOi} record: the pending record plus the trigger time and flags} */
  public static Map<String, @Nullable Object> triggeredGttRow(
      Map<String, @Nullable Object> gtt,
      String clientId,
      @Nullable Map<String, @Nullable Object> instrument) {
    Map<String, @Nullable Object> row = gttRow(gtt, clientId, instrument);
    row.put("norentm", requestTime(stamp(gtt.get("norentm"))));
    row.put("sms_flag", "0");
    row.put("email_flag", "0");
    row.put("push_flag", "0");
    return row;
  }

  /** {@return the {@code GetEnabledGTTs} reply (documented; {@code request_time} compact)} */
  public static Map<String, @Nullable Object> enabledGtts(OffsetDateTime when) {
    List<Map<String, @Nullable Object>> types = new ArrayList<>();
    for (String family : gttAlertFamilies()) {
      Map<String, @Nullable Object> type = wire();
      type.put("ai_t", family);
      types.add(type);
    }
    Map<String, @Nullable Object> reply = wire();
    reply.put("stat", "Ok");
    reply.put("request_time", when.withOffsetSameInstant(IST).format(COMPACT));
    reply.put("ai_ts", types);
    return reply;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, @Nullable Object> record(@Nullable Object value) {
    return value instanceof Map<?, ?> ? (Map<String, @Nullable Object>) value : Map.of();
  }

  private static Map<String, @Nullable Object> ocoLegRow(
      Map<String, @Nullable Object> leg, String clientId, boolean aliasProduct) {
    Map<String, @Nullable Object> row = wire();
    row.put("actid", clientId);
    row.put("trantype", leg.get("trantype"));
    row.put("prctyp", leg.get("prctyp"));
    row.put("qty", whole(leg.get("qty")));
    row.put("prc", priceText(decimalOf(leg.get("prc"))));
    row.put("C", "0");
    row.put("prd", leg.get("prd"));
    row.put("ordersource", "API");
    if (!text(leg.get("trgprc")).isBlank()) {
      row.put("trgprc", priceText(decimalOf(leg.get("trgprc"))));
    }
    if (aliasProduct) {
      row.put("s_prdt_ali", alias(text(leg.get("prd"))));
    }
    return row;
  }

  /**
   * One OCO record of {@code GetPendingGTTOrder} (the observed shape): leg 1's order fields copied
   * to the top level, {@code d} the {@code x} trigger, {@code remarks} empty, {@code norentm} and
   * {@code upd_tm} the placing time, legs without {@code tsym} / {@code exch} / {@code ret} ({@code
   * trgprc} only when the leg was sent with one), {@code qty} a number, only leg 1 with {@code
   * s_prdt_ali}, trigger values with two decimals.
   *
   * @param oco the stored alert
   * @param clientId the account
   * @param instrument the instrument row, or {@code null}
   * @return the row
   */
  public static Map<String, @Nullable Object> ocoRow(
      Map<String, @Nullable Object> oco,
      String clientId,
      @Nullable Map<String, @Nullable Object> instrument) {
    Map<String, @Nullable Object> shared = base(instrument);
    Map<String, @Nullable Object> first = record(oco.get("place_order_params"));
    Map<String, @Nullable Object> second = record(oco.get("place_order_params_leg2"));
    List<Map<String, @Nullable Object>> triggers = new ArrayList<>();
    String x = "0.00";
    if (oco.get("oivariable") instanceof List<?> slots) {
      for (Object item : slots) {
        Map<String, @Nullable Object> slot = record(item);
        Map<String, @Nullable Object> trigger = wire();
        trigger.put("var_name", slot.get("var_name"));
        trigger.put("d", priceText(decimalOf(slot.get("d"))));
        if ("x".equals(slot.get("var_name"))) {
          x = (String) trigger.get("d");
        }
        triggers.add(trigger);
      }
    }
    String placed = requestTime(stamp(oco.get("norentm")));
    Map<String, @Nullable Object> row = wire();
    row.put("stat", "Ok");
    row.put("ai_t", oco.get("ai_t"));
    row.put("al_id", oco.get("al_id"));
    row.put("tsym", oco.get("tsym"));
    row.put("exch", oco.get("exch"));
    row.put("token", shared.get("token"));
    row.put("remarks", "");
    row.put("validity", oco.get("validity"));
    row.put("pp", shared.get("pp"));
    row.put("ls", shared.get("ls"));
    row.put("ti", shared.get("ti"));
    row.put("norentm", placed);
    row.put("upd_tm", placed);
    row.put("d", x);
    row.put("trantype", first.get("trantype"));
    row.put("prctyp", first.get("prctyp"));
    row.put("qty", whole(first.get("qty")));
    row.put("prc", priceText(decimalOf(first.get("prc"))));
    row.put("prd", first.get("prd"));
    row.put("ordersource", "API");
    row.put("C", "0");
    row.put("place_order_params", ocoLegRow(first, clientId, true));
    row.put("place_order_params_leg2", ocoLegRow(second, clientId, false));
    row.put("oivariable", triggers);
    return row;
  }

  /** {@return a cancelled OCO as {@code GetTrgOi} lists it: the pending row, {@code CANCELLED}} */
  public static Map<String, @Nullable Object> cancelledOcoRow(
      Map<String, @Nullable Object> oco,
      String clientId,
      @Nullable Map<String, @Nullable Object> instrument) {
    Map<String, @Nullable Object> row = ocoRow(oco, clientId, instrument);
    row.put("stat", "CANCELLED");
    return row;
  }

  /** {@return a {@code GetPendingGTTOrder} record: the OCO shape for an OCO, else the GTT one} */
  public static Map<String, @Nullable Object> pendingGttRow(
      Map<String, @Nullable Object> alert,
      String clientId,
      @Nullable Map<String, @Nullable Object> instrument) {
    return BrokerState.isOco(alert)
        ? ocoRow(alert, clientId, instrument)
        : gttRow(alert, clientId, instrument);
  }
}
