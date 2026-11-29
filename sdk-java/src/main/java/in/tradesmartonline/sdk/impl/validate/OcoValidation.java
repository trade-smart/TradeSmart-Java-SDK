package in.tradesmartonline.sdk.impl.validate;

import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.GttAlertType;
import in.tradesmartonline.sdk.enums.GttValidity;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.enums.Validity;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.errors.RequestValidationException.FieldError;
import in.tradesmartonline.sdk.impl.validate.OrderValidation.Checks;
import in.tradesmartonline.sdk.impl.validate.OrderValidation.Price;
import in.tradesmartonline.sdk.params.ModifyOcoParams;
import in.tradesmartonline.sdk.params.OcoLeg;
import in.tradesmartonline.sdk.params.PlaceOcoParams;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The client-side validation of the OCO writes and their nested wire bodies (sdk-behaviour.md §2.9;
 * Python {@code models/oco.py}, {@code endpoints/oco.py}). Not API.
 *
 * <p>Every field is checked and every failure reported in one {@link RequestValidationException},
 * each entry's {@code loc} the wire path of the field: a shared field under its bare key ({@code
 * exch}, {@code prd}, {@code qty}, {@code trantype}, {@code ret}, {@code validity}, {@code
 * remarks}, {@code al_id}), a trigger value under {@code oivariable}, its index (0 stop-loss, 1
 * target) and {@code d}, a leg's order field under the leg's key ({@code place_order_params} for
 * the stop-loss, {@code place_order_params_leg2} for the target) and {@code prctyp} / {@code prc} /
 * {@code trgprc}. The side rule (BUY: the stop-loss trigger above the target trigger; SELL: below;
 * never equal; compared as numbers, never as text) runs only when both triggers and the side are
 * valid, and fails on {@code oivariable}. Messages never contain a value.
 */
public final class OcoValidation {

  /** The stop-loss leg's wire key (always slot {@code x}). */
  private static final String STOP_LOSS = "place_order_params";

  /** The target leg's wire key (always slot {@code y}). */
  private static final String TARGET = "place_order_params_leg2";

  private static final String OIVARIABLE = "oivariable";
  private static final String API = "API";

  /** A leg that was not set: no trigger, never sent (the call throws first). */
  private static final Leg MISSING = new Leg(null, "", new Price("", BigDecimal.ZERO), null);

  private OcoValidation() {}

  /**
   * The {@code PlaceOCOOrder} body: {@code uid, tsym, exch, validity, ai_t, oivariable,
   * place_order_params, place_order_params_leg2}.
   *
   * @param uid the client id
   * @param p the parameters
   * @return the body, nested, in wire key order
   * @throws RequestValidationException when a parameter is invalid
   */
  public static Map<String, Object> placeOco(String uid, PlaceOcoParams p) {
    return body(
        uid,
        false,
        null,
        new Fields(
            p.exchange(),
            p.tradingsymbol(),
            p.transactionType(),
            p.quantity(),
            p.product(),
            p.stopLoss(),
            p.target(),
            p.tag(),
            p.validity(),
            p.alertValidity()));
  }

  /**
   * The {@code ModifyOCOOrder} body: the {@code PlaceOCOOrder} keys with {@code al_id} second. The
   * validities have no defaults: unset is {@code missing} on {@code ret} / {@code validity}.
   *
   * @param uid the client id
   * @param alertId the alert id (non-blank)
   * @param p the parameters
   * @return the body, nested, in wire key order
   * @throws RequestValidationException when a parameter is invalid
   */
  public static Map<String, Object> modifyOco(
      String uid, @Nullable String alertId, ModifyOcoParams p) {
    return body(
        uid,
        true,
        alertId,
        new Fields(
            p.exchange(),
            p.tradingsymbol(),
            p.transactionType(),
            p.quantity(),
            p.product(),
            p.stopLoss(),
            p.target(),
            p.tag(),
            p.validity(),
            p.alertValidity()));
  }

  /**
   * The {@code CancelOCOOrder} body: {@code uid, al_id}.
   *
   * @param uid the client id
   * @param alertId the alert id (non-blank)
   * @return the body
   * @throws RequestValidationException on {@code al_id}
   */
  public static Map<String, String> cancelOco(String uid, @Nullable String alertId) {
    Checks v = new Checks();
    String alId = v.nonBlank(alertId, "al_id");
    v.throwIfInvalid();
    Map<String, String> out = new LinkedHashMap<>();
    out.put("uid", uid);
    out.put("al_id", alId);
    return out;
  }

  /** The OCO's fields, as the caller set them. */
  private record Fields(
      @Nullable Exchange exchange,
      @Nullable String tradingsymbol,
      @Nullable TransactionType transactionType,
      @Nullable Long quantity,
      @Nullable Product product,
      @Nullable OcoLeg stopLoss,
      @Nullable OcoLeg target,
      @Nullable String tag,
      @Nullable Validity validity,
      @Nullable GttValidity alertValidity) {}

  /** One checked leg: its trigger ({@code null} when invalid) and its order fields. */
  private record Leg(@Nullable Price trigger, String prctyp, Price prc, @Nullable Price trgprc) {}

  private static Map<String, Object> body(
      String uid, boolean modify, @Nullable String alertId, Fields f) {
    List<FieldError> errors = new ArrayList<>();
    Checks v = new Checks();
    String alId = modify ? v.nonBlank(alertId, "al_id") : null;
    String exch = v.exchange(f.exchange());
    if (v.ok("exch") && !OrderValidation.GTT_EXCHANGES.contains(exch)) {
      v.fail("exch", "value_error", "an OCO is offered on NSE, NFO, BSE, BFO and MCX only");
    }
    String tsym = v.text(f.tradingsymbol(), "tsym");
    String trantype = v.transactionType(f.transactionType());
    String prd = v.product(f.product());
    if (v.ok("prd") && !OrderValidation.GTT_PRODUCTS.contains(prd)) {
      v.fail(
          "prd",
          "value_error",
          "an OCO order's product must be CNC, NRML or CO (not MIS, BO or MTF)");
    }
    long qty = v.quantity(f.quantity(), "qty", 1);
    String ret = v.validity(f.validity());
    String validity = v.gttValidity(f.alertValidity());
    String remarks = f.tag() == null ? null : v.nonBlank(f.tag(), "remarks");
    errors.addAll(v.errors());

    Leg stopLoss = leg(STOP_LOSS, 0, f.stopLoss(), errors);
    Leg target = leg(TARGET, 1, f.target(), errors);

    // The side rule, only when both triggers and the side are valid (web terminal, no last price).
    Price slTrigger = stopLoss.trigger();
    Price tgTrigger = target.trigger();
    if (slTrigger != null && tgTrigger != null && v.ok("trantype")) {
      int order = slTrigger.value().compareTo(tgTrigger.value());
      boolean buy = trantype.equals(TransactionType.BUY.wire());
      if (buy && order <= 0) {
        errors.add(
            new FieldError(
                List.of(OIVARIABLE),
                "a BUY OCO needs the stop-loss trigger above the target trigger",
                "value_error"));
      } else if (!buy && order >= 0) {
        errors.add(
            new FieldError(
                List.of(OIVARIABLE),
                "a SELL OCO needs the stop-loss trigger below the target trigger",
                "value_error"));
      }
    }
    if (!errors.isEmpty() || slTrigger == null || tgTrigger == null) {
      throw new RequestValidationException(errors);
    }

    boolean buy = trantype.equals(TransactionType.BUY.wire());
    Shared shared = new Shared(uid, tsym, exch, trantype, prd, ret, Long.toString(qty), remarks);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("uid", uid);
    if (alId != null) {
      out.put("al_id", alId);
    }
    out.put("tsym", tsym);
    out.put("exch", exch);
    out.put("validity", validity);
    out.put("ai_t", buy ? GttAlertType.OCO_BUY.wire() : GttAlertType.OCO_SELL.wire());
    out.put(OIVARIABLE, List.of(variable("x", slTrigger.text()), variable("y", tgTrigger.text())));
    out.put(STOP_LOSS, legWire(shared, stopLoss));
    out.put(TARGET, legWire(shared, target));
    return out;
  }

  /**
   * Checks one leg; its failures are added to {@code errors} under their wire path. A missing leg
   * is {@code missing} on the leg's key.
   */
  private static Leg leg(String key, int index, @Nullable OcoLeg leg, List<FieldError> errors) {
    if (leg == null) {
      errors.add(new FieldError(List.of(key), "is required", "missing"));
      return MISSING;
    }
    Checks tv = new Checks();
    Price trigger = tv.signedPrice(leg.triggerValue(), "d");
    if (tv.ok("d") && trigger.value().signum() <= 0) {
      tv.fail("d", "greater_than", "must be greater than 0");
    }
    nest(errors, tv, List.of(OIVARIABLE, index));

    Checks lv = new Checks();
    String prctyp = lv.orderType(leg.orderType());
    Price prc = lv.orderPrice(leg.price(), prctyp);
    Price trgprc = lv.price(leg.triggerPrice(), "trgprc");
    if (lv.ok("prctyp")) {
      boolean stop = OrderValidation.STOP_TYPES.contains(prctyp);
      if (lv.ok("prc")
          && !OrderValidation.MARKET_TYPES.contains(prctyp)
          && prc.value().signum() <= 0) {
        lv.fail("prc", "value_error", "price must be greater than 0 for " + prctyp + " orders");
      }
      if (lv.ok("trgprc") && stop && (trgprc == null || trgprc.value().signum() <= 0)) {
        lv.fail(
            "trgprc",
            "value_error",
            "trigger_price is required and must be greater than 0 for " + prctyp);
      } else if (lv.ok("trgprc") && !stop && trgprc != null) {
        lv.fail("trgprc", "value_error", "trigger_price applies to SL-LMT and SL-MKT orders only");
      }
    }
    nest(errors, lv, List.of(key));
    return new Leg(tv.ok("d") ? trigger : null, prctyp, prc, trgprc);
  }

  /** Adds {@code checks}' errors to {@code errors}, each {@code loc} after {@code prefix}. */
  private static void nest(List<FieldError> errors, Checks checks, List<Object> prefix) {
    for (FieldError e : checks.errors()) {
      List<Object> loc = new ArrayList<>(prefix);
      loc.addAll(e.loc());
      errors.add(new FieldError(List.copyOf(loc), e.msg(), e.type()));
    }
  }

  /** The fields both legs share, already checked. */
  private record Shared(
      String uid,
      String tsym,
      String exch,
      String trantype,
      String prd,
      String ret,
      String qty,
      @Nullable String remarks) {}

  private static Map<String, String> variable(String name, String trigger) {
    Map<String, String> out = new LinkedHashMap<>();
    out.put("var_name", name);
    out.put("d", trigger);
    return out;
  }

  /**
   * A leg: {@code tsym, exch, trantype, prctyp, prd, ret, actid, uid, qty, prc, ordersource[,
   * trgprc][, remarks]}.
   */
  private static Map<String, String> legWire(Shared s, Leg leg) {
    Map<String, String> out = new LinkedHashMap<>();
    out.put("tsym", s.tsym());
    out.put("exch", s.exch());
    out.put("trantype", s.trantype());
    out.put("prctyp", leg.prctyp());
    out.put("prd", s.prd());
    out.put("ret", s.ret());
    out.put("actid", s.uid());
    out.put("uid", s.uid());
    out.put("qty", s.qty());
    out.put("prc", leg.prc().text());
    out.put("ordersource", API);
    Price trgprc = leg.trgprc();
    if (trgprc != null) {
      out.put("trgprc", trgprc.text());
    }
    String remarks = s.remarks();
    if (remarks != null) {
      out.put("remarks", remarks);
    }
    return out;
  }
}
