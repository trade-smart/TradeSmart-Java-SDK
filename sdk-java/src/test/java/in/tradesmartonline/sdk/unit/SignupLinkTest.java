package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.impl.SignupLink;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The "open an account" link: one tagged URL per place it is shown, all built from {@link
 * SignupLink}, and never inside an exception message or a log line.
 */
class SignupLinkTest {

  private static final Pattern SIGNUP_URL =
      Pattern.compile("https://signup\\.tradesmartonline\\.in/[^\\s)\"'>\\]]*");
  private static final Path MAIN = Path.of("src", "main", "java");
  private static final Path LINK_SOURCE =
      MAIN.resolve(Path.of("in", "tradesmartonline", "sdk", "impl", "SignupLink.java"));
  // The login command is the one place that shows the link at run time.
  private static final Path CLI = MAIN.resolve(Path.of("in", "tradesmartonline", "sdk", "cli"));

  @Test
  void theUrlCarriesTheJavaTagsInTheSharedOrder() {
    assertThat(SignupLink.url("registry"))
        .isEqualTo(
            "https://signup.tradesmartonline.in/?utm_source=JavaSDK&utm_medium=Organic"
                + "&utm_campaign=SDK_Open_Demat&utm_content=registry&channel=Organic"
                + "&platform=web");
  }

  @Test
  void theKnownPlacesAreExactlyTheDocumentedOnes() {
    assertThat(SignupLink.PLACES)
        .containsExactlyInAnyOrder("registry", "readme", "getting_started", "cli");
  }

  @Test
  void anUnknownPlaceIsRefused() {
    assertThatThrownBy(() -> SignupLink.url("readmee"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("readmee");
  }

  @ParameterizedTest
  @CsvSource({
    "README.md, registry",
    "repo-root/README.md, readme",
    "docs/getting-started.md, getting_started"
  })
  void eachPageCarriesOnlyItsOwnTaggedLink(String file, String place) throws IOException {
    String text = Files.readString(Path.of(file), StandardCharsets.UTF_8);
    Set<String> found = new LinkedHashSet<>();
    Matcher m = SIGNUP_URL.matcher(text);
    while (m.find()) {
      found.add(m.group());
    }
    assertThat(found).as(file).containsExactly(SignupLink.url(place));
  }

  @Test
  void noOtherPublicTextCarriesTheLink() throws IOException {
    List<String> offenders = new ArrayList<>();
    for (Path file : publicDocs()) {
      String norm = file.toString().replace('\\', '/');
      if (norm.equals("README.md")
          || norm.equals("repo-root/README.md")
          || norm.equals("docs/getting-started.md")) {
        continue;
      }
      if (Files.readString(file, StandardCharsets.UTF_8).contains("signup.tradesmartonline")) {
        offenders.add(norm);
      }
    }
    assertThat(offenders).isEmpty();
  }

  /**
   * The login command shows the {@code cli} link (to a first-time user), built from {@link
   * SignupLink}, never a literal URL; no other place uses the {@code cli} tag.
   */
  @Test
  void theLoginCommandShowsTheCliLink() throws IOException {
    List<String> users = new ArrayList<>();
    try (Stream<Path> walk = Files.walk(CLI)) {
      for (Path file : walk.filter(p -> p.toString().endsWith(".java")).toList()) {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        assertThat(text).as(file.toString()).doesNotContain("signup.tradesmartonline");
        if (text.contains("SignupLink.url(\"cli\")")) {
          users.add(file.getFileName().toString());
        }
      }
    }
    assertThat(users).containsExactly("Login.java");
    assertThat(SignupLink.url("cli")).contains("&utm_content=cli&");
  }

  @Test
  void noExceptionMessageOrLogLineCarriesTheLink() throws IOException {
    List<Path> files;
    try (Stream<Path> walk = Files.walk(MAIN)) {
      files =
          walk.filter(p -> p.toString().endsWith(".java"))
              .filter(p -> !p.equals(LINK_SOURCE))
              .filter(p -> !p.startsWith(CLI))
              .toList();
    }
    assertThat(files).isNotEmpty();
    List<String> offenders = new ArrayList<>();
    for (Path file : files) {
      String text = Files.readString(file, StandardCharsets.UTF_8);
      if (text.contains("signup.tradesmartonline") || text.contains("SignupLink")) {
        offenders.add(file.toString());
      }
    }
    assertThat(offenders).isEmpty();
  }

  private static List<Path> publicDocs() throws IOException {
    List<Path> files = new ArrayList<>();
    for (String name : List.of("CHANGELOG.md", "CONTRIBUTING.md", "repo-root/CONTRIBUTING.md")) {
      files.add(Path.of(name));
    }
    for (String dir : List.of("docs", "examples")) {
      try (Stream<Path> walk = Files.walk(Path.of(dir))) {
        walk.filter(Files::isRegularFile).forEach(files::add);
      }
    }
    return files;
  }
}
