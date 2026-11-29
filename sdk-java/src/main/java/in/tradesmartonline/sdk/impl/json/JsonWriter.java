package in.tradesmartonline.sdk.impl.json;

import java.math.BigDecimal;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Writes compact JSON ({@code ","} and {@code ":"} separators, no spaces) with map keys in their
 * insertion order, never sorted.
 *
 * <p>Strings are escaped exactly as the contract's {@code jData} rules say (§3.2): {@code "} and
 * {@code \} with a backslash; U+0008, U+0009, U+000A, U+000C, U+000D as {@code \b \t \n \f \r};
 * every other character below U+0020 as backslash-{@code u00XX} with lower-case hex; everything
 * else as itself (non-ASCII, DEL, U+2028/U+2029 and {@code < > & '} are not escaped).
 *
 * <p>Accepted values: {@code Map} with {@code String} keys, {@code List}, {@code String}, {@code
 * Boolean}, {@code null}, {@link JsonNumber} (its text, which must be an RFC 8259 number), {@code
 * BigDecimal} (plain text, never an exponent), {@code Long} and {@code Integer}. A {@code
 * double}/{@code float}, any other type, a string with a lone surrogate (it cannot be encoded as
 * UTF-8), a {@code BigDecimal} whose plain text could be over {@value #MAX_PLAIN_CHARS} characters
 * and nesting deeper than {@value #MAX_DEPTH} are refused with {@link IllegalArgumentException},
 * whose message names no value.
 */
public final class JsonWriter {

  /** The deepest nesting of maps and lists written. */
  public static final int MAX_DEPTH = 512;

  /** The longest plain text a {@code BigDecimal} may have (64 KiB); a longer one is refused. */
  public static final int MAX_PLAIN_CHARS = 65_536;

  private static final Pattern NUMBER =
      Pattern.compile("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?");

  private static final char[] HEX = "0123456789abcdef".toCharArray();

  private JsonWriter() {}

  /**
   * Writes {@code value} as compact JSON text.
   *
   * @throws IllegalArgumentException when {@code value} holds something that cannot be written
   *     exactly
   */
  public static String write(@Nullable Object value) {
    StringBuilder out = new StringBuilder();
    write(out, value, 0);
    return out.toString();
  }

  private static void write(StringBuilder out, @Nullable Object value, int depth) {
    if (value == null) {
      out.append("null");
    } else if (value instanceof String s) {
      writeString(out, s);
    } else if (value instanceof Boolean b) {
      out.append(b.booleanValue() ? "true" : "false");
    } else if (value instanceof JsonNumber n) {
      if (!NUMBER.matcher(n.text()).matches()) {
        throw new IllegalArgumentException("a JsonNumber whose text is not a JSON number");
      }
      out.append(n.text());
    } else if (value instanceof BigDecimal d) {
      // An upper bound of the plain text's length, so 1E+999999999 is refused, never expanded.
      if ((long) d.precision() + Math.abs((long) d.scale()) + 2 > MAX_PLAIN_CHARS) {
        throw new IllegalArgumentException(
            "a BigDecimal whose plain text would be over " + MAX_PLAIN_CHARS + " characters");
      }
      out.append(d.toPlainString());
    } else if (value instanceof Long || value instanceof Integer) {
      out.append(value);
    } else if (value instanceof Map<?, ?> map) {
      writeMap(out, map, enter(depth));
    } else if (value instanceof List<?> list) {
      writeList(out, list, enter(depth));
    } else {
      throw new IllegalArgumentException(
          "cannot write a value of type " + value.getClass().getName() + " as JSON");
    }
  }

  private static int enter(int depth) {
    if (depth + 1 > MAX_DEPTH) {
      throw new IllegalArgumentException("JSON nesting depth over " + MAX_DEPTH);
    }
    return depth + 1;
  }

  private static void writeMap(StringBuilder out, Map<?, ?> map, int depth) {
    out.append('{');
    Iterator<? extends Map.Entry<?, ?>> entries = map.entrySet().iterator();
    while (entries.hasNext()) {
      Map.Entry<?, ?> entry = entries.next();
      if (!(entry.getKey() instanceof String key)) {
        throw new IllegalArgumentException("a JSON object key that is not a String");
      }
      writeString(out, key);
      out.append(':');
      write(out, entry.getValue(), depth);
      if (entries.hasNext()) {
        out.append(',');
      }
    }
    out.append('}');
  }

  private static void writeList(StringBuilder out, List<?> list, int depth) {
    out.append('[');
    for (int i = 0; i < list.size(); i++) {
      if (i > 0) {
        out.append(',');
      }
      write(out, list.get(i), depth);
    }
    out.append(']');
  }

  private static void writeString(StringBuilder out, String s) {
    out.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\b' -> out.append("\\b");
        case '\t' -> out.append("\\t");
        case '\n' -> out.append("\\n");
        case '\f' -> out.append("\\f");
        case '\r' -> out.append("\\r");
        default -> {
          if (c < 0x20) {
            out.append("\\u00").append(HEX[c >> 4]).append(HEX[c & 0xF]);
          } else if (Character.isHighSurrogate(c)
              && i + 1 < s.length()
              && Character.isLowSurrogate(s.charAt(i + 1))) {
            out.append(c).append(s.charAt(++i));
          } else if (Character.isSurrogate(c)) {
            throw new IllegalArgumentException("a lone surrogate in a JSON string");
          } else {
            out.append(c);
          }
        }
      }
    }
    out.append('"');
  }
}
