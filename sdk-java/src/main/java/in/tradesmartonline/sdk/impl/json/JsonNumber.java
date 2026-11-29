package in.tradesmartonline.sdk.impl.json;

import java.math.BigDecimal;

/**
 * A JSON number kept as its exact source text, never read through a {@code double}. A field type
 * converts it later (to a {@code BigDecimal}, a {@code long} or a string id).
 *
 * @param text the number exactly as written in the JSON text
 */
public record JsonNumber(String text) {

  /**
   * The largest written exponent magnitude converted to a {@code BigDecimal}: beyond it the plain
   * text of the value could be gigabytes ({@code 1e999999999}), so the number stays its text.
   */
  public static final int MAX_EXPONENT = 10_000;

  /** Exponent digits beyond this many (leading zeros dropped) cannot fit a {@code long}. */
  private static final int MAX_EXPONENT_DIGITS = 18;

  /**
   * The number as an exact value for {@code raw}, {@code extra} and redacted bodies: a {@code
   * BigDecimal}, or the text itself when its written exponent lies beyond ±{@value #MAX_EXPONENT}
   * (it is never expanded) or the number lies outside the range that every supported JDK's {@code
   * BigDecimal(String)} accepts, so the result never depends on the JDK.
   *
   * <p>JDK 17 refuses an exponent that does not fit an {@code int} ("Exponent overflow") and a
   * scale (fraction digits minus exponent) outside the {@code int} range. JDK 21+ also accepts some
   * of the former, such as {@code 1e2147483648} (scale {@code Integer.MIN_VALUE}). The scale and
   * the exponent are therefore computed here from the text, and the number becomes a {@code
   * BigDecimal} only when the exponent fits an {@code int} and the scale lies in {@code
   * [Integer.MIN_VALUE + 1, Integer.MAX_VALUE]}. A scale of {@code Integer.MIN_VALUE} always needs
   * an exponent beyond an {@code int}, so it is text on every JDK.
   *
   * @return a {@code BigDecimal} or {@link #text}
   */
  public Object exactValue() {
    int e = Math.max(text.indexOf('e'), text.indexOf('E'));
    int point = text.indexOf('.');
    int mantissaEnd = e < 0 ? text.length() : e;
    long fractionDigits = point < 0 || point > mantissaEnd ? 0 : mantissaEnd - point - 1;
    long exponent = 0;
    if (e >= 0) {
      int start = e + 1;
      boolean negative = false;
      if (start < text.length() && (text.charAt(start) == '+' || text.charAt(start) == '-')) {
        negative = text.charAt(start) == '-';
        start++;
      }
      while (start < text.length() - 1 && text.charAt(start) == '0') {
        start++;
      }
      String digits = text.substring(start);
      if (digits.isEmpty() || digits.length() > MAX_EXPONENT_DIGITS) {
        return text;
      }
      try {
        exponent = Long.parseLong(digits);
      } catch (NumberFormatException ex) {
        return text;
      }
      if (exponent > MAX_EXPONENT) {
        return text;
      }
      exponent = negative ? -exponent : exponent;
    }
    long scale = fractionDigits - exponent;
    if (exponent != (int) exponent || scale <= Integer.MIN_VALUE || scale > Integer.MAX_VALUE) {
      return text;
    }
    try {
      return new BigDecimal(text);
    } catch (NumberFormatException ex) {
      return text;
    }
  }
}
