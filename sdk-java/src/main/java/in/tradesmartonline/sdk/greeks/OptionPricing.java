package in.tradesmartonline.sdk.greeks;

import in.tradesmartonline.sdk.impl.types.DoubleText;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.util.Locale;
import java.util.function.DoubleFunction;
import org.jspecify.annotations.Nullable;

/**
 * Option prices, Greeks and implied volatility (sdk-behaviour.md §10): two European models on
 * {@code double}.
 *
 * <ul>
 *   <li><b>Black-76</b> on the underlying future's price (the default; the dividend yield does not
 *       enter the model because a futures price already reflects dividends);
 *   <li><b>Black-Scholes-Merton</b> ({@code "bsm"}) on spot with a continuous annual dividend
 *       yield.
 * </ul>
 *
 * <p>Conventions: {@code years} is calendar time in years of 365 days; {@code rate} and {@code
 * dividendYield} are annual and continuously compounded ({@code 0.065} = 6.5 %); {@code theta} is
 * per calendar day, {@code vega} per volatility point (0.01) and {@code rho} per 1 % rate (0.01).
 * Black-76 rho holds the future price fixed ({@code -years * price}).
 *
 * <p>Expiry-day safety: time to expiry is floored at one minute ({@link #MIN_YEARS}) inside the
 * formulas ({@code yearsToExpiry} reports the real value), {@code d1} and {@code d2} are clamped to
 * [−40, 40], and any non-finite value becomes {@code null}: results never contain {@code NaN} or
 * infinity. Every result carries a {@code status}: {@code ok}, {@code near_expiry} (under 30
 * minutes left), {@code expired}, {@code price_at_or_below_intrinsic} or {@code no_price}.
 *
 * <p>{@code optionType} is {@code CE}, {@code CALL}, {@code PE} or {@code PUT} (any letter case,
 * surrounding white space ignored); {@code model} is {@code black76} or {@code bsm} (the same
 * rules). Invalid input throws {@link IllegalArgumentException} naming the parameter, except a
 * missing, non-positive or non-finite option price (or, for {@code greeksFromPrice}, underlying):
 * {@code impliedVolatility} answers {@code null} and {@code greeksFromPrice} a result of status
 * {@code no_price}. A rate or dividend yield whose discount factor overflows a {@code double} is
 * refused too.
 *
 * <p>These are model estimates; they may differ from other platforms and must not be the sole basis
 * of risk decisions.
 *
 * @since 2.1.0
 */
public final class OptionPricing {

  /** Default risk-free rate: 6.5 % a year, continuously compounded. */
  public static final double DEFAULT_RATE = 0.065;

  /**
   * Default dividend yield (annual, continuous): used by Black-Scholes-Merton; the Black-76
   * formulas ignore it.
   */
  public static final double DEFAULT_DIVIDEND_YIELD = 0.0;

  /** One minute in years of 365 days: the floor applied to time to expiry inside the formulas. */
  public static final double MIN_YEARS = 1.0 / (365 * 24 * 60);

  /** Thirty minutes in years of 365 days: below this a live result is {@code near_expiry}. */
  public static final double NEAR_EXPIRY_YEARS = 30.0 / (365 * 24 * 60);

  private static final double DAYS_PER_YEAR = 365.0;
  private static final double D_CLAMP = 40.0;
  private static final double IV_LOW = 1e-4;
  private static final double IV_HIGH = 5.0;
  private static final double IV_PRICE_TOL = 1e-8;
  private static final int IV_MAX_ITER = 200;
  private static final double SQRT_2 = StrictMath.sqrt(2.0);
  private static final double SQRT_2PI = StrictMath.sqrt(2.0 * Math.PI);

  private static final String OK = "ok";
  private static final String NEAR_EXPIRY = "near_expiry";
  private static final String EXPIRED = "expired";
  private static final String NO_PRICE = "no_price";
  private static final String AT_OR_BELOW_INTRINSIC = "price_at_or_below_intrinsic";

  private OptionPricing() {}

  // ------------------------------------------------------------------------------ public API

  /**
   * Black-76 price and Greeks for a European option on a future. {@code delta} and {@code gamma}
   * are with respect to the future's price; {@code rho} holds it fixed. {@code years <= 0} returns
   * the at-expiry result ({@code status} {@code expired}).
   *
   * @param forward the future's price (positive, finite)
   * @param strike the strike (positive, finite)
   * @param years time to expiry in years of 365 days (finite; may be negative)
   * @param rate the annual continuously compounded rate (finite)
   * @param volatility the annual volatility (positive, finite)
   * @param optionType {@code CE}, {@code CALL}, {@code PE} or {@code PUT}
   * @return the price and Greeks; {@code iv} is {@code volatility}
   * @throws IllegalArgumentException when an argument is invalid, or {@code exp(-rate * years)}
   *     overflows a double
   */
  public static Greeks black76(
      double forward,
      double strike,
      double years,
      double rate,
      double volatility,
      String optionType) {
    boolean call = isCall(optionType);
    requirePositive("forward", forward);
    requirePositive("strike", strike);
    requireFinite("years", years);
    requireFinite("rate", rate);
    requirePositive("volatility", volatility);
    return modelGreeks(forward, strike, years, rate, volatility, call, 0.0, false);
  }

  /**
   * Black-Scholes-Merton price and Greeks on spot with no dividend yield; see {@link
   * #blackScholes(double, double, double, double, double, String, double)}.
   *
   * @param spot the spot price (positive, finite)
   * @param strike the strike (positive, finite)
   * @param years time to expiry in years of 365 days (finite; may be negative)
   * @param rate the annual continuously compounded rate (finite)
   * @param volatility the annual volatility (positive, finite)
   * @param optionType {@code CE}, {@code CALL}, {@code PE} or {@code PUT}
   * @return the price and Greeks
   * @throws IllegalArgumentException when an argument is invalid, or {@code exp(-rate * years)}
   *     overflows a double
   */
  public static Greeks blackScholes(
      double spot, double strike, double years, double rate, double volatility, String optionType) {
    return blackScholes(spot, strike, years, rate, volatility, optionType, DEFAULT_DIVIDEND_YIELD);
  }

  /**
   * Black-Scholes-Merton price and Greeks on spot with a continuous dividend yield. {@code years <=
   * 0} returns the at-expiry result ({@code status} {@code expired}).
   *
   * @param spot the spot price (positive, finite)
   * @param strike the strike (positive, finite)
   * @param years time to expiry in years of 365 days (finite; may be negative)
   * @param rate the annual continuously compounded rate (finite)
   * @param volatility the annual volatility (positive, finite)
   * @param optionType {@code CE}, {@code CALL}, {@code PE} or {@code PUT}
   * @param dividendYield the annual continuous dividend yield (finite)
   * @return the price and Greeks; {@code iv} is {@code volatility}
   * @throws IllegalArgumentException when an argument is invalid, or {@code exp(-rate * years)} or
   *     {@code exp(-dividendYield * years)} overflows a double
   */
  public static Greeks blackScholes(
      double spot,
      double strike,
      double years,
      double rate,
      double volatility,
      String optionType,
      double dividendYield) {
    boolean call = isCall(optionType);
    requirePositive("spot", spot);
    requirePositive("strike", strike);
    requireFinite("years", years);
    requireFinite("rate", rate);
    requireFinite("dividendYield", dividendYield);
    requirePositive("volatility", volatility);
    return modelGreeks(spot, strike, years, rate, volatility, call, dividendYield, true);
  }

  /**
   * The Black-76 implied volatility; see {@link #impliedVolatility(double, double, double, double,
   * double, String, String, double)}.
   *
   * @param optionPrice the traded option price
   * @param underlying the future's price (positive, finite)
   * @param strike the strike (positive, finite)
   * @param years time to expiry in years of 365 days (finite)
   * @param rate the annual continuously compounded rate (finite)
   * @param optionType {@code CE}, {@code CALL}, {@code PE} or {@code PUT}
   * @return the volatility, or {@code null} when none reproduces the price
   * @throws IllegalArgumentException when an argument is invalid, or {@code exp(-rate * years)}
   *     overflows a double
   */
  public static @Nullable Double impliedVolatility(
      double optionPrice,
      double underlying,
      double strike,
      double years,
      double rate,
      String optionType) {
    return impliedVolatility(
        optionPrice,
        underlying,
        strike,
        years,
        rate,
        optionType,
        "black76",
        DEFAULT_DIVIDEND_YIELD);
  }

  /**
   * The volatility in [0.01 %, 500 %] that reproduces {@code optionPrice} within 1e-8
   * (sdk-behaviour.md §10.6). {@code null} for a non-positive or non-finite price, an expired
   * option ({@code years <= 0}) or a price no volatility in range reproduces: at or below intrinsic
   * value, or above what any volatility up to 500 % gives (typically a stale last price on expiry
   * day).
   *
   * @param optionPrice the traded option price
   * @param underlying the future's price for {@code black76}, the spot for {@code bsm} (positive,
   *     finite)
   * @param strike the strike (positive, finite)
   * @param years time to expiry in years of 365 days (finite)
   * @param rate the annual continuously compounded rate (finite)
   * @param optionType {@code CE}, {@code CALL}, {@code PE} or {@code PUT}
   * @param model {@code black76} or {@code bsm}
   * @param dividendYield the annual continuous dividend yield, used by {@code bsm} (finite)
   * @return the volatility, or {@code null} when none reproduces the price
   * @throws IllegalArgumentException when an argument is invalid, or a discount factor overflows a
   *     double
   */
  public static @Nullable Double impliedVolatility(
      double optionPrice,
      double underlying,
      double strike,
      double years,
      double rate,
      String optionType,
      String model,
      double dividendYield) {
    boolean call = isCall(optionType);
    boolean bsm = isBsm(model);
    requirePositive("underlying", underlying);
    requirePositive("strike", strike);
    requireFinite("years", years);
    requireFinite("rate", rate);
    requireFinite("dividendYield", dividendYield);
    return solve(optionPrice, underlying, strike, years, rate, call, dividendYield, bsm);
  }

  /**
   * Black-76 implied volatility and Greeks from a traded price; see {@link #greeksFromPrice(Double,
   * Double, double, double, double, String, String, double, double)}.
   *
   * @param optionPrice the traded option price, or {@code null}
   * @param underlying the future's price, or {@code null}
   * @param strike the strike (positive, finite)
   * @param years time to expiry in years of 365 days (finite)
   * @param rate the annual continuously compounded rate (finite)
   * @param optionType {@code CE}, {@code CALL}, {@code PE} or {@code PUT}
   * @return the Greeks at the implied volatility, with the status rules
   * @throws IllegalArgumentException when an argument is invalid, or {@code exp(-rate * years)}
   *     overflows a double
   */
  public static Greeks greeksFromPrice(
      @Nullable Double optionPrice,
      @Nullable Double underlying,
      double strike,
      double years,
      double rate,
      String optionType) {
    return greeksFromPrice(
        optionPrice,
        underlying,
        strike,
        years,
        rate,
        optionType,
        "black76",
        DEFAULT_DIVIDEND_YIELD,
        0.0);
  }

  /**
   * Implied volatility and Greeks from a traded option price, with the expiry-day rules
   * (sdk-behaviour.md §10.5), in this order:
   *
   * <ol>
   *   <li>no (or a non-finite or non-positive) underlying price: {@code no_price}, every value
   *       {@code null};
   *   <li>{@code years <= 0}: {@code expired}, {@code price} the intrinsic value, at-expiry Greeks;
   *   <li>no (or a non-finite or non-positive) option price: {@code no_price};
   *   <li>a price at or below the model's discounted intrinsic value plus half a tick, or one no
   *       volatility in [0.01 %, 500 %] reproduces (also a price above what 500 % gives): {@code
   *       price_at_or_below_intrinsic}, {@code iv} {@code null}, at-expiry Greeks;
   *   <li>otherwise {@code near_expiry} (under 30 minutes) or {@code ok}, with the Greeks at the
   *       solved volatility and {@code price} the traded price.
   * </ol>
   *
   * @param optionPrice the traded option price, or {@code null}
   * @param underlying the future's price for {@code black76}, the spot for {@code bsm}, or {@code
   *     null}
   * @param strike the strike (positive, finite)
   * @param years time to expiry in years of 365 days (finite)
   * @param rate the annual continuously compounded rate (finite)
   * @param optionType {@code CE}, {@code CALL}, {@code PE} or {@code PUT}
   * @param model {@code black76} or {@code bsm}
   * @param dividendYield the annual continuous dividend yield, used by {@code bsm} (finite)
   * @param tickSize the option's tick size (finite; {@code 0} if unknown, a negative one counts as
   *     0)
   * @return the Greeks at the implied volatility, with the status rules
   * @throws IllegalArgumentException when an argument is invalid, or a discount factor overflows a
   *     double
   */
  public static Greeks greeksFromPrice(
      @Nullable Double optionPrice,
      @Nullable Double underlying,
      double strike,
      double years,
      double rate,
      String optionType,
      String model,
      double dividendYield,
      double tickSize) {
    boolean call = isCall(optionType);
    boolean bsm = isBsm(model);
    requirePositive("strike", strike);
    requireFinite("years", years);
    requireFinite("rate", rate);
    requireFinite("dividendYield", dividendYield);
    requireFinite("tickSize", tickSize);

    if (underlying == null || !(Double.isFinite(underlying) && underlying > 0)) {
      return noPrice(years);
    }
    double u = underlying;
    if (years <= 0) {
      return expired(u, strike, call, years);
    }
    if (optionPrice == null || !(Double.isFinite(optionPrice) && optionPrice > 0)) {
      return noPrice(years);
    }
    double price = optionPrice;

    double t = Math.max(years, MIN_YEARS);
    double discK = discount("rate", rate, t);
    double discU = bsm ? discount("dividendYield", dividendYield, t) : discK;
    double forwardValue = u * discU - strike * discK;
    double intrinsic = call ? Math.max(forwardValue, 0.0) : Math.max(-forwardValue, 0.0);

    Double iv = null;
    if (price > intrinsic + Math.max(tickSize, 0.0) / 2.0) {
      iv = solve(price, u, strike, years, rate, call, dividendYield, bsm);
    }
    if (iv == null) {
      return atExpiry(u, strike, call, years, price, AT_OR_BELOW_INTRINSIC);
    }
    Greeks result = modelGreeks(u, strike, years, rate, iv, call, dividendYield, bsm);
    return new Greeks(
        price,
        result.iv(),
        result.delta(),
        result.gamma(),
        result.theta(),
        result.vega(),
        result.rho(),
        result.status(),
        years);
  }

  // ------------------------------------------------------------------------------ checks

  /** A null {@code optionType} is refused like any other invalid value (sdk-behaviour.md §10.1). */
  private static boolean isCall(@Nullable String optionType) {
    String kind = optionType == null ? "" : Whitespace.strip(optionType).toUpperCase(Locale.ROOT);
    return switch (kind) {
      case "CE", "CALL" -> true;
      case "PE", "PUT" -> false;
      default -> throw new IllegalArgumentException("optionType must be 'CE'/'CALL' or 'PE'/'PUT'");
    };
  }

  /** A null {@code model} is refused like any other invalid value. */
  private static boolean isBsm(@Nullable String model) {
    String name = model == null ? "" : Whitespace.strip(model).toLowerCase(Locale.ROOT);
    return switch (name) {
      case "bsm" -> true;
      case "black76" -> false;
      default -> throw new IllegalArgumentException("model must be 'black76' or 'bsm'");
    };
  }

  /** A price-like argument: the message names it but never carries its value. */
  private static void requirePositive(String name, double value) {
    if (!(Double.isFinite(value) && value > 0)) {
      throw new IllegalArgumentException(name + " must be a positive finite number");
    }
  }

  private static void requireFinite(String name, double value) {
    if (!Double.isFinite(value)) {
      throw new IllegalArgumentException(
          name + " must be a finite number, got " + DoubleText.shortestText(value));
    }
  }

  /**
   * {@code exp(-value * years)}; a factor too large for a double (an absurd but finite rate or
   * yield) is an {@code IllegalArgumentException} (sdk-behaviour.md §10.3), its numbers in the
   * shortest round-trip form on every JDK. One that underflows to 0 is kept.
   */
  private static double discount(String name, double value, double years) {
    double factor = StrictMath.exp(-value * years);
    if (factor == Double.POSITIVE_INFINITY) {
      throw new IllegalArgumentException(
          name
              + " is out of range: exp(-"
              + name
              + " * years) overflows a float ("
              + name
              + "="
              + DoubleText.shortestText(value)
              + ", years="
              + DoubleText.shortestText(years)
              + ")");
    }
    return factor;
  }

  // ------------------------------------------------------------------------------ results

  private static @Nullable Double finite(double value) {
    return Double.isFinite(value) ? value : null;
  }

  private static String liveStatus(double years) {
    return years < NEAR_EXPIRY_YEARS ? NEAR_EXPIRY : OK;
  }

  private static Greeks noPrice(double years) {
    return new Greeks(null, null, null, null, null, null, null, NO_PRICE, years);
  }

  /** At-expiry values: delta 1/0 (call) or 0/−1 (put) by moneyness, ±0.5 at the money. */
  private static Greeks atExpiry(
      double underlying, double strike, boolean call, double years, double price, String status) {
    double delta;
    if (underlying > strike) {
      delta = call ? 1.0 : 0.0;
    } else if (underlying < strike) {
      delta = call ? 0.0 : -1.0;
    } else {
      delta = call ? 0.5 : -0.5;
    }
    return new Greeks(finite(price), null, delta, 0.0, 0.0, 0.0, 0.0, status, years);
  }

  private static Greeks expired(double underlying, double strike, boolean call, double years) {
    double intrinsic =
        call ? Math.max(underlying - strike, 0.0) : Math.max(strike - underlying, 0.0);
    return atExpiry(underlying, strike, call, years, intrinsic, EXPIRED);
  }

  private static Greeks modelGreeks(
      double underlying,
      double strike,
      double years,
      double rate,
      double vol,
      boolean call,
      double q,
      boolean bsm) {
    if (years <= 0) {
      return expired(underlying, strike, call, years);
    }
    double t = Math.max(years, MIN_YEARS);
    Value v = value(underlying, strike, t, rate, vol, call, q, bsm);
    return new Greeks(
        finite(v.price()),
        finite(vol),
        finite(v.delta()),
        finite(v.gamma()),
        finite(v.theta() / DAYS_PER_YEAR),
        finite(v.vega() * 0.01),
        finite(v.rho() * 0.01),
        liveStatus(years),
        years);
  }

  // ------------------------------------------------------------------------------ core maths

  /** Price, delta, gamma, annual theta, raw vega (per 1.00) and raw rho (per 1.00). */
  private record Value(
      double price, double delta, double gamma, double theta, double vega, double rho) {}

  /**
   * The model at the already floored {@code t > 0}. Black-76 is BSM with the carry equal to zero
   * (the underlying is discounted at {@code rate}) and rho holding the future fixed. Should {@code
   * σ√t} underflow to 0, {@code d1} takes its limit (±40, or 0) and, if {@code U·σ√t} is 0, gamma
   * is NaN (reported as {@code null}): never a division error.
   */
  private static Value value(
      double underlying,
      double strike,
      double t,
      double rate,
      double vol,
      boolean call,
      double q,
      boolean bsm) {
    double sqrtT = StrictMath.sqrt(t);
    double sigT = vol * sqrtT;
    double discK = discount("rate", rate, t);
    double yieldRate = bsm ? q : rate;
    double discU = bsm ? discount("dividendYield", q, t) : discK;
    double drift = StrictMath.log(underlying / strike) + (rate - yieldRate + 0.5 * vol * vol) * t;
    double limit = drift != 0 ? signClamp(drift) : 0.0;
    double d1 = sigT > 0 ? clamp(drift / sigT) : limit;
    double d2 = clamp(d1 - sigT);
    double pdfD1 = pdf(d1);
    double uDisc = underlying * discU;
    double kDisc = strike * discK;
    double decay = -uDisc * pdfD1 * vol / (2.0 * sqrtT);
    double price;
    double delta;
    double theta;
    double rho;
    if (call) {
      double nd1 = cdf(d1);
      double nd2 = cdf(d2);
      price = uDisc * nd1 - kDisc * nd2;
      delta = discU * nd1;
      theta = decay - rate * kDisc * nd2 + yieldRate * uDisc * nd1;
      rho = kDisc * t * nd2;
    } else {
      double nmd1 = cdf(-d1);
      double nmd2 = cdf(-d2);
      price = kDisc * nmd2 - uDisc * nmd1;
      delta = -discU * nmd1;
      theta = decay + rate * kDisc * nmd2 - yieldRate * uDisc * nmd1;
      rho = -kDisc * t * nmd2;
    }
    if (!bsm) {
      rho = -t * price;
    }
    price = Math.max(price, 0.0);
    double gammaDenominator = underlying * sigT;
    double gamma = gammaDenominator > 0 ? discU * pdfD1 / gammaDenominator : Double.NaN;
    double vega = uDisc * pdfD1 * sqrtT;
    return new Value(price, delta, gamma, theta, vega, rho);
  }

  /** Python's {@code max(-40, min(40, d))}: a NaN {@code d} becomes +40. */
  private static double clamp(double d) {
    double upper = d < D_CLAMP ? d : D_CLAMP;
    return upper > -D_CLAMP ? upper : -D_CLAMP;
  }

  /** Python's {@code copysign(40, x)}: the sign bit decides, a NaN included. */
  private static double signClamp(double x) {
    return Double.doubleToRawLongBits(x) < 0 ? -D_CLAMP : D_CLAMP;
  }

  // ------------------------------------------------------------------------------ the solver

  private static @Nullable Double solve(
      double price,
      double underlying,
      double strike,
      double years,
      double rate,
      boolean call,
      double q,
      boolean bsm) {
    if (!(Double.isFinite(price) && price > 0) || years <= 0) {
      return null;
    }
    double t = Math.max(years, MIN_YEARS);
    Double sigma = solveIv(price, vol -> value(underlying, strike, t, rate, vol, call, q, bsm));
    return sigma == null ? null : finite(sigma);
  }

  /**
   * Bracketed Newton with a bisection fallback on [1e-4, 5.0] (sdk-behaviour.md §10.6); the price
   * increases with volatility.
   */
  private static @Nullable Double solveIv(double target, DoubleFunction<Value> model) {
    double lo = IV_LOW;
    double hi = IV_HIGH;
    double fLo = model.apply(lo).price() - target;
    if (fLo > IV_PRICE_TOL) {
      return null; // below the cheapest price any volatility in range gives
    }
    if (Math.abs(fLo) <= IV_PRICE_TOL) {
      return lo;
    }
    double fHi = model.apply(hi).price() - target;
    if (fHi < -IV_PRICE_TOL) {
      return null; // above the dearest price any volatility in range gives
    }
    if (Math.abs(fHi) <= IV_PRICE_TOL) {
      return hi;
    }
    double sigma = 0.3;
    for (int i = 0; i < IV_MAX_ITER; i++) {
      Value v = model.apply(sigma);
      double diff = v.price() - target;
      if (diff > 0) {
        hi = sigma;
      } else {
        lo = sigma;
      }
      double newton = v.vega() > 0 ? sigma - diff / v.vega() : Double.NaN;
      boolean converged = Math.abs(diff) <= IV_PRICE_TOL;
      boolean inside = lo < newton && newton < hi;
      if (converged && !inside) {
        return sigma;
      }
      if (inside) {
        if (converged) {
          // One polishing Newton step, kept only if it still re-prices within tolerance.
          double polished = model.apply(newton).price() - target;
          return Math.abs(polished) <= IV_PRICE_TOL ? newton : sigma;
        }
        sigma = newton;
      } else {
        sigma = 0.5 * (lo + hi);
      }
      if (hi - lo <= 1e-15 * hi) {
        break;
      }
    }
    double last = model.apply(sigma).price() - target;
    return Math.abs(last) <= IV_PRICE_TOL ? sigma : null;
  }

  // ------------------------------------------------------------------------------ normal law

  private static double cdf(double x) {
    return 0.5 * erfc(-x / SQRT_2);
  }

  private static double pdf(double x) {
    return StrictMath.exp(-x * x / 2.0) / SQRT_2PI;
  }

  // The complementary error function: a port of FreeBSD msun s_erf.c (the routine libm and
  // Python's math.erfc use, ported the same way by the JavaScript SDK), so the normal CDF agrees
  // with the Python SDK to about 1e-15.
  private static final double ERX = 0.8450629115104675;
  private static final double PP0 = 0.12837916709551256;
  private static final double PP1 = -0.3250421072470015;
  private static final double PP2 = -0.02848174957559851;
  private static final double PP3 = -0.005770270296489442;
  private static final double PP4 = -2.3763016656650163E-5;
  private static final double QQ1 = 0.39791722395915535;
  private static final double QQ2 = 0.0650222499887673;
  private static final double QQ3 = 0.005081306281875766;
  private static final double QQ4 = 1.3249473800432164E-4;
  private static final double QQ5 = -3.960228278775368E-6;
  private static final double PA0 = -0.0023621185607526594;
  private static final double PA1 = 0.41485611868374833;
  private static final double PA2 = -0.3722078760357013;
  private static final double PA3 = 0.31834661990116175;
  private static final double PA4 = -0.11089469428239668;
  private static final double PA5 = 0.035478304325618236;
  private static final double PA6 = -0.002166375594868791;
  private static final double QA1 = 0.10642088040084423;
  private static final double QA2 = 0.540397917702171;
  private static final double QA3 = 0.07182865441419627;
  private static final double QA4 = 0.12617121980876164;
  private static final double QA5 = 0.01363708391202905;
  private static final double QA6 = 0.011984499846799107;
  private static final double RA0 = -0.009864944034847148;
  private static final double RA1 = -0.6938585727071818;
  private static final double RA2 = -10.558626225323291;
  private static final double RA3 = -62.375332450326006;
  private static final double RA4 = -162.39666946257347;
  private static final double RA5 = -184.60509290671104;
  private static final double RA6 = -81.2874355063066;
  private static final double RA7 = -9.814329344169145;
  private static final double SA1 = 19.651271667439257;
  private static final double SA2 = 137.65775414351904;
  private static final double SA3 = 434.56587747522923;
  private static final double SA4 = 645.3872717332679;
  private static final double SA5 = 429.00814002756783;
  private static final double SA6 = 108.63500554177944;
  private static final double SA7 = 6.570249770319282;
  private static final double SA8 = -0.0604244152148581;
  private static final double RB0 = -0.0098649429247001;
  private static final double RB1 = -0.799283237680523;
  private static final double RB2 = -17.757954917754752;
  private static final double RB3 = -160.63638485582192;
  private static final double RB4 = -637.5664433683896;
  private static final double RB5 = -1025.0951316110772;
  private static final double RB6 = -483.5191916086514;
  private static final double SB1 = 30.33806074348246;
  private static final double SB2 = 325.7925129965739;
  private static final double SB3 = 1536.729586084437;
  private static final double SB4 = 3199.8582195085955;
  private static final double SB5 = 2553.0504064331644;
  private static final double SB6 = 474.52854120695537;
  private static final double SB7 = -22.44095244658582;

  /** Complementary error function (msun {@code erfc}). */
  private static double erfc(double x) {
    if (Double.isNaN(x)) {
      return Double.NaN;
    }
    long bits = Double.doubleToRawLongBits(x);
    int hx = (int) (bits >>> 32);
    int ix = hx & 0x7fffffff;
    boolean negative = hx < 0;
    if (ix >= 0x7ff00000) {
      return negative ? 2.0 : 0.0;
    }
    if (ix < 0x3feb0000) { // |x| < 0.84375
      if (ix < 0x3c700000) {
        return 1.0 - x;
      }
      double z = x * x;
      double r = PP0 + z * (PP1 + z * (PP2 + z * (PP3 + z * PP4)));
      double s = 1.0 + z * (QQ1 + z * (QQ2 + z * (QQ3 + z * (QQ4 + z * QQ5))));
      double y = r / s;
      if (negative || ix < 0x3fd00000) {
        return 1.0 - (x + x * y);
      }
      return 0.5 - (x * y + (x - 0.5));
    }
    if (ix < 0x3ff40000) { // 0.84375 <= |x| < 1.25
      double s = Math.abs(x) - 1.0;
      double p = PA0 + s * (PA1 + s * (PA2 + s * (PA3 + s * (PA4 + s * (PA5 + s * PA6)))));
      double q = 1.0 + s * (QA1 + s * (QA2 + s * (QA3 + s * (QA4 + s * (QA5 + s * QA6)))));
      return negative ? 1.0 + (ERX + p / q) : 1.0 - ERX - p / q;
    }
    if (ix < 0x403c0000) { // 1.25 <= |x| < 28
      double ax = Math.abs(x);
      double s = 1.0 / (ax * ax);
      double r;
      double t;
      if (ix < 0x4006db6d) { // |x| < 1/0.35
        r = RA0 + s * (RA1 + s * (RA2 + s * (RA3 + s * (RA4 + s * (RA5 + s * (RA6 + s * RA7))))));
        t =
            1.0
                + s
                    * (SA1
                        + s
                            * (SA2
                                + s
                                    * (SA3
                                        + s
                                            * (SA4
                                                + s * (SA5 + s * (SA6 + s * (SA7 + s * SA8)))))));
      } else {
        if (negative && ix >= 0x40180000) { // x < -6
          return 2.0;
        }
        r = RB0 + s * (RB1 + s * (RB2 + s * (RB3 + s * (RB4 + s * (RB5 + s * RB6)))));
        t = 1.0 + s * (SB1 + s * (SB2 + s * (SB3 + s * (SB4 + s * (SB5 + s * (SB6 + s * SB7))))));
      }
      double z = Double.longBitsToDouble(Double.doubleToRawLongBits(ax) & 0xffffffff00000000L);
      double q = StrictMath.exp(-z * z - 0.5625) * StrictMath.exp((z - ax) * (z + ax) + r / t);
      return negative ? 2.0 - q / ax : q / ax;
    }
    return negative ? 2.0 : 0.0;
  }
}
