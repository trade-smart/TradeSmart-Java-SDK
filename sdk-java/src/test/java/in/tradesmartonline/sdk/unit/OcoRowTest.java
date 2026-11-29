package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.GttAlertType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.impl.validate.OcoValidation;
import in.tradesmartonline.sdk.models.Gtt;
import in.tradesmartonline.sdk.models.OcoSide;
import in.tradesmartonline.sdk.models.TriggeredGtt;
import in.tradesmartonline.sdk.params.OcoLeg;
import in.tradesmartonline.sdk.params.PlaceOcoParams;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * The OCO readers of a GTT row (§2.9 "Reading back"): {@code isOco()}, {@code stopLoss()}, {@code
 * target()}, chosen by the row's alert type and the trigger values (compared numerically), the legs
 * matched by {@code var_name}, never by position or the leg's {@code trantype}.
 */
class OcoRowTest {

  private static Map<String, Object> leg(String side, String price) {
    Map<String, Object> leg = new LinkedHashMap<>();
    leg.put("trantype", side);
    leg.put("prctyp", "LMT");
    leg.put("prd", "C");
    leg.put("qty", "1");
    leg.put("prc", price);
    return leg;
  }

  private static Map<String, Object> trigger(String varName, String value) {
    return Map.of("var_name", varName, "d", value);
  }

  private static Map<String, Object> row(String alertType, List<Map<String, Object>> triggers) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("stat", "Ok");
    row.put("al_id", "26111800000042");
    row.put("ai_t", alertType);
    row.put("oivariable", triggers);
    row.put("place_order_params", leg("B", "1440.00"));
    row.put("place_order_params_leg2", leg("B", "1160.00"));
    return row;
  }

  @Test
  void aPlainGttRowIsNotAnOcoAndHasNoSidesOrTriggers() {
    Gtt gtt = Gtt.parse(Map.of("stat", "Ok", "al_id", "1", "ai_t", "LTP_A_O", "d", "100"));
    assertThat(gtt.isOco()).isFalse();
    assertThat(gtt.stopLoss()).isNull();
    assertThat(gtt.target()).isNull();
    assertThat(gtt.ocoTriggers()).isEmpty();
  }

  @Test
  void aBuyOcoTakesTheHigherTriggerAsTheStopLossWhicheverSlotItIsIn() {
    // Target in x (the docs' slot order): still read by value.
    Gtt gtt =
        Gtt.parse(row("LMT_BOS_O", List.of(trigger("y", "1430.00"), trigger("x", "1170.00"))));
    assertThat(gtt.isOco()).isTrue();
    OcoSide stopLoss = gtt.stopLoss();
    OcoSide target = gtt.target();
    assertThat(stopLoss).isNotNull();
    assertThat(target).isNotNull();
    assertThat(stopLoss.leg()).isSameAs(gtt.ocoSecond());
    assertThat(stopLoss.triggerValue()).isEqualTo(new BigDecimal("1430.00"));
    assertThat(target.leg()).isSameAs(gtt.ocoFirst());
    assertThat(target.triggerValue()).isEqualTo(new BigDecimal("1170.00"));
  }

  @Test
  void aSellOcoTakesTheLowerTriggerAsTheStopLossAndIgnoresTheLegsTrantype() {
    TriggeredGtt gtt =
        TriggeredGtt.parse(
            row("lmt_sob_o", List.of(trigger("x", "1170.00"), trigger("y", "1430.00"))));
    assertThat(gtt.isOco()).isTrue();
    assertThat(gtt.stopLoss()).isNotNull();
    assertThat(gtt.stopLoss().leg()).isSameAs(gtt.ocoFirst());
    assertThat(gtt.target().leg()).isSameAs(gtt.ocoSecond());
  }

  @Test
  void aRepeatedVarNameGivesNoSides() {
    Gtt gtt =
        Gtt.parse(row("LMT_BOS_O", List.of(trigger("x", "1430.00"), trigger("x", "1170.00"))));
    assertThat(gtt.isOco()).isTrue();
    assertThat(gtt.stopLoss()).isNull();
    assertThat(gtt.target()).isNull();
  }

  @Test
  void numericallyEqualTriggersWrittenDifferentlyGiveNoSides() {
    Gtt gtt = Gtt.parse(row("LMT_SOB_O", List.of(trigger("x", "1400.00"), trigger("y", "1400"))));
    assertThat(gtt.stopLoss()).isNull();
    assertThat(gtt.target()).isNull();
  }

  @Test
  void aMissingLegOrTriggerGivesNoSides() {
    Map<String, Object> noSecond =
        row("LMT_BOS_O", List.of(trigger("x", "1430.00"), trigger("y", "1170.00")));
    noSecond.remove("place_order_params_leg2");
    Gtt gtt = Gtt.parse(noSecond);
    assertThat(gtt.ocoSecond()).isNull();
    assertThat(gtt.stopLoss()).isNull();
    assertThat(gtt.target()).isNull();

    Gtt oneTrigger = Gtt.parse(row("LMT_BOS_O", List.of(trigger("x", "1430.00"))));
    assertThat(oneTrigger.stopLoss()).isNull();
    assertThat(oneTrigger.target()).isNull();
  }

  @Test
  void theOcoAlertTypesAreKnownByWireCodeInAnyCase() {
    assertThat(GttAlertType.of("lmt_bos_o")).isSameAs(GttAlertType.OCO_BUY);
    assertThat(GttAlertType.of("LMT_SOB_O")).isSameAs(GttAlertType.OCO_SELL);
  }

  @Test
  void anOcoSideIsAValueWithoutRaw() {
    Gtt gtt =
        Gtt.parse(row("LMT_BOS_O", List.of(trigger("x", "1430.00"), trigger("y", "1170.00"))));
    OcoSide side = new OcoSide(gtt.ocoFirst(), new BigDecimal("1430.00"));
    assertThat(gtt.stopLoss()).isEqualTo(side);
  }

  @Test
  void aPlacedBuyOcoReadsBackWithTheSentStopLossAndTarget() {
    roundTrip(TransactionType.BUY, "1430", "1429.5", "1170.1", "1170.1");
  }

  @Test
  void aPlacedSellOcoReadsBackWithTheSentStopLossAndTarget() {
    roundTrip(TransactionType.SELL, "95", "94.5", "110.25", "110.25");
  }

  /**
   * Builds the {@code PlaceOCOOrder} body the SDK sends, turns it into the list row the server
   * returns (the same legs and triggers, values with two decimals, the alert type it was sent
   * with), and checks that {@code stopLoss()} and {@code target()} pick the sent sides.
   */
  private static void roundTrip(
      TransactionType side, String slTrigger, String slPrice, String tgTrigger, String tgPrice) {
    Map<String, Object> body =
        OcoValidation.placeOco(
            "CLIENT1",
            PlaceOcoParams.builder()
                .exchange(Exchange.NSE)
                .tradingsymbol("ACC-EQ")
                .transactionType(side)
                .quantity(1)
                .product(Product.CNC)
                .stopLoss(OcoLeg.builder().triggerValue(slTrigger).price(slPrice).build())
                .target(OcoLeg.builder().triggerValue(tgTrigger).price(tgPrice).build())
                .build());
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("stat", "Ok");
    row.put("al_id", "26111800000042");
    row.put("ai_t", body.get("ai_t"));
    List<Map<String, Object>> triggers = new ArrayList<>();
    for (Object item : (List<?>) body.get("oivariable")) {
      Map<?, ?> t = (Map<?, ?>) item;
      triggers.add(Map.of("var_name", t.get("var_name"), "d", twoDecimals(t.get("d"))));
    }
    row.put("oivariable", triggers);
    for (String key : List.of("place_order_params", "place_order_params_leg2")) {
      Map<String, Object> leg = new LinkedHashMap<>();
      ((Map<?, ?>) body.get(key)).forEach((k, v) -> leg.put(String.valueOf(k), v));
      leg.put("prc", twoDecimals(leg.get("prc")));
      row.put(key, leg);
    }

    Gtt gtt = Gtt.parse(row);
    assertThat(gtt.isOco()).isTrue();
    OcoSide stopLoss = gtt.stopLoss();
    OcoSide target = gtt.target();
    assertThat(stopLoss).isNotNull();
    assertThat(target).isNotNull();
    assertThat(stopLoss.triggerValue()).isEqualByComparingTo(slTrigger);
    assertThat(stopLoss.leg().price()).isEqualByComparingTo(slPrice);
    assertThat(target.triggerValue()).isEqualByComparingTo(tgTrigger);
    assertThat(target.leg().price()).isEqualByComparingTo(tgPrice);
  }

  private static String twoDecimals(@Nullable Object value) {
    return new BigDecimal(String.valueOf(value))
        .setScale(2, RoundingMode.UNNECESSARY)
        .toPlainString();
  }
}
