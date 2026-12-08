package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.Rejections;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code rejection_texts.json}: the rejection-reason classifier (sdk-behaviour.md §4.2.2). The file
 * is hand-written with its own case shape ({@code name}, {@code text}, {@code expected_kind}), read
 * as UTF-8 with the SDK's own JSON reader; a {@code null} text is the absent value.
 */
class RejectionTextsVectorsTest {

  private static final Path FILE =
      Path.of("..", "specifications", "conformance", "rejection_texts.json");

  private static List<?> cases() {
    try {
      Map<?, ?> root = (Map<?, ?>) JsonReader.parse(Files.readString(FILE, StandardCharsets.UTF_8));
      return (List<?>) root.get("cases");
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read conformance vector file " + FILE, e);
    }
  }

  static Stream<Arguments> vectors() {
    return cases().stream()
        .map(item -> (Map<?, ?>) item)
        .map(c -> Arguments.of(c.get("name"), c.get("text"), c.get("expected_kind")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("vectors")
  void vector(String name, String text, String expectedKind) {
    assertThat(Rejections.kind(text)).isEqualTo(expectedKind);
  }

  @Test
  void everyCaseHasExactlyItsThreeKeys() {
    for (Object item : cases()) {
      VectorFiles.assertKeys(
          "a case of rejection_texts.json", item, "name", "text", "expected_kind");
    }
  }

  @Test
  void theFileCoversPositiveNegativeAndAbsentTexts() {
    List<Map<?, ?>> all = cases().stream().<Map<?, ?>>map(c -> (Map<?, ?>) c).toList();
    assertThat(all).anyMatch(c -> "price_band".equals(c.get("expected_kind")));
    assertThat(all).anyMatch(c -> c.get("expected_kind") == null);
    assertThat(all).anyMatch(c -> c.get("text") == null);
    assertThat(all).anyMatch(c -> "".equals(c.get("text")));
  }
}
