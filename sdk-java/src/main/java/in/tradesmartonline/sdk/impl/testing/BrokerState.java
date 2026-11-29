package in.tradesmartonline.sdk.impl.testing;

import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.impl.log.Redactor;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.testing.Drill;
import in.tradesmartonline.sdk.testing.OfflineOrder;
import in.tradesmartonline.sdk.testing.OfflineRequest;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * Everything the offline broker knows (sdk-behaviour.md §16): what the test set, what the strategy
 * sent, the order lifecycle, the GTT and OCO lists and the armed drills; no I/O. Not API.
 *
 * <p>Every method that reads or changes the state holds this object's monitor (the REST routes run
 * a whole call under it). Every order or position change queues a wire stream message ({@code om},
 * {@code pm}); {@link #drain()} delivers them to the listeners in order, outside the monitor, and
 * the caller of a change runs it once the monitor is released. Every change is computed and checked
 * first and applied last, so a failure changes nothing.
 */
public final class BrokerState {

  /** The states in which an order can still change. */
  static final List<String> OPEN_STATES = List.of("PENDING", "OPEN", "TRIGGER_PENDING");

  private static final List<String> FILLABLE = List.of("OPEN", "TRIGGER_PENDING");
  private static final List<String> NO_PRICE = List.of("MKT", "SL-MKT");

  /** How a new order is booked. */
  public static final List<String> PLACE_MODES = List.of("open", "pending", "reject");

  /** {@code ExitSNOOrder} applies to cover and bracket orders only (documented). */
  private static final List<String> EXITABLE = List.of("H", "B");

  /** The documented required fields of {@code PlaceGTTOrder} / {@code ModifyGTTOrder}. */
  private static final List<String> GTT_FIELDS =
      List.of(
          "exch",
          "tsym",
          "ai_t",
          "d",
          "validity",
          "remarks",
          "trantype",
          "prctyp",
          "prd",
          "ret",
          "qty",
          "prc");

  private static final List<String> OCO_FIELDS = List.of("exch", "tsym", "ai_t", "validity");
  private static final List<String> OCO_LEGS =
      List.of("place_order_params", "place_order_params_leg2");
  private static final List<String> OCO_LEG_FIELDS =
      List.of("trantype", "prctyp", "prd", "ret", "qty", "prc");
  private static final List<String> OCO_ALERT_TYPES = List.of("LMT_BOS_O", "LMT_SOB_O");
  private static final String NO_TRIGGERS = "oivariable required: one trigger each for x and y";

  /** Why a {@code PlaceGTTOrder} / {@code ModifyGTTOrder} with an OCO alert type is refused. */
  static final String OCO_ON_GTT_PATH = "ai_t must not be an OCO alert type; use PlaceOCOOrder";

  /** What {@code triggerGtt} says for an OCO alert (sdk-behaviour.md §16 "OCO"). */
  static final String OCO_NEVER_TRIGGERED =
      "OCO alerts are never triggered by the offline broker: no fired OCO has been observed, so"
          + " the fired row and order shapes would be invented";

  /** The order fields a triggered GTT places (its order row also gets {@code add_ord_id}). */
  private static final List<String> GTT_ORDER_FIELDS =
      List.of(
          "exch",
          "tsym",
          "trantype",
          "prctyp",
          "prd",
          "ret",
          "qty",
          "prc",
          "trgprc",
          "dscqty",
          "remarks");

  private static final SdkLog LOG = SdkLog.of("tradesmart");

  /**
   * An order's values at one moment; a change makes a new one.
   *
   * @param id the order id
   * @param exchange the exchange code
   * @param symbol the trading symbol
   * @param side {@code B} or {@code S}
   * @param quantity the order quantity
   * @param price the limit price, or {@code null}
   * @param triggerPrice the trigger price, or {@code null}
   * @param orderType the order type code
   * @param product the product code
   * @param status the status
   * @param filledQuantity the quantity filled
   * @param averagePrice the average fill price, or {@code null}
   * @param rejectReason the reject reason, or {@code null}
   * @param payload the request as received, secrets masked
   */
  public record OrderState(
      String id,
      String exchange,
      String symbol,
      String side,
      long quantity,
      @Nullable BigDecimal price,
      @Nullable BigDecimal triggerPrice,
      String orderType,
      String product,
      String status,
      long filledQuantity,
      @Nullable BigDecimal averagePrice,
      @Nullable String rejectReason,
      Map<String, @Nullable Object> payload) {

    OrderState withStatus(String newStatus) {
      return new OrderState(
          id,
          exchange,
          symbol,
          side,
          quantity,
          price,
          triggerPrice,
          orderType,
          product,
          newStatus,
          filledQuantity,
          averagePrice,
          rejectReason,
          payload);
    }

    OrderState rejected(String reason) {
      return new OrderState(
          id,
          exchange,
          symbol,
          side,
          quantity,
          price,
          triggerPrice,
          orderType,
          product,
          "REJECTED",
          filledQuantity,
          averagePrice,
          reason,
          payload);
    }

    OrderState modified(
        long newQuantity,
        @Nullable BigDecimal newPrice,
        @Nullable BigDecimal newTrigger,
        String newType,
        String newStatus) {
      return new OrderState(
          id,
          exchange,
          symbol,
          side,
          newQuantity,
          newPrice,
          newTrigger,
          newType,
          product,
          newStatus,
          filledQuantity,
          averagePrice,
          rejectReason,
          payload);
    }

    OrderState filled(long newFilled, BigDecimal newAverage, String newStatus) {
      return new OrderState(
          id,
          exchange,
          symbol,
          side,
          quantity,
          price,
          triggerPrice,
          orderType,
          product,
          newStatus,
          newFilled,
          newAverage,
          rejectReason,
          payload);
    }
  }

  /** An order of the book as the test reads it: live, it always shows the current values. */
  static final class LiveOrder implements OfflineOrder {

    /** The order's values and its history rows (newest first) at one moment, published together. */
    private record Snapshot(OrderState state, List<Map<String, @Nullable Object>> history) {}

    private volatile Snapshot snapshot;
    private final String placed;

    LiveOrder(OrderState state, String placed) {
      this.snapshot = new Snapshot(state, List.of());
      this.placed = placed;
    }

    OrderState state() {
      return snapshot.state();
    }

    String placed() {
      return placed;
    }

    /** Applies a change and puts its history row first (under the broker's monitor). */
    void apply(OrderState next, Map<String, @Nullable Object> row) {
      List<Map<String, @Nullable Object>> history = snapshot.history();
      List<Map<String, @Nullable Object>> rows = new ArrayList<>(history.size() + 1);
      rows.add(Collections.unmodifiableMap(row));
      rows.addAll(history);
      this.snapshot = new Snapshot(next, Collections.unmodifiableList(rows));
    }

    @Override
    public String id() {
      return state().id();
    }

    @Override
    public String exchange() {
      return state().exchange();
    }

    @Override
    public String symbol() {
      return state().symbol();
    }

    @Override
    public String side() {
      return state().side();
    }

    @Override
    public long quantity() {
      return state().quantity();
    }

    @Override
    public @Nullable BigDecimal price() {
      return state().price();
    }

    @Override
    public @Nullable BigDecimal triggerPrice() {
      return state().triggerPrice();
    }

    @Override
    public String orderType() {
      return state().orderType();
    }

    @Override
    public String product() {
      return state().product();
    }

    @Override
    public String status() {
      return state().status();
    }

    @Override
    public long filledQuantity() {
      return state().filledQuantity();
    }

    @Override
    public @Nullable BigDecimal averagePrice() {
      return state().averagePrice();
    }

    @Override
    public @Nullable String rejectReason() {
      return state().rejectReason();
    }

    @Override
    public Map<String, @Nullable Object> payload() {
      return state().payload();
    }

    @Override
    public List<Map<String, @Nullable Object>> history() {
      return snapshot.history();
    }

    @Override
    public String toString() {
      OrderState s = state();
      return "OfflineOrder(id=" + s.id() + ", status=" + s.status() + ")";
    }
  }

  /**
   * The outcome of a strategy call on the book.
   *
   * @param accepted whether it applied
   * @param text the order or alert id when accepted, else the refusal
   */
  public record Outcome(boolean accepted, String text) {}

  private final String clientId;
  private String defaultPlace = "open";
  private String defaultRejectMessage = "RMS:Rejected by OfflineBroker";
  final List<LiveOrder> orders = new ArrayList<>();
  final List<OfflineRequest> requests = new ArrayList<>();
  final List<Map<String, @Nullable Object>> trades = new ArrayList<>();
  List<Map<String, @Nullable Object>> positions = new ArrayList<>();
  final Map<String, Map<String, @Nullable Object>> instruments = new LinkedHashMap<>();
  final Map<String, Map<String, @Nullable Object>> quotes = new HashMap<>();
  final Map<String, List<Map<String, @Nullable Object>>> candles = new HashMap<>();
  final Map<String, @Nullable Object> funds = new LinkedHashMap<>();
  List<Map<String, @Nullable Object>> holdings = new ArrayList<>();
  final Map<String, @Nullable Object> user = new LinkedHashMap<>();
  final Map<String, @Nullable Object> replies = new HashMap<>();

  /** Pending GTTs and OCOs (wire payloads plus {@code al_id}), in placement order. */
  final List<Map<String, @Nullable Object>> gtts = new ArrayList<>();

  /** Triggered GTTs with the time they fired ({@code norentm}, an {@code OffsetDateTime}). */
  final List<Map<String, @Nullable Object>> triggeredGtts = new ArrayList<>();

  /** Cancelled OCOs: {@code GetTrgOi} lists them with the row {@code stat} {@code CANCELLED}. */
  final List<Map<String, @Nullable Object>> cancelledOcos = new ArrayList<>();

  private final Map<String, Deque<Drill>> drills = new HashMap<>();
  private final List<Consumer<Map<String, @Nullable Object>>> listeners =
      new CopyOnWriteArrayList<>();
  private final Deque<Map<String, @Nullable Object>> outbox = new ArrayDeque<>();
  private final ReentrantLock drainLock = new ReentrantLock();
  private final String day;
  private long orderSeq;
  private long fillSeq;
  private long gttSeq;
  private final Map<String, BigDecimal> filledValue = new HashMap<>();

  /**
   * An empty broker state.
   *
   * @param clientId the account id of the offline broker
   */
  public BrokerState(String clientId) {
    this.clientId = Objects.requireNonNull(clientId, "clientId");
    this.day = Replies.idDay(now());
  }

  /** {@return now, in IST} */
  static OffsetDateTime now() {
    return OffsetDateTime.now(Replies.IST);
  }

  /** {@return the account id} */
  public String clientId() {
    return clientId;
  }

  /** {@return how a new order is booked} */
  public synchronized String defaultPlace() {
    return defaultPlace;
  }

  /**
   * Sets how a new order is booked.
   *
   * @param mode {@code open}, {@code pending} or {@code reject}
   * @throws IllegalArgumentException for another mode
   */
  public synchronized void defaultPlace(String mode) {
    if (!PLACE_MODES.contains(mode)) {
      throw new IllegalArgumentException(
          "defaultPlace must be 'open', 'pending' or 'reject', not '" + mode + "'");
    }
    this.defaultPlace = mode;
  }

  /** {@return the reason given to orders rejected by the {@code reject} mode} */
  public synchronized String defaultRejectMessage() {
    return defaultRejectMessage;
  }

  /**
   * Sets the reason given to orders rejected by the {@code reject} mode.
   *
   * @param message the reason
   */
  public synchronized void defaultRejectMessage(String message) {
    this.defaultRejectMessage = Objects.requireNonNull(message, "message");
  }

  // ------------------------------------------------------------------ values

  /**
   * {@code value} as a decimal ({@code null} when absent or blank text).
   *
   * @throws IllegalArgumentException when it is not a number; the message names the field only
   */
  static @Nullable BigDecimal numberOf(@Nullable Object value, String name) {
    if (value == null || (value instanceof String s && s.strip().isEmpty())) {
      return null;
    }
    BigDecimal number = Replies.toDecimal(value);
    if (number == null) {
      throw new IllegalArgumentException(name + " must be a number");
    }
    return number;
  }

  /** {@code value} as a whole number; whole-number text such as {@code 10.0} is accepted. */
  static long whole(@Nullable Object value, String name) {
    BigDecimal number = numberOf(value, name);
    if (number == null) {
      return 0;
    }
    try {
      return number.stripTrailingZeros().longValueExact();
    } catch (ArithmeticException e) {
      throw new IllegalArgumentException(name + " must be a whole number", e);
    }
  }

  private static @Nullable BigDecimal orderPrice(String orderType, @Nullable Object value) {
    return NO_PRICE.contains(orderType) ? null : numberOf(value, "prc");
  }

  private static String workingStatus(String orderType) {
    return orderType.startsWith("SL") ? "TRIGGER_PENDING" : "OPEN";
  }

  private static boolean blank(@Nullable Object value) {
    return Replies.text(value).strip().isEmpty();
  }

  private static Map<String, @Nullable Object> mask(Map<String, ?> payload) {
    return Redactor.redactMap(payload);
  }

  /** {@return whether a stored alert is an OCO (by its alert type)} */
  static boolean isOco(Map<String, @Nullable Object> alert) {
    return OCO_ALERT_TYPES.contains(Replies.text(alert.get("ai_t")));
  }

  /**
   * {@code fields} with friendly names mapped to wire keys and values as wire text.
   *
   * @throws IllegalArgumentException for an unknown name or a value that must be a number and is
   *     not, so a typo in a test fails at once instead of being served and ignored
   */
  static Map<String, @Nullable Object> checked(
      Map<String, ?> fields,
      Map<String, String> friendly,
      Map<String, Boolean> known,
      String what) {
    Map<String, @Nullable Object> wire = Replies.wire();
    for (Map.Entry<String, ?> e : fields.entrySet()) {
      String name = Objects.requireNonNull(e.getKey(), "a field name");
      String key = friendly.getOrDefault(name, name);
      Boolean numeric = known.get(key);
      if (numeric == null) {
        throw new IllegalArgumentException(
            "unknown "
                + what
                + " field '"
                + name
                + "'; use "
                + String.join(", ", friendly.keySet())
                + " or the API's names");
      }
      if (numeric) {
        numberOf(e.getValue(), name);
      }
      wire.put(key, Replies.wireValue(e.getValue()));
    }
    return wire;
  }

  /** The quote fields of a {@code setQuote} or {@code tick} call. */
  static Map<String, @Nullable Object> quoteFields(Map<String, ?> fields) {
    return checked(fields, Replies.QUOTE_FIELDS, Replies.QUOTE_WIRE, "quote");
  }

  private static String key(String exchange, String token) {
    return exchange + '\u0000' + token;
  }

  // ------------------------------------------------------------------ positions

  private static void recomputePosition(Map<String, @Nullable Object> row) {
    long dayBuy = whole(row.get("daybuyqty"), "daybuyqty");
    long daySell = whole(row.get("daysellqty"), "daysellqty");
    long cfBuy = whole(row.get("cfbuyqty"), "cfbuyqty");
    long cfSell = whole(row.get("cfsellqty"), "cfsellqty");
    BigDecimal dayBuyAmt = amount(row, "daybuyamt");
    BigDecimal daySellAmt = amount(row, "daysellamt");
    BigDecimal cfBuyAmt = amount(row, "cfbuyamt");
    BigDecimal cfSellAmt = amount(row, "cfsellamt");
    long buyQty = cfBuy + dayBuy;
    long sellQty = cfSell + daySell;
    BigDecimal buyAmt = cfBuyAmt.add(dayBuyAmt);
    BigDecimal sellAmt = cfSellAmt.add(daySellAmt);
    BigDecimal buyAvg = average(buyAmt, buyQty);
    BigDecimal sellAvg = average(sellAmt, sellQty);
    long net = buyQty - sellQty;
    BigDecimal netAvg = net > 0 ? buyAvg : net < 0 ? sellAvg : BigDecimal.ZERO;
    row.put("netqty", Long.toString(net));
    row.put("netavgprc", Replies.averageText(netAvg));
    row.put("dayavgprc", Replies.averageText(netAvg));
    row.put("bep", Replies.averageText(netAvg));
    row.put("daybuyavgprc", Replies.averageText(average(dayBuyAmt, dayBuy)));
    row.put("daysellavgprc", Replies.averageText(average(daySellAmt, daySell)));
    row.put("cfbuyavgprc", Replies.averageText(average(cfBuyAmt, cfBuy)));
    row.put("cfsellavgprc", Replies.averageText(average(cfSellAmt, cfSell)));
    row.put("totbuyamt", Replies.priceText(buyAmt));
    row.put("totsellamt", Replies.priceText(sellAmt));
    row.put("totbuyavgprc", Replies.averageText(buyAvg));
    row.put("totsellavgprc", Replies.averageText(sellAvg));
    row.put("rpnl", Replies.priceText(realised(buyAmt, buyQty, sellAmt, sellQty)));
  }

  private static BigDecimal amount(Map<String, @Nullable Object> row, String key) {
    BigDecimal value = numberOf(row.get(key), key);
    return value == null ? BigDecimal.ZERO : value;
  }

  private static BigDecimal average(BigDecimal total, long count) {
    return count > 0 ? total.divide(BigDecimal.valueOf(count), Replies.AVERAGE) : BigDecimal.ZERO;
  }

  /** The realised profit in the reference's decimal context (shown unrounded, as there). */
  private static BigDecimal realised(
      BigDecimal buyAmt, long buyQty, BigDecimal sellAmt, long sellQty) {
    BigDecimal sell =
        sellQty > 0
            ? sellAmt.divide(BigDecimal.valueOf(sellQty), Replies.REFERENCE)
            : BigDecimal.ZERO;
    BigDecimal buy =
        buyQty > 0 ? buyAmt.divide(BigDecimal.valueOf(buyQty), Replies.REFERENCE) : BigDecimal.ZERO;
    return sell.subtract(buy, Replies.REFERENCE)
        .multiply(BigDecimal.valueOf(Math.min(buyQty, sellQty)), Replies.REFERENCE);
  }

  /** The API's product code for a product name ({@code MIS}) or a code ({@code I}). */
  private static String productCode(@Nullable Object value) {
    String given = Replies.text(value);
    List<String> names = new ArrayList<>();
    for (Product product : Product.values()) {
      if (product.wire().equals(given) || product.name().equals(given)) {
        return product.wire();
      }
      names.add(product.name());
    }
    throw new IllegalArgumentException(
        "unknown product '" + given + "'; use " + String.join(", ", names) + " or the API's code");
  }

  private static void normalisePosition(Map<String, @Nullable Object> values) {
    if (values.containsKey("prd")) {
      values.put("prd", productCode(values.get("prd")));
    }
    for (String key : Replies.POSITION_QTY) {
      if (values.containsKey(key)) {
        values.put(key, Long.toString(whole(values.get(key), key)));
      }
    }
    for (String key : Replies.POSITION_AMOUNT) {
      if (values.containsKey(key)) {
        numberOf(values.get(key), key);
      }
    }
  }

  // ------------------------------------------------------------------ set by the test

  /**
   * Adds (or replaces) an instrument row.
   *
   * @param exchange the exchange code
   * @param token the token
   * @param row the row ({@link Replies#instrumentRow})
   */
  public synchronized void addInstrument(
      String exchange, String token, Map<String, @Nullable Object> row) {
    instruments.put(key(exchange, token), row);
  }

  /** The instrument row with this trading symbol, or {@code null} (under the monitor). */
  synchronized @Nullable Map<String, @Nullable Object> findInstrument(
      String exchange, String symbol) {
    for (Map<String, @Nullable Object> row : instruments.values()) {
      if (exchange.equals(row.get("exch")) && symbol.equals(row.get("tsym"))) {
        return row;
      }
    }
    return null;
  }

  /**
   * Sets quote fields (friendly names or wire keys).
   *
   * @param exchange the exchange code
   * @param token the token
   * @param fields the fields
   * @throws IllegalArgumentException for an unknown field or a non-numeric value (nothing changes)
   */
  public void setQuote(String exchange, String token, Map<String, ?> fields) {
    Map<String, @Nullable Object> wire = quoteFields(fields);
    synchronized (this) {
      quotes.computeIfAbsent(key(exchange, token), k -> Replies.wire()).putAll(wire);
    }
  }

  /**
   * Updates the quote and queues the change as a touchline ({@code tf}) and a depth ({@code df})
   * feed (the caller drains).
   *
   * @param exchange the exchange code
   * @param token the token
   * @param fields the changed fields (friendly names or wire keys)
   * @throws IllegalArgumentException for an unknown field or a non-numeric value (nothing changes)
   */
  public void tick(String exchange, String token, Map<String, ?> fields) {
    Map<String, @Nullable Object> wire = quoteFields(fields);
    OffsetDateTime now = now();
    synchronized (this) {
      quotes.computeIfAbsent(key(exchange, token), k -> Replies.wire()).putAll(wire);
      outbox.add(Replies.feed("tf", exchange, token, wire, now));
      outbox.add(Replies.feed("df", exchange, token, wire, now));
    }
  }

  /**
   * The acknowledgement of a touchline ({@code tk}) or depth ({@code dk}) subscription, with the
   * instrument and its current quote.
   *
   * @param kind {@code tk} or {@code dk}
   * @param exchange the exchange code
   * @param token the token
   * @return the message
   */
  synchronized Map<String, @Nullable Object> subscriptionAck(
      String kind, String exchange, String token) {
    Map<String, @Nullable Object> fields = quotes.get(key(exchange, token));
    return Replies.snapshot(
        kind,
        exchange,
        token,
        instruments.get(key(exchange, token)),
        fields == null ? Map.of() : fields,
        now());
  }

  /** The {@code GetQuotes} reply for an instrument, or {@code null} when no quote was set. */
  synchronized @Nullable Map<String, @Nullable Object> quote(String exchange, String token) {
    Map<String, @Nullable Object> fields = quotes.get(key(exchange, token));
    if (fields == null) {
      return null;
    }
    return Replies.quote(exchange, token, instruments.get(key(exchange, token)), fields, now());
  }

  /** The instrument row of {@code exchange|token}, or {@code null}. */
  synchronized @Nullable Map<String, @Nullable Object> instrument(String exchange, String token) {
    return instruments.get(key(exchange, token));
  }

  /**
   * Sets the candles of an instrument.
   *
   * @param exchange the exchange code
   * @param token the token
   * @param given the candles (friendly names or wire keys, and {@code time})
   * @throws IllegalArgumentException for an unknown field, a non-numeric value or an unsupported
   *     time (nothing changes)
   */
  public void setCandles(String exchange, String token, List<? extends Map<String, ?>> given) {
    List<Map<String, @Nullable Object>> rows = new ArrayList<>();
    for (Map<String, ?> candle : given) {
      Map<String, @Nullable Object> row = Replies.wire();
      Map<String, Object> rest = new LinkedHashMap<>();
      for (Map.Entry<String, ?> e : candle.entrySet()) {
        Object value = e.getValue();
        if ("time".equals(e.getKey())) {
          if (value != null && !(value instanceof String) && !Replies.isTime(value)) {
            throw new IllegalArgumentException(
                "candle time must be an Instant, OffsetDateTime, ZonedDateTime, LocalDate or"
                    + " text, not a "
                    + value.getClass().getSimpleName());
          }
          row.put("time", value);
        } else {
          rest.put(e.getKey(), value);
          row.put(e.getKey(), Replies.wireValue(value));
        }
      }
      checked(rest, Replies.CANDLE_FIELDS, Replies.CANDLE_WIRE, "candle");
      rows.add(row);
    }
    synchronized (this) {
      candles.put(key(exchange, token), rows);
    }
  }

  /** The candles of an instrument (copies), oldest as set. */
  synchronized List<Map<String, @Nullable Object>> candles(String exchange, String token) {
    List<Map<String, @Nullable Object>> out = new ArrayList<>();
    for (Map<String, @Nullable Object> row :
        candles.getOrDefault(key(exchange, token), List.of())) {
      out.add(new LinkedHashMap<>(row));
    }
    return out;
  }

  /**
   * Sets {@code Limits} fields (wire keys).
   *
   * @param wire the fields
   */
  public synchronized void setFunds(Map<String, ?> wire) {
    for (Map.Entry<String, ?> e : wire.entrySet()) {
      funds.put(e.getKey(), Replies.wireValue(e.getValue()));
    }
  }

  /**
   * Sets the {@code Holdings} records (wire keys).
   *
   * @param rows the records
   */
  public void setHoldings(List<? extends Map<String, ?>> rows) {
    List<Map<String, @Nullable Object>> copy = new ArrayList<>();
    for (Map<String, ?> row : rows) {
      Map<String, @Nullable Object> values = Replies.wire();
      for (Map.Entry<String, ?> e : row.entrySet()) {
        values.put(e.getKey(), Replies.wireValue(e.getValue()));
      }
      copy.add(values);
    }
    synchronized (this) {
      holdings = copy;
    }
  }

  /**
   * Sets the starting positions (wire keys; at least {@code exch}, {@code tsym}, {@code prd}). A
   * row with only {@code netqty} / {@code netavgprc} is carried forward as a buy or a sell.
   *
   * @param rows the positions
   * @throws IllegalArgumentException for an unknown product or a bad number (nothing changes)
   */
  public synchronized void setPositions(List<? extends Map<String, ?>> rows) {
    List<Map<String, @Nullable Object>> result = new ArrayList<>();
    for (Map<String, ?> given : rows) {
      Map<String, @Nullable Object> values = Replies.wire();
      for (Map.Entry<String, ?> e : given.entrySet()) {
        values.put(e.getKey(), Replies.wireValue(e.getValue()));
      }
      normalisePosition(values);
      Map<String, @Nullable Object> row =
          newPosition(
              Replies.text(values.get("exch")),
              Replies.text(values.get("tsym")),
              Replies.text(values.get("prd")));
      row.putAll(values);
      long net = whole(values.get("netqty"), "netqty");
      boolean carried =
          List.of("cfbuyqty", "cfsellqty", "daybuyqty", "daysellqty").stream()
              .anyMatch(values::containsKey);
      if (net != 0 && !carried) {
        String side = net > 0 ? "buy" : "sell";
        BigDecimal price = numberOf(values.get("netavgprc"), "netavgprc");
        BigDecimal avg = price == null ? BigDecimal.ZERO : price;
        row.put("cf" + side + "qty", Long.toString(Math.abs(net)));
        row.put(
            "cf" + side + "amt",
            Replies.priceText(avg.multiply(BigDecimal.valueOf(Math.abs(net)))));
      }
      recomputePosition(row);
      result.add(row);
    }
    positions = result;
  }

  /**
   * Sets {@code UserDetails} fields (wire keys).
   *
   * @param wire the fields
   */
  public synchronized void setUser(Map<String, ?> wire) {
    for (Map.Entry<String, ?> e : wire.entrySet()) {
      user.put(e.getKey(), Replies.wireValue(e.getValue()));
    }
  }

  /**
   * Answers {@code endpoint} with this body from now on.
   *
   * @param endpoint the endpoint
   * @param body a map or a list ({@link Replies#jsonValue})
   */
  public void setReply(String endpoint, Object body) {
    if (!(body instanceof Map<?, ?>) && !(body instanceof List<?>)) {
      throw new IllegalArgumentException("a reply body is a Map or a List");
    }
    Object copy = Replies.jsonValue(body);
    synchronized (this) {
      replies.put(Objects.requireNonNull(endpoint, "endpoint"), copy);
    }
  }

  // ------------------------------------------------------------------ requests and drills

  /** Records a REST call (secrets masked). */
  synchronized void record(String endpoint, Map<String, @Nullable Object> payload) {
    requests.add(new OfflineRequest(endpoint, mask(payload)));
  }

  /** {@return the REST calls received, oldest first} */
  public synchronized List<OfflineRequest> requests() {
    return List.copyOf(requests);
  }

  /** {@return the orders, oldest first} */
  public synchronized List<OfflineOrder> orders() {
    return List.copyOf(orders);
  }

  /**
   * Arms {@code drill} for the next call of {@code endpoint} (drills queue up per endpoint).
   *
   * @param endpoint the endpoint
   * @param drill the drill
   */
  public synchronized void failNext(String endpoint, Drill drill) {
    Objects.requireNonNull(endpoint, "endpoint");
    Objects.requireNonNull(drill, "drill");
    drills.computeIfAbsent(endpoint, k -> new ArrayDeque<>()).add(drill);
  }

  /** {@return the next drill armed for {@code endpoint}, removed, or {@code null}} */
  synchronized @Nullable Drill takeDrill(String endpoint) {
    Deque<Drill> queue = drills.get(endpoint);
    return queue == null ? null : queue.poll();
  }

  // ------------------------------------------------------------------ events

  /**
   * Calls {@code listener} with every stream message ({@code om}, {@code pm}); the stream server's
   * seam.
   *
   * @param listener the listener; one that throws is logged and the others still run
   */
  public void addListener(Consumer<Map<String, @Nullable Object>> listener) {
    listeners.add(Objects.requireNonNull(listener, "listener"));
  }

  /**
   * Delivers the queued messages one by one, in the order the changes were made, outside the
   * monitor and never interleaved between threads. A change a listener makes is queued behind the
   * waiting messages: a nested call returns at once and the running one delivers it.
   */
  public void drain() {
    if (drainLock.isHeldByCurrentThread()) {
      return;
    }
    drainLock.lock();
    try {
      while (true) {
        Map<String, @Nullable Object> event;
        synchronized (this) {
          event = outbox.poll();
        }
        if (event == null) {
          return;
        }
        for (Consumer<Map<String, @Nullable Object>> listener : listeners) {
          try {
            listener.accept(event);
          } catch (RuntimeException e) {
            LOG.debug(
                "OfflineBroker stream listener failed on a '{}' message: {}",
                event.get("t"),
                e.getClass().getSimpleName());
          }
        }
      }
    } finally {
      drainLock.unlock();
    }
  }

  // ------------------------------------------------------------------ orders: strategy side

  /**
   * Books a new order as the place mode says (the caller drains).
   *
   * @param payload the {@code PlaceOrder} payload
   * @return the order
   * @throws IllegalArgumentException for a bad number in the payload (nothing changes)
   */
  synchronized LiveOrder place(Map<String, ?> payload) {
    String orderType = Replies.text(payload.get("prctyp"));
    for (String leg : List.of("blprc", "bpprc", "trailprc")) {
      numberOf(payload.get(leg), leg);
    }
    long quantity = whole(payload.get("qty"), "qty");
    BigDecimal price = orderPrice(orderType, payload.get("prc"));
    BigDecimal trigger = numberOf(payload.get("trgprc"), "trgprc");
    String id = day + String.format(Locale.ROOT, "%08d", orderSeq + 1);
    OrderState order =
        new OrderState(
            id,
            Replies.text(payload.get("exch")),
            Replies.text(payload.get("tsym")),
            Replies.text(payload.get("trantype")),
            quantity,
            price,
            trigger,
            orderType,
            Replies.text(payload.get("prd")),
            "PENDING",
            0,
            null,
            null,
            mask(payload));
    OffsetDateTime now = now();
    String placed = Replies.epoch(now);
    LiveOrder live = new LiveOrder(order, placed);
    List<OrderState> steps = new ArrayList<>(List.of(order));
    List<String> reports = new ArrayList<>(List.of("NewAck"));
    if (defaultPlace.equals("open")) {
      steps.add(order.withStatus(workingStatus(orderType)));
      reports.add("New");
    } else if (defaultPlace.equals("reject")) {
      steps.add(order.rejected(defaultRejectMessage));
      reports.add("Rejected");
    }
    List<Map<String, @Nullable Object>> messages = new ArrayList<>();
    List<Map<String, @Nullable Object>> rows = new ArrayList<>();
    for (int i = 0; i < steps.size(); i++) {
      rows.add(historyRow(steps.get(i), placed, now, reports.get(i)));
      messages.add(Replies.orderUpdate(steps.get(i), clientId, now, reports.get(i), null));
    }
    orderSeq++;
    for (int i = 0; i < steps.size(); i++) {
      live.apply(steps.get(i), rows.get(i));
    }
    orders.add(live);
    outbox.addAll(messages);
    return live;
  }

  /**
   * Applies a {@code ModifyOrder} (the caller drains).
   *
   * @param payload the payload
   * @return the order id, or the refusal
   * @throws IllegalArgumentException for a bad number (nothing changes)
   */
  synchronized Outcome modify(Map<String, ?> payload) {
    String orderId = Replies.text(payload.get("norenordno"));
    LiveOrder live = find(orderId);
    if (live == null) {
      return new Outcome(false, "Order not found to Modify");
    }
    OrderState order = live.state();
    if (!OPEN_STATES.contains(order.status())) {
      return new Outcome(false, "order is not open to modify");
    }
    String orderType = Replies.text(payload.get("prctyp"), order.orderType());
    long quantity = order.quantity();
    if (payload.containsKey("qty")) {
      quantity = whole(payload.get("qty"), "qty");
      if (quantity <= order.filledQuantity()) {
        return new Outcome(
            false, "quantity must be more than the filled quantity " + order.filledQuantity());
      }
    }
    BigDecimal price = order.price();
    if (payload.containsKey("prc") || NO_PRICE.contains(orderType)) {
      price = orderPrice(orderType, payload.get("prc"));
    }
    BigDecimal trigger = order.triggerPrice();
    if (payload.containsKey("trgprc")) {
      trigger = numberOf(payload.get("trgprc"), "trgprc");
    } else if (!orderType.startsWith("SL")) {
      trigger = null;
    }
    String status = order.status();
    if (!orderType.equals(order.orderType()) && !status.equals("PENDING")) {
      status = workingStatus(orderType);
    }
    update(live, "Replaced", order.modified(quantity, price, trigger, orderType, status));
    return new Outcome(true, orderId);
  }

  /** Applies a {@code CancelOrder} (the caller drains). */
  synchronized Outcome cancelRequest(String orderId) {
    LiveOrder live = find(orderId);
    if (live == null) {
      return new Outcome(false, "Order not found to Cancel");
    }
    if (!OPEN_STATES.contains(live.state().status())) {
      return new Outcome(false, "order is not open to cancel");
    }
    update(live, "Canceled", live.state().withStatus("CANCELED"));
    return new Outcome(true, orderId);
  }

  /**
   * Applies an {@code ExitSNOOrder} (the caller drains). Only a cover ({@code H}) or bracket
   * ({@code B}) order can be exited (documented); the broker cancels the whole order (assumed: it
   * models no SNO legs, so the test fills any square-off itself).
   */
  synchronized Outcome exitRequest(String orderId) {
    LiveOrder live = find(orderId);
    if (live == null) {
      return new Outcome(false, "Order not found to Exit");
    }
    if (!EXITABLE.contains(live.state().product())) {
      return new Outcome(false, "order is not a cover or bracket order");
    }
    if (!OPEN_STATES.contains(live.state().status())) {
      return new Outcome(false, "order is not open to exit");
    }
    update(live, "Canceled", live.state().withStatus("CANCELED"));
    return new Outcome(true, orderId);
  }

  // ------------------------------------------------------------------ GTT

  private static Map<String, @Nullable Object> stored(Map<String, ?> payload) {
    Map<String, @Nullable Object> fields = new LinkedHashMap<>(mask(payload));
    fields.remove("uid");
    fields.remove("al_id");
    return fields;
  }

  private static Map<String, @Nullable Object> gttFields(Map<String, ?> payload) {
    List<String> missing = new ArrayList<>();
    for (String key : GTT_FIELDS) {
      if (blank(payload.get(key))) {
        missing.add(key);
      }
    }
    if (!missing.isEmpty()) {
      throw new IllegalArgumentException(String.join(", ", missing) + " required");
    }
    if (OCO_ALERT_TYPES.contains(Replies.text(payload.get("ai_t")))) {
      // Stored as a GTT, it would be listed as an OCO row: refused like any other bad field.
      throw new IllegalArgumentException(OCO_ON_GTT_PATH);
    }
    numberOf(payload.get("d"), "d");
    numberOf(payload.get("prc"), "prc");
    numberOf(payload.get("trgprc"), "trgprc");
    whole(payload.get("qty"), "qty");
    return stored(payload);
  }

  private String nextAlertId() {
    gttSeq++;
    return day + String.format(Locale.ROOT, "%08d", gttSeq);
  }

  private static Map<String, @Nullable Object> withId(
      String alertId, Map<String, @Nullable Object> fields) {
    Map<String, @Nullable Object> alert = Replies.wire();
    alert.put("al_id", alertId);
    alert.putAll(fields);
    return alert;
  }

  /** Stores a {@code PlaceGTTOrder} as a pending GTT; {@return its alert id} */
  synchronized String placeGtt(Map<String, ?> payload) {
    Map<String, @Nullable Object> fields = gttFields(payload);
    String alertId = nextAlertId();
    gtts.add(withId(alertId, fields));
    return alertId;
  }

  /** Applies a {@code ModifyGTTOrder}. */
  synchronized Outcome modifyGtt(Map<String, ?> payload) {
    String alertId = Replies.text(payload.get("al_id"));
    Map<String, @Nullable Object> fields = gttFields(payload);
    Map<String, @Nullable Object> gtt = pendingAlert(alertId);
    if (gtt == null || isOco(gtt)) {
      return new Outcome(false, "GTT not found to Modify");
    }
    if (!Objects.equals(fields.get("ai_t"), gtt.get("ai_t"))) {
      return new Outcome(false, "ai_t cannot be modified"); // documented
    }
    gtts.set(gtts.indexOf(gtt), withId(alertId, fields));
    return new Outcome(true, alertId);
  }

  /** Applies a {@code CancelGTTOrder}. */
  synchronized Outcome cancelGtt(String alertId) {
    Map<String, @Nullable Object> gtt = pendingAlert(alertId);
    if (gtt == null || isOco(gtt)) {
      return new Outcome(false, "GTT not found to Cancel");
    }
    gtts.remove(gtt);
    return new Outcome(true, alertId);
  }

  /**
   * Fires a pending GTT: places its order as {@link #place} does ({@code add_ord_id} = the alert
   * id) and lists the GTT as triggered (the caller drains).
   *
   * @param alertId the alert id
   * @return the new order id
   * @throws IllegalArgumentException when no GTT with that id is pending
   * @throws IllegalStateException for an OCO alert: OCO alerts are never triggered
   */
  public synchronized String triggerGtt(String alertId) {
    Map<String, @Nullable Object> gtt = pendingAlert(alertId);
    if (gtt == null) {
      throw new IllegalArgumentException("no pending GTT with alert id '" + alertId + "'");
    }
    if (isOco(gtt)) {
      throw new IllegalStateException(OCO_NEVER_TRIGGERED);
    }
    Map<String, @Nullable Object> payload = Replies.wire();
    for (String field : GTT_ORDER_FIELDS) {
      if (gtt.containsKey(field)) {
        payload.put(field, gtt.get(field));
      }
    }
    payload.put("uid", clientId);
    payload.put("actid", clientId);
    payload.put("add_ord_id", alertId);
    LiveOrder order = place(payload); // checks first: a failure changes nothing
    gtts.remove(gtt);
    Map<String, @Nullable Object> fired = new LinkedHashMap<>(gtt);
    fired.put("norentm", now());
    triggeredGtts.add(fired);
    return order.id();
  }

  // ------------------------------------------------------------------ OCO (stored with the GTTs)

  /** The OCO's fields; the reference broker's checks and messages, one problem at a time. */
  private static Map<String, @Nullable Object> ocoFields(Map<String, ?> payload) {
    List<String> missing = new ArrayList<>();
    for (String key : OCO_FIELDS) {
      if (blank(payload.get(key))) {
        missing.add(key);
      }
    }
    if (!missing.isEmpty()) {
      throw new IllegalArgumentException(String.join(", ", missing) + " required");
    }
    if (!OCO_ALERT_TYPES.contains(Replies.text(payload.get("ai_t")))) {
      throw new IllegalArgumentException(
          "ai_t must be one of " + String.join(", ", OCO_ALERT_TYPES));
    }
    if (!(payload.get("oivariable") instanceof List<?> triggers) || triggers.size() != 2) {
      throw new IllegalArgumentException(NO_TRIGGERS);
    }
    List<Object> seen = new ArrayList<>();
    for (Object item : triggers) {
      if (!(item instanceof Map<?, ?> slot)) {
        throw new IllegalArgumentException(NO_TRIGGERS);
      }
      Object name = slot.get("var_name");
      BigDecimal number = numberOf(slot.get("d"), "d");
      if ((!"x".equals(name) && !"y".equals(name)) || seen.contains(name) || number == null) {
        throw new IllegalArgumentException(NO_TRIGGERS);
      }
      seen.add(name);
    }
    for (String key : OCO_LEGS) {
      if (!(payload.get(key) instanceof Map<?, ?> leg)) {
        throw new IllegalArgumentException(key + " required");
      }
      List<String> absent = new ArrayList<>();
      for (String field : OCO_LEG_FIELDS) {
        if (blank(leg.get(field))) {
          absent.add(field);
        }
      }
      if (!absent.isEmpty()) {
        throw new IllegalArgumentException(key + ": " + String.join(", ", absent) + " required");
      }
      numberOf(leg.get("prc"), "prc");
      numberOf(leg.get("trgprc"), "trgprc");
      whole(leg.get("qty"), "qty");
    }
    return stored(payload);
  }

  /** Stores a {@code PlaceOCOOrder} as a pending OCO; {@return its alert id} */
  synchronized String placeOco(Map<String, ?> payload) {
    Map<String, @Nullable Object> fields = ocoFields(payload);
    String alertId = nextAlertId();
    Map<String, @Nullable Object> oco = withId(alertId, fields);
    oco.put("norentm", now());
    gtts.add(oco);
    return alertId;
  }

  /** Applies a {@code ModifyOCOOrder}: {@return true when the alert is a pending OCO} */
  synchronized boolean modifyOco(Map<String, ?> payload) {
    String alertId = Replies.text(payload.get("al_id"));
    Map<String, @Nullable Object> fields = ocoFields(payload);
    Map<String, @Nullable Object> oco = pendingAlert(alertId);
    if (oco == null || !isOco(oco)) {
      return false;
    }
    Map<String, @Nullable Object> next = withId(alertId, fields);
    next.put("norentm", oco.get("norentm"));
    gtts.set(gtts.indexOf(oco), next);
    return true;
  }

  /** Applies a {@code CancelOCOOrder}: {@return true when the alert is a pending OCO} */
  synchronized boolean cancelOco(String alertId) {
    Map<String, @Nullable Object> oco = pendingAlert(alertId);
    if (oco == null || !isOco(oco)) {
      return false;
    }
    gtts.remove(oco);
    cancelledOcos.add(oco);
    return true;
  }

  private @Nullable Map<String, @Nullable Object> pendingAlert(String alertId) {
    for (Map<String, @Nullable Object> gtt : gtts) {
      if (alertId.equals(gtt.get("al_id"))) {
        return gtt;
      }
    }
    return null;
  }

  // ------------------------------------------------------------------ orders: test side

  /** PENDING to working (the caller drains). */
  public synchronized void accept(String orderId) {
    LiveOrder live = require(orderId, List.of("PENDING"), "accept");
    update(live, "New", live.state().withStatus(workingStatus(live.state().orderType())));
  }

  /** Rejects an open order (the caller drains). */
  public synchronized void reject(String orderId, String message) {
    LiveOrder live = require(orderId, OPEN_STATES, "reject");
    update(live, "Rejected", live.state().rejected(Objects.requireNonNull(message, "message")));
  }

  /** Cancels an open order, as the exchange would (the caller drains). */
  public synchronized void cancel(String orderId) {
    LiveOrder live = require(orderId, OPEN_STATES, "cancel");
    update(live, "Canceled", live.state().withStatus("CANCELED"));
  }

  /** TRIGGER_PENDING to OPEN (the caller drains). */
  public synchronized void trigger(String orderId) {
    LiveOrder live = require(orderId, List.of("TRIGGER_PENDING"), "trigger");
    update(live, "New", live.state().withStatus("OPEN"));
  }

  /**
   * Fills {@code quantity} (all that is open when {@code null}) at {@code price}; partial fills
   * accumulate (the caller drains).
   *
   * @param orderId the order id
   * @param price the fill price
   * @param quantity the quantity, or {@code null}
   */
  public synchronized void fill(String orderId, @Nullable Object price, @Nullable Long quantity) {
    LiveOrder live = require(orderId, FILLABLE, "fill");
    OrderState order = live.state();
    long remaining = order.quantity() - order.filledQuantity();
    long count = quantity == null ? remaining : quantity;
    if (count < 1 || count > remaining) {
      throw new IllegalArgumentException(
          "fill quantity must be 1 to " + remaining + ", got " + count);
    }
    BigDecimal fillPrice = numberOf(price, "price");
    if (fillPrice == null) {
      throw new IllegalArgumentException("fill needs a price");
    }
    long filled = order.filledQuantity() + count;
    BigDecimal value =
        filledValue
            .getOrDefault(order.id(), BigDecimal.ZERO)
            .add(fillPrice.multiply(BigDecimal.valueOf(count)));
    OrderState next =
        order.filled(
            filled,
            value.divide(BigDecimal.valueOf(filled), Replies.AVERAGE),
            filled == order.quantity() ? "COMPLETE" : "OPEN");
    String fillId = Long.toString(fillSeq + 1);
    OffsetDateTime now = now();
    Map<String, @Nullable Object> row = historyRow(next, live.placed(), now, "Fill");
    Map<String, @Nullable Object> om =
        Replies.orderUpdate(
            next, clientId, now, "Fill", new Replies.Fill(fillId, count, fillPrice));
    Map<String, @Nullable Object> trade =
        Replies.tradeRow(
            next,
            clientId,
            findInstrument(order.exchange(), order.symbol()),
            now,
            fillId,
            count,
            fillPrice);
    Map<String, @Nullable Object> existing = position(order);
    Map<String, @Nullable Object> position =
        existing == null
            ? newPosition(order.exchange(), order.symbol(), order.product())
            : new LinkedHashMap<>(existing);
    String side = order.side().equals("B") ? "buy" : "sell";
    String qtyKey = "day" + side + "qty";
    String amountKey = "day" + side + "amt";
    position.put(qtyKey, Long.toString(whole(position.get(qtyKey), qtyKey) + count));
    position.put(
        amountKey,
        Replies.priceText(
            amount(position, amountKey).add(fillPrice.multiply(BigDecimal.valueOf(count)))));
    recomputePosition(position);
    Map<String, @Nullable Object> pm = Replies.positionUpdate(position);
    // Everything is computed: apply it.
    fillSeq++;
    filledValue.put(order.id(), value);
    live.apply(next, row);
    trades.add(trade);
    if (existing == null) {
      positions.add(position);
    } else {
      positions.set(positions.indexOf(existing), position);
    }
    outbox.add(om);
    outbox.add(pm);
  }

  // ------------------------------------------------------------------ helpers

  private @Nullable LiveOrder find(String orderId) {
    for (LiveOrder order : orders) {
      if (order.id().equals(orderId)) {
        return order;
      }
    }
    return null;
  }

  private LiveOrder require(String orderId, List<String> states, String action) {
    LiveOrder live = find(orderId);
    if (live == null) {
      throw new IllegalArgumentException("no order with id '" + orderId + "'");
    }
    String status = live.state().status();
    if (!states.contains(status)) {
      throw new IllegalStateException(
          "cannot "
              + action
              + " order "
              + orderId
              + ": it is "
              + status
              + ", not "
              + String.join(" or ", states));
    }
    return live;
  }

  private Map<String, @Nullable Object> historyRow(
      OrderState order, String placed, OffsetDateTime when, String report) {
    return Replies.historyRow(
        order, placed, clientId, findInstrument(order.exchange(), order.symbol()), when, report);
  }

  /** Builds the row and the {@code om} for {@code next} first, then applies them. */
  private void update(LiveOrder live, String report, OrderState next) {
    OffsetDateTime now = now();
    Map<String, @Nullable Object> row = historyRow(next, live.placed(), now, report);
    Map<String, @Nullable Object> message = Replies.orderUpdate(next, clientId, now, report, null);
    live.apply(next, row);
    outbox.add(message);
  }

  private Map<String, @Nullable Object> newPosition(
      String exchange, String symbol, String product) {
    Map<String, @Nullable Object> instrument = findInstrument(exchange, symbol);
    String token = instrument != null && instrument.get("token") instanceof String t ? t : "";
    return Replies.positionRow(clientId, exchange, token, symbol, product, instrument);
  }

  private @Nullable Map<String, @Nullable Object> position(OrderState order) {
    for (Map<String, @Nullable Object> row : positions) {
      if (order.exchange().equals(row.get("exch"))
          && order.symbol().equals(row.get("tsym"))
          && order.product().equals(row.get("prd"))) {
        return row;
      }
    }
    return null;
  }

  @Override
  public String toString() {
    return "BrokerState(clientId=" + clientId + ")";
  }
}
