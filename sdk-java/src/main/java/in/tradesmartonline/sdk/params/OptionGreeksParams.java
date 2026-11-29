package in.tradesmartonline.sdk.params;

import in.tradesmartonline.sdk.greeks.OptionPricing;
import in.tradesmartonline.sdk.impl.types.DoubleText;
import java.math.BigDecimal;
import org.jspecify.annotations.Nullable;

/**
 * The options of {@code optionGreeks(exchange, tradingsymbol, params)} (sdk-behaviour.md §10.7):
 * the rates, the prices the SDK would otherwise fetch with {@code quote()}, and the expiry time.
 * Immutable and reusable.
 *
 * <pre>{@code
 * OptionGreeksParams.builder()
 *     .rate(0.065)                  // annual, continuous (the default)
 *     .dividendYield(0.012)         // the index's dividend yield (default 0)
 *     .optionPrice("152.35")        // else quoted
 *     .build()
 * }</pre>
 *
 * <p>A price is a {@code BigDecimal}, decimal text, a {@code double}, a {@code long} or an {@code
 * int}; a NaN or infinite {@code double} counts as no price. {@link Builder#build()} does not
 * validate: the call refuses a non-finite rate or dividend yield, price text that is not a decimal
 * number, and {@code spotPrice} with {@code underlyingPrice}, with {@link IllegalArgumentException}
 * naming the parameter, before anything is read or requested.
 *
 * @since 2.1.0
 */
public final class OptionGreeksParams {

  private final double rate;
  private final double dividendYield;
  private final @Nullable Object optionPrice;
  private final @Nullable Object underlyingPrice;
  private final @Nullable Object spotPrice;
  private final @Nullable String expiryTime;

  private OptionGreeksParams(Builder builder) {
    this.rate = builder.rate;
    this.dividendYield = builder.dividendYield;
    this.optionPrice = builder.optionPrice;
    this.underlyingPrice = builder.underlyingPrice;
    this.spotPrice = builder.spotPrice;
    this.expiryTime = builder.expiryTime;
  }

  /**
   * A new builder.
   *
   * @return the builder
   */
  public static Builder builder() {
    return new Builder();
  }

  /**
   * The risk-free rate, annual and continuously compounded.
   *
   * @return the rate; {@link OptionPricing#DEFAULT_RATE} unless set
   */
  public double rate() {
    return rate;
  }

  /**
   * The dividend yield (or, for a currency option, the foreign interest rate), annual and
   * continuous.
   *
   * @return the yield; {@link OptionPricing#DEFAULT_DIVIDEND_YIELD} unless set
   */
  public double dividendYield() {
    return dividendYield;
  }

  /**
   * The option's price, as given.
   *
   * @return the price, or {@code null} when it is to be quoted
   */
  public @Nullable Object optionPrice() {
    return optionPrice;
  }

  /**
   * The underlying future's price (Black-76), as given.
   *
   * @return the price, or {@code null} when the future is to be selected and quoted
   */
  public @Nullable Object underlyingPrice() {
    return underlyingPrice;
  }

  /**
   * The spot price (Black-Scholes-Merton), as given.
   *
   * @return the price, or {@code null} for Black-76
   */
  public @Nullable Object spotPrice() {
    return spotPrice;
  }

  /**
   * The expiry time ({@code HH:MM} or {@code HH:MM:SS}, IST) that overrides the exchange's close.
   *
   * @return the time, or {@code null} for the exchange's close
   */
  public @Nullable String expiryTime() {
    return expiryTime;
  }

  /** {@return the rates and the expiry time; a price only as set or unset (never its value)} */
  @Override
  public String toString() {
    return "OptionGreeksParams[rate="
        + DoubleText.shortestText(rate)
        + ", dividendYield="
        + DoubleText.shortestText(dividendYield)
        + ", optionPrice="
        + (optionPrice == null ? "unset" : "set")
        + ", underlyingPrice="
        + (underlyingPrice == null ? "unset" : "set")
        + ", spotPrice="
        + (spotPrice == null ? "unset" : "set")
        + ", expiryTime="
        + expiryTime
        + "]";
  }

  /** Builds {@link OptionGreeksParams}. */
  public static final class Builder {

    private double rate = OptionPricing.DEFAULT_RATE;
    private double dividendYield = OptionPricing.DEFAULT_DIVIDEND_YIELD;
    private @Nullable Object optionPrice;
    private @Nullable Object underlyingPrice;
    private @Nullable Object spotPrice;
    private @Nullable String expiryTime;

    private Builder() {}

    /**
     * Sets the risk-free rate (default {@code 0.065}).
     *
     * @param value annual and continuous ({@code 0.065} is 6.5 %); must be finite
     * @return this builder
     */
    public Builder rate(double value) {
      this.rate = value;
      return this;
    }

    /**
     * Sets the dividend yield, or the foreign interest rate of a currency option (default {@code
     * 0}): used to carry a future of another expiry to the option's expiry, and by
     * Black-Scholes-Merton.
     *
     * @param value annual and continuous; must be finite
     * @return this builder
     */
    public Builder dividendYield(double value) {
      this.dividendYield = value;
      return this;
    }

    /**
     * Sets the option's price (then the option is not quoted).
     *
     * @param value the price, or {@code null} for none
     * @return this builder
     */
    public Builder optionPrice(@Nullable BigDecimal value) {
      this.optionPrice = value;
      return this;
    }

    /**
     * Sets the option's price (then the option is not quoted) as decimal text (the call refuses
     * text that is not a decimal number).
     *
     * @param value the price text, or {@code null} for none
     * @return this builder
     */
    public Builder optionPrice(@Nullable String value) {
      this.optionPrice = value;
      return this;
    }

    /**
     * Sets the option's price (then the option is not quoted); a NaN or infinite value counts as no
     * price.
     *
     * @param value the price
     * @return this builder
     */
    public Builder optionPrice(double value) {
      this.optionPrice = value;
      return this;
    }

    /**
     * Sets the option's price (then the option is not quoted) as a whole number.
     *
     * @param value the price
     * @return this builder
     */
    public Builder optionPrice(long value) {
      this.optionPrice = value;
      return this;
    }

    /**
     * Sets the option's price (then the option is not quoted) as a whole number.
     *
     * @param value the price
     * @return this builder
     */
    public Builder optionPrice(int value) {
      this.optionPrice = value;
      return this;
    }

    /**
     * Sets the underlying future's price, used as the Black-76 forward (then no future is selected
     * or quoted; not with {@link #spotPrice}).
     *
     * @param value the price, or {@code null} for none
     * @return this builder
     */
    public Builder underlyingPrice(@Nullable BigDecimal value) {
      this.underlyingPrice = value;
      return this;
    }

    /**
     * Sets the underlying future's price, used as the Black-76 forward (then no future is selected
     * or quoted; not with {@link #spotPrice}) as decimal text (the call refuses text that is not a
     * decimal number).
     *
     * @param value the price text, or {@code null} for none
     * @return this builder
     */
    public Builder underlyingPrice(@Nullable String value) {
      this.underlyingPrice = value;
      return this;
    }

    /**
     * Sets the underlying future's price, used as the Black-76 forward (then no future is selected
     * or quoted; not with {@link #spotPrice}); a NaN or infinite value counts as no price.
     *
     * @param value the price
     * @return this builder
     */
    public Builder underlyingPrice(double value) {
      this.underlyingPrice = value;
      return this;
    }

    /**
     * Sets the underlying future's price, used as the Black-76 forward (then no future is selected
     * or quoted; not with {@link #spotPrice}) as a whole number.
     *
     * @param value the price
     * @return this builder
     */
    public Builder underlyingPrice(long value) {
      this.underlyingPrice = value;
      return this;
    }

    /**
     * Sets the underlying future's price, used as the Black-76 forward (then no future is selected
     * or quoted; not with {@link #spotPrice}) as a whole number.
     *
     * @param value the price
     * @return this builder
     */
    public Builder underlyingPrice(int value) {
      this.underlyingPrice = value;
      return this;
    }

    /**
     * Sets the spot price: the model becomes Black-Scholes-Merton with the dividend yield (no
     * future; not with {@link #underlyingPrice}).
     *
     * @param value the price, or {@code null} for none
     * @return this builder
     */
    public Builder spotPrice(@Nullable BigDecimal value) {
      this.spotPrice = value;
      return this;
    }

    /**
     * Sets the spot price: the model becomes Black-Scholes-Merton with the dividend yield (no
     * future; not with {@link #underlyingPrice}) as decimal text (the call refuses text that is not
     * a decimal number).
     *
     * @param value the price text, or {@code null} for none
     * @return this builder
     */
    public Builder spotPrice(@Nullable String value) {
      this.spotPrice = value;
      return this;
    }

    /**
     * Sets the spot price: the model becomes Black-Scholes-Merton with the dividend yield (no
     * future; not with {@link #underlyingPrice}); a NaN or infinite value counts as no price.
     *
     * @param value the price
     * @return this builder
     */
    public Builder spotPrice(double value) {
      this.spotPrice = value;
      return this;
    }

    /**
     * Sets the spot price: the model becomes Black-Scholes-Merton with the dividend yield (no
     * future; not with {@link #underlyingPrice}) as a whole number.
     *
     * @param value the price
     * @return this builder
     */
    public Builder spotPrice(long value) {
      this.spotPrice = value;
      return this;
    }

    /**
     * Sets the spot price: the model becomes Black-Scholes-Merton with the dividend yield (no
     * future; not with {@link #underlyingPrice}) as a whole number.
     *
     * @param value the price
     * @return this builder
     */
    public Builder spotPrice(int value) {
      this.spotPrice = value;
      return this;
    }

    /**
     * Sets the expiry time that overrides the exchange's close (needed on an exchange without one).
     *
     * @param value {@code HH:MM} or {@code HH:MM:SS} in IST, or {@code null} for the close
     * @return this builder
     */
    public Builder expiryTime(@Nullable String value) {
      this.expiryTime = value;
      return this;
    }

    /**
     * Builds the parameters; nothing is validated here.
     *
     * @return the parameters
     */
    public OptionGreeksParams build() {
      return new OptionGreeksParams(this);
    }
  }
}
