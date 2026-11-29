package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.Secret;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.auth.Expiry;
import in.tradesmartonline.sdk.impl.auth.StoredLogin;
import in.tradesmartonline.sdk.impl.auth.TokenFile;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.json.JsonWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code token_file.json}: the timestamps the writer stores, and the forms the reader accepts or
 * refuses (sdk-behaviour.md §6.5). A read case writes the given texts into a token file with a
 * synthetic client id and token, then loads it.
 */
class TokenFileVectorsTest {

  @TempDir Path dir;

  static Stream<Arguments> cases() {
    return VectorFiles.load("token_file.json").cases().stream().map(c -> Arguments.of(c.name(), c));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c) throws IOException {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    Path file = dir.resolve("token.json");
    switch ((String) input.get("function")) {
      case "write" -> {
        OffsetDateTime issued = OffsetDateTime.parse((String) input.get("issued_at"));
        TokenFile.write(
            file,
            new StoredLogin("SYNTH01", Secret.of("synthetic-token"), issued, Expiry.next(issued)));
        Map<?, ?> stored =
            (Map<?, ?>) JsonReader.parse(Files.readString(file, StandardCharsets.UTF_8));
        assertThat(stored).isNotNull();
        assertThat(stored.get("issued_at")).isEqualTo(expected.get("issued_at"));
        assertThat(stored.get("expires_at")).isEqualTo(expected.get("expires_at"));
        assertThat(stored.get("client_id")).isEqualTo("SYNTH01");
        assertThat(stored.get("access_token")).isEqualTo("synthetic-token");
      }
      case "read" -> {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("client_id", "SYNTH01");
        content.put("access_token", "synthetic-token");
        content.put("issued_at", input.get("issued_at"));
        content.put("expires_at", input.get("expires_at"));
        Files.writeString(file, JsonWriter.write(content), StandardCharsets.UTF_8);
        if (Files.getFileAttributeView(file, PosixFileAttributeView.class) != null) {
          Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        }
        if (expected.containsKey("error")) {
          assertThat(expected.get("error")).isEqualTo("invalid");
          assertThatThrownBy(() -> TokenFile.read(file, Clock.systemUTC()))
              .isExactlyInstanceOf(ConfigurationException.class)
              .hasMessageContaining(file.toString())
              .hasMessageNotContaining("synthetic-token");
          return;
        }
        Optional<StoredLogin> login = TokenFile.read(file, Clock.systemUTC());
        assertThat(login).isPresent();
        StoredLogin got = login.orElseThrow();
        assertThat(got.clientId()).isEqualTo("SYNTH01");
        assertThat(got.accessToken().reveal()).isEqualTo("synthetic-token");
        // The instants read (fractions beyond microseconds truncated), at any offset.
        assertThat(got.issuedAt().toInstant())
            .isEqualTo(OffsetDateTime.parse((String) expected.get("issued_at")).toInstant());
        assertThat(got.expiresAt().toInstant())
            .isEqualTo(OffsetDateTime.parse((String) expected.get("expires_at")).toInstant());
      }
      default -> throw new AssertionError("unknown function in " + name);
    }
  }
}
