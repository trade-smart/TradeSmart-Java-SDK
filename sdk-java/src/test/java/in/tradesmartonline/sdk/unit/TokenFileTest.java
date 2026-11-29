package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.Secret;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.auth.EnvResolver;
import in.tradesmartonline.sdk.impl.auth.Expiry;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.impl.auth.ResolvedCredentials;
import in.tradesmartonline.sdk.impl.auth.StoredLogin;
import in.tradesmartonline.sdk.impl.auth.TokenFile;
import in.tradesmartonline.sdk.impl.auth.TokenText;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.support.TestEnvironment;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The shared token file (sdk-behaviour.md §6.5): location rules with the platform injected, the
 * read checks and the atomic write.
 */
class TokenFileTest {

  private static final OffsetDateTime ISSUED = OffsetDateTime.parse("2026-11-10T09:15:30+05:30");
  private static final Clock NOW =
      Clock.fixed(Instant.parse("2026-11-10T05:00:00Z"), ZoneOffset.UTC);

  @TempDir Path dir;

  /** The isolated test environment with {@code overrides} applied ({@code null} removes). */
  private static Function<String, @Nullable String> env(@Nullable String... overrides) {
    Map<String, @Nullable String> map = new HashMap<>(TestEnvironment.current());
    for (int i = 0; i < overrides.length; i += 2) {
      String name = overrides[i];
      assertThat(name).isNotNull();
      if (overrides[i + 1] == null) {
        map.remove(name);
      } else {
        map.put(name, overrides[i + 1]);
      }
    }
    return map::get;
  }

  private static String home(String variable) {
    return TestEnvironment.current().get(variable);
  }

  private static boolean posix(Path path) {
    return Files.getFileAttributeView(path, PosixFileAttributeView.class) != null;
  }

  private Path writeJson(Path file, String json) throws IOException {
    Files.writeString(file, json, StandardCharsets.UTF_8);
    if (posix(file)) {
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    }
    return file;
  }

  private static String login(String token) {
    return "{\"client_id\": \"SYNTH01\", \"access_token\": \""
        + token
        + "\", \"issued_at\": \"2026-11-10T09:15:30+05:30\","
        + " \"expires_at\": \"2026-11-11T06:00:00+05:30\"}";
  }

  // ---- location --------------------------------------------------------------------------------

  @Test
  void windowsWithoutAppdataFallsBackToTheProfileRoamingFolder() {
    Path path =
        TokenFile.resolvePath(
            env("TRADESMART_TOKEN_FILE", null, "APPDATA", null), Platform.WINDOWS, dir);
    assertThat(path)
        .isEqualTo(Path.of(home("USERPROFILE"), "AppData", "Roaming", "tradesmart", "token.json"));
  }

  @Test
  void windowsUsesAppdata() {
    Path path = TokenFile.resolvePath(env("TRADESMART_TOKEN_FILE", null), Platform.WINDOWS, dir);
    assertThat(path).isEqualTo(Path.of(home("APPDATA"), "tradesmart", "token.json"));
  }

  @Test
  void windowsExpandsATildeWithABackslash() {
    Path path =
        TokenFile.resolvePath(
            env("TRADESMART_TOKEN_FILE", "~\\sub\\tok.json"), Platform.WINDOWS, dir);
    assertThat(path).isEqualTo(Path.of(home("USERPROFILE"), "sub", "tok.json"));
  }

  @Test
  void posixExpandsATildeAndUsesHome() {
    Path path =
        TokenFile.resolvePath(env("TRADESMART_TOKEN_FILE", " ~/tok.json\n"), Platform.POSIX, dir);
    assertThat(path).isEqualTo(Path.of(home("HOME"), "tok.json"));
    assertThat(TokenFile.resolvePath(env("TRADESMART_TOKEN_FILE", "~"), Platform.POSIX, dir))
        .isEqualTo(Path.of(home("HOME")));
  }

  @Test
  void posixDefaultIsXdgConfigHomeThenDotConfig() {
    assertThat(TokenFile.resolvePath(env("TRADESMART_TOKEN_FILE", null), Platform.POSIX, dir))
        .isEqualTo(Path.of(home("XDG_CONFIG_HOME"), "tradesmart", "token.json"));
    assertThat(
            TokenFile.resolvePath(
                env("TRADESMART_TOKEN_FILE", "  ", "XDG_CONFIG_HOME", null), Platform.POSIX, dir))
        .isEqualTo(Path.of(home("HOME"), ".config", "tradesmart", "token.json"));
  }

  @Test
  void theRealUserHomeIsNeverConsulted() {
    Path fakeHome = dir.resolve("fake-home");
    Path posixPath =
        TokenFile.resolvePath(
            env(
                "TRADESMART_TOKEN_FILE",
                null,
                "XDG_CONFIG_HOME",
                null,
                "HOME",
                fakeHome.toString()),
            Platform.POSIX,
            dir);
    assertThat(posixPath).isEqualTo(fakeHome.resolve(".config/tradesmart/token.json"));
    Path windowsPath =
        TokenFile.resolvePath(
            env("TRADESMART_TOKEN_FILE", null, "APPDATA", null, "USERPROFILE", fakeHome.toString()),
            Platform.WINDOWS,
            dir);
    assertThat(windowsPath).isEqualTo(fakeHome.resolve("AppData/Roaming/tradesmart/token.json"));
  }

  /**
   * The proof that {@code user.home} is never a fallback: without the home variable, a location
   * that needs the home folder fails instead of using the JVM's home (which, in the test
   * containers, holds a real saved login).
   */
  @Test
  void aMissingHomeIsAConfigurationErrorWhenTheHomeIsNeeded() {
    assertThatThrownBy(
            () ->
                TokenFile.resolvePath(
                    env("TRADESMART_TOKEN_FILE", null, "XDG_CONFIG_HOME", null, "HOME", null),
                    Platform.POSIX,
                    dir))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessageContaining("HOME");
    assertThatThrownBy(
            () ->
                TokenFile.resolvePath(
                    env(
                        "TRADESMART_TOKEN_FILE",
                        "~\\tok.json",
                        "USERPROFILE",
                        " ",
                        // A Windows runner also sets these, which the SDK uses as the home.
                        "HOMEDRIVE",
                        null,
                        "HOMEPATH",
                        null),
                    Platform.WINDOWS,
                    dir))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessageContaining("USERPROFILE");
  }

  /**
   * A path the file system rejects (on Windows: {@code set TRADESMART_TOKEN_FILE="C:\...\tok.json"}
   * keeps the quotes; here a NUL character, which every file system rejects) is a configuration
   * error that does not repeat the value, not an {@code InvalidPathException}.
   */
  @Test
  void aTokenFilePathTheFileSystemRejectsIsAConfigurationErrorWithoutTheValue() {
    for (Platform platform : Platform.values()) {
      assertThatThrownBy(
              () ->
                  TokenFile.resolvePath(
                      env("TRADESMART_TOKEN_FILE", "zq\u0000x/tok.json"), platform, dir))
          .isExactlyInstanceOf(ConfigurationException.class)
          .hasMessageStartingWith("TRADESMART_TOKEN_FILE is not a valid path")
          .hasMessageNotContaining("zq");
    }
    assertThatThrownBy(
            () ->
                TokenFile.resolvePath(
                    env("TRADESMART_TOKEN_FILE", null, "XDG_CONFIG_HOME", "zq\u0000x"),
                    Platform.POSIX,
                    dir))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessageNotContaining("zq");
  }

  /**
   * {@code TRADESMART_TOKEN_FILE=~/tok.json} is a valid value: when the home folder variable used
   * for the {@code ~} holds a path the file system rejects, the message names that variable, not
   * {@code TRADESMART_TOKEN_FILE}, and never repeats the value.
   */
  @Test
  void anInvalidHomeFolderUnderATildeTokenFileIsNamedInTheMessage() {
    assertThatThrownBy(
            () ->
                TokenFile.resolvePath(
                    env("TRADESMART_TOKEN_FILE", "~/tok.json", "HOME", "zq\u0000x"),
                    Platform.POSIX,
                    dir))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessageStartingWith("HOME is not a valid path")
        .hasMessageNotContaining("TRADESMART_TOKEN_FILE is not")
        .hasMessageNotContaining("zq");
    assertThatThrownBy(
            () ->
                TokenFile.resolvePath(
                    env("TRADESMART_TOKEN_FILE", "~\\tok.json", "USERPROFILE", "zq\u0000x"),
                    Platform.WINDOWS,
                    dir))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessageStartingWith("USERPROFILE is not a valid path")
        .hasMessageNotContaining("zq");
    assertThatThrownBy(
            () ->
                TokenFile.resolvePath(
                    env(
                        "TRADESMART_TOKEN_FILE",
                        "~",
                        "USERPROFILE",
                        null,
                        "HOMEDRIVE",
                        "C:",
                        "HOMEPATH",
                        "\\zq\u0000x"),
                    Platform.WINDOWS,
                    dir))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessageStartingWith("HOMEDRIVE and HOMEPATH are not a valid path")
        .hasMessageNotContaining("zq");
  }

  /** Without {@code TRADESMART_TOKEN_FILE}, the folder variable that is invalid is named too. */
  @Test
  void anInvalidConfigFolderVariableIsNamedInTheMessage() {
    assertThatThrownBy(
            () ->
                TokenFile.resolvePath(
                    env("TRADESMART_TOKEN_FILE", null, "XDG_CONFIG_HOME", "zq\u0000x"),
                    Platform.POSIX,
                    dir))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessageStartingWith("XDG_CONFIG_HOME is not a valid path")
        .hasMessageNotContaining("zq");
    assertThatThrownBy(
            () ->
                TokenFile.resolvePath(
                    env("TRADESMART_TOKEN_FILE", null, "APPDATA", "zq\u0000x"),
                    Platform.WINDOWS,
                    dir))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessageStartingWith("APPDATA is not a valid path")
        .hasMessageNotContaining("zq");
  }

  @Test
  void aRelativePathIsMadeAbsoluteAgainstTheInjectedCwd() {
    Path cwd = dir.resolve("work");
    for (Platform platform : Platform.values()) {
      Path path =
          TokenFile.resolvePath(env("TRADESMART_TOKEN_FILE", "conf/../tok.json"), platform, cwd);
      assertThat(path).isEqualTo(cwd.resolve("tok.json"));
      assertThat(path.isAbsolute()).isTrue();
    }
  }

  @Test
  void anAbsolutePathIsKept() {
    Path file = dir.resolve("abs.json");
    assertThat(
            TokenFile.resolvePath(
                env("TRADESMART_TOKEN_FILE", file.toString()), Platform.current(), dir))
        .isEqualTo(file);
  }

  @Test
  @DisabledOnOs(OS.WINDOWS) // creating a symbolic link needs a privilege on Windows
  void aSymbolicLinkIsKeptAsGivenAndReadThrough() throws IOException {
    Path real = writeJson(dir.resolve("real.json"), login("synthetic-token"));
    Path link = Files.createSymbolicLink(dir.resolve("link.json"), real);
    Path path =
        TokenFile.resolvePath(env("TRADESMART_TOKEN_FILE", link.toString()), Platform.POSIX, dir);
    assertThat(path).isEqualTo(link);
    assertThat(TokenFile.read(path, NOW)).isPresent();
  }

  // ---- read ----------------------------------------------------------------------------------

  @Test
  void noFileIsNoSavedLogin() {
    assertThat(TokenFile.read(dir.resolve("absent.json"), NOW)).isEmpty();
  }

  @Test
  void aTokenWithATrailingCrLfIsReadFine() throws IOException {
    Path file = writeJson(dir.resolve("t.json"), login("synthetic-token\\r\\n"));
    StoredLogin got = TokenFile.read(file, NOW).orElseThrow();
    assertThat(got.accessToken().reveal()).isEqualTo("synthetic-token");
    assertThat(got.clientId()).isEqualTo("SYNTH01");
    assertThat(got.toString()).doesNotContain("synthetic-token");
  }

  /** Fields are stripped of Python's whitespace set (no-break and narrow spaces, NEL included). */
  @Test
  void fieldsAreStrippedOfPythonWhitespace() throws IOException {
    String json =
        "{\"client_id\": \"\\u00a0SYNTH01\\u202f\", \"access_token\": \"\\u2007synthetic-token\\u0085\","
            + " \"issued_at\": \"2026-11-10T09:15:30+05:30\","
            + " \"expires_at\": \"2026-11-11T06:00:00+05:30\"}";
    StoredLogin got = TokenFile.read(writeJson(dir.resolve("ws.json"), json), NOW).orElseThrow();
    assertThat(got.clientId()).isEqualTo("SYNTH01");
    assertThat(got.accessToken().reveal()).isEqualTo("synthetic-token");
    Path blank = writeJson(dir.resolve("blank.json"), login("\\u00a0\\u2007"));
    assertThatThrownBy(() -> TokenFile.read(blank, NOW))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessageContaining("has no usable 'access_token'");
  }

  @Test
  void aTokenWithANonAsciiCharacterIsRefusedWithoutShowingIt() throws IOException {
    Path file = writeJson(dir.resolve("t.json"), login("synthétic-tok"));
    Function<String, @Nullable String> environment = env("TRADESMART_TOKEN_FILE", file.toString());
    // The file and fromEnv's resolution accept it (as in Python, §6.3: the stream classes do not
    // check the token); the REST client refuses it when the token is set (TokenText).
    ResolvedCredentials resolved =
        EnvResolver.resolve(
            environment, Platform.current(), dir, NOW, EnvResolver.Kind.CLIENT, true);
    AccessToken token = resolved.savedToken();
    assertThat(token).isNotNull();
    assertThatThrownBy(() -> TokenText.requireSendable(token.accessToken().reveal()))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage(TokenText.UNSENDABLE)
        .hasMessageNotContaining("synth");
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void aFileOpenToGroupOrOthersIsRefusedOnPosix() throws IOException {
    Path file = writeJson(dir.resolve("t.json"), login("synthetic-token"));
    assumeTrue(posix(file));
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
    assertThatThrownBy(() -> TokenFile.read(file, NOW))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage(
            "the saved login at "
                + file
                + " has unsafe permissions (group or others can access it); delete it and log"
                + " in again, or restrict it with chmod 600");
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void aFileOwnedByAnotherUserIsRefusedOnPosix() throws IOException {
    Path file = writeJson(dir.resolve("t.json"), login("synthetic-token"));
    assumeTrue(posix(file));
    try {
      Files.setAttribute(file, "unix:uid", 4242); // needs root (the test containers run as root)
    } catch (IOException | UnsupportedOperationException | SecurityException e) {
      assumeTrue(false, "cannot change the owner here");
    }
    assertThatThrownBy(() -> TokenFile.read(file, NOW))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage(
            "the saved login at " + file + " is owned by another user; delete it and log in again");
  }

  @Test
  void aFileSystemWithoutPosixAttributesSkipsThePermissionCheck() throws IOException {
    Path zip = dir.resolve("no-posix.zip");
    try (FileSystem fs =
        FileSystems.newFileSystem(URI.create("jar:" + zip.toUri()), Map.of("create", "true"))) {
      Path file = fs.getPath("/token.json");
      Files.writeString(file, login("synthetic-token"), StandardCharsets.UTF_8);
      assertThat(Files.getFileAttributeView(file, PosixFileAttributeView.class)).isNull();
      assertThat(TokenFile.read(file, NOW)).isPresent();
    }
  }

  @Test
  void unusableFilesAreRefusedNamingTheFileNeverItsContent() throws IOException {
    Map<String, String> cases =
        Map.of(
            "not JSON synthetic-token",
            "is not valid JSON",
            "[\"synthetic-token\"]",
            "is not a JSON object",
            "{\"client_id\": \"SYNTH01\", \"access_token\": \"synthetic-token\","
                + " \"issued_at\": \"2026-11-10T09:15:30+05:30\"}",
            "has no usable 'expires_at'",
            "{\"client_id\": \" \", \"access_token\": \"synthetic-token\","
                + " \"issued_at\": \"2026-11-10T09:15:30+05:30\","
                + " \"expires_at\": \"2026-11-11T06:00:00+05:30\"}",
            "has no usable 'client_id'",
            "{\"client_id\": \"SYNTH01\", \"access_token\": 12345,"
                + " \"issued_at\": \"2026-11-10T09:15:30+05:30\","
                + " \"expires_at\": \"2026-11-11T06:00:00+05:30\"}",
            "has no usable 'access_token'",
            "{\"client_id\": \"SYNTH01\", \"access_token\": \"synthetic-token\","
                + " \"issued_at\": \"2026-13-10T09:15:30+05:30\","
                + " \"expires_at\": \"2026-11-11T06:00:00+05:30\"}",
            "has an invalid 'issued_at'");
    int i = 0;
    for (Map.Entry<String, String> c : cases.entrySet()) {
      Path file = writeJson(dir.resolve("bad" + i++ + ".json"), c.getKey());
      assertThatThrownBy(() -> TokenFile.read(file, NOW))
          .isExactlyInstanceOf(ConfigurationException.class)
          .hasMessage("the saved login at " + file + " " + c.getValue())
          .hasMessageNotContaining("synthetic-token");
    }
  }

  @Test
  void invalidUtf8AndAFolderCannotBeRead() throws IOException {
    Path file = dir.resolve("bin.json");
    Files.write(file, new byte[] {'{', (byte) 0xff, '}'});
    if (posix(file)) {
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    }
    assertThatThrownBy(() -> TokenFile.read(file, NOW))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage("the saved login at " + file + " cannot be read");
    Path folder = Files.createDirectory(dir.resolve("folder.json"));
    assertThatThrownBy(() -> TokenFile.read(folder, NOW))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage("the saved login at " + folder + " cannot be read");
  }

  @Test
  void anIssuedAtInTheFutureIsRefused() throws IOException {
    Path file = writeJson(dir.resolve("t.json"), login("synthetic-token"));
    Clock early = Clock.fixed(ISSUED.toInstant().minusSeconds(301), ZoneOffset.UTC);
    assertThatThrownBy(() -> TokenFile.read(file, early))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage(
            "the saved login at "
                + file
                + " has an 'issued_at' in the future (check this computer's clock); log in"
                + " again");
    Clock withinSkew = Clock.fixed(ISSUED.toInstant().minusSeconds(300), ZoneOffset.UTC);
    assertThat(TokenFile.read(file, withinSkew)).isPresent();
  }

  // ---- write ---------------------------------------------------------------------------------

  private static StoredLogin stored() {
    return new StoredLogin("SYNTH01", Secret.of("synthetic-token"), ISSUED, Expiry.next(ISSUED));
  }

  @Test
  void writeCreatesAPrivateFileInAPrivateFolderAndReadsBack() throws IOException {
    Path file = dir.resolve("new").resolve("token.json");
    TokenFile.write(file, stored());
    @SuppressWarnings("unchecked")
    Map<Object, Object> json =
        (Map<Object, Object>) JsonReader.parse(Files.readString(file, StandardCharsets.UTF_8));
    assertThat(json)
        .containsEntry("client_id", "SYNTH01")
        .containsEntry("access_token", "synthetic-token")
        .containsEntry("issued_at", "2026-11-10T09:15:30+05:30")
        .containsEntry("expires_at", "2026-11-11T06:00:00+05:30");
    if (posix(file)) {
      assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
          .isEqualTo("rw-------");
      assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file.getParent())))
          .isEqualTo("rwx------");
    }
    Optional<StoredLogin> back = TokenFile.read(file, NOW);
    assertThat(back).isPresent();
    assertThat(back.orElseThrow().accessToken().reveal()).isEqualTo("synthetic-token");
    assertThat(back.orElseThrow().expiresAt()).isEqualTo(Expiry.next(ISSUED));
    assertThat(tempFiles(file.getParent())).isEmpty();
  }

  @Test
  void writeReplacesAnExistingFile() throws IOException {
    Path file = writeJson(dir.resolve("token.json"), login("old-token"));
    TokenFile.write(file, stored());
    assertThat(TokenFile.read(file, NOW).orElseThrow().accessToken().reveal())
        .isEqualTo("synthetic-token");
    assertThat(tempFiles(dir)).isEmpty();
  }

  @Test
  void aWriteFailureLeavesNoPartialFile() throws IOException {
    // The target is a folder that is not empty: the final atomic move fails.
    Path target = Files.createDirectory(dir.resolve("token.json"));
    Files.writeString(target.resolve("keep.txt"), "x");
    assertThatThrownBy(() -> TokenFile.write(target, stored())).isInstanceOf(IOException.class);
    assertThat(tempFiles(dir)).isEmpty();
    assertThat(Files.isDirectory(target)).isTrue();
    assertThat(Files.readString(target.resolve("keep.txt"))).isEqualTo("x");
  }

  private static List<Path> tempFiles(Path folder) throws IOException {
    try (Stream<Path> files = Files.list(folder)) {
      return files.filter(p -> p.getFileName().toString().endsWith(".tmp")).toList();
    }
  }
}
