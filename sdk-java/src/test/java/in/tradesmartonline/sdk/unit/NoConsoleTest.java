package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** The SDK logs through SLF4J only; it never writes to the console (the cli package excepted). */
class NoConsoleTest {

  private static final List<String> FORBIDDEN =
      List.of("System.out", "System.err", "printStackTrace");
  private static final Path MAIN = Path.of("src", "main", "java");
  private static final Path CLI = MAIN.resolve(Path.of("in", "tradesmartonline", "sdk", "cli"));

  @Test
  void mainSourcesNeverWriteToTheConsole() throws IOException {
    List<Path> files;
    try (Stream<Path> walk = Files.walk(MAIN)) {
      files =
          walk.filter(p -> p.toString().endsWith(".java")).filter(p -> !p.startsWith(CLI)).toList();
    }
    assertThat(files).as("main sources scanned").isNotEmpty();

    List<String> offenders = new ArrayList<>();
    for (Path file : files) {
      String text = Files.readString(file, StandardCharsets.UTF_8);
      for (String word : FORBIDDEN) {
        if (text.contains(word)) {
          offenders.add(file + ": " + word);
        }
      }
    }
    assertThat(offenders).isEmpty();
  }
}
