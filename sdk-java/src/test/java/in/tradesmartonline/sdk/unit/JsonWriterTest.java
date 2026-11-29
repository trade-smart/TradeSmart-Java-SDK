package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.json.JsonWriter;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class JsonWriterTest {

  @Test
  void writesCompactJsonInInsertionOrder() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("uid", "TEST123");
    map.put("exch", "NSE");
    map.put("token", "22");
    assertThat(JsonWriter.write(map))
        .isEqualTo("{\"uid\":\"TEST123\",\"exch\":\"NSE\",\"token\":\"22\"}");
    assertThat(JsonWriter.write(new LinkedHashMap<>())).isEqualTo("{}");
  }

  @Test
  void writesEveryValueKind() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("s", "x");
    map.put("t", true);
    map.put("f", false);
    map.put("n", null);
    map.put("l", Arrays.asList(1L, 2, new JsonNumber("1E+2"), new BigDecimal("1E+2")));
    map.put("d", new BigDecimal("101.10"));
    map.put("e", List.of());
    assertThat(JsonWriter.write(map))
        .isEqualTo(
            "{\"s\":\"x\",\"t\":true,\"f\":false,\"n\":null,\"l\":[1,2,1E+2,100],"
                + "\"d\":101.10,\"e\":[]}");
    assertThat(JsonWriter.write(null)).isEqualTo("null");
  }

  @Test
  void escapesExactlyAsTheJDataRulesSay() {
    String escaped = "\"\\\b\t\n\f\r" + (char) 0x01 + (char) 0x1f + (char) 0x00;
    // DEL, U+2028, U+2029 and an emoji (a surrogate pair) are written as themselves, and so are
    // non-ASCII letters, '/' and the HTML characters.
    String asIs = " <>&'/é" + new String(new int[] {0x7f, 0x2028, 0x2029, 0x1F600}, 0, 4);
    assertThat(JsonWriter.write(escaped + asIs))
        .isEqualTo("\"\\\"\\\\\\b\\t\\n\\f\\r\\u0001\\u001f\\u0000" + asIs + "\"");
  }

  @Test
  void roundTripsThroughTheReader() {
    String text = "{\"a\":[1,-2.50e+3,\"x\\n\"],\"b\":{\"c\":null,\"d\":true}}";
    assertThat(JsonWriter.write(JsonReader.parse(text))).isEqualTo(text);
  }

  @Test
  void refusesValuesItCannotWriteExactly() {
    for (Object bad :
        Arrays.asList(
            1.5d,
            1.5f,
            new Object(),
            Map.of(1, "x"),
            "a" + (char) 0xD800 + "b",
            String.valueOf((char) 0xDC00),
            new JsonNumber("NaN"),
            new JsonNumber("01"))) {
      assertThatThrownBy(() -> JsonWriter.write(bad)).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void refusesNestingDeeperThan512() {
    List<Object> outer = new ArrayList<>();
    List<Object> current = outer;
    for (int i = 1; i < 512; i++) { // 512 lists in all
      List<Object> next = new ArrayList<>();
      current.add(next);
      current = next;
    }
    assertThat(JsonWriter.write(outer)).hasSize(1024);
    current.add(new ArrayList<>());
    assertThatThrownBy(() -> JsonWriter.write(outer)).isInstanceOf(IllegalArgumentException.class);
  }
}
