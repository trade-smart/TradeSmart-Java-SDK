package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The {@code login} service of {@code compose.yaml} passes the environment switch and the sandbox
 * values to the container (and only it: the shared list, which the live suites and the live-order
 * driver see, never carries them). A service's own {@code environment:} list replaces the shared
 * one in a YAML merge, so the login service repeats every shared name.
 */
class ComposeLoginServiceTest {

  private static final List<String> SWITCH =
      List.of(
          "TRADESMART_ENVIRONMENT",
          "TRADESMART_SANDBOX_CLIENT_ID",
          "TRADESMART_SANDBOX_APP_KEY",
          "TRADESMART_SANDBOX_SECRET_KEY",
          "TRADESMART_SANDBOX_ACCESS_TOKEN");

  private static List<String> lines() throws IOException {
    return Files.readAllLines(Path.of("compose.yaml"), StandardCharsets.UTF_8);
  }

  /** The {@code - NAME} items of the {@code environment:} list after line {@code from}. */
  private static List<String> environmentAfter(List<String> lines, int from) {
    int start = from;
    while (!lines.get(start).trim().equals("environment:")) {
      start++;
    }
    List<String> names = new ArrayList<>();
    for (int i = start + 1; i < lines.size(); i++) {
      String line = lines.get(i).trim();
      if (line.startsWith("#") || line.isEmpty()) {
        continue;
      }
      if (!line.startsWith("- ")) {
        break;
      }
      names.add(line.substring(2).trim());
    }
    return names;
  }

  private static int lineOf(List<String> lines, String text) {
    int at = lines.indexOf(text);
    assertThat(at).as(text).isNotNegative();
    return at;
  }

  @Test
  void theLoginServiceAloneGetsTheSwitchAndKeepsEverySharedName() throws IOException {
    List<String> lines = lines();
    List<String> shared = environmentAfter(lines, lineOf(lines, "x-sdk: &sdk"));
    List<String> login = environmentAfter(lines, lineOf(lines, "  login:"));

    assertThat(shared).isNotEmpty().doesNotContainAnyElementsOf(SWITCH);
    assertThat(login)
        .containsAll(shared)
        .containsAll(SWITCH)
        .doesNotContain("TRADESMART_SANDBOX_TOKEN_FILE");
    for (String service : List.of("  dev:", "  live:", "  jdk17:", "  jdk21:", "  jdk27:")) {
      int at = lineOf(lines, service);
      int next = at + 1;
      while (next < lines.size() && !lines.get(next).matches("  \\S.*:")) {
        next++;
      }
      assertThat(String.join("\n", lines.subList(at, next)))
          .as(service)
          .doesNotContain("TRADESMART_ENVIRONMENT");
    }
  }
}
