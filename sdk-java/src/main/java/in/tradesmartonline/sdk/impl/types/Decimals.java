package in.tradesmartonline.sdk.impl.types;

import java.math.BigDecimal;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The contract's decimal (price) grammar and plain decimal text.
 *
 * <p>Accepted after trimming: an optional sign, ASCII digits with an optional fraction (either side
 * of the point may be empty, not both), and an optional exponent; the value's exponent (exponent
 * minus fraction digits) must lie within ±{@value #MAX_EXPONENT}. No {@code _} separators, no
 * non-ASCII digits, no {@code NaN} or {@code Infinity} (the JavaScript SDK's grammar, design
 * §7.15).
 */
public final class Decimals {

  /** The largest exponent magnitude accepted (its plain text would otherwise be huge). */
  public static final int MAX_EXPONENT = 1000;

  private static final Pattern GRAMMAR =
      Pattern.compile("[+-]?(?:([0-9]+)(?:\\.([0-9]*))?|\\.([0-9]+))(?:[eE]([+-]?[0-9]{1,9}))?");

  private Decimals() {}

  /**
   * Parses decimal text (surrounding whitespace ignored, as Python's {@code str.strip()} defines
   * it: {@link Whitespace}).
   *
   * @throws NumberFormatException when the text is not in the grammar; the message names no value
   */
  public static BigDecimal parse(String text) {
    String trimmed = Whitespace.strip(text);
    Matcher m = GRAMMAR.matcher(trimmed);
    if (!m.matches()) {
      throw new NumberFormatException("not a decimal number");
    }
    String afterPoint = m.group(2);
    String onlyFraction = m.group(3);
    String exponentText = m.group(4);
    int fractionDigits =
        afterPoint != null ? afterPoint.length() : onlyFraction != null ? onlyFraction.length() : 0;
    long exponent = exponentText == null ? 0 : Long.parseLong(exponentText);
    if (Math.abs(exponent - fractionDigits) > MAX_EXPONENT) {
      throw new NumberFormatException("decimal exponent out of range");
    }
    return new BigDecimal(trimmed);
  }

  /**
   * The plain text of {@code value}: no exponent, its own trailing zeros kept, and no sign on zero
   * ({@code BigDecimal} has no negative zero).
   */
  public static String plain(BigDecimal value) {
    return value.toPlainString();
  }
}
