package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.errors.RequestValidationException.FieldError;
import in.tradesmartonline.sdk.impl.wire.JData;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** {@code jdata_encoding.json}: the REST body, text and bytes (§3.2). */
class JdataEncodingVectorsTest {

  static Stream<Arguments> cases() {
    return VectorFiles.load("jdata_encoding.json").cases().stream()
        .map(c -> Arguments.of(c.name(), c));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    // A value is a string, or a nested object or list as the file gives it (the reader keeps the
    // key and item order, which is the wire order).
    Map<String, Object> payload = new LinkedHashMap<>();
    for (Object pair : (List<?>) input.get("payload")) {
      List<?> kv = (List<?>) pair;
      payload.put((String) kv.get(0), kv.get(1));
    }

    if (expected.containsKey("error")) {
      assertThat(expected.get("error")).isEqualTo("RequestValidationError");
      List<List<Object>> fields =
          ((List<?>) expected.get("fields")).stream().map(f -> List.<Object>of(f)).toList();
      assertThatThrownBy(() -> JData.encode(payload))
          .isInstanceOfSatisfying(
              RequestValidationException.class,
              e -> {
                assertThat(e.errors())
                    .extracting(FieldError::loc)
                    .containsExactlyElementsOf(fields);
                assertThat(e.errors()).extracting(FieldError::type).containsOnly("string_unicode");
              });
      return;
    }
    byte[] body = JData.encode(payload);

    // Byte for byte, and as text.
    assertThat(HexFormat.of().formatHex(body)).isEqualTo(expected.get("utf8_hex"));
    assertThat(new String(body, StandardCharsets.UTF_8)).isEqualTo(expected.get("body"));
  }

  @Test
  void aLoneSurrogateInAValueIsRefusedNamingTheKeyNotTheValue() {
    Map<String, String> payload = new LinkedHashMap<>();
    payload.put("uid", "TEST123");
    payload.put("remarks", "bad\uD800value");

    assertThatThrownBy(() -> JData.encode(payload))
        .isInstanceOfSatisfying(
            RequestValidationException.class,
            e -> {
              assertThat(e.errors())
                  .containsExactly(
                      new FieldError(
                          List.of("remarks"), "text is not valid UTF-8", "string_unicode"));
              assertThat(e.getMessage()).contains("remarks").doesNotContain("bad");
            });
  }

  @Test
  void oneEntryPerOffendingKeySortedIncludingABadKey() {
    Map<String, String> payload = new LinkedHashMap<>();
    payload.put("zz", "\uDC00");
    payload.put("ok", "fine");
    payload.put("aa", "x\uDBFF");
    payload.put("k\uD801", "v"); // the key itself cannot be encoded

    assertThatThrownBy(() -> JData.encode(payload))
        .isInstanceOfSatisfying(
            RequestValidationException.class,
            e ->
                assertThat(e.errors())
                    .extracting(FieldError::loc, FieldError::type)
                    .containsExactly(
                        tuple(List.of("aa"), "string_unicode"),
                        tuple(List.of("k�"), "string_unicode"),
                        tuple(List.of("zz"), "string_unicode")));
  }

  @Test
  void aLoneSurrogateInANestedKeyOrDeepValueNamesOnlyItsTopLevelKeyOnce() {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("uid", "TEST123");
    payload.put("place_order_params", Map.of("re\uD800marks", "fine"));
    payload.put("oivariable", List.of(Map.of("d", "\uDFFF"), Map.of("d", List.of("x\uD800"))));

    assertThatThrownBy(() -> JData.encode(payload))
        .isInstanceOfSatisfying(
            RequestValidationException.class,
            e ->
                assertThat(e.errors())
                    .extracting(FieldError::loc)
                    .containsExactly(List.of("oivariable"), List.of("place_order_params")));
  }

  @Test
  void aNullOrAnotherTypeAtAnyDepthIsAProgrammingErrorNamingTheTopLevelKey() {
    Map<String, Object> leg = new LinkedHashMap<>();
    leg.put("prc", null);
    Map<String, Object> nestedNull = Map.of("place_order_params", leg);
    List<Object> items = new ArrayList<>();
    items.add("x");
    items.add(null);
    Map<String, Object> nullItem = Map.of("oivariable", items);
    Map<String, Object> number = Map.of("oivariable", List.of(Map.of("d", 5L)));
    Map<Object, Object> badKey = new LinkedHashMap<>();
    badKey.put(1, "x");
    Map<String, Object> nonStringKey = Map.of("place_order_params", badKey);
    List<Object> cyclic = new ArrayList<>();
    cyclic.add(cyclic);
    Map<String, Object> tooDeep = Map.of("oivariable", cyclic);

    for (Map<String, Object> payload :
        List.of(nestedNull, nullItem, number, nonStringKey, tooDeep)) {
      String key = payload.keySet().iterator().next();
      assertThatThrownBy(() -> JData.encode(payload))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(key);
    }
  }

  @Test
  void theDepthLimitIsTheJsonWritersWithTheKeyNamed() {
    Object deepest = "x";
    for (int i = 0; i < 511; i++) {
      deepest = List.of(deepest);
    }
    assertThat(JData.encode(Map.of("k", deepest))).isNotEmpty();
    Object tooDeep = List.of(deepest);
    assertThatThrownBy(() -> JData.encode(Map.of("k", tooDeep)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("the jData value of k ");
  }

  @Test
  void aNullIsRefusedEvenWhenAnotherKeyHoldsALoneSurrogate() {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("remarks", "bad\uD800");
    payload.put("prc", null);

    assertThatThrownBy(() -> JData.encode(payload)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aValidSurrogatePairIsSentAsUtf8() {
    byte[] body = JData.encode(Map.of("remarks", "😀"));
    assertThat(HexFormat.of().formatHex(body))
        .isEqualTo("6a446174613d7b2272656d61726b73223a22f09f9880227d");
  }

  @Test
  void aNonStringOrNullValueIsAProgrammingError() {
    Map<String, Object> number = new LinkedHashMap<>();
    number.put("qty", 5L);
    Map<String, Object> nullValue = new LinkedHashMap<>();
    nullValue.put("actid", null);

    assertThatThrownBy(() -> JData.encode(number))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("qty");
    assertThatThrownBy(() -> JData.encode(nullValue))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("actid");
  }
}
