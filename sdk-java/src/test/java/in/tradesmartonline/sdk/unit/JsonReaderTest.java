package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.json.JsonParseException;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class JsonReaderTest {

  @Test
  void numbersKeepTheirExactSourceText() {
    Map<?, ?> map = (Map<?, ?>) JsonReader.parse("{\"a\":26111500000123456,\"b\":1.10,\"c\":1E+2}");

    assertThat(map.get("a")).isEqualTo(new JsonNumber("26111500000123456"));
    assertThat(map.get("b")).isEqualTo(new JsonNumber("1.10"));
    assertThat(map.get("c")).isEqualTo(new JsonNumber("1E+2"));
  }

  /**
   * The exact value is the same on every supported JDK: a {@code BigDecimal} only when the written
   * exponent lies within ±{@value JsonNumber#MAX_EXPONENT} (so its plain text is never huge) and
   * the scale (fraction digits minus exponent) lies in {@code [Integer.MIN_VALUE + 1,
   * Integer.MAX_VALUE]} (JDK 17's {@code BigDecimal(String)} range), else the text.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "1e2147483648", // scale Integer.MIN_VALUE: a number on JDK 21+, refused on JDK 17
        "1e2147483649",
        "1E-2147483648", // exponent fits an int, scale 2^31
        "0.5e-2147483647", // scale 2^31
        "1.5e2147483648", // scale in range, exponent beyond an int (refused on JDK 17)
        "-1e99999999999999999999999",
        "1e-99999999999999999999999",
        "1e2147483647", // exponent fits an int but is beyond ±10000: never expanded
        "1e-2147483647",
        "12.5e2147483647",
        "1e10001",
        "1e-10001"
      })
  void anExponentOutsideTheCommonRangeIsKeptAsText(String text) {
    assertThat(new JsonNumber(text).exactValue()).isEqualTo(text);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "1e10000", // the bound itself
        "1e-10000",
        "12.5e10000",
        "1e00000000000000000002", // leading zeros in the exponent
        "-0.000",
        "26111500000123456789",
        "1.10",
        "1E+2"
      })
  void anExponentInsideTheCommonRangeIsAnExactBigDecimal(String text) {
    assertThat(new JsonNumber(text).exactValue()).isEqualTo(new BigDecimal(text));
  }

  @Test
  void readsEveryValueKindInInsertionOrder() {
    Object value =
        JsonReader.parse(
            " {\"z\":\"s\",\"y\":true,\"x\":false,\"w\":null,\"v\":[1,-0.5e-3,{}],\"u\":[]}\r\n\t");

    assertThat(value).isInstanceOf(LinkedHashMap.class);
    Map<?, ?> map = (Map<?, ?>) value;
    assertThat(new ArrayList<Object>(map.keySet())).containsExactly("z", "y", "x", "w", "v", "u");
    assertThat(map.get("z")).isEqualTo("s");
    assertThat(map.get("y")).isEqualTo(Boolean.TRUE);
    assertThat(map.get("x")).isEqualTo(Boolean.FALSE);
    assertThat(map.containsKey("w")).isTrue();
    assertThat(map.get("w")).isNull();
    assertThat(map.get("v")).isInstanceOf(ArrayList.class);
    assertThat(new ArrayList<Object>((List<?>) map.get("v")))
        .containsExactly(new JsonNumber("1"), new JsonNumber("-0.5e-3"), new LinkedHashMap<>());
    assertThat((List<?>) map.get("u")).isEmpty();
  }

  @Test
  void topLevelScalarsAreAllowed() {
    assertThat(JsonReader.parse("\"x\"")).isEqualTo("x");
    assertThat(JsonReader.parse("0")).isEqualTo(new JsonNumber("0"));
    assertThat(JsonReader.parse("null")).isNull();
  }

  @Test
  void duplicateKeyKeepsTheLastValueAtTheFirstPosition() {
    Map<?, ?> map = (Map<?, ?>) JsonReader.parse("{\"a\":1,\"a\":2}");
    assertThat(map).hasSize(1);
    assertThat(map.get("a")).isEqualTo(new JsonNumber("2"));

    Map<?, ?> ordered = (Map<?, ?>) JsonReader.parse("{\"a\":1,\"b\":2,\"a\":3}");
    assertThat(new ArrayList<Object>(ordered.keySet())).containsExactly("a", "b");
    assertThat(ordered.get("a")).isEqualTo(new JsonNumber("3"));
  }

  @Test
  void decodesEscapesAndSurrogatePairs() {
    assertThat(JsonReader.parse("\"\\\"\\\\\\/\\b\\f\\n\\r\\t\\u0041\\u00e9\""))
        .isEqualTo("\"\\/\b\f\n\r\tAé");
    assertThat(JsonReader.parse("\"\\ud83d\\ude00\"")).isEqualTo("\uD83D\uDE00");
    assertThat(JsonReader.parse("\"M&M é \u2028\"")).isEqualTo("M&M é \u2028");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        " ",
        "[NaN]",
        "[Infinity]",
        "[-Infinity]",
        "[1,]",
        "{\"a\":1,}",
        "[,1]",
        "{\"a\" 1}",
        "{a:1}",
        "{'a':1}",
        "\"\\ud800\\u12\"",
        "\"\\ud8\"",
        "\"\\u\"",
        "[01]",
        "[-]",
        "[1.]",
        "[.5]",
        "[1e]",
        "[+1]",
        "[0x10]",
        "\"a\tb\"",
        "\"\\x\"",
        "\"\\u12G4\"",
        "\"abc",
        "[1",
        "{\"a\":1",
        "tru",
        "nul",
        "[1] [2]",
        "[1]x",
        "\uFEFF[1]",
        "\u00A0[1]",
        "{\"a\":1}}"
      })
  void refusesInvalidJson(String text) {
    assertThatThrownBy(() -> JsonReader.parse(text))
        .isInstanceOf(JsonParseException.class)
        .hasMessageContaining("offset");
  }

  @Test
  void keepsLoneSurrogatesAsPythonAndJavaScriptDo() {
    // Escaped: the RFC grammar allows any \\uXXXX; the string holds the lone code unit.
    assertThat(JsonReader.parse("\"\\ud800\"")).isEqualTo(String.valueOf((char) 0xD800));
    assertThat(JsonReader.parse("\"\\udc00\"")).isEqualTo(String.valueOf((char) 0xDC00));
    assertThat(JsonReader.parse("\"\\ud800\\u0041\"")).isEqualTo((char) 0xD800 + "A");
    assertThat(JsonReader.parse("\"\\ud800x\"")).isEqualTo((char) 0xD800 + "x");
    assertThat(JsonReader.parse("\"\\udc00\\ud800\""))
        .isEqualTo("" + (char) 0xDC00 + (char) 0xD800);
    // Raw (only possible in a Java string, never after UTF-8 decoding): kept as well.
    assertThat(JsonReader.parse("\"a" + (char) 0xD800 + "b\""))
        .isEqualTo("a" + (char) 0xD800 + "b");
  }

  @Test
  void nestingDepthIsLimitedTo512() {
    assertThat(JsonReader.parse(nested(512))).isInstanceOf(List.class);
    assertThatThrownBy(() -> JsonReader.parse(nested(513)))
        .isInstanceOf(JsonParseException.class)
        .hasMessageContaining("depth");
    assertThatThrownBy(() -> JsonReader.parse("{\"a\":" + nested(512) + "}"))
        .isInstanceOf(JsonParseException.class);
  }

  @Test
  void theMessageNeverContainsTheInput() {
    String secret = "SECRETTOKEN123";
    for (String text :
        List.of(
            "{\"susertoken\":\"" + secret + "\",}",
            "{\"" + secret + "\":NaN}",
            "\"" + secret,
            "[\"" + secret + "\\q\"]",
            secret)) {
      assertThatThrownBy(() -> JsonReader.parse(text))
          .isInstanceOf(JsonParseException.class)
          .satisfies(
              e -> assertThat(e.getMessage()).doesNotContain(secret).doesNotContain("SECRET"));
    }
  }

  private static String nested(int depth) {
    char[] open = new char[depth];
    char[] close = new char[depth];
    Arrays.fill(open, '[');
    Arrays.fill(close, ']');
    return new String(open) + new String(close);
  }
}
