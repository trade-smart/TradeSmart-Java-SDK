package in.tradesmartonline.sdk.impl.wire;

import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.impl.types.Decimals;
import in.tradesmartonline.sdk.impl.types.DoubleText;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.math.BigDecimal;

/**
 * The wire text of a price input (sdk-behaviour.md §7.3): always plain decimal text, never an
 * exponent and never a binary expansion.
 *
 * <ul>
 *   <li>{@code BigDecimal}: its plain text, trailing zeros kept ({@code 101.10} → {@code
 *       "101.10"}).
 *   <li>{@code String}: checked against the contract's decimal grammar ({@link Decimals#parse}) and
 *       sent with its own digits, as Python writes {@code format(Decimal(text.strip()), "f")}:
 *       trailing zeros and the sign of a negative zero kept ({@code "-0.00"} stays {@code
 *       "-0.00"}), an exponent applied ({@code "1e2"} → {@code "100"}), a {@code +} sign and
 *       leading zeros dropped.
 *   <li>{@code Long}/{@code Integer}: the integer's text ({@code 2000} → {@code "2000"}).
 *   <li>{@code Double}: its shortest round-trip text from {@link DoubleText}, the same on every JDK
 *       ({@code 0.1 + 0.2} → {@code "0.30000000000000004"}, {@code 1e-7} → {@code "0.0000001"}).
 * </ul>
 *
 * <p>Anything else, a string outside the grammar, a non-finite double or a value whose exponent is
 * beyond ±{@value Decimals#MAX_EXPONENT} is a {@link RequestValidationException} on the field; its
 * message never contains the value. Range rules (a price ≥ 0, &gt; 0 for a limit order) are the
 * caller's.
 */
public final class PriceText {

  /**
   * What a builder keeps for a NaN or infinite {@code double} price input: an opaque value (not a
   * {@code Double}) that {@link #of} refuses with {@code finite_number} on the field, so the call
   * still fails with nothing sent.
   */
  public static final Object NOT_FINITE = new NotFinite();

  /** The type of {@link #NOT_FINITE}. */
  private static final class NotFinite {
    @Override
    public String toString() {
      return "not a finite number";
    }
  }

  private PriceText() {}

  /**
   * A builder's {@code double} price input converted at the edge (no binary floating point reaches
   * the wire): a finite value is its shortest decimal ({@link DoubleText#shortest}, so its plain
   * text is the wire text), a NaN or infinite one is {@link #NOT_FINITE}. Never a {@code Double}.
   *
   * @param value the price
   * @return a {@code BigDecimal} or {@link #NOT_FINITE}
   */
  public static Object fromDouble(double value) {
    return Double.isFinite(value) ? DoubleText.shortest(value) : NOT_FINITE;
  }

  /**
   * A builder's {@code long} price input converted at the edge: the integer as a {@code BigDecimal}
   * of scale 0 (wire text the integer's digits).
   *
   * @param value the price
   * @return the value
   */
  public static BigDecimal fromLong(long value) {
    return BigDecimal.valueOf(value);
  }

  /**
   * The wire text of {@code input}.
   *
   * @param input a {@code BigDecimal}, {@code String}, {@code Long}, {@code Integer} or {@code
   *     Double}
   * @param field the wire key the error names, such as {@code "prc"}
   * @throws RequestValidationException when {@code input} is not a usable price
   */
  public static String of(Object input, String field) {
    if (input == NOT_FINITE) {
      throw RequestValidationException.of(field, "finite_number", "expected a finite number");
    }
    if (input instanceof BigDecimal decimal) {
      if (Math.abs((long) decimal.scale()) > Decimals.MAX_EXPONENT) {
        throw RequestValidationException.of(field, "value_error", "decimal exponent out of range");
      }
      return decimal.toPlainString();
    }
    if (input instanceof String text) {
      return ofText(text, field);
    }
    if (input instanceof Long || input instanceof Integer) {
      return input.toString();
    }
    if (input instanceof Double number) {
      if (!Double.isFinite(number)) {
        throw RequestValidationException.of(field, "finite_number", "expected a finite number");
      }
      return DoubleText.plain(number);
    }
    throw RequestValidationException.of(
        field,
        "decimal_type",
        "expected a BigDecimal, decimal text, an integer or a finite double");
  }

  private static String ofText(String text, String field) {
    BigDecimal value;
    try {
      value = Decimals.parse(text);
    } catch (NumberFormatException e) {
      throw RequestValidationException.of(field, "decimal_parsing", "expected decimal text");
    }
    String plain = value.toPlainString();
    // BigDecimal has no negative zero; Python's Decimal keeps the sign, so put it back.
    if (value.signum() == 0 && Whitespace.strip(text).startsWith("-")) {
      return "-" + plain;
    }
    return plain;
  }
}
