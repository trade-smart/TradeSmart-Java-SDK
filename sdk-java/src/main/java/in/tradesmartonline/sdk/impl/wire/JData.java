package in.tradesmartonline.sdk.impl.wire;

import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.errors.RequestValidationException.FieldError;
import in.tradesmartonline.sdk.impl.json.JsonWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SortedSet;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * The REST request body (contract §3.2): {@code jData=} followed by the payload as compact JSON in
 * the map's own key order, with only {@code %}, {@code &} and {@code +} percent-encoded (in that
 * order), as UTF-8 bytes. A value is a string, or a nested object ({@code Map} with {@code String}
 * keys) or list of such values (the OCO bodies, §2.9): keys and items keep their order and every
 * string at any depth follows the same rules. The JSON escapes are {@link JsonWriter}'s, which are
 * exactly §3.2's.
 */
public final class JData {

  private static final String STRING_UNICODE = "string_unicode";
  private static final String NOT_UTF8 = "text is not valid UTF-8";

  private JData() {}

  /**
   * Encodes {@code payload}; the bytes exist before anything is sent.
   *
   * @param payload wire keys to wire values, in wire order (every value a {@code String}, or a
   *     {@code Map} with {@code String} keys or a {@code List} of such values, at any depth)
   * @return the body bytes
   * @throws RequestValidationException when a key or value at any depth holds a lone surrogate (it
   *     cannot be encoded as UTF-8): one {@code string_unicode} entry per top-level key that holds
   *     one (a nested value is named by its top-level key), sorted, the value never shown
   * @throws IllegalArgumentException when a key or value at any depth is {@code null} or of another
   *     type, or the nesting is deeper than {@link JsonWriter#MAX_DEPTH} (a programming error: the
   *     caller converts values to wire text first); the message names the top-level key only
   */
  public static byte[] encode(Map<String, ? extends @Nullable Object> payload) {
    SortedSet<String> bad = new TreeSet<>();
    for (Map.Entry<String, ? extends @Nullable Object> entry : payload.entrySet()) {
      @Nullable String key = entry.getKey();
      if (key == null) {
        throw new IllegalArgumentException("a jData key is null");
      }
      boolean encodable;
      try {
        encodable = isUtf8(entry.getValue(), 0);
      } catch (NotWireValue e) {
        throw new IllegalArgumentException(
            "the jData value of "
                + displayed(key)
                + " is not a wire value (a null or another type at some depth, or nested too"
                + " deeply)");
      }
      if (hasLoneSurrogate(key) || !encodable) {
        bad.add(displayed(key));
      }
    }
    if (!bad.isEmpty()) {
      List<FieldError> errors = new ArrayList<>(bad.size());
      for (String key : bad) {
        errors.add(new FieldError(List.of(key), NOT_UTF8, STRING_UNICODE));
      }
      throw new RequestValidationException(errors);
    }
    String json =
        JsonWriter.write(payload).replace("%", "%25").replace("&", "%26").replace("+", "%2B");
    return ("jData=" + json).getBytes(StandardCharsets.UTF_8);
  }

  /**
   * Whether every key and string of {@code value}, at any depth, encodes as UTF-8. The whole value
   * is walked, so a {@code null} after a lone surrogate is still found.
   *
   * @throws NotWireValue when {@code value} holds a {@code null}, a key that is not a {@code
   *     String} or another type, or nests deeper than {@link JsonWriter#MAX_DEPTH}
   */
  private static boolean isUtf8(@Nullable Object value, int depth) {
    if (value instanceof String text) {
      return !hasLoneSurrogate(text);
    }
    // A container at this depth is JsonWriter's depth + 2 (the payload object is its depth 1).
    if (depth + 2 > JsonWriter.MAX_DEPTH) {
      throw new NotWireValue();
    }
    boolean ok = true;
    if (value instanceof Map<?, ?> map) {
      for (Map.Entry<?, ?> entry : map.entrySet()) {
        if (!(entry.getKey() instanceof String key)) {
          throw new NotWireValue();
        }
        ok &= !hasLoneSurrogate(key);
        ok &= isUtf8(entry.getValue(), depth + 1);
      }
      return ok;
    }
    if (value instanceof List<?> list) {
      for (Object item : list) {
        ok &= isUtf8(item, depth + 1);
      }
      return ok;
    }
    throw new NotWireValue();
  }

  /** Not a wire value; cheap (no stack trace) and always turned into an IAE by {@link #encode}. */
  private static final class NotWireValue extends RuntimeException {
    private static final long serialVersionUID = 1L;

    NotWireValue() {
      super(null, null, false, false);
    }
  }

  /** Whether {@code text} has a surrogate that is not part of a pair. */
  private static boolean hasLoneSurrogate(String text) {
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (Character.isHighSurrogate(c)
          && i + 1 < text.length()
          && Character.isLowSurrogate(text.charAt(i + 1))) {
        i++;
      } else if (Character.isSurrogate(c)) {
        return true;
      }
    }
    return false;
  }

  /** {@code key} with each lone surrogate shown as U+FFFD, so an error stays valid text. */
  private static String displayed(String key) {
    StringBuilder out = new StringBuilder(key.length());
    for (int i = 0; i < key.length(); i++) {
      char c = key.charAt(i);
      if (Character.isHighSurrogate(c)
          && i + 1 < key.length()
          && Character.isLowSurrogate(key.charAt(i + 1))) {
        out.append(c).append(key.charAt(++i));
      } else {
        out.append(Character.isSurrogate(c) ? '�' : c);
      }
    }
    return out.toString();
  }
}
