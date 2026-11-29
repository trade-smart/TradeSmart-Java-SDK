package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.models.Gtt;
import in.tradesmartonline.sdk.models.OcoLegRow;
import in.tradesmartonline.sdk.models.OcoRow;
import in.tradesmartonline.sdk.models.OcoSide;
import in.tradesmartonline.sdk.models.OcoTrigger;
import in.tradesmartonline.sdk.models.TriggeredGtt;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code oco_rows.json} (§2.9 "Reading back"): {@code input.row} parsed as a {@code Gtt} ({@code
 * input.list} {@code pending}) or a {@code TriggeredGtt} ({@code triggered}), compared field by
 * field: the alert id, {@code isOco()}, the two legs, the trigger list and the two sides. Decimal
 * strings compare as numbers ({@code decimal_abs} 0, {@code compareTo}). An expected {@code null}
 * trigger list is {@code List.of()} in Java (lists are never null in the Java models).
 */
class OcoRowsVectorsTest {

  static Stream<Arguments> cases() {
    return VectorFiles.load("oco_rows.json").cases().stream().map(c -> Arguments.of(c.name(), c));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  @SuppressWarnings("unchecked")
  void vector(String name, VectorFiles.VectorCase c) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    Map<String, Object> row = (Map<String, Object>) input.get("row");
    OcoRow parsed;
    String alertId;
    switch ((String) input.get("list")) {
      case "pending" -> {
        Gtt gtt = Gtt.parse(row);
        parsed = gtt;
        alertId = gtt.alertId();
      }
      case "triggered" -> {
        TriggeredGtt gtt = TriggeredGtt.parse(row);
        parsed = gtt;
        alertId = gtt.alertId();
      }
      default -> throw new AssertionError("unknown list " + input.get("list"));
    }

    assertThat(alertId).isEqualTo(expected.get("alert_id"));
    assertThat(parsed.isOco()).isEqualTo(expected.get("is_oco"));
    assertLeg("oco_first", parsed.ocoFirst(), (Map<?, ?>) expected.get("oco_first"));
    assertLeg("oco_second", parsed.ocoSecond(), (Map<?, ?>) expected.get("oco_second"));
    assertTriggers(parsed.ocoTriggers(), (List<?>) expected.get("oco_triggers"));
    assertSide("stop_loss", parsed, parsed.stopLoss(), (Map<?, ?>) expected.get("stop_loss"));
    assertSide("target", parsed, parsed.target(), (Map<?, ?>) expected.get("target"));
  }

  private static void assertLeg(String what, @Nullable OcoLegRow leg, @Nullable Map<?, ?> want) {
    if (want == null) {
      assertThat(leg).as(what).isNull();
      return;
    }
    assertThat(leg).as(what).isNotNull();
    Object quantity = want.get("quantity");
    assertThat(leg.quantity())
        .as(what + ".quantity")
        .isEqualTo(quantity == null ? null : Long.valueOf(((JsonNumber) quantity).text()));
    assertDecimal(what + ".price", leg.price(), want.get("price"));
    assertDecimal(what + ".trigger_price", leg.triggerPrice(), want.get("trigger_price"));
  }

  private static void assertTriggers(List<OcoTrigger> triggers, @Nullable List<?> want) {
    if (want == null) {
      assertThat(triggers).as("oco_triggers (null in the contract)").isEqualTo(List.of());
      return;
    }
    assertThat(triggers).as("oco_triggers").hasSize(want.size());
    for (int i = 0; i < want.size(); i++) {
      Map<?, ?> item = (Map<?, ?>) want.get(i);
      assertThat(triggers.get(i).varName()).as("var_name " + i).isEqualTo(item.get("var_name"));
      assertDecimal(
          "trigger_value " + i, triggers.get(i).triggerValue(), item.get("trigger_value"));
    }
  }

  private static void assertSide(
      String what, OcoRow row, @Nullable OcoSide side, @Nullable Map<?, ?> want) {
    if (want == null) {
      assertThat(side).as(what).isNull();
      return;
    }
    assertThat(side).as(what).isNotNull();
    OcoLegRow leg =
        switch ((String) want.get("leg")) {
          case "first" -> row.ocoFirst();
          case "second" -> row.ocoSecond();
          default -> throw new AssertionError("unknown leg " + want.get("leg"));
        };
    assertThat(side.leg()).as(what + ".leg").isSameAs(leg);
    assertDecimal(what + ".trigger_value", side.triggerValue(), want.get("trigger_value"));
    // The wire digits are kept, not only the value.
    assertThat(side.triggerValue().toPlainString())
        .as(what + ".trigger_value text")
        .isEqualTo(want.get("trigger_value"));
  }

  private static void assertDecimal(
      String what, @Nullable BigDecimal actual, @Nullable Object want) {
    if (want == null) {
      assertThat(actual).as(what).isNull();
      return;
    }
    assertThat(actual).as(what).isNotNull();
    assertThat(actual.compareTo(new BigDecimal((String) want))).as(what).isZero();
  }
}
