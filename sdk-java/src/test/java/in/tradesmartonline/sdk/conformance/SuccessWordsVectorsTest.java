package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.errors.OrderRejectedException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.impl.call.Classifier;
import in.tradesmartonline.sdk.impl.call.Classifier.Classified;
import in.tradesmartonline.sdk.impl.call.SuccessWords;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.params.Expect;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** {@code success_words.json}: per-endpoint success words (sdk-behaviour.md §4.2.1). */
class SuccessWordsVectorsTest {

  /** The never-retried names (conformance README): state-changing as the endpoint is. */
  private static final Set<String> STATE_CHANGING =
      Set.of(
          "PlaceOrder",
          "PlaceMultiOrder",
          "ModifyOrder",
          "CancelOrder",
          "ExitSNOOrder",
          "GenAcsTok",
          "PlaceGTTOrder",
          "ModifyGTTOrder",
          "CancelGTTOrder",
          "PlaceOCOOrder",
          "ModifyOCOOrder",
          "CancelOCOOrder",
          "PlaceIceBergOrder",
          "ModifyIceBergOrder",
          "CancelIceBergOrder");

  static Stream<Arguments> cases() {
    return VectorFiles.load("success_words.json").cases().stream()
        .map(c -> Arguments.of(c.name(), c));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    String endpoint = (String) input.get("endpoint");
    int status = Integer.parseInt(((JsonNumber) input.get("http_status")).text());
    Classified result =
        Classifier.classify(
            endpoint,
            status,
            (String) input.get("body"),
            STATE_CHANGING.contains(endpoint),
            NotOkClassificationVectorsTest.expect(input.get("expect")),
            false,
            null);
    NotOkClassificationVectorsTest.assertOutcome(result, expected, endpoint, status);
  }

  private static Classified placeGtt(String stat) {
    return Classifier.classify(
        "PlaceGTTOrder",
        200,
        "{\"stat\":\"" + stat + "\",\"al_id\":\"26111200000010\"}",
        true,
        Expect.OBJECT);
  }

  /**
   * The documented cancel word is no longer a success (owner decision 2026-11-18, §4.2.1), in any
   * case fold either: Python's {@code casefold()} spells it with the sharp s, the long s or the
   * {@code st} ligature, and every spelling is unknown on both cancel names.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {"Oi delete success", "Oi delete succeß", "OI DELETE SUCCEẞ", "Oi delete ſuccess"})
  void theDocumentedCancelWordIsUnknownInAnyFold(String stat) {
    for (String endpoint : new String[] {"CancelGTTOrder", "CancelOCOOrder"}) {
      Classified result =
          Classifier.classify(
              endpoint, 200, "{\"stat\":\"" + stat + "\",\"al_id\":\"1\"}", true, Expect.OBJECT);
      assertThat(result).isInstanceOf(Classifier.Failed.class);
      assertThat(((Classifier.Failed) result).error())
          .isInstanceOf(OrderStatusUnknownException.class);
    }
  }

  /** {@code Invalid Oi} folds as Python's {@code casefold()} too, and only on the four names. */
  @Test
  void invalidOiIsARejectionOnTheModifyAndCancelNamesOnly() {
    for (String endpoint :
        new String[] {"ModifyGTTOrder", "CancelGTTOrder", "ModifyOCOOrder", "CancelOCOOrder"}) {
      Classified result =
          Classifier.classify(
              endpoint,
              200,
              "{\"stat\":\"INVALID OI\",\"request_time\":\"10:00:00 18-11-2026\"}",
              true,
              Expect.OBJECT);
      assertThat(((Classifier.Failed) result).error())
          .isInstanceOfSatisfying(
              OrderRejectedException.class,
              e -> {
                assertThat(e.getMessage()).isEqualTo("Invalid Oi");
                assertThat(e.emsg()).isEqualTo("INVALID OI");
                assertThat(e.requestTime()).isEqualTo("10:00:00 18-11-2026");
              });
    }
    for (String endpoint : new String[] {"PlaceOCOOrder", "PlaceGTTOrder", "CancelOrder"}) {
      Classified result =
          Classifier.classify(endpoint, 200, "{\"stat\":\"Invalid Oi\"}", true, Expect.OBJECT);
      assertThat(((Classifier.Failed) result).error())
          .isInstanceOf(OrderStatusUnknownException.class);
    }
    assertThat(SuccessWords.isFailureWord("ModifyOCOOrder", "invalid oi")).isTrue();
    assertThat(SuccessWords.isFailureWord("ModifyOCOOrder", "Invalid Oi ")).isFalse();
    assertThat(SuccessWords.isFailureWord("ModifyOCOOrder", Boolean.FALSE)).isFalse();
    assertThat(SuccessWords.isFailureWord("PlaceOCOOrder", "Invalid Oi")).isFalse();
  }

  /** Characters whose Python case fold is not ASCII never spell an ASCII word. */
  @ParameterizedTest
  @ValueSource(strings = {"Oİ created", "Oı created", "Ｏi created", "Oi created"})
  void otherUnicodeVariantsAreUnknown(String stat) {
    assertThat(placeGtt(stat)).isInstanceOf(Classifier.Failed.class);
    assertThat(((Classifier.Failed) placeGtt(stat)).error())
        .isInstanceOf(OrderStatusUnknownException.class);
  }

  @Test
  void theWordsAndTheAckField() {
    assertThat(SuccessWords.isSuccess("PlaceGTTOrder", "oI CrEaTeD")).isTrue();
    assertThat(SuccessWords.isSuccess("ModifyGTTOrder", "Oi created")).isFalse();
    assertThat(SuccessWords.isSuccess("PlaceIceBergOrder", "true")).isTrue();
    assertThat(SuccessWords.isSuccess("PlaceIceBergOrder", Boolean.TRUE)).isFalse();
    assertThat(SuccessWords.isSuccess("Limits", "Ok")).isTrue();
    assertThat(SuccessWords.isSuccess("Limits", "ok")).isFalse();
    assertThat(SuccessWords.isSuccess("Limits", null)).isFalse();
    assertThat(SuccessWords.isSuccess("CancelGTTOrder", "OI deleted")).isTrue();
    assertThat(SuccessWords.isSuccess("CancelGTTOrder", "Oi delete success")).isFalse();
    assertThat(SuccessWords.isSuccess("PlaceOCOOrder", "oi CREATED")).isTrue();
    assertThat(SuccessWords.isSuccess("CancelOCOOrder", "OI deleted")).isTrue();
    assertThat(SuccessWords.isSuccess("CancelOCOOrder", "OI replaced")).isFalse();
    assertThat(SuccessWords.ackField("CancelGTTOrder")).isEqualTo("al_id");
    assertThat(SuccessWords.ackField("ModifyOCOOrder")).isEqualTo("al_id");
    assertThat(SuccessWords.ackField("PlaceIceBergOrder")).isNull();
    assertThat(SuccessWords.hasOwnWords("ModifyIceBergOrder")).isTrue();
    assertThat(SuccessWords.hasOwnWords("CancelOCOOrder")).isTrue();
    assertThat(SuccessWords.hasOwnWords("PlaceOrder")).isFalse();
    assertThat(SuccessWords.checkHint("PlaceOCOOrder")).isEqualTo("pending_gtts()");
    assertThat(SuccessWords.checkHint("CancelGTTOrder")).isEqualTo("pending_gtts()");
    assertThat(SuccessWords.checkHint("PlaceIceBergOrder")).isEqualTo("orders()");
  }
}
