package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.impl.instruments.Parser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code script_master_parse.json} (§8.3): script-master text to header-keyed rows, or {@code
 * ResponseParseError} (HTTP status 200, empty body) for a file that is not UTF-8 text or not valid
 * CSV. Each case runs through the file parser ({@link Parser#load}), the path every caller takes.
 */
class ScriptMasterParseVectorsTest {

  private static final String FILE = "script_master_parse.json";

  @TempDir Path dir;

  static Stream<Arguments> cases() {
    return VectorFiles.load(FILE).cases().stream().map(c -> Arguments.of(c.name(), c));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c) throws Exception {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    byte[] bytes =
        input.containsKey("bytes_hex")
            ? HexFormat.of().parseHex((String) input.get("bytes_hex"))
            : ((String) input.get("text")).getBytes(StandardCharsets.UTF_8);
    Path file = dir.resolve("NSE_symbols.txt");
    Files.write(file, bytes);

    if (expected.containsKey("error")) {
      assertThat(expected.get("error")).isEqualTo("ResponseParseError");
      assertThatThrownBy(() -> Parser.load(file))
          .isInstanceOfSatisfying(
              ResponseParseException.class,
              e -> {
                assertThat(e.httpStatus()).isEqualTo(200);
                assertThat(e.body()).isEmpty();
                assertThat(e.endpoint()).isEqualTo("script_master");
                assertThat(e.getMessage())
                    .contains("NSE_symbols.txt")
                    .contains("delete it and download the instruments again");
                assertThat(e.getCause()).isNull();
              });
      return;
    }
    List<Map<String, String>> rows = Parser.load(file);
    assertThat(rows).isEqualTo(expected.get("rows"));
    assertThat(Parser.parse(bytes, "NSE_symbols.txt")).isEqualTo(rows);
  }
}
