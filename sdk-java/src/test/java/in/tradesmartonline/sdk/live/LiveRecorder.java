package in.tradesmartonline.sdk.live;

import in.tradesmartonline.sdk.impl.json.JsonWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Records what a live run observed (response shapes, latencies) as JSON lines in the git-ignored
 * {@code sdk-java/.live-results/} (sdk-behaviour.md §14 "Live results"). Local only, never public.
 *
 * <p>Account ids never reach the file: a field named {@code client_id}, {@code user_id}, {@code
 * account_id}, {@code uid} or {@code actid} (any case, with or without {@code _}, so {@code
 * clientId} too) becomes {@code <name>_matches}, a boolean telling whether it equals one of the
 * run's own ids. Secret-valued keys are redacted. A model's {@code raw} map (the same data again,
 * under the wire names) is left out. Nothing here touches the network.
 */
public final class LiveRecorder {

  /**
   * The default folder: {@code .live-results/} in {@code sdk-java/} (the tests' working folder).
   */
  public static final Path RESULTS_DIR = Path.of("").toAbsolutePath().resolve(".live-results");

  private static final Set<String> ID_KEYS =
      Set.of("clientid", "userid", "accountid", "uid", "actid");
  private static final Set<String> SECRET_KEYS =
      Set.of(
          "accesstoken",
          "susertoken",
          "secret",
          "secretkey",
          "apikey",
          "appkey",
          "checksum",
          "code",
          "authcode",
          "authorization",
          "password",
          "refreshtoken",
          "sessionid",
          "jdata",
          "jkey",
          "key");
  private static final int LONG_VALUE = 24;
  private static final String REDACTED = "<redacted>";
  private static final Pattern SUITE = Pattern.compile("[A-Za-z0-9_-]+");

  private LiveRecorder() {}

  /**
   * Appends one sanitised JSON line ({@code at}, {@code test}, then {@code data}) to {@code
   * .live-results/<suite>.jsonl}.
   *
   * @return the file written
   */
  public static Path record(
      String suite, String test, Map<String, ?> data, Collection<String> ownIds) {
    return record(RESULTS_DIR, suite, test, data, ownIds);
  }

  /**
   * {@link #record(String, String, Map, Collection)} into {@code dir} (a test seam; a live run uses
   * {@link #RESULTS_DIR}).
   *
   * @throws IllegalArgumentException when {@code suite} is not a plain file name
   */
  public static Path record(
      Path dir, String suite, String test, Map<String, ?> data, Collection<String> ownIds) {
    if (!SUITE.matcher(suite).matches()) {
      throw new IllegalArgumentException("suite must be a plain file name");
    }
    Map<String, Object> line = new LinkedHashMap<>();
    line.put("at", Instant.now().toString());
    line.put("test", test);
    Object clean = sanitize(data, ownIds);
    if (clean instanceof Map<?, ?> map) {
      map.forEach((key, value) -> line.put(String.valueOf(key), value));
    }
    Path file = dir.resolve(suite + ".jsonl");
    try {
      Files.createDirectories(dir);
      Files.writeString(
          file,
          JsonWriter.write(line) + "\n",
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return file;
  }

  /**
   * A copy of {@code value} that is safe to write: ids as {@code *_matches}, secrets redacted,
   * records as maps of their components (without {@code raw}), times and other values as text;
   * strings, booleans, whole numbers and {@code BigDecimal} as they are.
   */
  public static @Nullable Object sanitize(@Nullable Object value, Collection<String> ownIds) {
    if (value == null
        || value instanceof String
        || value instanceof Boolean
        || value instanceof Long
        || value instanceof Integer
        || value instanceof BigDecimal) {
      return value;
    }
    if (value instanceof Collection<?> list) {
      List<@Nullable Object> out = new ArrayList<>();
      for (Object item : list) {
        out.add(sanitize(item, ownIds));
      }
      return out;
    }
    Map<String, @Nullable Object> fields = fields(value);
    if (fields == null) {
      return String.valueOf(value);
    }
    Map<String, @Nullable Object> out = new LinkedHashMap<>();
    fields.forEach(
        (key, item) -> {
          if (ID_KEYS.contains(norm(key))) {
            out.put(key + "_matches", matchesOwn(item, ownIds));
          } else if (isSecret(key, item)) {
            out.put(key, REDACTED);
          } else {
            out.put(key, sanitize(item, ownIds));
          }
        });
    return out;
  }

  /**
   * The shape of {@code value}: types and list lengths, never values ({@code "string"}, {@code
   * "decimal"}, {@code "number"}, {@code "boolean"}, {@code "date"}, {@code "null"}; a list as
   * {@code [shape of the first, "length n"]} or {@code ["empty"]}; a map or record as its keys'
   * shapes, ids as {@code *_matches}).
   */
  public static Object shapeOf(@Nullable Object value, Collection<String> ownIds) {
    if (value == null) {
      return "null";
    }
    if (value instanceof BigDecimal) {
      return "decimal";
    }
    if (value instanceof Number) {
      return "number";
    }
    if (value instanceof Boolean) {
      return "boolean";
    }
    if (value instanceof TemporalAccessor) {
      return "date";
    }
    if (value instanceof Collection<?> list) {
      if (list.isEmpty()) {
        return List.of("empty");
      }
      return List.of(shapeOf(list.iterator().next(), ownIds), "length " + list.size());
    }
    Map<String, @Nullable Object> fields = fields(value);
    if (fields == null) {
      return "string"; // text, and the open enums (which print as their wire code)
    }
    Map<String, Object> out = new LinkedHashMap<>();
    fields.forEach(
        (key, item) -> {
          if (ID_KEYS.contains(norm(key))) {
            out.put(key + "_matches", matchesOwn(item, ownIds));
          } else {
            out.put(key, shapeOf(item, ownIds));
          }
        });
    return out;
  }

  /** A map's entries or a record's components (without {@code raw}); null for anything else. */
  private static @Nullable Map<String, @Nullable Object> fields(Object value) {
    Map<String, @Nullable Object> out = new LinkedHashMap<>();
    if (value instanceof Map<?, ?> map) {
      map.forEach((key, item) -> out.put(String.valueOf(key), item));
      return out;
    }
    RecordComponent[] components = value.getClass().getRecordComponents();
    if (components == null) {
      return null;
    }
    for (RecordComponent component : components) {
      if (component.getName().equals("raw")) {
        continue;
      }
      try {
        java.lang.reflect.Method accessor = component.getAccessor();
        accessor.setAccessible(true); // a record that is not public (in a test)
        out.put(component.getName(), accessor.invoke(value));
      } catch (IllegalAccessException | InvocationTargetException e) {
        throw new IllegalStateException("cannot read " + component.getName(), e);
      }
    }
    return out;
  }

  private static String norm(String key) {
    return key.toLowerCase(Locale.ROOT).replace("_", "");
  }

  private static boolean isSecret(String key, @Nullable Object value) {
    String k = norm(key);
    if (SECRET_KEYS.contains(k)) {
      return true;
    }
    // A bare "token" is usually an instrument token (the script master's column): redacted only
    // when the value looks secret.
    return k.equals("token")
        && value instanceof String s
        && (s.length() >= LONG_VALUE || s.toLowerCase(Locale.ROOT).startsWith("bearer "));
  }

  private static boolean matchesOwn(@Nullable Object value, Collection<String> ownIds) {
    return value instanceof String s && !s.isEmpty() && ownIds.contains(s);
  }
}
