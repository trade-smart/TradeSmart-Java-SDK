package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.impl.instruments.Parser;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.junit.jupiter.api.Test;

/**
 * The compact rows of the streaming parser behave as the unmodifiable insertion-ordered maps they
 * replace, and its errors keep the order of a whole-file check (sdk-behaviour.md §8.3): not UTF-8
 * first, then a NUL character, then other CSV errors, wherever each one is in the file.
 */
class ScriptMasterRowsTest {

  private static List<Map<String, String>> parse(String text) {
    return Parser.parse(text.getBytes(StandardCharsets.UTF_8), "NSE_symbols.txt");
  }

  @Test
  void aRowIsAnUnmodifiableOrderedMap() {
    List<Map<String, String>> rows = parse("A,B,A,C\n1,2,3,4\n5,6\n");
    Map<String, String> full = rows.get(0);
    Map<String, String> expected = new LinkedHashMap<>();
    expected.put("A", "3"); // a duplicate name: the last column wins, at the first one's place
    expected.put("B", "2");
    expected.put("C", "4");
    assertThat(full).isEqualTo(expected).hasSameHashCodeAs(expected);
    assertThat(full).containsExactly(Map.entry("A", "3"), Map.entry("B", "2"), Map.entry("C", "4"));
    assertThat(full.toString()).isEqualTo(expected.toString());
    assertThat(full.get("D")).isNull();
    assertThat(full.get(null)).isNull();
    assertThat(full.containsKey("C")).isTrue();
    assertThat(full.getOrDefault("D", "-")).isEqualTo("-");
    assertThat(full.getOrDefault("A", "-")).isEqualTo("3");
    assertThat(full.isEmpty()).isFalse();

    Map<String, String> shorter = rows.get(1); // no key for the missing columns
    assertThat(shorter).hasSize(2).containsEntry("A", "5").containsEntry("B", "6");
    assertThat(shorter.containsKey("C")).isFalse();
    assertThat(shorter.keySet()).containsExactly("A", "B");

    Iterator<Map.Entry<String, String>> it = shorter.entrySet().iterator();
    it.next();
    it.next();
    assertThat(it.hasNext()).isFalse();
    assertThatThrownBy(it::next).isInstanceOf(NoSuchElementException.class);
    assertThatThrownBy(() -> shorter.entrySet().iterator().remove())
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void everyMutatorRefuses() {
    Map<String, String> row = parse("A,B\n1,2\n").get(0);
    List<Runnable> mutators =
        List.of(
            () -> row.put("A", "x"),
            () -> row.remove("A"),
            () -> row.putAll(Map.of("A", "x")),
            row::clear,
            () -> row.putIfAbsent("C", "x"),
            () -> row.remove("A", "1"),
            () -> row.replace("A", "1", "x"),
            () -> row.replace("A", "x"),
            () -> row.replaceAll((k, v) -> v),
            () -> row.computeIfAbsent("C", k -> "x"),
            () -> row.computeIfPresent("A", (k, v) -> v),
            () -> row.compute("A", (k, v) -> v),
            () -> row.merge("A", "x", (a, b) -> a),
            () -> row.entrySet().iterator().next().setValue("x"));
    for (Runnable mutator : mutators) {
      assertThatThrownBy(mutator::run).isInstanceOf(UnsupportedOperationException.class);
    }
    assertThat(row).containsEntry("A", "1").containsEntry("B", "2");
  }

  @Test
  void repeatedValuesAreShared() {
    List<Map<String, String>> rows = parse("Exchange,Token\nNSE,1\nNSE,2\n");
    assertThat(rows.get(1).get("Exchange")).isSameAs(rows.get(0).get("Exchange"));
  }

  @Test
  void aFileThatIsNotUtf8IsReportedSoEvenAfterACsvError() {
    // A field over the limit first, then (far later) bytes that are not UTF-8.
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    bytes.writeBytes("A\n".getBytes(StandardCharsets.UTF_8));
    bytes.writeBytes("x".repeat(200_000).getBytes(StandardCharsets.UTF_8));
    bytes.writeBytes("\n".repeat(300_000).getBytes(StandardCharsets.UTF_8));
    bytes.write(0xff);
    assertThatThrownBy(() -> Parser.parse(bytes.toByteArray(), "NSE_symbols.txt"))
        .isInstanceOf(ResponseParseException.class)
        .hasMessageContaining("is not valid UTF-8 text");
  }

  @Test
  void aNulLaterInTheFileWinsOverALongField() {
    String text = "A\n" + "x".repeat(200_000) + "\n".repeat(300_000) + "y\0\n";
    assertThatThrownBy(() -> parse(text))
        .isInstanceOf(ResponseParseException.class)
        .hasMessageContaining("(line contains NUL)");
    assertThatThrownBy(() -> parse("A\n" + "x".repeat(200_000) + "\n"))
        .isInstanceOf(ResponseParseException.class)
        .hasMessageContaining("field larger than field limit (131072)");
  }

  @Test
  void aTruncatedUtf8SequenceAtTheEndIsNotUtf8() {
    byte[] text = "A\n€".getBytes(StandardCharsets.UTF_8);
    byte[] cut = Arrays.copyOf(text, text.length - 1);
    assertThatThrownBy(() -> Parser.parse(cut, "NSE_symbols.txt"))
        .isInstanceOf(ResponseParseException.class)
        .hasMessageContaining("is not valid UTF-8 text");
  }
}
