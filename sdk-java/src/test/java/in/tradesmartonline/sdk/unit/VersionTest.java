package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.Version;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class VersionTest {

  /**
   * The places a page names this SDK's version: the artifact or jar ({@code tradesmart:2.1.1},
   * {@code tradesmart-2.1.1.jar}), the User-Agent ({@code tradesmart-java/2.1.1}), "Version 2.1.1"
   * (bold or not), the Maven {@code <version>} of the {@code tradesmart} artifact and a value shown
   * for {@code Version.VERSION}. Other version numbers (dependencies, the Maven wrapper) do not
   * match.
   */
  private static final List<Pattern> MENTIONS =
      List.of(
          Pattern.compile("\\btradesmart(?:-java)?[-:/](\\d+\\.\\d+\\.\\d+)"),
          Pattern.compile("\\bVersion \\**(\\d+\\.\\d+\\.\\d+)"),
          Pattern.compile(
              "<artifactId>tradesmart</artifactId>\\s*<version>(\\d+\\.\\d+\\.\\d+)</version>"),
          Pattern.compile("\\bVersion\\.VERSION\\b[^\\d\\n]*(\\d+\\.\\d+\\.\\d+)"));

  @Test
  void theVersionIs210() {
    assertThat(Version.VERSION).isEqualTo("2.1.1");
  }

  @Test
  void versionEqualsThePomVersion() throws IOException {
    Properties properties = new Properties();
    try (InputStream in = VersionTest.class.getResourceAsStream("/version.properties")) {
      assertThat(in).as("version.properties on the test class path").isNotNull();
      properties.load(in);
    }
    String pomVersion = properties.getProperty("version");

    assertThat(pomVersion).as("filtered POM version").isNotBlank().doesNotContain("${");
    assertThat(Version.VERSION).isEqualTo(pomVersion);
  }

  /** Every page and example that names the SDK's version names {@code Version.VERSION}. */
  @Test
  void everyVersionMentionInTheDocsIsTheCurrentVersion() throws IOException {
    List<Path> files = new ArrayList<>();
    for (String name :
        List.of(
            "README.md", "CONTRIBUTING.md", "repo-root/README.md", "repo-root/CONTRIBUTING.md")) {
      files.add(Path.of(name));
    }
    for (String folder : List.of("docs", "examples")) {
      try (Stream<Path> walk = Files.walk(Path.of(folder))) {
        walk.filter(Files::isRegularFile).sorted().forEach(files::add);
      }
    }
    List<String> seen = new ArrayList<>();
    List<String> stale = new ArrayList<>();
    for (Path file : files) {
      String text = Files.readString(file, StandardCharsets.UTF_8);
      for (Pattern pattern : MENTIONS) {
        Matcher m = pattern.matcher(text);
        while (m.find()) {
          String where = file.toString().replace('\\', '/') + ": " + m.group();
          seen.add(where);
          if (!m.group(1).equals(Version.VERSION)) {
            stale.add(where);
          }
        }
      }
    }
    assertThat(seen).as("version mentions found").hasSizeGreaterThanOrEqualTo(10);
    assertThat(stale).isEmpty();
  }

  @Test
  void theMentionPatternsSkipOtherVersionNumbers() {
    for (String other :
        List.of(
            "maven-wrapper-3.3.4.jar",
            "<artifactId>slf4j-api</artifactId>\n  <version>2.0.17</version>",
            "slf4j-api-2.0.17.jar",
            "TradeSmart SDK behaviour 2.0 — required")) {
      for (Pattern pattern : MENTIONS) {
        assertThat(pattern.matcher(other).find()).as("%s / %s", pattern, other).isFalse();
      }
    }
  }
}
