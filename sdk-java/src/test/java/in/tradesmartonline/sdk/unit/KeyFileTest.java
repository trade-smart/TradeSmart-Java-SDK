package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import in.tradesmartonline.sdk.Secret;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.KeyFileException;
import in.tradesmartonline.sdk.impl.auth.KeyFile;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.impl.auth.SavedKeys;
import in.tradesmartonline.sdk.impl.auth.TokenFile;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.support.TestEnvironment;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/**
 * The saved-keys file {@code credentials.json} of the login command (sdk-behaviour.md §6.7), shared
 * byte for byte with the Python and JavaScript SDKs: format, merge rules, refusals, private write
 * and read, and a file written by Python (CRLF line endings, a differently cased client id) read
 * and rewritten here.
 */
class KeyFileTest {

  private static final String APP = "synthetic-app-key";
  private static final String SECRET = "synthetic-secret-key";

  @TempDir Path dir;

  private Path file() {
    return dir.resolve(KeyFile.FILE_NAME);
  }

  private static boolean posix(Path path) {
    return Files.getFileAttributeView(path, PosixFileAttributeView.class) != null;
  }

  /** Writes {@code text} as the key file, private on POSIX. */
  private Path put(String text) throws IOException {
    Path file = file();
    Files.writeString(file, text, StandardCharsets.UTF_8);
    if (posix(file)) {
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    }
    return file;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> json(Path file) throws IOException {
    return (Map<String, Object>) JsonReader.parse(Files.readString(file, StandardCharsets.UTF_8));
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> clients(Path file) throws IOException {
    return (Map<String, Object>) json(file).get("clients");
  }

  private static Map<String, String> entry(String... pairs) {
    Map<String, String> map = new LinkedHashMap<>();
    for (int i = 0; i < pairs.length; i += 2) {
      map.put(pairs[i], pairs[i + 1]);
    }
    return map;
  }

  private static List<Path> tempFiles(Path folder) throws IOException {
    try (Stream<Path> files = Files.list(folder)) {
      return files.filter(p -> p.getFileName().toString().endsWith(".tmp")).toList();
    }
  }

  // ---- location ------------------------------------------------------------------------------

  @Test
  void theFileIsCredentialsJsonBesideTheTokenFile() {
    assertThat(KeyFile.FILE_NAME).isEqualTo("credentials.json");
    Path token = dir.resolve("custom").resolve("tok.json");
    assertThat(KeyFile.pathFor(token)).isEqualTo(dir.resolve("custom").resolve("credentials.json"));
  }

  @Test
  void theWindowsLocationIsBesideTheTokenFileInAppdata() {
    Map<String, @Nullable String> map = new HashMap<>(TestEnvironment.current());
    map.remove(TokenFile.ENV_VAR);
    map.put("APPDATA", dir.resolve("Roaming").toString());
    Function<String, @Nullable String> env = map::get;
    Path token = TokenFile.resolvePath(env, Platform.WINDOWS, dir);
    assertThat(KeyFile.pathFor(token))
        .isEqualTo(dir.resolve("Roaming").resolve("tradesmart").resolve("credentials.json"));
  }

  // ---- save and read -------------------------------------------------------------------------

  @Test
  void saveWritesThePythonShapeAndReturnsThePath() throws IOException {
    Path file = file();
    assertThat(KeyFile.save(file, "SYNTH01", APP, SECRET)).isEqualTo(file);
    assertThat(Files.readString(file, StandardCharsets.UTF_8))
        .startsWith("{\n  \"version\": 1,\n  \"clients\": {\n");
    assertThat(json(file).keySet()).containsExactly("version", "clients");
    assertThat(clients(file))
        .isEqualTo(Map.of("SYNTH01", entry("app_key", APP, "secret_key", SECRET)));
    SavedKeys keys = KeyFile.read(file, "SYNTH01").orElseThrow();
    assertThat(keys.appKey()).isEqualTo(APP);
    assertThat(keys.secretKey()).isEqualTo(Secret.of(SECRET));
  }

  @Test
  void noFileOrNoEntryIsEmpty() throws IOException {
    Path file = file();
    assertThat(KeyFile.read(file, "SYNTH01")).isEmpty();
    assertThat(KeyFile.clientIds(file)).isEmpty();
    KeyFile.save(file, "SYNTH01", APP, null);
    assertThat(KeyFile.read(file, "OTHER")).isEmpty();
  }

  @Test
  void clientIdsMatchIgnoringCaseAndAMissingKeyIsNull() throws IOException {
    Path file = file();
    KeyFile.save(file, "Synth01", APP, null);
    SavedKeys keys = KeyFile.read(file, " SYNTH01 ").orElseThrow();
    assertThat(keys.appKey()).isEqualTo(APP);
    assertThat(keys.secretKey()).isNull();
    KeyFile.save(file, "OTHER", null, SECRET);
    SavedKeys other = KeyFile.read(file, "other").orElseThrow();
    assertThat(other.appKey()).isNull();
    assertThat(other.secretKey()).isEqualTo(Secret.of(SECRET));
  }

  @Test
  void saveMergesKeepingOtherEntriesAndReplacingADifferentlyCasedEntry() throws IOException {
    Path file = file();
    KeyFile.save(file, "OTHER", "o", "p");
    KeyFile.save(file, "synth01", APP, null);
    KeyFile.save(file, "SYNTH01", null, SECRET);
    assertThat(clients(file))
        .containsExactly(
            Map.entry("OTHER", entry("app_key", "o", "secret_key", "p")),
            Map.entry("SYNTH01", entry("app_key", APP, "secret_key", SECRET)));
  }

  @Test
  void keysAreTrimmedAndNothingToSaveIsRefusedLeavingTheFileAlone() throws IOException {
    Path file = file();
    KeyFile.save(file, " SYNTH01 ", "  " + APP + "\t", " \n");
    assertThat(clients(file)).isEqualTo(Map.of("SYNTH01", entry("app_key", APP)));
    byte[] before = Files.readAllBytes(file);
    assertThatThrownBy(() -> KeyFile.save(file, "SYNTH01", null, null))
        .isExactlyInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KeyFile.save(file, "SYNTH01", " ", "\t"))
        .isExactlyInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KeyFile.save(file, "  ", APP, SECRET))
        .isExactlyInstanceOf(IllegalArgumentException.class);
    assertThat(Files.readAllBytes(file)).isEqualTo(before);
  }

  @Test
  void clientIdsAreSorted() throws IOException {
    Path file = file();
    KeyFile.save(file, "b", APP, null);
    KeyFile.save(file, "A", APP, null);
    KeyFile.save(file, "C", APP, null);
    assertThat(KeyFile.clientIds(file)).containsExactly("A", "C", "b");
    assertThatThrownBy(() -> KeyFile.clientIds(file).add("x"))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void savedKeysNeverShowTheKeys() throws IOException {
    Path file = file();
    KeyFile.save(file, "SYNTH01", APP, SECRET);
    SavedKeys keys = KeyFile.read(file, "SYNTH01").orElseThrow();
    assertThat(keys.toString())
        .isEqualTo("SavedKeys[appKey=***, secretKey=***]")
        .doesNotContain(APP)
        .doesNotContain(SECRET);
    assertThat(new SavedKeys(null, null).toString())
        .isEqualTo("SavedKeys[appKey=null, secretKey=null]");
    assertThat(new SavedKeys(APP, null).toString())
        .isEqualTo("SavedKeys[appKey=***, secretKey=null]");
  }

  @Test
  void theWriteIsPythonsJsonDumpsWithIndentTwo() throws IOException {
    Path file = file();
    KeyFile.save(file, "Zé", "k1", null);
    KeyFile.save(file, "12345", "k2", "s2");
    KeyFile.save(file, "😀", null, "s3");
    KeyFile.save(file, "zÉ", null, "s4\u007f");
    KeyFile.save(file, "tab\tid", "q\"\\\n\r\b\f\u0001", null);
    // json.dumps({"version": 1, "clients": {...}}, indent=2): ensure_ascii escapes (lower-case
    // hex, surrogate pairs), 2-space indent, no trailing newline, a replaced entry re-added last.
    String expected =
        String.join(
            "\n",
            "{",
            "  \"version\": 1,",
            "  \"clients\": {",
            "    \"12345\": {",
            "      \"app_key\": \"k2\",",
            "      \"secret_key\": \"s2\"",
            "    },",
            "    \"\\ud83d\\ude00\": {",
            "      \"secret_key\": \"s3\"",
            "    },",
            "    \"z\\u00c9\": {",
            "      \"app_key\": \"k1\",",
            "      \"secret_key\": \"s4\\u007f\"",
            "    },",
            "    \"tab\\tid\": {",
            "      \"app_key\": \"q\\\"\\\\\\n\\r\\b\\f\\u0001\"",
            "    }",
            "  }",
            "}");
    byte[] bytes = Files.readAllBytes(file);
    assertThat(new String(bytes, StandardCharsets.UTF_8)).isEqualTo(expected);
    for (byte b : bytes) {
      assertThat(b).isBetween((byte) 0, (byte) 0x7f);
    }
    assertThat(KeyFile.read(file, "TAB\tID").orElseThrow().appKey())
        .isEqualTo("q\"\\\n\r\b\f\u0001");
  }

  @Test
  void aRewriteKeepsTheFileOrderOfOtherEntries() throws IOException {
    Path file =
        put(
            "{\"version\": 1, \"clients\": {\"b\": {\"app_key\": \"x\"}, \"12345\": {\"app_key\":"
                + " \"y\"}, \"c\": {\"app_key\": \"z\"}}}");
    KeyFile.save(file, "zz", "n", null);
    assertThat(clients(file).keySet()).containsExactly("b", "12345", "c", "zz");
    KeyFile.save(file, "B", null, "s");
    assertThat(clients(file).keySet()).containsExactly("12345", "c", "zz", "B");
    assertThat(clients(file).get("B")).isEqualTo(entry("app_key", "x", "secret_key", "s"));
    assertThat(KeyFile.forget(file, "c")).isTrue();
    assertThat(clients(file).keySet()).containsExactly("12345", "zz", "B");
  }

  // ---- a file written by Python (specifications/sdk-behaviour.md §6.7) -----------------------

  @Test
  void aPythonCrLfFileWithADifferentlyCasedIdIsReadMergedAndRewrittenIntact() throws IOException {
    String python =
        String.join(
            "\r\n",
            "{",
            "  \"version\": 1,",
            "  \"clients\": {",
            "    \"synth01\": {",
            "      \"app_key\": \"old-app\"",
            "    },",
            "    \"ZED\": {",
            "      \"app_key\": \"z-app\",",
            "      \"secret_key\": \"z-secret\"",
            "    },",
            "    \"Mid\": {",
            "      \"secret_key\": \"m-secret\"",
            "    }",
            "  }",
            "}",
            "");
    Path file = put(python);
    SavedKeys keys = KeyFile.read(file, "SYNTH01").orElseThrow();
    assertThat(keys.appKey()).isEqualTo("old-app");
    assertThat(keys.secretKey()).isNull();
    assertThat(KeyFile.clientIds(file)).containsExactly("Mid", "ZED", "synth01");

    KeyFile.save(file, "SYNTH01", null, SECRET);

    assertThat(clients(file))
        .containsExactly(
            Map.entry("ZED", entry("app_key", "z-app", "secret_key", "z-secret")),
            Map.entry("Mid", entry("secret_key", "m-secret")),
            Map.entry("SYNTH01", entry("app_key", "old-app", "secret_key", SECRET)));
    assertThat(KeyFile.clientIds(file)).containsExactly("Mid", "SYNTH01", "ZED");
    assertThat(Files.readString(file, StandardCharsets.UTF_8)).doesNotContain("\r");
  }

  // ---- refusals ------------------------------------------------------------------------------

  private static String doc(String clients) {
    return "{\"version\": 1, \"clients\": " + clients + "}";
  }

  @Test
  void unusableFilesAreRefusedNamingTheFileNeverItsContentAndNeverOverwritten() throws IOException {
    String deep = "[".repeat(200_000) + "\"" + APP + "\"" + "]".repeat(200_000);
    Map<String, String> cases = new LinkedHashMap<>();
    cases.put("not json " + APP, "are not valid JSON");
    cases.put("{\"version\": 1, \"clients\": " + deep + "}", "are not valid JSON");
    cases.put("[\"" + APP + "\"]", "are not a saved-keys file of this SDK");
    cases.put("\"" + APP + "\"", "are not a saved-keys file of this SDK");
    cases.put("{\"clients\": {}}", "are not a saved-keys file of this SDK");
    cases.put(
        "{\"version\": 2, \"clients\": {}}", "use a format this version of the SDK does not know");
    cases.put(
        "{\"version\": \"1\", \"clients\": {}}",
        "use a format this version of the SDK does not know");
    cases.put(
        "{\"version\": null, \"clients\": {}}",
        "use a format this version of the SDK does not know");
    cases.put(
        "{\"version\": true, \"clients\": {}}",
        "use a format this version of the SDK does not know");
    cases.put("{\"version\": 1}", "are not in the expected format");
    cases.put(doc("[\"" + APP + "\"]"), "are not in the expected format");
    cases.put(doc("{\"A\": \"" + APP + "\"}"), "are not in the expected format");
    cases.put(doc("{\" \": {\"app_key\": \"" + APP + "\"}}"), "are not in the expected format");
    cases.put(
        doc("{\"A\": {\"app_key\": 5, \"secret_key\": \"" + SECRET + "\"}}"),
        "are not in the expected format");
    cases.put(
        doc("{\"A\": {\"app_key\": \"  \", \"secret_key\": \"" + SECRET + "\"}}"),
        "are not in the expected format");
    cases.put(doc("{\"A\": {}}"), "are not in the expected format");
    cases.put(
        doc("{\"A\": {\"app_key\": null, \"secret_key\": null}}"),
        "are not in the expected format");
    cases.put(
        doc("{\"B\": {\"app_key\": \"" + APP + "\"}, \"A\": {\"note\": \"" + SECRET + "\"}}"),
        "are not in the expected format");
    for (Map.Entry<String, String> c : cases.entrySet()) {
      Path file = put(c.getKey());
      byte[] before = Files.readAllBytes(file);
      String expected = "the saved keys at " + file + " " + c.getValue();
      List<Executable> ops = new ArrayList<>();
      ops.add(() -> KeyFile.read(file, "A"));
      ops.add(() -> KeyFile.clientIds(file));
      ops.add(() -> KeyFile.save(file, "A", "new-key", null));
      ops.add(() -> KeyFile.forget(file, "A"));
      for (Executable op : ops) {
        assertThatThrownBy(op::execute)
            .as(c.getValue())
            .isExactlyInstanceOf(KeyFileException.class)
            .isInstanceOf(ConfigurationException.class)
            .hasMessage(expected)
            .hasMessageNotContaining(APP)
            .hasMessageNotContaining(SECRET);
      }
      assertThat(Files.readAllBytes(file)).isEqualTo(before);
    }
  }

  @Test
  void invalidUtf8AndAFolderCannotBeRead() throws IOException {
    Path file = file();
    Files.write(file, new byte[] {(byte) 0xff, (byte) 0xfe, 0});
    if (posix(file)) {
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    }
    assertThatThrownBy(() -> KeyFile.read(file, "A"))
        .isExactlyInstanceOf(KeyFileException.class)
        .hasMessage("the saved keys at " + file + " cannot be read");
    Path folder = Files.createDirectory(dir.resolve("folder.json"));
    assertThatThrownBy(() -> KeyFile.read(folder, "A"))
        .isExactlyInstanceOf(KeyFileException.class)
        .hasMessage("the saved keys at " + folder + " cannot be read");
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void aFileOpenToGroupOrOthersIsRefusedOnPosixAndNotOverwritten() throws IOException {
    Path file = put(doc("{\"SYNTH01\": {\"app_key\": \"" + APP + "\"}}"));
    assumeTrue(posix(file));
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
    byte[] before = Files.readAllBytes(file);
    String message =
        "the saved keys at "
            + file
            + " has unsafe permissions (group or others can access it); delete it and log in"
            + " again, or restrict it with chmod 600";
    assertThatThrownBy(() -> KeyFile.read(file, "SYNTH01"))
        .isExactlyInstanceOf(KeyFileException.class)
        .hasMessage(message);
    assertThatThrownBy(() -> KeyFile.save(file, "SYNTH01", "x", null))
        .isExactlyInstanceOf(KeyFileException.class)
        .hasMessage(message);
    assertThat(Files.readAllBytes(file)).isEqualTo(before);
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    assertThat(KeyFile.read(file, "SYNTH01").orElseThrow().appKey()).isEqualTo(APP);
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void aFileOwnedByAnotherUserIsRefusedOnPosix() throws IOException {
    Path file = put(doc("{\"SYNTH01\": {\"app_key\": \"" + APP + "\"}}"));
    assumeTrue(posix(file));
    try {
      Files.setAttribute(file, "unix:uid", 4242); // needs root (the test containers run as root)
    } catch (IOException | UnsupportedOperationException | SecurityException e) {
      assumeTrue(false, "cannot change the owner here");
    }
    byte[] before = Files.readAllBytes(file);
    assertThatThrownBy(() -> KeyFile.read(file, "SYNTH01"))
        .isExactlyInstanceOf(KeyFileException.class)
        .hasMessage(
            "the saved keys at " + file + " is owned by another user; delete it and log in again");
    assertThatThrownBy(() -> KeyFile.forget(file, "SYNTH01"))
        .isExactlyInstanceOf(KeyFileException.class);
    assertThat(Files.readAllBytes(file)).isEqualTo(before);
  }

  @Test
  void aFileSystemWithoutPosixAttributesSkipsThePermissionCheck() throws IOException {
    Path zip = dir.resolve("no-posix.zip");
    try (FileSystem fs =
        FileSystems.newFileSystem(URI.create("jar:" + zip.toUri()), Map.of("create", "true"))) {
      Path file = fs.getPath("/credentials.json");
      Files.writeString(file, doc("{\"SYNTH01\": {\"app_key\": \"" + APP + "\"}}"));
      assertThat(Files.getFileAttributeView(file, PosixFileAttributeView.class)).isNull();
      assertThat(KeyFile.read(file, "synth01").map(SavedKeys::appKey)).isEqualTo(Optional.of(APP));
    }
  }

  // ---- private, atomic write -----------------------------------------------------------------

  @Test
  void saveCreatesAPrivateFileInAPrivateFolder() throws IOException {
    Path file = dir.resolve("new").resolve(KeyFile.FILE_NAME);
    KeyFile.save(file, "SYNTH01", APP, SECRET);
    if (posix(file)) {
      assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
          .isEqualTo("rw-------");
      assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file.getParent())))
          .isEqualTo("rwx------");
    }
    assertThat(tempFiles(file.getParent())).isEmpty();
  }

  @Test
  void saveReplacesTheFileAtomicallyRatherThanWritingIntoIt() throws IOException {
    Path file = file();
    KeyFile.save(file, "SYNTH01", APP, null);
    Object before = Files.readAttributes(file, BasicFileAttributes.class).fileKey();
    KeyFile.save(file, "SYNTH01", null, SECRET);
    Object after = Files.readAttributes(file, BasicFileAttributes.class).fileKey();
    if (before != null) {
      assertThat(after).isNotEqualTo(before); // a new file moved over the old one
    }
    if (posix(file)) {
      assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
          .isEqualTo("rw-------");
    }
    assertThat(tempFiles(dir)).isEmpty();
  }

  @Test
  void aWriteFailureLeavesNoPartialFile() throws IOException {
    // A valid name whose temp file name (".<name>.<16 hex>.tmp") is too long for the file system.
    Path file = dir.resolve("k".repeat(240));
    assertThatThrownBy(() -> KeyFile.save(file, "SYNTH01", APP, SECRET))
        .isInstanceOf(IOException.class);
    assertThat(Files.exists(file)).isFalse();
    try (Stream<Path> files = Files.list(dir)) {
      assertThat(files.toList()).isEmpty();
    }
  }

  // ---- forget and delete ---------------------------------------------------------------------

  @Test
  void forgetIsFalseWhenNothingIsSaved() throws IOException {
    Path file = file();
    assertThat(KeyFile.forget(file, "SYNTH01")).isFalse();
    KeyFile.save(file, "OTHER", APP, null);
    byte[] before = Files.readAllBytes(file);
    assertThat(KeyFile.forget(file, "SYNTH01")).isFalse();
    assertThat(Files.readAllBytes(file)).isEqualTo(before);
  }

  @Test
  void forgetRemovesOneEntryIgnoringCaseAndDeletesTheFileWhenNoneIsLeft() throws IOException {
    Path file = file();
    KeyFile.save(file, "SYNTH01", APP, SECRET);
    KeyFile.save(file, "OTHER", APP, null);
    assertThat(KeyFile.forget(file, "synth01")).isTrue();
    assertThat(KeyFile.clientIds(file)).containsExactly("OTHER");
    assertThat(KeyFile.forget(file, "Other")).isTrue();
    assertThat(Files.exists(file)).isFalse();
    assertThat(tempFiles(dir)).isEmpty();
  }

  @Test
  void deleteRemovesTheFileWhateverItHolds() throws IOException {
    Path file = put("not json " + APP);
    assertThat(KeyFile.delete(file)).isTrue();
    assertThat(Files.exists(file)).isFalse();
    assertThat(KeyFile.delete(file)).isFalse();
  }
}
