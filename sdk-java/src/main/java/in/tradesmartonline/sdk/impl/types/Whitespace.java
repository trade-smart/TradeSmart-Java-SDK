package in.tradesmartonline.sdk.impl.types;

/**
 * Whitespace exactly as Python's {@code str.isspace()} / {@code str.strip()} define it (Unicode
 * category Zs, or bidirectional class WS, B or S): U+0009-000D, U+001C-001F, U+0020, U+0085,
 * U+00A0, U+1680, U+2000-200A, U+2028, U+2029, U+202F, U+205F and U+3000. Java's {@code
 * String.strip()} and {@code isBlank()} miss U+0085, U+00A0, U+2007 and U+202F.
 */
public final class Whitespace {

  private Whitespace() {}

  /** Whether {@code c} is whitespace for Python. */
  public static boolean isSpace(char c) {
    return Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\u0085';
  }

  /** {@code text} without leading and trailing whitespace (Python's {@code str.strip()}). */
  public static String strip(String text) {
    int start = 0;
    int end = text.length();
    while (start < end && isSpace(text.charAt(start))) {
      start++;
    }
    while (end > start && isSpace(text.charAt(end - 1))) {
      end--;
    }
    return text.substring(start, end);
  }

  /** Whether {@code text} is empty or whitespace only. */
  public static boolean isBlank(String text) {
    for (int i = 0; i < text.length(); i++) {
      if (!isSpace(text.charAt(i))) {
        return false;
      }
    }
    return true;
  }
}
