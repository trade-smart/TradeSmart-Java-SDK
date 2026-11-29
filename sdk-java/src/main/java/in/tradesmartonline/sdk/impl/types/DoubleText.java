package in.tradesmartonline.sdk.impl.types;

import java.math.BigDecimal;
import java.math.BigInteger;

/**
 * The shortest decimal that reads back as a given {@code double}: the same digits on every JDK.
 *
 * <p>{@code Double.toString} gives the shortest digits only from JDK 19 (Schubfach); the SDK's
 * floor is 17, whose {@code Double.toString} can give more digits than needed (JDK-4511638: on
 * 17.0.21 {@code 1e23} prints as {@code "9.999999999999999E22"}). So the SDK never uses it for wire
 * text and computes the digits here instead.
 *
 * <p>The result is the output Schubfach and Ryu define: of the decimals that round to the double
 * (IEEE round to nearest, ties to even, so the interval ends are included when the double's
 * significand is even), the ones with the fewest significant digits, and of those the closest to
 * the double, a tie going to the even last digit. That is exactly what Python's {@code repr} and
 * JavaScript's {@code Number.prototype.toString} give, and what JDK 19+'s {@code Double.toString}
 * gives except for its rule that picks two digits where one suffices (only for the smallest
 * subnormals, such as {@code 4.9E-324} for Python's {@code 5e-324}); the SDK follows Python.
 *
 * <p>The digits are found with exact {@link BigInteger} arithmetic instead of Schubfach's 128-bit
 * table of powers of ten: the same result, provably exact, and fast enough for a price (a few
 * microseconds). No binary floating-point operation decides a digit.
 */
public final class DoubleText {

  private static final long SIGNIFICAND_MASK = (1L << 52) - 1;
  private static final int EXPONENT_BIAS_AND_SHIFT = 1075; // 1023 + 52
  private static final int MIN_BINARY_EXPONENT = -1074;

  private DoubleText() {}

  /**
   * The shortest decimal of {@code value} (see the class description), with no trailing zeros in
   * its unscaled value; both zeros give {@link BigDecimal#ZERO}.
   *
   * @throws IllegalArgumentException when {@code value} is NaN or infinite
   */
  public static BigDecimal shortest(double value) {
    if (!Double.isFinite(value)) {
      throw new IllegalArgumentException("not a finite number");
    }
    if (value == 0) {
      return BigDecimal.ZERO;
    }
    BigDecimal magnitude = shortestPositive(Math.abs(value));
    return value < 0 ? magnitude.negate() : magnitude;
  }

  /**
   * The shortest decimal of {@code value} in plain notation (never an exponent), such as {@code
   * "0.0000001"} for {@code 1e-7} and {@code "100000000000000000000000"} for {@code 1e23}.
   *
   * @throws IllegalArgumentException when {@code value} is NaN or infinite
   */
  public static String plain(double value) {
    return shortest(value).toPlainString();
  }

  /**
   * {@code value} as {@code Double.toString} lays it out, but with the shortest digits on every
   * JDK: plain with at least one fraction digit when {@code 1e-3 <= |value| < 1e7} ({@code
   * "0.002"}, {@code "-1000000.0"}), else one digit, a point, the rest (at least one) and {@code E}
   * with the exponent ({@code "1.0E23"}, {@code "1.5E-5"}). Zeros, NaN and the infinities print as
   * Java prints them. For the numbers in a message (sdk-behaviour.md §10.3: "the language's
   * shortest round-trip form"); JDK 17-18's own {@code Double.toString} can print more digits.
   *
   * @param value any double
   * @return its text
   */
  public static String shortestText(double value) {
    if (Double.isNaN(value)) {
      return "NaN";
    }
    if (Double.isInfinite(value)) {
      return value > 0 ? "Infinity" : "-Infinity";
    }
    String sign = Double.doubleToRawLongBits(value) < 0 ? "-" : "";
    if (value == 0) {
      return sign + "0.0";
    }
    double magnitude = Math.abs(value);
    BigDecimal digits = shortestPositive(magnitude);
    if (magnitude >= 1e-3 && magnitude < 1e7) {
      String plain = digits.toPlainString();
      return sign + (plain.indexOf('.') < 0 ? plain + ".0" : plain);
    }
    String unscaled = digits.unscaledValue().toString();
    int exponent = unscaled.length() - 1 - digits.scale();
    String rest = unscaled.length() > 1 ? unscaled.substring(1) : "0";
    return sign + unscaled.charAt(0) + "." + rest + "E" + exponent;
  }

  /** The shortest decimal of a finite {@code value > 0}. */
  private static BigDecimal shortestPositive(double value) {
    long bits = Double.doubleToRawLongBits(value);
    int biasedExponent = (int) (bits >>> 52);
    long fraction = bits & SIGNIFICAND_MASK;
    long significand;
    int binaryExponent;
    if (biasedExponent == 0) { // subnormal
      significand = fraction;
      binaryExponent = MIN_BINARY_EXPONENT;
    } else {
      significand = fraction | (1L << 52);
      binaryExponent = biasedExponent - EXPONENT_BIAS_AND_SHIFT;
    }
    // value = significand * 2^binaryExponent. The decimals that round to it lie between the
    // midpoints to its neighbours. In units of 2^(binaryExponent - 2) the value is 4 * significand,
    // the upper midpoint 4 * significand + 2, and the lower one 4 * significand - 2, or - 1 when
    // the value is the lowest of its binade (the gap below is half as wide), but not for the
    // smallest normal, whose lower neighbour is a subnormal at the same spacing.
    boolean lowerGapHalved = fraction == 0 && biasedExponent > 1;
    BigInteger four = BigInteger.valueOf(significand).shiftLeft(2);
    Interval interval =
        new Interval(
            binaryExponent - 2,
            four.subtract(BigInteger.valueOf(lowerGapHalved ? 1 : 2)),
            four,
            four.add(BigInteger.TWO),
            (significand & 1) == 0);

    // The interval is about 2^binaryExponent wide, so it holds a multiple of 10^k for this k (10^k
    // is at most a tenth of that). Raise k while a multiple of 10^(k+1) still fits: the largest
    // such k gives the fewest significant digits.
    int k = (int) Math.floor(binaryExponent * 0.30102999566398120) - 2;
    while (interval.hasMultipleOf(k + 1)) {
      k++;
    }
    return new BigDecimal(interval.closestMultiplier(k), -k);
  }

  /**
   * The rounding interval of a double: {@code low}, {@code mid} (the double itself) and {@code
   * high} in units of {@code 2^unitExponent}; {@code inclusive} when the ends round to the double.
   */
  private record Interval(
      int unitExponent, BigInteger low, BigInteger mid, BigInteger high, boolean inclusive) {

    boolean hasMultipleOf(int k) {
      return lowestMultiplier(k).compareTo(highestMultiplier(k)) <= 0;
    }

    /**
     * The integer {@code c} for which {@code c * 10^k} is in the interval, closest to the double.
     */
    BigInteger closestMultiplier(int k) {
      BigInteger[] qr = numerator(mid, k).divideAndRemainder(denominator(k));
      int half = qr[1].shiftLeft(1).compareTo(denominator(k));
      BigInteger nearest =
          half > 0 || (half == 0 && qr[0].testBit(0)) ? qr[0].add(BigInteger.ONE) : qr[0];
      return nearest.max(lowestMultiplier(k)).min(highestMultiplier(k));
    }

    /** The smallest {@code c} with {@code c * 10^k} in the interval. */
    private BigInteger lowestMultiplier(int k) {
      BigInteger[] qr = numerator(low, k).divideAndRemainder(denominator(k));
      boolean onTheEnd = qr[1].signum() == 0;
      return onTheEnd && inclusive ? qr[0] : qr[0].add(BigInteger.ONE);
    }

    /** The largest {@code c} with {@code c * 10^k} in the interval. */
    private BigInteger highestMultiplier(int k) {
      BigInteger[] qr = numerator(high, k).divideAndRemainder(denominator(k));
      boolean onTheEnd = qr[1].signum() == 0;
      return onTheEnd && !inclusive ? qr[0].subtract(BigInteger.ONE) : qr[0];
    }

    /** {@code units * 2^unitExponent / 10^k} as numerator / denominator, both positive. */
    private BigInteger numerator(BigInteger units, int k) {
      BigInteger n = units.shiftLeft(Math.max(unitExponent, 0));
      return k < 0 ? n.multiply(BigInteger.TEN.pow(-k)) : n;
    }

    private BigInteger denominator(int k) {
      BigInteger d = BigInteger.ONE.shiftLeft(Math.max(-unitExponent, 0));
      return k > 0 ? d.multiply(BigInteger.TEN.pow(k)) : d;
    }
  }
}
