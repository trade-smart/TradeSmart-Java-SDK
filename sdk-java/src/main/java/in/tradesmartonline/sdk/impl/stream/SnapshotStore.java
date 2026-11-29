package in.tradesmartonline.sdk.impl.stream;

import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.json.JsonWriter;
import in.tradesmartonline.sdk.impl.log.Redactor;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;

/**
 * The latest merged fields per instrument (sdk-behaviour.md §9.3): every key but {@code t} of the
 * {@code tk}, {@code tf}, {@code dk} and {@code df} messages, merged per {@code e|tk} (latest value
 * wins; a key keeps its first position). Updated by the reader before delivery; read from any
 * thread.
 *
 * <p>Each value is its exact wire text: a JSON string is its value, a number its text as sent
 * ({@code 1E+2} stays {@code 1E+2}), and {@code true}, {@code false}, {@code null}, objects and
 * arrays their JSON text. The value of a redacted key (§13) is {@code ***}.
 */
public final class SnapshotStore {

  private final Map<String, Map<String, String>> entries = new ConcurrentHashMap<>();

  /** An empty store. */
  public SnapshotStore() {}

  /**
   * Merges one message's fields into the entry of its {@code e|tk}; ignored unless both are
   * non-empty text (or numbers).
   *
   * @param wire the message's JSON object as read (numbers as exact text)
   */
  public void update(Map<String, ? extends @Nullable Object> wire) {
    String instrument = keyOf(wire);
    if (instrument == null) {
      return;
    }
    entries.compute(
        instrument,
        (key, old) -> {
          Map<String, String> next = old == null ? new LinkedHashMap<>() : new LinkedHashMap<>(old);
          for (Map.Entry<String, ? extends @Nullable Object> field : wire.entrySet()) {
            String name = field.getKey();
            if (!name.equals("t")) {
              next.put(name, text(name, field.getValue()));
            }
          }
          return Collections.unmodifiableMap(next);
        });
  }

  /**
   * The merged fields of {@code key} ({@code EXCH|TOKEN} exactly as the server reports it).
   *
   * @return an unmodifiable copy, or {@code null} when the instrument was never seen
   */
  public @Nullable Map<String, String> get(String key) {
    return entries.get(key);
  }

  /**
   * The {@code e|tk} key a message's entry is kept under, as {@link #update} reads it.
   *
   * @param wire the message's JSON object as read
   * @return the key, or {@code null} unless both are non-empty text (or numbers)
   */
  public static @Nullable String keyOf(Map<String, ? extends @Nullable Object> wire) {
    String exchange = part(wire.get("e"));
    String token = part(wire.get("tk"));
    return exchange == null || token == null ? null : exchange + "|" + token;
  }

  private static @Nullable String part(@Nullable Object value) {
    String text = value instanceof String s ? s : value instanceof JsonNumber n ? n.text() : "";
    return text.isEmpty() ? null : text;
  }

  private static String text(String name, @Nullable Object value) {
    if (Redactor.isSensitiveKey(name)) {
      return Redactor.MASK;
    }
    if (value instanceof String s) {
      return s;
    }
    if (value instanceof JsonNumber n) {
      return n.text();
    }
    if (value == null) {
      return "null";
    }
    if (value instanceof Boolean b) {
      return b.toString();
    }
    // Numbers stay their wire text: never expanded, never quoted.
    Object redacted = Redactor.redactWire(value);
    try {
      return JsonWriter.write(redacted);
    } catch (IllegalArgumentException e) {
      // A string with a lone surrogate: no exact JSON text exists. BigDecimal.toString is bounded.
      return String.valueOf(Redactor.redactValue(value));
    }
  }
}
