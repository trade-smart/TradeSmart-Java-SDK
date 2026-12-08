package in.tradesmartonline.sdk.impl.log;

import java.util.regex.Pattern;

/**
 * Server-controlled text made safe for an error message or a log line (sdk-behaviour.md §13).
 * Mirrors the Python SDK's {@code tradesmart._text} module.
 *
 * <p>Every C0 and C1 control character, DEL, and every bidirectional control (the embeddings and
 * overrides U+202A-U+202E, the isolates U+2066-U+2069) becomes one space, so server text can never
 * forge a line, move the cursor or reorder the text around it. Nothing is trimmed or collapsed.
 * This class does not mask secrets: {@link Redactor} does, and it runs first, so a secret is never
 * half-shown at a cut. An exception's {@code emsg()} stays the raw server text; only messages are
 * cleaned.
 */
public final class ServerText {

  /** The longest text kept in a failure message, in code points. */
  public static final int MESSAGE_LIMIT = 2000;

  /** The longest single server value kept in a message (a stream reject text, an account name). */
  public static final int VALUE_LIMIT = 500;

  /** What a cut text ends with (U+2026). */
  private static final String ELLIPSIS = Character.toString(0x2026);

  // One character class, written with escapes: the source holds no literal control or bidi
  // character. U+0000-U+001F, U+007F-U+009F, U+202A-U+202E, U+2066-U+2069.
  private static final Pattern CONTROLS =
      Pattern.compile("[\\u0000-\\u001f\\u007f-\\u009f\\u202a-\\u202e\\u2066-\\u2069]");

  private ServerText() {}

  /** {@code text} with every control and bidi control character replaced by one space. */
  public static String clean(String text) {
    return CONTROLS.matcher(text).replaceAll(" ");
  }

  /**
   * {@link #clean(String)}, then cut to at most {@code maxCodePoints} code points: a longer text
   * becomes its first {@code maxCodePoints} code points followed by an ellipsis (U+2026). The cut
   * never splits a surrogate pair.
   */
  public static String clean(String text, int maxCodePoints) {
    return cut(clean(text), maxCodePoints);
  }

  /**
   * {@code text} redacted ({@link Redactor#redact(String)}), cleaned, and redacted again. The
   * second pass is defence in depth: cleaning turns a control character into a space, which can
   * join a secret the first pass could not see (a {@code Bearer} and a token split by an escape
   * character, a quoted key with a control before its colon).
   */
  public static String redactAndClean(String text) {
    return Redactor.redact(clean(Redactor.redact(text)));
  }

  /**
   * {@link #redactAndClean(String)}, then cut to at most {@code maxCodePoints} code points as
   * {@link #clean(String, int)} does. Redaction comes before the cut, so a secret is never
   * half-shown at it.
   */
  public static String redactAndClean(String text, int maxCodePoints) {
    return cut(redactAndClean(text), maxCodePoints);
  }

  private static String cut(String text, int maxCodePoints) {
    if (text.codePointCount(0, text.length()) <= maxCodePoints) {
      return text;
    }
    return text.substring(0, text.offsetByCodePoints(0, maxCodePoints)) + ELLIPSIS;
  }
}
