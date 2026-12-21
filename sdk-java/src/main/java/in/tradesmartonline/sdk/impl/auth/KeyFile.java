package in.tradesmartonline.sdk.impl.auth;

import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.Secret;
import in.tradesmartonline.sdk.errors.KeyFileException;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.json.JsonParseException;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * The App Key and Secret key saved per client id by the login command (sdk-behaviour.md §6.7),
 * shared with the Python and JavaScript login commands: {@value #FILE_NAME} in the folder of the
 * token file, holding
 *
 * <pre>{"version": 1, "clients": {"&lt;client id&gt;": {"app_key": "...", "secret_key": "..."}}}
 * </pre>
 *
 * <p>An entry may hold one key only. Client ids are matched ignoring case. Written and read like
 * the token file ({@link TokenFile}: folder {@code rwx------}, file {@code rw-------}, atomic
 * replace; on a file system with POSIX attributes a file owned by another user or open to
 * group/others is refused). The text written is exactly what Python's {@code json.dumps(...,
 * indent=2)} writes, so the three SDKs rewrite one another's files byte for byte. <b>Not
 * encrypted</b>: whoever can read the file can read the keys. No locking: two saves at the same
 * moment may lose one entry (the last write wins).
 *
 * <p>Nothing here logs. Messages name the file, never its contents, and {@link SavedKeys} never
 * shows the keys.
 */
public final class KeyFile {

  /** The file name, beside the token file. */
  public static final String FILE_NAME = "credentials.json";

  /** The sandbox's saved-keys file name (§6.8): never {@value #FILE_NAME}. */
  public static final String SANDBOX_FILE_NAME = "sandbox-credentials.json";

  private static final String APP_KEY = "app_key";
  private static final String SECRET_KEY = "secret_key";
  private static final List<String> FIELDS = List.of(APP_KEY, SECRET_KEY);

  private KeyFile() {}

  /**
   * The saved-keys file in the folder of {@code tokenFile}.
   *
   * @param tokenFile the token file in use
   * @return {@value #FILE_NAME} beside it
   */
  public static Path pathFor(Path tokenFile) {
    return tokenFile.resolveSibling(FILE_NAME);
  }

  /**
   * The saved-keys file name of {@code environment}.
   *
   * @param environment the environment
   * @return {@value #FILE_NAME} or {@value #SANDBOX_FILE_NAME}
   */
  public static String fileName(ApiEnvironment environment) {
    return environment == ApiEnvironment.SANDBOX ? SANDBOX_FILE_NAME : FILE_NAME;
  }

  /**
   * The saved-keys file of {@code environment} in the folder of {@code tokenFile}.
   *
   * @param tokenFile the token file in use
   * @param environment the environment
   * @return the file beside it
   */
  public static Path pathFor(Path tokenFile, ApiEnvironment environment) {
    return tokenFile.resolveSibling(fileName(environment));
  }

  /**
   * The keys saved for {@code clientId} (case ignored).
   *
   * @param path the saved-keys file
   * @param clientId the client id
   * @return the keys, or empty when there is no file or no entry
   * @throws KeyFileException when the file exists but cannot be used
   */
  public static Optional<SavedKeys> read(Path path, String clientId) {
    Map<String, Map<String, String>> entries = load(path);
    List<String> names = matching(entries, clientId);
    if (names.isEmpty()) {
      return Optional.empty();
    }
    Map<String, String> entry = Objects.requireNonNull(entries.get(names.get(0)));
    String secret = entry.get(SECRET_KEY);
    return Optional.of(
        new SavedKeys(entry.get(APP_KEY), secret == null ? null : Secret.of(secret)));
  }

  /**
   * The client ids with saved keys, sorted.
   *
   * @param path the saved-keys file
   * @return an unmodifiable list, empty when there is no file
   * @throws KeyFileException when the file exists but cannot be used
   */
  public static List<String> clientIds(Path path) {
    return load(path).keySet().stream().sorted().toList();
  }

  /**
   * Saves the given keys for {@code clientId}; other client ids' entries and a key not given are
   * kept. An entry spelt differently (case) is replaced by {@code clientId}'s spelling, re-added
   * last. Keys and the client id are trimmed; a blank key counts as not given.
   *
   * @param path the saved-keys file
   * @param clientId the client id (as the server spells it)
   * @param appKey the App Key, or {@code null} to keep the saved one
   * @param secretKey the Secret key, or {@code null} to keep the saved one
   * @return {@code path}
   * @throws IllegalArgumentException when there is nothing to save or the client id is blank
   *     (nothing is written)
   * @throws KeyFileException when the existing file cannot be used (it is never overwritten)
   * @throws IOException when the file cannot be written
   */
  public static Path save(
      Path path, String clientId, @Nullable String appKey, @Nullable String secretKey)
      throws IOException {
    Map<String, String> given = new LinkedHashMap<>();
    if (appKey != null && !Whitespace.isBlank(appKey)) {
      given.put(APP_KEY, Whitespace.strip(appKey));
    }
    if (secretKey != null && !Whitespace.isBlank(secretKey)) {
      given.put(SECRET_KEY, Whitespace.strip(secretKey));
    }
    if (given.isEmpty()) {
      throw new IllegalArgumentException("nothing to save: give appKey and/or secretKey");
    }
    if (Whitespace.isBlank(clientId)) {
      throw new IllegalArgumentException("the client id is blank");
    }
    Map<String, Map<String, String>> entries = load(path);
    Map<String, String> merged = new LinkedHashMap<>();
    for (String name : matching(entries, clientId)) {
      merged.putAll(Objects.requireNonNull(entries.remove(name)));
    }
    merged.putAll(given);
    entries.put(Whitespace.strip(clientId), merged);
    TokenFile.writePrivate(path, serialise(entries));
    return path;
  }

  /**
   * Removes the keys of {@code clientId} (case ignored). The file is removed when no entry is left.
   *
   * @param path the saved-keys file
   * @param clientId the client id
   * @return {@code false} when none were saved
   * @throws KeyFileException when the file exists but cannot be used (it is not changed)
   * @throws IOException when the file cannot be written or removed
   */
  public static boolean forget(Path path, String clientId) throws IOException {
    Map<String, Map<String, String>> entries = load(path);
    List<String> names = matching(entries, clientId);
    if (names.isEmpty()) {
      return false;
    }
    names.forEach(entries::remove);
    if (entries.isEmpty()) {
      Files.deleteIfExists(path);
    } else {
      TokenFile.writePrivate(path, serialise(entries));
    }
    return true;
  }

  /**
   * Removes the whole file, whatever it holds (a link is removed, not its target).
   *
   * @param path the saved-keys file
   * @return {@code false} when there was none
   * @throws IOException when it cannot be removed, or is a folder
   */
  public static boolean delete(Path path) throws IOException {
    if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
      throw new FileSystemException(path.toString(), null, "is a folder, not a file");
    }
    return Files.deleteIfExists(path);
  }

  // ---- read ----------------------------------------------------------------------------------

  private static KeyFileException refuse(Path path, String problem) {
    return new KeyFileException("the saved keys at " + path + " " + problem);
  }

  /** Every entry in file order (empty when there is no file); each holds one or both keys. */
  private static Map<String, Map<String, String>> load(Path path) {
    String text = TokenFile.readPrivateText(path, "saved keys", KeyFileException::new);
    Map<String, Map<String, String>> entries = new LinkedHashMap<>();
    if (text == null) {
      return entries;
    }
    Object data;
    try {
      // Nesting deeper than the reader allows is refused here, as Python's RecursionError is.
      data = JsonReader.parse(text);
    } catch (JsonParseException e) {
      throw refuse(path, "are not valid JSON");
    }
    if (!(data instanceof Map<?, ?> document) || !document.containsKey("version")) {
      throw refuse(path, "are not a saved-keys file of this SDK");
    }
    if (!isVersionOne(document.get("version"))) {
      throw refuse(path, "use a format this version of the SDK does not know");
    }
    if (!(document.get("clients") instanceof Map<?, ?> clients)) {
      throw refuse(path, "are not in the expected format");
    }
    for (Map.Entry<?, ?> client : clients.entrySet()) {
      if (!(client.getKey() instanceof String id)
          || Whitespace.isBlank(id)
          || !(client.getValue() instanceof Map<?, ?> entry)) {
        throw refuse(path, "are not in the expected format");
      }
      Map<String, String> keys = new LinkedHashMap<>();
      for (String name : FIELDS) {
        Object value = entry.get(name);
        if (value == null) {
          continue;
        }
        if (!(value instanceof String s) || Whitespace.isBlank(s)) {
          throw refuse(path, "are not in the expected format");
        }
        keys.put(name, Whitespace.strip(s));
      }
      if (keys.isEmpty()) {
        throw refuse(path, "are not in the expected format");
      }
      entries.put(Whitespace.strip(id), keys);
    }
    return entries;
  }

  /** A JSON number equal to 1 ({@code 1}, {@code 1.0}, {@code 1e0}), as Python compares it. */
  private static boolean isVersionOne(@Nullable Object value) {
    return value instanceof JsonNumber number
        && number.exactValue() instanceof BigDecimal decimal
        && decimal.compareTo(BigDecimal.ONE) == 0;
  }

  /** The names of {@code entries} that match {@code clientId} ignoring case. */
  private static List<String> matching(Map<String, Map<String, String>> entries, String clientId) {
    String wanted = fold(clientId);
    List<String> names = new ArrayList<>();
    for (String name : entries.keySet()) {
      if (fold(name).equals(wanted)) {
        names.add(name);
      }
    }
    return names;
  }

  /** Close to Python's {@code str.casefold()} (for example {@code ß} folds to {@code ss}). */
  private static String fold(String text) {
    return Whitespace.strip(text).toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
  }

  // ---- write ---------------------------------------------------------------------------------

  /**
   * The text Python's {@code json.dumps({"version": 1, "clients": ...}, indent=2)} writes: 2-space
   * indent, {@code ": "} and {@code ","} separators, entries in map order, no trailing newline,
   * ASCII only ({@code ensure_ascii}).
   */
  private static String serialise(Map<String, Map<String, String>> entries) {
    StringBuilder out = new StringBuilder("{\n  \"version\": 1,\n  \"clients\": ");
    if (entries.isEmpty()) {
      out.append("{}");
    } else {
      out.append("{\n");
      boolean firstEntry = true;
      for (Map.Entry<String, Map<String, String>> entry : entries.entrySet()) {
        if (!firstEntry) {
          out.append(",\n");
        }
        firstEntry = false;
        out.append("    ");
        quote(out, entry.getKey());
        out.append(": {\n");
        boolean firstField = true;
        for (Map.Entry<String, String> field : entry.getValue().entrySet()) {
          if (!firstField) {
            out.append(",\n");
          }
          firstField = false;
          out.append("      ");
          quote(out, field.getKey());
          out.append(": ");
          quote(out, field.getValue());
        }
        out.append("\n    }");
      }
      out.append("\n  }");
    }
    return out.append("\n}").toString();
  }

  private static final char[] HEX = "0123456789abcdef".toCharArray();

  /** A JSON string as Python's {@code ensure_ascii} writes it (UTF-16 units, lower-case hex). */
  private static void quote(StringBuilder out, String text) {
    out.append('"');
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        case '\b' -> out.append("\\b");
        case '\f' -> out.append("\\f");
        default -> {
          if (c < 0x20 || c > 0x7e) {
            out.append("\\u")
                .append(HEX[(c >> 12) & 0xf])
                .append(HEX[(c >> 8) & 0xf])
                .append(HEX[(c >> 4) & 0xf])
                .append(HEX[c & 0xf]);
          } else {
            out.append(c);
          }
        }
      }
    }
    out.append('"');
  }
}
