package in.tradesmartonline.sdk.impl.options;

import in.tradesmartonline.sdk.greeks.Greeks;
import in.tradesmartonline.sdk.greeks.OptionGreeks;
import in.tradesmartonline.sdk.greeks.OptionPricing;
import in.tradesmartonline.sdk.impl.instruments.RowCache;
import in.tradesmartonline.sdk.impl.types.Decimals;
import in.tradesmartonline.sdk.impl.types.DoubleText;
import in.tradesmartonline.sdk.impl.types.FieldTypes;
import in.tradesmartonline.sdk.params.OptionGreeksParams;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import org.jspecify.annotations.Nullable;

/**
 * The non-I/O steps of {@code optionGreeks()} (sdk-behaviour.md §10.7; Python {@code
 * _option_contracts.py} "client assembly"): the checks before any request, the plan (option, model,
 * future), and the result from the fetched or given prices. Both clients fetch the data and hand it
 * to these functions. The maths on {@code double} lives here, off the wire path. Not API.
 */
public final class GreeksFlow {

  private static final String BLACK76 = "black76";
  private static final String BSM = "bsm";

  private GreeksFlow() {}

  /**
   * What {@code optionGreeks()} must fetch: {@code future} is quoted unless its price was given.
   *
   * @param exchange the exchange code
   * @param option the option
   * @param future the selected future, or {@code null} (a price was given for the underlying)
   * @param model {@code black76} or {@code bsm}
   */
  public record Plan(
      String exchange, OptionContract option, @Nullable UnderlyingFuture future, String model) {}

  /**
   * Step 0: {@code rate} and {@code dividendYield} finite, then each price {@code null} or a number
   * of an accepted type, then {@code expiryTime} {@code null} or {@code HH:MM[:SS]}. Nothing is
   * read or requested before this.
   *
   * @param params the options
   * @throws IllegalArgumentException naming the first failing parameter
   */
  public static void checkInputs(OptionGreeksParams params) {
    finite(params.rate(), "rate");
    finite(params.dividendYield(), "dividendYield");
    price(params.optionPrice(), "optionPrice");
    price(params.underlyingPrice(), "underlyingPrice");
    price(params.spotPrice(), "spotPrice");
    ExpiryInstants.checkExpiryTime(params.expiryTime());
  }

  /**
   * Step 2's refusal, checked before the script master is read: a spot and an underlying price
   * together.
   *
   * @param params the options
   * @throws IllegalArgumentException when both are given
   */
  public static void checkModel(OptionGreeksParams params) {
    if (params.spotPrice() != null && params.underlyingPrice() != null) {
      throw new IllegalArgumentException(
          "pass spotPrice (Black-Scholes-Merton) or underlyingPrice (Black-76), not both");
    }
  }

  /**
   * Resolves the option and chooses the model: {@code bsm} on a given spot, else {@code black76};
   * the underlying future is selected only when no price was given for it.
   *
   * @param index the exchange's script-master index
   * @param exchange the exchange code
   * @param tradingsymbol the option's trading symbol
   * @param params the options
   * @return the plan
   * @throws IllegalArgumentException for an unknown or malformed option, or no usable future
   */
  public static Plan plan(
      RowCache.Index index,
      String exchange,
      @Nullable String tradingsymbol,
      OptionGreeksParams params) {
    checkModel(params);
    if (tradingsymbol == null) {
      throw new IllegalArgumentException("tradingsymbol is required");
    }
    OptionContract option =
        OptionContracts.findOption(index.optionRows(tradingsymbol), tradingsymbol);
    if (params.spotPrice() != null) {
      return new Plan(exchange, option, null, BSM);
    }
    UnderlyingFuture future =
        params.underlyingPrice() == null
            ? OptionContracts.selectFuture(OptionContracts.futureRows(index, option), option)
            : null;
    return new Plan(exchange, option, future, BLACK76);
  }

  /**
   * Whether the option's expiry instant is at or before {@code now} (then it is not quoted).
   *
   * @param plan the plan
   * @param expiryTime the IST close override, or {@code null}
   * @param now the current instant
   * @return {@code true} once expired
   * @throws IllegalArgumentException for an exchange without a close and no {@code expiryTime}, or
   *     a malformed {@code expiryTime}
   */
  public static boolean hasExpired(Plan plan, @Nullable String expiryTime, Instant now) {
    return ExpiryInstants.hasExpired(plan.exchange(), plan.option().expiry(), expiryTime, now);
  }

  /**
   * The Greeks of {@code plan} from the fetched (or given) prices (§10.3, §10.5).
   *
   * @param plan the plan
   * @param optionPrice the option's price (given, or the quote's last price), or {@code null}
   * @param underlyingPrice the spot ({@code bsm}) or the future's price ({@code black76}), or
   *     {@code null}
   * @param params the options (rates and expiry time)
   * @param now the current instant
   * @return the result
   * @throws IllegalArgumentException when the carry factor overflows (an absurd finite rate)
   */
  public static OptionGreeks result(
      Plan plan,
      @Nullable Object optionPrice,
      @Nullable Object underlyingPrice,
      OptionGreeksParams params,
      Instant now) {
    double rate = params.rate();
    double dividendYield = params.dividendYield();
    String expiryTime = params.expiryTime();
    OptionContract option = plan.option();
    UnderlyingFuture future = plan.future();
    boolean black76 = BLACK76.equals(plan.model());
    Instant expiry = ExpiryInstants.instant(plan.exchange(), option.expiry(), expiryTime);
    double years = ExpiryInstants.yearsBetween(now, expiry);
    Double optionNumber = price(optionPrice, "optionPrice");
    Double underlying = price(underlyingPrice, black76 ? "underlyingPrice" : "spotPrice");
    Double forward = null;
    if (black76) {
      forward = underlying;
      if (forward != null && future != null) {
        double carried =
            Carry.optionForward(
                    plan.exchange(),
                    option.expiry(),
                    future.expiry(),
                    forward,
                    rate,
                    dividendYield,
                    now,
                    expiryTime)
                .forward();
        forward = Double.isFinite(carried) ? carried : null; // Python _as_float(..., "forward")
      }
    }
    BigDecimal tick = option.tickSize();
    Greeks greeks =
        OptionPricing.greeksFromPrice(
            optionNumber,
            black76 ? forward : underlying,
            option.strike().doubleValue(),
            years,
            rate,
            option.optionType(),
            plan.model(),
            dividendYield,
            tick == null ? 0.0 : tick.doubleValue());
    return new OptionGreeks(
        greeks.price(),
        greeks.iv(),
        greeks.delta(),
        greeks.gamma(),
        greeks.theta(),
        greeks.vega(),
        greeks.rho(),
        greeks.status(),
        greeks.yearsToExpiry(),
        option.tradingsymbol(),
        optionNumber,
        future == null ? null : future.tradingsymbol(),
        underlying,
        forward,
        future == null ? null : future.sameExpiry(),
        plan.model(),
        rate,
        dividendYield,
        OffsetDateTime.ofInstant(expiry, FieldTypes.IST),
        OffsetDateTime.ofInstant(now, FieldTypes.IST));
  }

  private static void finite(double value, String name) {
    if (!Double.isFinite(value)) {
      throw new IllegalArgumentException(
          name + " must be a finite number, got " + DoubleText.shortestText(value));
    }
  }

  /**
   * A price as a {@code double}; {@code null}, NaN or infinite is no price ({@code null}). Another
   * type, or text outside the decimal grammar, is refused naming the parameter but never the value
   * (a price never goes into an exception).
   */
  private static @Nullable Double price(@Nullable Object value, String name) {
    if (value == null) {
      return null;
    }
    double number;
    if (value instanceof BigDecimal decimal) {
      number = decimal.doubleValue();
    } else if (value instanceof String text) {
      try {
        number = Decimals.parse(text).doubleValue();
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException(
            name + " must be a finite number, got text that is not a decimal number");
      }
    } else if (value instanceof Double d) {
      number = d;
    } else if (value instanceof Long || value instanceof Integer) {
      number = ((Number) value).doubleValue();
    } else {
      throw new IllegalArgumentException(
          name
              + " must be a finite number, got a "
              + value.getClass().getName()
              + " (expected a BigDecimal, decimal text, a Long, an Integer or a Double)");
    }
    return Double.isFinite(number) ? number : null;
  }
}
