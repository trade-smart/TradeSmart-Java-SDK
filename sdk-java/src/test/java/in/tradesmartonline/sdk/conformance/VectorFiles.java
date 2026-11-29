package in.tradesmartonline.sdk.conformance;

import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Loads a shared conformance vector file from {@code ../specifications/conformance/} (see its
 * README) with the SDK's own JSON reader, so the vectors also test it: objects become {@code
 * LinkedHashMap}, arrays {@code ArrayList}, numbers {@code JsonNumber} (exact text), then {@code
 * String}, {@code Boolean} and {@code null}.
 */
public final class VectorFiles {

  private static final Path FOLDER = Path.of("..", "specifications", "conformance");

  private VectorFiles() {}

  /**
   * One vector file. {@code tolerance} is {@code null} when the file's tolerance is empty (exact).
   */
  public record VectorFile(
      String description, String source, @Nullable Tolerance tolerance, List<VectorCase> cases) {}

  /** One case: its name and the parsed {@code input} and {@code expected} values. */
  public record VectorCase(String name, @Nullable Object input, @Nullable Object expected) {}

  /**
   * The allowed differences of a file (README "Tolerances"); a missing key is {@code null}, to be
   * read as 0.
   */
  public record Tolerance(
      @Nullable BigDecimal abs, @Nullable BigDecimal rel, @Nullable BigDecimal decimalAbs) {}

  /**
   * Loads {@code file} (a name such as {@code "checksum.json"}).
   *
   * @throws UncheckedIOException when the file cannot be read
   */
  public static VectorFile load(String file) {
    String text;
    try {
      text = Files.readString(FOLDER.resolve(file), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read conformance vector file " + file, e);
    }
    Map<?, ?> root = (Map<?, ?>) JsonReader.parse(text);
    List<VectorCase> cases = new ArrayList<>();
    for (Object item : (List<?>) root.get("cases")) {
      Map<?, ?> c = (Map<?, ?>) item;
      cases.add(new VectorCase((String) c.get("name"), c.get("input"), c.get("expected")));
    }
    return new VectorFile(
        (String) root.get("description"),
        (String) root.get("source"),
        tolerance((Map<?, ?>) root.get("tolerance")),
        Collections.unmodifiableList(cases));
  }

  /**
   * The README's "the set of keys must match exactly": {@code object} has exactly {@code keys}, so
   * a key the test does not read fails the case instead of being ignored.
   *
   * @param what the object, for the message (such as {@code "expected"})
   * @param object a JSON object of the file
   * @param keys its keys, in any order
   */
  public static void assertKeys(String what, @Nullable Object object, String... keys) {
    org.assertj.core.api.Assertions.assertThat(object).as(what).isInstanceOf(Map.class);
    org.assertj.core.api.Assertions.assertThat(
            ((Map<?, ?>) object).keySet().stream().map(String::valueOf).toList())
        .as("the keys of %s", what)
        .containsExactlyInAnyOrder(keys);
  }

  private static @Nullable Tolerance tolerance(@Nullable Map<?, ?> map) {
    if (map == null || map.isEmpty()) {
      return null;
    }
    return new Tolerance(
        decimal(map.get("abs")), decimal(map.get("rel")), decimal(map.get("decimal_abs")));
  }

  /** A JSON number, or a decimal string such as {@code "1e-12"}. */
  private static @Nullable BigDecimal decimal(@Nullable Object value) {
    if (value == null) {
      return null;
    }
    String text = value instanceof JsonNumber number ? number.text() : (String) value;
    return new BigDecimal(text);
  }
}
