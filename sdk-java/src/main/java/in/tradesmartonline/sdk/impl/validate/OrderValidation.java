package in.tradesmartonline.sdk.impl.validate;

import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.GttAlertType;
import in.tradesmartonline.sdk.enums.GttValidity;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.enums.Validity;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.errors.RequestValidationException.FieldError;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import in.tradesmartonline.sdk.impl.wire.PriceText;
import in.tradesmartonline.sdk.params.ModifyGttParams;
import in.tradesmartonline.sdk.params.ModifyOrderParams;
import in.tradesmartonline.sdk.params.OrderMarginParams;
import in.tradesmartonline.sdk.params.PlaceGttParams;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The client-side validation of the order and GTT calls and their wire payloads (sdk-behaviour.md
 * §2.4, §2.8; Python {@code models/orders.py}, {@code models/gtt.py}). Not API.
 *
 * <p>As Python's request models: every field is checked first, in wire key order, and every failing
 * field is reported in one {@link RequestValidationException} whose entries name the wire keys;
 * only when every field is valid do the cross-field rules run, and the first one that fails is
 * reported alone, with an empty {@code loc} and its message. A required parameter that is not set
 * fails its own field ({@code missing}). Messages never contain a value. Each method returns the
 * payload in wire key order, the optional keys only when given.
 */
public final class OrderValidation {

  /** {@code MKT} and {@code SL-MKT}: no price needed ({@code prc} is sent as {@code 0}). */
  static final Set<String> MARKET_TYPES = Set.of("MKT", "SL-MKT");

  /** {@code SL-LMT} and {@code SL-MKT}: a trigger price is required. */
  static final Set<String> STOP_TYPES = Set.of("SL-LMT", "SL-MKT");

  /** The exchanges a GTT is documented for. */
  static final Set<String> GTT_EXCHANGES = Set.of("NSE", "NFO", "BSE", "BFO", "MCX");

  /** The products a GTT order is documented for: CNC, NRML, CO. */
  static final Set<String> GTT_PRODUCTS = Set.of("C", "M", "H");

  /** The OCO alert types, refused by the GTT calls (§2.9). */
  private static final Set<String> OCO_TYPES =
      Set.of(GttAlertType.OCO_BUY.wire(), GttAlertType.OCO_SELL.wire());

  private static final String API = "API";

  private OrderValidation() {}

  // ------------------------------------------------------------------ orders (§2.4)

  /**
   * The {@code PlaceOrder} payload: {@code uid, actid, exch, tsym, qty, prc, trgprc, dscqty, prd,
   * trantype, prctyp, ret, amo, remarks, ordersource, blprc, bpprc, trailprc, mkt_protection,
   * algo_id}; {@code amo} always ({@code Yes}/{@code No}), {@code ordersource} always {@code API}.
   *
   * @param uid the client id
   * @param p the parameters
   * @param configAlgoId {@code ClientConfig.algoId()}, used when {@code p} sets none
   * @return the payload
   * @throws RequestValidationException when a parameter is invalid
   */
  public static Map<String, String> placeOrder(
      String uid, PlaceOrderParams p, @Nullable String configAlgoId) {
    Checks v = new Checks();
    String exch = v.exchange(p.exchange());
    String tsym = v.text(p.tradingsymbol(), "tsym");
    long qty = v.quantity(p.quantity(), "qty", 1);
    String prctyp = v.orderType(p.orderType());
    Price prc = v.orderPrice(p.price(), prctyp);
    Price trgprc = v.price(p.triggerPrice(), "trgprc");
    Long dscqty = v.optionalQuantity(p.disclosedQuantity(), "dscqty", 0);
    String prd = v.product(p.product());
    String trantype = v.transactionType(p.transactionType());
    String ret = v.validity(p.validity());
    String remarks = p.tag();
    Price blprc = v.price(p.bookLossPrice(), "blprc");
    Price bpprc = v.price(p.bookProfitPrice(), "bpprc");
    Price trailprc = v.price(p.trailPrice(), "trailprc");
    Price mkt = v.price(p.marketProtection(), "mkt_protection");
    String algo = v.algoId(p.algoId() != null ? p.algoId() : configAlgoId);
    v.throwIfInvalid();

    // Every field is valid here: the rules of Python's PlaceOrderRequest, in its order.
    priceRules(prctyp, prc, trgprc);
    if (dscqty != null && dscqty > qty) {
      throw rule("disclosed_quantity cannot exceed quantity");
    }
    if (prd.equals(Product.CO.wire()) && blprc == null) {
      throw rule("book_loss_price is required for cover orders");
    }
    if (prd.equals(Product.BO.wire()) && (blprc == null || bpprc == null)) {
      throw rule("book_loss_price and book_profit_price are required for bracket orders");
    }
    triggerAndLegRules(prctyp, prd, trgprc, blprc, bpprc, trailprc);
    if (prd.equals(Product.MTF.wire()) && exch.equals(Exchange.MCX.wire())) {
      throw rule("MTF is not offered for MCX");
    }

    Map<String, String> out = new LinkedHashMap<>();
    out.put("uid", uid);
    out.put("actid", uid);
    out.put("exch", exch);
    out.put("tsym", tsym);
    out.put("qty", Long.toString(qty));
    out.put("prc", prc.text());
    putPrice(out, "trgprc", trgprc);
    if (dscqty != null) {
      out.put("dscqty", Long.toString(dscqty));
    }
    out.put("prd", prd);
    out.put("trantype", trantype);
    out.put("prctyp", prctyp);
    out.put("ret", ret);
    out.put("amo", p.amo() ? "Yes" : "No");
    if (remarks != null) {
      out.put("remarks", remarks);
    }
    out.put("ordersource", API);
    putPrice(out, "blprc", blprc);
    putPrice(out, "bpprc", bpprc);
    putPrice(out, "trailprc", trailprc);
    putPrice(out, "mkt_protection", mkt);
    if (algo != null) {
      out.put("algo_id", algo);
    }
    return out;
  }

  /**
   * The {@code ModifyOrder} payload: {@code uid, actid, exch, norenordno, tsym, qty, prc, prctyp,
   * prd, trgprc, ret, remarks, ordersource, blprc, bpprc, trailprc, algo_id} (no {@code amo};
   * {@code ret} only when a validity is set).
   *
   * @param uid the client id
   * @param orderId the order id (non-empty)
   * @param p the parameters
   * @param configAlgoId {@code ClientConfig.algoId()}, used when {@code p} sets none
   * @return the payload
   * @throws RequestValidationException when a parameter is invalid
   */
  public static Map<String, String> modifyOrder(
      String uid, @Nullable String orderId, ModifyOrderParams p, @Nullable String configAlgoId) {
    Checks v = new Checks();
    String exch = v.exchange(p.exchange());
    String norenordno = v.nonEmpty(orderId, "norenordno");
    String tsym = v.text(p.tradingsymbol(), "tsym");
    long qty = v.quantity(p.quantity(), "qty", 1);
    String prctyp = v.orderType(p.orderType());
    Price prc = v.orderPrice(p.price(), prctyp);
    String prd = v.product(p.product());
    Price trgprc = v.price(p.triggerPrice(), "trgprc");
    String ret = p.validity() == null ? null : v.validity(p.validity());
    Price blprc = v.price(p.bookLossPrice(), "blprc");
    Price bpprc = v.price(p.bookProfitPrice(), "bpprc");
    Price trailprc = v.price(p.trailPrice(), "trailprc");
    String algo = v.algoId(p.algoId() != null ? p.algoId() : configAlgoId);
    v.throwIfInvalid();

    priceRules(prctyp, prc, trgprc);
    triggerAndLegRules(prctyp, prd, trgprc, blprc, bpprc, trailprc);

    Map<String, String> out = new LinkedHashMap<>();
    out.put("uid", uid);
    out.put("actid", uid);
    out.put("exch", exch);
    out.put("norenordno", norenordno);
    out.put("tsym", tsym);
    out.put("qty", Long.toString(qty));
    out.put("prc", prc.text());
    out.put("prctyp", prctyp);
    out.put("prd", prd);
    putPrice(out, "trgprc", trgprc);
    if (ret != null) {
      out.put("ret", ret);
    }
    if (p.tag() != null) {
      out.put("remarks", p.tag());
    }
    out.put("ordersource", API);
    putPrice(out, "blprc", blprc);
    putPrice(out, "bpprc", bpprc);
    putPrice(out, "trailprc", trailprc);
    if (algo != null) {
      out.put("algo_id", algo);
    }
    return out;
  }

  /**
   * The {@code CancelOrder} payload: {@code uid, norenordno}.
   *
   * @param uid the client id
   * @param orderId the order id (non-empty)
   * @return the payload
   * @throws RequestValidationException on {@code norenordno}
   */
  public static Map<String, String> cancelOrder(String uid, @Nullable String orderId) {
    Checks v = new Checks();
    String norenordno = v.nonEmpty(orderId, "norenordno");
    v.throwIfInvalid();
    Map<String, String> out = new LinkedHashMap<>();
    out.put("uid", uid);
    out.put("norenordno", norenordno);
    return out;
  }

  /**
   * The {@code ExitSNOOrder} payload: {@code uid, norenordno, prd}; the product must be CO ({@code
   * H}) or BO ({@code B}).
   *
   * @param uid the client id
   * @param orderId the order id (non-empty)
   * @param product the product
   * @return the payload
   * @throws RequestValidationException when a parameter is invalid
   */
  public static Map<String, String> exitOrder(
      String uid, @Nullable String orderId, @Nullable Product product) {
    Checks v = new Checks();
    String norenordno = v.nonEmpty(orderId, "norenordno");
    String prd = v.product(product);
    v.throwIfInvalid();
    if (!prd.equals(Product.CO.wire()) && !prd.equals(Product.BO.wire())) {
      throw rule("product must be H (cover) or B (bracket)");
    }
    Map<String, String> out = new LinkedHashMap<>();
    out.put("uid", uid);
    out.put("norenordno", norenordno);
    out.put("prd", prd);
    return out;
  }

  /**
   * The {@code GetOrderMargin} payload: {@code uid, actid, exch, tsym, qty, prc, prd, trantype,
   * prctyp[, trgprc, blprc, norenordno, snonum]}; the price is required (no market default) and
   * every order type is accepted.
   *
   * @param uid the client id
   * @param p the parameters
   * @return the payload
   * @throws RequestValidationException when a parameter is invalid
   */
  public static Map<String, String> orderMargin(String uid, OrderMarginParams p) {
    Checks v = new Checks();
    String exch = v.exchange(p.exchange());
    String tsym = v.text(p.tradingsymbol(), "tsym");
    long qty = v.quantity(p.quantity(), "qty", 1);
    Price prc = v.requiredPrice(p.price(), "prc");
    String prd = v.product(p.product());
    String trantype = v.transactionType(p.transactionType());
    String prctyp = v.orderType(p.orderType());
    Price trgprc = v.price(p.triggerPrice(), "trgprc");
    Price blprc = v.price(p.bookLossPrice(), "blprc");
    v.throwIfInvalid();

    Map<String, String> out = new LinkedHashMap<>();
    out.put("uid", uid);
    out.put("actid", uid);
    out.put("exch", exch);
    out.put("tsym", tsym);
    out.put("qty", Long.toString(qty));
    out.put("prc", prc.text());
    out.put("prd", prd);
    out.put("trantype", trantype);
    out.put("prctyp", prctyp);
    putPrice(out, "trgprc", trgprc);
    putPrice(out, "blprc", blprc);
    if (p.orderId() != null) {
      out.put("norenordno", p.orderId());
    }
    if (p.snoNumber() != null) {
      out.put("snonum", p.snoNumber());
    }
    return out;
  }

  // ------------------------------------------------------------------ GTT (§2.8)

  /**
   * The {@code PlaceGTTOrder} payload: {@code uid, actid, exch, tsym, ai_t, d, validity, remarks,
   * trantype, prctyp, prd, ret, qty, prc[, trgprc][, dscqty]}; no {@code ordersource}, {@code amo}
   * or {@code algo_id}.
   *
   * @param uid the client id
   * @param p the parameters
   * @return the payload
   * @throws RequestValidationException when a parameter is invalid
   */
  public static Map<String, String> placeGtt(String uid, PlaceGttParams p) {
    Map<String, String> out = new LinkedHashMap<>();
    out.put("uid", uid);
    out.put("actid", uid);
    gtt(
        out,
        false,
        null,
        new GttFields(
            p.exchange(),
            p.tradingsymbol(),
            p.alertType(),
            p.triggerValue(),
            p.alertValidity(),
            p.tag(),
            p.transactionType(),
            p.orderType(),
            p.product(),
            p.validity(),
            p.quantity(),
            p.price(),
            p.triggerPrice(),
            p.disclosedQuantity()));
    return out;
  }

  /**
   * The {@code ModifyGTTOrder} payload: the {@code PlaceGTTOrder} keys with {@code al_id} third.
   *
   * @param uid the client id
   * @param alertId the alert id (non-blank)
   * @param p the parameters
   * @return the payload
   * @throws RequestValidationException when a parameter is invalid
   */
  public static Map<String, String> modifyGtt(
      String uid, @Nullable String alertId, ModifyGttParams p) {
    Map<String, String> out = new LinkedHashMap<>();
    out.put("uid", uid);
    out.put("actid", uid);
    gtt(
        out,
        true,
        alertId,
        new GttFields(
            p.exchange(),
            p.tradingsymbol(),
            p.alertType(),
            p.triggerValue(),
            p.alertValidity(),
            p.tag(),
            p.transactionType(),
            p.orderType(),
            p.product(),
            p.validity(),
            p.quantity(),
            p.price(),
            p.triggerPrice(),
            p.disclosedQuantity()));
    return out;
  }

  /**
   * The {@code CancelGTTOrder} payload: {@code uid, al_id} (no {@code actid}, as documented).
   *
   * @param uid the client id
   * @param alertId the alert id (non-blank)
   * @return the payload
   * @throws RequestValidationException on {@code al_id}
   */
  public static Map<String, String> cancelGtt(String uid, @Nullable String alertId) {
    Checks v = new Checks();
    String alId = v.nonBlank(alertId, "al_id");
    v.throwIfInvalid();
    Map<String, String> out = new LinkedHashMap<>();
    out.put("uid", uid);
    out.put("al_id", alId);
    return out;
  }

  /** The order fields of a GTT write, as the caller set them. */
  private record GttFields(
      @Nullable Exchange exchange,
      @Nullable String tradingsymbol,
      @Nullable GttAlertType alertType,
      @Nullable Object triggerValue,
      @Nullable GttValidity alertValidity,
      @Nullable String tag,
      @Nullable TransactionType transactionType,
      @Nullable OrderType orderType,
      @Nullable Product product,
      @Nullable Validity validity,
      @Nullable Long quantity,
      @Nullable Object price,
      @Nullable Object triggerPrice,
      @Nullable Long disclosedQuantity) {}

  /**
   * Checks a GTT write's fields (Python {@code _GttRules}) and appends them after {@code uid,
   * actid}: {@code al_id} first on a modify ({@code modify}), then the order fields.
   */
  private static void gtt(
      Map<String, String> out, boolean modify, @Nullable String alertId, GttFields f) {
    Checks v = new Checks();
    String alId = modify ? v.nonBlank(alertId, "al_id") : null;
    String exch = v.exchange(f.exchange());
    if (v.ok("exch") && !GTT_EXCHANGES.contains(exch)) {
      v.fail("exch", "value_error", "a GTT is offered on NSE, NFO, BSE, BFO and MCX only");
    }
    String tsym = v.text(f.tradingsymbol(), "tsym");
    String aiT = v.alertType(f.alertType());
    Price d = v.signedPrice(f.triggerValue(), "d");
    String validity = v.gttValidity(f.alertValidity());
    String remarks = v.nonBlank(f.tag(), "remarks");
    String trantype = v.transactionType(f.transactionType());
    String prctyp = v.orderType(f.orderType());
    String prd = v.product(f.product());
    if (v.ok("prd") && !GTT_PRODUCTS.contains(prd)) {
      v.fail(
          "prd",
          "value_error",
          "a GTT order's product must be CNC, NRML or CO (not MIS, BO or MTF)");
    }
    String ret = v.validity(f.validity());
    long qty = v.quantity(f.quantity(), "qty", 1);
    Price prc = v.orderPrice(f.price(), prctyp);
    Price trgprc = v.price(f.triggerPrice(), "trgprc");
    Long dscqty = v.optionalQuantity(f.disclosedQuantity(), "dscqty", 0);
    v.throwIfInvalid();

    priceRules(prctyp, prc, trgprc);
    triggerTypeRule(prctyp, trgprc);
    if (dscqty != null && dscqty > qty) {
      throw rule("disclosed_quantity cannot exceed quantity");
    }

    if (alId != null) {
      out.put("al_id", alId);
    }
    out.put("exch", exch);
    out.put("tsym", tsym);
    out.put("ai_t", aiT);
    out.put("d", d.text());
    out.put("validity", validity);
    out.put("remarks", remarks);
    out.put("trantype", trantype);
    out.put("prctyp", prctyp);
    out.put("prd", prd);
    out.put("ret", ret);
    out.put("qty", Long.toString(qty));
    out.put("prc", prc.text());
    putPrice(out, "trgprc", trgprc);
    if (dscqty != null) {
      out.put("dscqty", Long.toString(dscqty));
    }
  }

  // ------------------------------------------------------------------ rules

  /** Price > 0 unless MKT / SL-MKT; SL-LMT / SL-MKT need a trigger price > 0 (Python). */
  private static void priceRules(String orderType, Price price, @Nullable Price triggerPrice) {
    if (!MARKET_TYPES.contains(orderType) && price.value().signum() <= 0) {
      throw rule("price must be greater than 0 for " + orderType + " orders");
    }
    if (STOP_TYPES.contains(orderType)
        && (triggerPrice == null || triggerPrice.value().signum() <= 0)) {
      throw rule("trigger_price is required and must be greater than 0 for " + orderType);
    }
  }

  /** A trigger price only on SL-LMT / SL-MKT (Python {@code _check_trigger_type}). */
  private static void triggerTypeRule(String orderType, @Nullable Price triggerPrice) {
    if (triggerPrice != null && !STOP_TYPES.contains(orderType)) {
      throw rule("trigger_price applies to SL-LMT and SL-MKT orders only");
    }
  }

  /** Python {@code _check_trigger_and_legs}: the trigger type, the CO / BO legs. */
  private static void triggerAndLegRules(
      String orderType,
      String product,
      @Nullable Price triggerPrice,
      @Nullable Price bookLossPrice,
      @Nullable Price bookProfitPrice,
      @Nullable Price trailPrice) {
    triggerTypeRule(orderType, triggerPrice);
    boolean coOrBo = product.equals(Product.CO.wire()) || product.equals(Product.BO.wire());
    if (!coOrBo && (bookLossPrice != null || bookProfitPrice != null || trailPrice != null)) {
      throw rule(
          "book_loss_price, book_profit_price and trail_price apply to cover/bracket orders only");
    }
    if (bookProfitPrice != null && !product.equals(Product.BO.wire())) {
      throw rule("book_profit_price applies to bracket orders only");
    }
  }

  /** A failed cross-field rule: an empty {@code loc}, named by its message (Python). */
  private static RequestValidationException rule(String message) {
    return new RequestValidationException(
        List.of(new FieldError(List.of(), message, "value_error")));
  }

  private static void putPrice(Map<String, String> out, String key, @Nullable Price price) {
    if (price != null) {
      out.put(key, price.text());
    }
  }

  // ------------------------------------------------------------------ field checks

  /** A checked price: its wire text and its value (for the sign rules). */
  record Price(String text, BigDecimal value) {}

  /**
   * Collects the failed field checks of one call. A required check that fails returns a placeholder
   * ({@code ""}, {@code 0}, a zero price) that is never sent: the caller throws with {@link
   * #throwIfInvalid()} before it builds a payload. Also used by {@link OcoValidation}, which nests
   * the errors of a leg under the leg's wire key ({@link #errors()}).
   */
  static final class Checks {

    private static final Price FAILED = new Price("", BigDecimal.ZERO);

    private final List<FieldError> errors = new ArrayList<>();
    private final Set<String> failed = new HashSet<>();

    /** Records a failed field check; returns the placeholder text. */
    String fail(String key, String type, String msg) {
      failed.add(key);
      errors.add(new FieldError(List.of(key), msg, type));
      return "";
    }

    /** Whether no check of {@code key} failed. */
    boolean ok(String key) {
      return !failed.contains(key);
    }

    void throwIfInvalid() {
      if (!errors.isEmpty()) {
        throw new RequestValidationException(errors);
      }
    }

    /** The failed checks so far, in order (a copy). */
    List<FieldError> errors() {
      return List.copyOf(errors);
    }

    private String missing(String key) {
      return fail(key, "missing", "is required");
    }

    String exchange(@Nullable Exchange value) {
      if (value == null) {
        return missing("exch");
      }
      return value.isKnown() ? value.wire() : fail("exch", "enum", "unknown exchange");
    }

    String product(@Nullable Product value) {
      if (value == null) {
        return missing("prd");
      }
      return value.isKnown() ? value.wire() : fail("prd", "enum", "unknown product");
    }

    String orderType(@Nullable OrderType value) {
      if (value == null) {
        return missing("prctyp");
      }
      return value.isKnown() ? value.wire() : fail("prctyp", "enum", "unknown order type");
    }

    String transactionType(@Nullable TransactionType value) {
      if (value == null) {
        return missing("trantype");
      }
      return value.isKnown() ? value.wire() : fail("trantype", "enum", "unknown transaction type");
    }

    String validity(@Nullable Validity value) {
      if (value == null) {
        return missing("ret");
      }
      return value.isKnown() ? value.wire() : fail("ret", "enum", "unknown validity");
    }

    String gttValidity(@Nullable GttValidity value) {
      if (value == null) {
        return missing("validity");
      }
      return value.isKnown() ? value.wire() : fail("validity", "enum", "unknown GTT validity");
    }

    /** A known alert type that is not an OCO code (§2.8, §2.9). */
    String alertType(@Nullable GttAlertType value) {
      if (value == null) {
        return missing("ai_t");
      }
      if (!value.isKnown()) {
        return fail("ai_t", "enum", "unknown alert type");
      }
      if (OCO_TYPES.contains(value.wire())) {
        return fail(
            "ai_t",
            "value_error",
            "an OCO alert type is placed and changed with placeOco / modifyOco, not placeGtt /"
                + " modifyGtt");
      }
      return value.wire();
    }

    /** A required string, any text (an empty one included). */
    String text(@Nullable String value, String key) {
      return value == null ? missing(key) : value;
    }

    /** A required non-empty string (order ids). */
    String nonEmpty(@Nullable String value, String key) {
      if (value == null) {
        return missing(key);
      }
      return value.isEmpty() ? fail(key, "string_too_short", "must not be empty") : value;
    }

    /** A required string with a non-whitespace character (GTT tag, alert id, algo id). */
    String nonBlank(@Nullable String value, String key) {
      if (value == null) {
        return missing(key);
      }
      return Whitespace.isBlank(value)
          ? fail(key, "string_pattern_mismatch", "must not be blank")
          : value;
    }

    /** The algo id when one is given (per call or configured): a non-blank string. */
    @Nullable String algoId(@Nullable String value) {
      return value == null ? null : nonBlank(value, "algo_id");
    }

    /** A required whole number of at least {@code min}. */
    long quantity(@Nullable Long value, String key, long min) {
      if (value == null) {
        missing(key);
        return 0;
      }
      Long checked = optionalQuantity(value, key, min);
      return checked == null ? 0 : checked;
    }

    /** An optional whole number of at least {@code min}: {@code null} when not given. */
    @Nullable Long optionalQuantity(@Nullable Long value, String key, long min) {
      if (value != null && value < min) {
        fail(key, "greater_than_equal", "must be greater than or equal to " + min);
        return null;
      }
      return value;
    }

    /**
     * An optional price (Python {@code Money}, at least 0): {@code null} when not given. Blank text
     * counts as not given (Python {@code _parse_price}); a blank required price is still refused.
     */
    @Nullable Price price(@Nullable Object value, String key) {
      if (value == null || (value instanceof String s && Whitespace.isBlank(s))) {
        return null;
      }
      return requiredPrice(value, key);
    }

    /** A required price: a finite decimal, at least 0. */
    Price requiredPrice(@Nullable Object value, String key) {
      Price price = signedPrice(value, key);
      if (ok(key) && price.value().signum() < 0) {
        fail(key, "greater_than_equal", "must be greater than or equal to 0");
        return FAILED;
      }
      return price;
    }

    /** A required finite decimal of any sign (the GTT trigger value). */
    Price signedPrice(@Nullable Object value, String key) {
      if (value == null) {
        missing(key);
        return FAILED;
      }
      String text;
      try {
        text = PriceText.of(value, key);
      } catch (RequestValidationException e) {
        failed.add(key);
        errors.addAll(e.errors());
        return FAILED;
      }
      return new Price(text, new BigDecimal(text));
    }

    /**
     * The order price: as given, or {@code 0} for a MKT / SL-MKT order without one (Python {@code
     * _default_market_price}); otherwise required.
     */
    Price orderPrice(@Nullable Object value, String orderType) {
      if (value == null && MARKET_TYPES.contains(orderType)) {
        return new Price("0", BigDecimal.ZERO);
      }
      return requiredPrice(value, "prc");
    }
  }
}
