package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.support.TestEnvironment;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class IsolationTest {

  private static Path tempRoot() throws IOException {
    return Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
  }

  @Test
  void tokenFileIsInsideAnEmptyTempFolder() throws IOException {
    Map<String, String> env = TestEnvironment.current();
    Path tokenFile = Path.of(env.get("TRADESMART_TOKEN_FILE"));
    Path folder = tokenFile.getParent().toRealPath();

    assertThat(folder).startsWith(tempRoot());
    try (Stream<Path> entries = Files.list(folder)) {
      assertThat(entries).isEmpty();
    }
  }

  @Test
  void homeAndConfigFoldersPointInsideTheTempFolder() throws IOException {
    Map<String, String> env = TestEnvironment.current();
    for (String name :
        List.of(
            "HOME",
            "USERPROFILE",
            "APPDATA",
            "LOCALAPPDATA",
            "XDG_CONFIG_HOME",
            "XDG_CACHE_HOME")) {
      assertThat(env.get(name)).as(name).isNotNull();
      assertThat(Path.of(env.get(name)).toRealPath()).as(name).startsWith(tempRoot());
    }
  }

  @Test
  void otherTradesmartVariablesAreDropped() {
    Map<String, String> env = TestEnvironment.current();

    assertThat(
            env.keySet().stream()
                .filter(name -> name.startsWith("TRADESMART_"))
                .collect(Collectors.toList()))
        .containsExactly("TRADESMART_TOKEN_FILE");
  }

  @Test
  void environmentIsImmutable() {
    Map<String, String> env = TestEnvironment.current();

    assertThatThrownBy(() -> env.put("TRADESMART_ACCESS_TOKEN", "synthetic"))
        .isInstanceOf(UnsupportedOperationException.class);
  }
}
