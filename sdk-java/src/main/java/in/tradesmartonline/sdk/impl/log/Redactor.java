package in.tradesmartonline.sdk.impl.log;

import in.tradesmartonline.sdk.impl.json.JsonNumber;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * Secret redaction (sdk-behaviour.md §13): the redacted keys (any case) and text patterns, and the
 * cut of error bodies. Mirrors the Python SDK's {@code tradesmart._logging} module
 * (https://github.com/trade-smart/TradeSmart-Python-SDK); the JSON-pair pattern follows the
 * JavaScript SDK's stricter form (a quoted value may hold escaped quotes or the other quote
 * character, an unquoted value such as a number is masked too), and a quoted secret without its
 * closing quote is masked to the end of the text.
 */
public final class Redactor {

  /** What every secret becomes. */
  public static final String MASK = "***";

  /** The longest error body kept (500 for script-master errors, passed explicitly). */
  public static final int BODY_LIMIT = 2000;

  /** Shown instead of a structure nested too deeply to walk. */
  public static final String TOO_DEEP = "<response nested too deeply to show>";

  /**
   * The deepest nesting walked. Above the JSON reader's limit (512), so a parsed body is always
   * redacted in full; only a structure built in code (or a cycle) can reach it.
   */
  static final int MAX_DEPTH = 1000;

  /**
   * Keys whose values are secrets, in normalised form: lower case with {@code _} and {@code -}
   * removed, so {@code secretKey}, {@code SecretKey}, {@code SECRET_KEY} and {@code secret-key} are
   * the same key ({@link #isSensitiveKey}).
   */
  private static final Set<String> SENSITIVE_KEYS =
      Set.of(
          "authorization",
          "accesstoken",
          "susertoken",
          "refreshtoken",
          "checksum",
          "code",
          "secretkey",
          "appkey",
          "password");

  /** The text alternation: each key with an optional {@code _} or {@code -} between its letters. */
  private static final String KEYS_ALT =
      SENSITIVE_KEYS.stream().sorted().map(Redactor::keySource).collect(Collectors.joining("|"));

  // Python's re is Unicode-aware for str patterns (\s, \b and IGNORECASE); these flags match it.
  private static final int FLAGS =
      Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS;
  private static final Pattern BEARER = Pattern.compile("Bearer\\s+\\S+", FLAGS);
  // The quoted key and its colon only; the value is scanned by hand, in linear time and without
  // the deep recursion a repeated regex group causes in java.util.regex on long values.
  private static final Pattern JSON_KEY =
      Pattern.compile("([\"'])(?:" + KEYS_ALT + ")\\1\\s*:\\s*", FLAGS);
  private static final Pattern PAIR = Pattern.compile("\\b(" + KEYS_ALT + ")=[^&\\s]*", FLAGS);

  private Redactor() {}

  /** Whether {@code key} names a secret, in any case and with or without {@code _} or {@code -}. */
  public static boolean isSensitiveKey(String key) {
    return SENSITIVE_KEYS.contains(key.toLowerCase(Locale.ROOT).replace("_", "").replace("-", ""));
  }

  /** A regex source for one normalised key, allowing {@code _} or {@code -} between its letters. */
  private static String keySource(String name) {
    StringBuilder out = new StringBuilder(name.length() * 6);
    for (int i = 0; i < name.length(); i++) {
      if (i > 0) {
        out.append("[_-]?");
      }
      out.append(name.charAt(i)); // the names are ASCII letters
    }
    return out.toString();
  }

  /** {@code text} with every secret pattern of §13 masked. */
  public static String redact(String text) {
    String out = BEARER.matcher(text).replaceAll("Bearer " + MASK);
    out = maskJsonPairs(out);
    return PAIR.matcher(out).replaceAll(m -> Matcher.quoteReplacement(m.group(1) + "=" + MASK));
  }

  /**
   * {@code text} redacted, then cut to at most {@code maxLength} code points. Redaction comes
   * first, so a secret is never half-shown at the cut, and the cut never splits a surrogate pair.
   */
  public static String redact(String text, int maxLength) {
    String out = redact(text);
    if (out.codePointCount(0, out.length()) <= maxLength) {
      return out;
    }
    return out.substring(0, out.offsetByCodePoints(0, maxLength));
  }

  /**
   * An unmodifiable, order-keeping copy of {@code map} with secrets masked: the value under a
   * redacted key (any case) becomes {@code ***} (whatever it is, {@code null} included), strings
   * are redacted as text, and nested values are converted as {@link #redactValue} says. Never
   * mutates the input. A part nested more than {@value #MAX_DEPTH} levels deep is replaced by
   * {@link #TOO_DEEP}.
   */
  public static Map<String, @Nullable Object> redactMap(Map<?, ?> map) {
    return walkMap(map, 0, false, true);
  }

  /**
   * {@code value} with secrets masked. A {@code Map} becomes an unmodifiable, order-keeping map
   * (keys as text; the value under a redacted key is {@code ***}); any other {@code Collection} and
   * an {@code Object[]} become an unmodifiable list in iteration order; an {@code Optional} keeps
   * its shape with its content walked; a {@code String} is redacted as text; a JSON number read by
   * the SDK's JSON reader becomes an exact {@link BigDecimal} (its text when it is outside the
   * range every supported JDK holds: {@link JsonNumber#exactValue}), so no internal type reaches a
   * public value; a {@code Throwable} becomes {@code "<SimpleName>: <redacted message>"}; anything
   * else is returned as it is. The result of a map, collection or array is serializable when its
   * leaves are. A value nested too deeply to walk (or a cycle) becomes {@link #TOO_DEEP} as a whole
   * (sdk-behaviour.md §4.2).
   */
  public static @Nullable Object redactValue(@Nullable Object value) {
    try {
      return walk(value, 0, true, true);
    } catch (TooDeep e) {
      return TOO_DEEP;
    }
  }

  /**
   * As {@link #redactValue}, but a JSON number read by the SDK's JSON reader stays a {@link
   * JsonNumber}, for writing wire data back as JSON ({@code JsonWriter} writes its text unchanged):
   * no number is ever expanded, so the text written stays the size order of the text read. Not for
   * public values.
   */
  public static @Nullable Object redactWire(@Nullable Object value) {
    try {
      return walk(value, 0, true, false);
    } catch (TooDeep e) {
      return TOO_DEEP;
    }
  }

  /** As {@link #redactMap}, but JSON numbers stay {@link JsonNumber}s ({@link #redactWire}). */
  public static Map<String, @Nullable Object> redactWireMap(Map<?, ?> map) {
    return walkMap(map, 0, false, false);
  }

  /**
   * @param whole a value nested too deeply replaces the whole result ({@link TooDeep})
   * @param exact a JSON number becomes its exact value, else it stays a {@link JsonNumber}
   */
  private static @Nullable Object walk(
      @Nullable Object value, int depth, boolean whole, boolean exact) {
    if (value instanceof String text) {
      return redact(text);
    }
    if (value instanceof JsonNumber number) {
      return exact ? number.exactValue() : number;
    }
    if (value instanceof Throwable error) {
      String message = error.getMessage();
      return redact(error.getClass().getSimpleName() + (message == null ? "" : ": " + message));
    }
    if (!(value instanceof Map<?, ?>)
        && !(value instanceof Collection<?>)
        && !(value instanceof Object[])
        && !(value instanceof Optional<?>)) {
      return value;
    }
    if (depth >= MAX_DEPTH) {
      if (whole) {
        throw new TooDeep();
      }
      return TOO_DEEP;
    }
    if (value instanceof Map<?, ?> map) {
      return walkMap(map, depth, whole, exact);
    }
    if (value instanceof Optional<?> optional) {
      return optional.isPresent()
          ? Optional.ofNullable(walk(optional.get(), depth + 1, whole, exact))
          : optional;
    }
    Collection<?> items =
        value instanceof Object[] array ? Arrays.asList(array) : (Collection<?>) value;
    List<@Nullable Object> out = new ArrayList<>(items.size());
    for (Object item : items) {
      out.add(walk(item, depth + 1, whole, exact));
    }
    return Collections.unmodifiableList(out);
  }

  private static Map<String, @Nullable Object> walkMap(
      Map<?, ?> map, int depth, boolean whole, boolean exact) {
    Map<String, @Nullable Object> out = new LinkedHashMap<>();
    for (Map.Entry<?, ?> entry : map.entrySet()) {
      String key = String.valueOf(entry.getKey());
      out.put(key, isSensitiveKey(key) ? MASK : walk(entry.getValue(), depth + 1, whole, exact));
    }
    return Collections.unmodifiableMap(out);
  }

  /** Masks the value of every {@code "key": value} / {@code 'key': value} pair of a secret key. */
  private static String maskJsonPairs(String text) {
    Matcher key = JSON_KEY.matcher(text);
    StringBuilder out = new StringBuilder();
    int copied = 0;
    int from = 0;
    while (key.find(from)) {
      int start = key.end();
      from = start;
      if (start >= text.length()) {
        break;
      }
      char first = text.charAt(start);
      String masked;
      int end;
      if (first == '"' || first == '\'') {
        int close = closingQuote(text, start);
        end = close < 0 ? text.length() : close + 1;
        masked = close < 0 ? first + MASK : first + MASK + first;
      } else {
        end = bareEnd(text, start);
        masked = MASK;
      }
      if (end == start) {
        continue;
      }
      out.append(text, copied, start).append(masked);
      copied = end;
      from = end;
    }
    if (copied == 0) {
      return text;
    }
    return out.append(text, copied, text.length()).toString();
  }

  /** The index of the unescaped quote closing the value that opens at {@code open}, else -1. */
  private static int closingQuote(String text, int open) {
    char quote = text.charAt(open);
    int i = open + 1;
    while (i < text.length()) {
      char c = text.charAt(i);
      if (c == '\\') {
        i += 2;
      } else if (c == quote) {
        return i;
      } else {
        i++;
      }
    }
    return -1;
  }

  /** The end of an unquoted value: the first comma, brace, bracket, quote or whitespace. */
  private static int bareEnd(String text, int start) {
    int i = start;
    while (i < text.length()) {
      char c = text.charAt(i);
      if (c == ',' || c == '}' || c == ']' || c == '"' || c == '\'' || isSpace(c)) {
        break;
      }
      i++;
    }
    return i;
  }

  private static boolean isSpace(char c) {
    return Character.isWhitespace(c) || Character.isSpaceChar(c);
  }

  /** Ends the walk of {@link #redactValue} at a value nested too deeply. */
  private static final class TooDeep extends RuntimeException {
    private static final long serialVersionUID = 1L;

    TooDeep() {
      super(null, null, false, false);
    }
  }
}
