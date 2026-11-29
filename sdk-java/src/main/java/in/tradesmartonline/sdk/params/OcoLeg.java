package in.tradesmartonline.sdk.params;

import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.impl.wire.PriceText;
import java.math.BigDecimal;
import org.jspecify.annotations.Nullable;

/**
 * One side of an OCO ({@code placeOco} / {@code modifyOco}, sdk-behaviour.md §2.9): the trigger
 * value the last price must reach, and the order sent when it does. Immutable and reusable; a
 * request object, not a model.
 *
 * <pre>{@code
 * OcoLeg stopLoss = OcoLeg.builder().triggerValue("1170").price("1160").build();
 * }</pre>
 *
 * <p>{@code triggerValue} is required, a number greater than 0, sent with its own digits (the OCO
 * trigger, the leg's {@code oivariable} item {@code d}). The order is {@code orderType} ({@code
 * LIMIT} unless set) at {@code price}: required and greater than 0 for {@code LIMIT} and {@code
 * SL}, sent as {@code 0} when unset on {@code MARKET} and {@code SL_M}. {@code triggerPrice} is the
 * stop trigger of that order, required for {@code SL} and {@code SL_M} and refused for the others;
 * it is not the OCO trigger value. Numbers take the same forms as {@link PlaceOrderParams}. {@link
 * Builder#build()} does not validate: the call does, before anything is sent.
 *
 * @since 2.1.0
 */
public final class OcoLeg {

  private final @Nullable Object triggerValue;
  private final @Nullable Object price;
  private final @Nullable OrderType orderType;
  private final @Nullable Object triggerPrice;

  private OcoLeg(Builder b) {
    this.triggerValue = b.triggerValue;
    this.price = b.price;
    this.orderType = b.orderType;
    this.triggerPrice = b.triggerPrice;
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
   * The OCO trigger value of this leg (the {@code oivariable} item {@code d}) as set.
   *
   * @return a {@code BigDecimal} (set as a {@code BigDecimal}, {@code long} or finite {@code
   *     double}), the {@code String} as given, an opaque value for a NaN or infinite {@code double}
   *     (the call refuses it), or {@code null}; never a {@code Double}
   */
  public @Nullable Object triggerValue() {
    return triggerValue;
  }

  /**
   * The order price ({@code prc}) as set.
   *
   * @return a {@code BigDecimal} (set as a {@code BigDecimal}, {@code long} or finite {@code
   *     double}), the {@code String} as given, an opaque value for a NaN or infinite {@code double}
   *     (the call refuses it), or {@code null}; never a {@code Double}
   */
  public @Nullable Object price() {
    return price;
  }

  /**
   * The order type ({@code prctyp}); {@code LIMIT} unless set.
   *
   * @return the type, or {@code null} when set to {@code null}
   */
  public @Nullable OrderType orderType() {
    return orderType;
  }

  /**
   * The order's own stop trigger price ({@code trgprc}) as set.
   *
   * @return a {@code BigDecimal} (set as a {@code BigDecimal}, {@code long} or finite {@code
   *     double}), the {@code String} as given, an opaque value for a NaN or infinite {@code double}
   *     (the call refuses it), or {@code null}; never a {@code Double}
   */
  public @Nullable Object triggerPrice() {
    return triggerPrice;
  }

  @Override
  public String toString() {
    // Trigger values and prices are not shown (§13).
    return "OcoLeg[orderType=" + orderType + "]";
  }

  /** Builds {@link OcoLeg}. */
  public static final class Builder {

    private @Nullable Object triggerValue;
    private @Nullable Object price;
    private @Nullable OrderType orderType = OrderType.LIMIT;
    private @Nullable Object triggerPrice;

    private Builder() {}

    /**
     * Sets the OCO trigger value.
     *
     * @param value the value, sent with its own digits
     * @return this builder
     */
    public Builder triggerValue(@Nullable BigDecimal value) {
      this.triggerValue = value;
      return this;
    }

    /**
     * Sets the OCO trigger value as decimal text.
     *
     * @param value the value
     * @return this builder
     */
    public Builder triggerValue(@Nullable String value) {
      this.triggerValue = value;
      return this;
    }

    /**
     * Sets a whole-number OCO trigger value.
     *
     * @param value the value
     * @return this builder
     */
    public Builder triggerValue(long value) {
      this.triggerValue = PriceText.fromLong(value);
      return this;
    }

    /**
     * Sets the OCO trigger value from a {@code double}, converted at once to its shortest decimal
     * (NaN and infinity are refused by the call).
     *
     * @param value the value
     * @return this builder
     */
    public Builder triggerValue(double value) {
      this.triggerValue = PriceText.fromDouble(value);
      return this;
    }

    /**
     * Sets the order price.
     *
     * @param value the price, sent with its own digits
     * @return this builder
     */
    public Builder price(@Nullable BigDecimal value) {
      this.price = value;
      return this;
    }

    /**
     * Sets the order price as decimal text.
     *
     * @param value the price
     * @return this builder
     */
    public Builder price(@Nullable String value) {
      this.price = value;
      return this;
    }

    /**
     * Sets a whole-number order price.
     *
     * @param value the price
     * @return this builder
     */
    public Builder price(long value) {
      this.price = PriceText.fromLong(value);
      return this;
    }

    /**
     * Sets the order price from a {@code double}, converted at once to its shortest decimal (NaN
     * and infinity are refused by the call).
     *
     * @param value the price
     * @return this builder
     */
    public Builder price(double value) {
      this.price = PriceText.fromDouble(value);
      return this;
    }

    /**
     * Sets the order type ({@code LIMIT} unless set).
     *
     * @param value the type
     * @return this builder
     */
    public Builder orderType(@Nullable OrderType value) {
      this.orderType = value;
      return this;
    }

    /**
     * Sets the order type by its word or code, in any case.
     *
     * @param value the type
     * @return this builder
     */
    public Builder orderType(@Nullable String value) {
      this.orderType = value == null ? null : OrderType.of(value);
      return this;
    }

    /**
     * Sets the order's stop trigger price ({@code SL} and {@code SL_M} legs only).
     *
     * @param value the trigger price
     * @return this builder
     */
    public Builder triggerPrice(@Nullable BigDecimal value) {
      this.triggerPrice = value;
      return this;
    }

    /**
     * Sets the order's stop trigger price as decimal text.
     *
     * @param value the trigger price
     * @return this builder
     */
    public Builder triggerPrice(@Nullable String value) {
      this.triggerPrice = value;
      return this;
    }

    /**
     * Sets a whole-number stop trigger price.
     *
     * @param value the trigger price
     * @return this builder
     */
    public Builder triggerPrice(long value) {
      this.triggerPrice = PriceText.fromLong(value);
      return this;
    }

    /**
     * Sets the stop trigger price from a {@code double}, converted at once to its shortest decimal
     * (NaN and infinity are refused by the call).
     *
     * @param value the trigger price
     * @return this builder
     */
    public Builder triggerPrice(double value) {
      this.triggerPrice = PriceText.fromDouble(value);
      return this;
    }

    /**
     * Builds the leg; nothing is validated here.
     *
     * @return the leg
     */
    public OcoLeg build() {
      return new OcoLeg(this);
    }
  }
}
