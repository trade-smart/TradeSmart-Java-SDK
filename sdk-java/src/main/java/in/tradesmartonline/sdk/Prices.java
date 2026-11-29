package in.tradesmartonline.sdk;

import in.tradesmartonline.sdk.impl.types.Decimals;
import in.tradesmartonline.sdk.impl.types.DoubleText;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.Objects;

/**
 * Price helpers.
 *
 * @since 2.1.0
 */
public final class Prices {

  /**
   * The arithmetic of the Python reference's default decimal context (28 significant digits, ties
   * to even), so the results match it digit for digit.
   */
  private static final MathContext PYTHON_DECIMAL = new MathContext(28, RoundingMode.HALF_EVEN);

  private Prices() {}

  /**
   * Rounds {@code price} to the nearest multiple of {@code tickSize}. A half-way price rounds away
   * from zero ({@code -100.025} at tick {@code 0.05} gives {@code -100.05}), and the result has the
   * tick's decimal places, the tick's trailing zeros ignored ({@code 100.04} at tick {@code 0.10}
   * gives {@code 100.0}; at tick {@code 1}, {@code 1234.5} gives {@code 1235}).
   *
   * <p>A negative price that rounds to zero gives zero ({@code BigDecimal} has no negative zero;
   * the Python reference writes {@code -0.00}).
   *
   * @param price the price
   * @param tickSize the tick size, greater than zero
   * @return the rounded price
   * @throws IllegalArgumentException when {@code tickSize} is zero or below; the message never
   *     contains a value
   */
  public static BigDecimal roundToTick(BigDecimal price, BigDecimal tickSize) {
    Objects.requireNonNull(price, "price");
    Objects.requireNonNull(tickSize, "tickSize");
    if (tickSize.signum() <= 0) {
      throw new IllegalArgumentException("tickSize must be greater than 0");
    }
    BigDecimal ticks = price.divide(tickSize, PYTHON_DECIMAL).setScale(0, RoundingMode.HALF_UP);
    int places = Math.max(tickSize.stripTrailingZeros().scale(), 0);
    return ticks.multiply(tickSize, PYTHON_DECIMAL).setScale(places, RoundingMode.HALF_EVEN);
  }

  /**
   * {@link #roundToTick(BigDecimal, BigDecimal)} for {@code double} values, each read through its
   * shortest round-trip decimal (never its binary expansion), so {@code roundToTick(1584.45 *
   * 1.001, 0.05)} is {@code 1586.05}.
   *
   * @param price the price
   * @param tickSize the tick size, greater than zero
   * @return the rounded price
   * @throws IllegalArgumentException when either value is NaN or infinite or {@code tickSize} is
   *     zero or below
   */
  public static BigDecimal roundToTick(double price, double tickSize) {
    BigDecimal tick = finite(tickSize, "tickSize");
    return roundToTick(finite(price, "price"), tick);
  }

  /**
   * {@link #roundToTick(BigDecimal, BigDecimal)} for decimal text (surrounding whitespace ignored;
   * the contract's decimal grammar: no {@code NaN}, {@code Infinity} or {@code _} separators).
   *
   * @param price the price as decimal text
   * @param tickSize the tick size as decimal text, greater than zero
   * @return the rounded price
   * @throws IllegalArgumentException when either text is not a finite decimal or {@code tickSize}
   *     is zero or below; the message never contains the text
   */
  public static BigDecimal roundToTick(String price, String tickSize) {
    BigDecimal tick = decimal(tickSize, "tickSize");
    return roundToTick(decimal(price, "price"), tick);
  }

  private static BigDecimal finite(double value, String name) {
    if (!Double.isFinite(value)) {
      throw new IllegalArgumentException(name + " must be a finite number");
    }
    return DoubleText.shortest(value);
  }

  private static BigDecimal decimal(String text, String name) {
    Objects.requireNonNull(text, name);
    try {
      return Decimals.parse(text);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(name + " must be a finite number");
    }
  }
}
