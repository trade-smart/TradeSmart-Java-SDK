package in.tradesmartonline.sdk.impl.options;

import in.tradesmartonline.sdk.impl.types.DoubleText;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The cost-of-carry forward (sdk-behaviour.md §10.3; Python {@code _option_contracts.py}): pure
 * functions, no I/O. Not API.
 */
public final class Carry {

  /** Exchanges whose options are written on the future itself (no carry). */
  private static final Set<String> OPTIONS_ON_FUTURES = Set.of("MCX");

  private Carry() {}

  /**
   * The forward an option's Black-76 price uses, and whether the future expires with the option.
   *
   * @param forward the forward; not finite when the inputs are not (the caller maps that to null)
   * @param sameExpiryFuture whether the future's expiry date is the option's
   */
  public record Forward(double forward, boolean sameExpiryFuture) {}

  /**
   * A future's price brought to the option's expiry: {@code F * exp(-(r - q) * (Tf - To))}. A
   * factor that underflows to 0 gives 0; a non-finite input (or a product that overflows) gives a
   * non-finite result, as Python's.
   *
   * @param futurePrice the future's price {@code F}
   * @param rate the risk-free rate {@code r}
   * @param futureYears years to the future's expiry {@code Tf}
   * @param optionYears years to the option's expiry {@code To}
   * @param dividendYield the index's dividend yield, or the foreign rate of a currency pair {@code
   *     q}
   * @return the forward
   * @throws IllegalArgumentException when the carry factor overflows a {@code double} (an absurd
   *     finite rate or yield, §10.3 "Rate and yield range")
   */
  public static double adjustedForward(
      double futurePrice,
      double rate,
      double futureYears,
      double optionYears,
      double dividendYield) {
    double factor = StrictMath.exp(-(rate - dividendYield) * (futureYears - optionYears));
    if (factor == Double.POSITIVE_INFINITY) {
      throw new IllegalArgumentException(
          "rate - dividendYield is out of range: exp(-(rate - dividendYield) * (futureYears -"
              + " optionYears)) overflows a float (rate="
              + DoubleText.shortestText(rate)
              + ", dividendYield="
              + DoubleText.shortestText(dividendYield)
              + ", futureYears="
              + DoubleText.shortestText(futureYears)
              + ", optionYears="
              + DoubleText.shortestText(optionYears)
              + ")");
    }
    return futurePrice * factor;
  }

  /**
   * The Black-76 forward of an option from a future's price: carried to the option's expiry ({@link
   * #adjustedForward}) on every exchange except MCX (options on the future itself), and used as is
   * for a future of the option's own expiry, whatever the dividend yield.
   *
   * @param exchange the exchange (trimmed, any case)
   * @param optionExpiry the option's expiry date
   * @param futureExpiry the future's expiry date
   * @param futurePrice the future's price
   * @param rate the risk-free rate
   * @param dividendYield the dividend yield (or foreign rate)
   * @param now the current instant
   * @param expiryTime the IST close override for both expiries, or {@code null}
   * @return the forward
   * @throws IllegalArgumentException as {@link #adjustedForward} and {@link ExpiryInstants#instant}
   */
  public static Forward optionForward(
      String exchange,
      LocalDate optionExpiry,
      LocalDate futureExpiry,
      double futurePrice,
      double rate,
      double dividendYield,
      Instant now,
      @Nullable String expiryTime) {
    boolean sameExpiry = futureExpiry.equals(optionExpiry);
    String key = Whitespace.strip(exchange).toUpperCase(Locale.ROOT);
    if (sameExpiry || OPTIONS_ON_FUTURES.contains(key)) {
      return new Forward(futurePrice, sameExpiry);
    }
    double optionYears =
        ExpiryInstants.yearsBetween(
            now, ExpiryInstants.instant(exchange, optionExpiry, expiryTime));
    double futureYears =
        ExpiryInstants.yearsBetween(
            now, ExpiryInstants.instant(exchange, futureExpiry, expiryTime));
    return new Forward(
        adjustedForward(futurePrice, rate, futureYears, optionYears, dividendYield), false);
  }
}
