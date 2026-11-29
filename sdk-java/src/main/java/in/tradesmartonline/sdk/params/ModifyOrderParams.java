package in.tradesmartonline.sdk.params;

import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.Validity;
import in.tradesmartonline.sdk.impl.wire.PriceText;
import java.math.BigDecimal;
import org.jspecify.annotations.Nullable;

/**
 * The parameters of {@code modifyOrder(orderId, params)} ({@code ModifyOrder}, sdk-behaviour.md
 * §2.4). Immutable and reusable.
 *
 * <pre>{@code
 * ModifyOrderParams.builder()
 *     .exchange(Exchange.NSE)
 *     .tradingsymbol("INFY-EQ")
 *     .quantity(1)
 *     .price("1501")
 *     .orderType(OrderType.LIMIT)
 *     .product(Product.CNC)
 *     .build()
 * }</pre>
 *
 * <p>{@code exchange}, {@code tradingsymbol}, {@code quantity}, {@code orderType} and {@code
 * product} are required; {@code price} too, except for {@code MARKET} and {@code SL_M} orders (sent
 * as {@code 0}). Every other option is sent only when set: {@code validity} has no default here
 * ({@code ret} is sent only when it is set). Every order type is accepted; the server decides which
 * it takes. {@code algoId} overrides {@code ClientConfig.algoId()} for this call. Enums and prices
 * take the same forms as {@link PlaceOrderParams}. {@link Builder#build()} does not validate: the
 * call does, before anything is sent.
 *
 * @since 2.1.0
 */
public final class ModifyOrderParams {

  private final @Nullable Exchange exchange;
  private final @Nullable String tradingsymbol;
  private final @Nullable Long quantity;
  private final @Nullable Object price;
  private final @Nullable OrderType orderType;
  private final @Nullable Product product;
  private final @Nullable Object triggerPrice;
  private final @Nullable Validity validity;
  private final @Nullable String tag;
  private final @Nullable Object bookLossPrice;
  private final @Nullable Object bookProfitPrice;
  private final @Nullable Object trailPrice;
  private final @Nullable String algoId;

  private ModifyOrderParams(Builder b) {
    this.exchange = b.exchange;
    this.tradingsymbol = b.tradingsymbol;
    this.quantity = b.quantity;
    this.price = b.price;
    this.orderType = b.orderType;
    this.product = b.product;
    this.triggerPrice = b.triggerPrice;
    this.validity = b.validity;
    this.tag = b.tag;
    this.bookLossPrice = b.bookLossPrice;
    this.bookProfitPrice = b.bookProfitPrice;
    this.trailPrice = b.trailPrice;
    this.algoId = b.algoId;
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
   * The exchange ({@code exch}).
   *
   * @return the exchange, or {@code null} when not set
   */
  public @Nullable Exchange exchange() {
    return exchange;
  }

  /**
   * The trading symbol ({@code tsym}).
   *
   * @return the symbol, or {@code null} when not set
   */
  public @Nullable String tradingsymbol() {
    return tradingsymbol;
  }

  /**
   * The quantity ({@code qty}).
   *
   * @return the quantity, or {@code null} when not set
   */
  public @Nullable Long quantity() {
    return quantity;
  }

  /**
   * The price ({@code prc}) as set.
   *
   * @return a {@code BigDecimal} (set as a {@code BigDecimal}, {@code long} or finite {@code
   *     double}), the {@code String} as given, an opaque value for a NaN or infinite {@code double}
   *     (the call refuses it), or {@code null}; never a {@code Double}
   */
  public @Nullable Object price() {
    return price;
  }

  /**
   * The order type ({@code prctyp}).
   *
   * @return the type, or {@code null} when not set
   */
  public @Nullable OrderType orderType() {
    return orderType;
  }

  /**
   * The product ({@code prd}).
   *
   * @return the product, or {@code null} when not set
   */
  public @Nullable Product product() {
    return product;
  }

  /**
   * The stop-loss trigger price ({@code trgprc}) as set.
   *
   * @return a {@code BigDecimal} (set as a {@code BigDecimal}, {@code long} or finite {@code
   *     double}), the {@code String} as given, an opaque value for a NaN or infinite {@code double}
   *     (the call refuses it), or {@code null}; never a {@code Double}
   */
  public @Nullable Object triggerPrice() {
    return triggerPrice;
  }

  /**
   * The order's validity ({@code ret}).
   *
   * @return the validity, or {@code null} when not set (then not sent)
   */
  public @Nullable Validity validity() {
    return validity;
  }

  /**
   * The caller's tag ({@code remarks}).
   *
   * @return the tag, or {@code null} when not set
   */
  public @Nullable String tag() {
    return tag;
  }

  /**
   * The cover / bracket stop-loss leg ({@code blprc}) as set.
   *
   * @return a {@code BigDecimal} (set as a {@code BigDecimal}, {@code long} or finite {@code
   *     double}), the {@code String} as given, an opaque value for a NaN or infinite {@code double}
   *     (the call refuses it), or {@code null}; never a {@code Double}
   */
  public @Nullable Object bookLossPrice() {
    return bookLossPrice;
  }

  /**
   * The bracket target leg ({@code bpprc}) as set.
   *
   * @return a {@code BigDecimal} (set as a {@code BigDecimal}, {@code long} or finite {@code
   *     double}), the {@code String} as given, an opaque value for a NaN or infinite {@code double}
   *     (the call refuses it), or {@code null}; never a {@code Double}
   */
  public @Nullable Object bookProfitPrice() {
    return bookProfitPrice;
  }

  /**
   * The cover / bracket trailing value ({@code trailprc}) as set.
   *
   * @return a {@code BigDecimal} (set as a {@code BigDecimal}, {@code long} or finite {@code
   *     double}), the {@code String} as given, an opaque value for a NaN or infinite {@code double}
   *     (the call refuses it), or {@code null}; never a {@code Double}
   */
  public @Nullable Object trailPrice() {
    return trailPrice;
  }

  /**
   * The algo ID for this call ({@code algo_id}); when not set, {@code ClientConfig.algoId()}.
   *
   * @return the algo ID, or {@code null} when not set
   */
  public @Nullable String algoId() {
    return algoId;
  }

  @Override
  public String toString() {
    // Prices and symbols are not shown (§13).
    return "ModifyOrderParams[exchange="
        + exchange
        + ", quantity="
        + quantity
        + ", orderType="
        + orderType
        + ", product="
        + product
        + ", validity="
        + validity
        + "]";
  }

  /** Builds {@link ModifyOrderParams}. */
  public static final class Builder {

    private @Nullable Exchange exchange;
    private @Nullable String tradingsymbol;
    private @Nullable Long quantity;
    private @Nullable Object price;
    private @Nullable OrderType orderType;
    private @Nullable Product product;
    private @Nullable Object triggerPrice;
    private @Nullable Validity validity;
    private @Nullable String tag;
    private @Nullable Object bookLossPrice;
    private @Nullable Object bookProfitPrice;
    private @Nullable Object trailPrice;
    private @Nullable String algoId;

    private Builder() {}

    /**
     * Sets the exchange.
     *
     * @param value the exchange
     * @return this builder
     */
    public Builder exchange(@Nullable Exchange value) {
      this.exchange = value;
      return this;
    }

    /**
     * Sets the exchange by its code, in any case.
     *
     * @param value the code
     * @return this builder
     */
    public Builder exchange(@Nullable String value) {
      this.exchange = value == null ? null : Exchange.of(value);
      return this;
    }

    /**
     * Sets the trading symbol.
     *
     * @param value the symbol
     * @return this builder
     */
    public Builder tradingsymbol(@Nullable String value) {
      this.tradingsymbol = value;
      return this;
    }

    /**
     * Sets the quantity (at least 1).
     *
     * @param value the quantity
     * @return this builder
     */
    public Builder quantity(long value) {
      this.quantity = value;
      return this;
    }

    /**
     * Sets the price.
     *
     * @param value the price, sent with its own digits
     * @return this builder
     */
    public Builder price(@Nullable BigDecimal value) {
      this.price = value;
      return this;
    }

    /**
     * Sets the price as decimal text.
     *
     * @param value the price
     * @return this builder
     */
    public Builder price(@Nullable String value) {
      this.price = value;
      return this;
    }

    /**
     * Sets a whole-number price.
     *
     * @param value the price
     * @return this builder
     */
    public Builder price(long value) {
      this.price = PriceText.fromLong(value);
      return this;
    }

    /**
     * Sets the price from a {@code double}, converted at once to its shortest decimal (NaN and
     * infinity are refused by the call).
     *
     * @param value the price
     * @return this builder
     */
    public Builder price(double value) {
      this.price = PriceText.fromDouble(value);
      return this;
    }

    /**
     * Sets the order type.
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
     * Sets the product.
     *
     * @param value the product
     * @return this builder
     */
    public Builder product(@Nullable Product value) {
      this.product = value;
      return this;
    }

    /**
     * Sets the product by its name or code, in any case.
     *
     * @param value the product
     * @return this builder
     */
    public Builder product(@Nullable String value) {
      this.product = value == null ? null : Product.of(value);
      return this;
    }

    /**
     * Sets the stop-loss trigger price.
     *
     * @param value the trigger price
     * @return this builder
     */
    public Builder triggerPrice(@Nullable BigDecimal value) {
      this.triggerPrice = value;
      return this;
    }

    /**
     * Sets the stop-loss trigger price as decimal text.
     *
     * @param value the trigger price
     * @return this builder
     */
    public Builder triggerPrice(@Nullable String value) {
      this.triggerPrice = value;
      return this;
    }

    /**
     * Sets a whole-number stop-loss trigger price.
     *
     * @param value the trigger price
     * @return this builder
     */
    public Builder triggerPrice(long value) {
      this.triggerPrice = PriceText.fromLong(value);
      return this;
    }

    /**
     * Sets the stop-loss trigger price from a {@code double}, converted at once to its shortest
     * decimal (NaN and infinity are refused by the call).
     *
     * @param value the trigger price
     * @return this builder
     */
    public Builder triggerPrice(double value) {
      this.triggerPrice = PriceText.fromDouble(value);
      return this;
    }

    /**
     * Sets the order's validity (no default: {@code ret} is sent only when set).
     *
     * @param value the validity
     * @return this builder
     */
    public Builder validity(@Nullable Validity value) {
      this.validity = value;
      return this;
    }

    /**
     * Sets the order's validity by its code.
     *
     * @param value the validity
     * @return this builder
     */
    public Builder validity(@Nullable String value) {
      this.validity = value == null ? null : Validity.of(value);
      return this;
    }

    /**
     * Sets the caller's tag, sent as {@code remarks}.
     *
     * @param value the tag
     * @return this builder
     */
    public Builder tag(@Nullable String value) {
      this.tag = value;
      return this;
    }

    /**
     * Sets the cover / bracket stop-loss leg.
     *
     * @param value the price
     * @return this builder
     */
    public Builder bookLossPrice(@Nullable BigDecimal value) {
      this.bookLossPrice = value;
      return this;
    }

    /**
     * Sets the cover / bracket stop-loss leg as decimal text.
     *
     * @param value the price
     * @return this builder
     */
    public Builder bookLossPrice(@Nullable String value) {
      this.bookLossPrice = value;
      return this;
    }

    /**
     * Sets a whole-number cover / bracket stop-loss leg.
     *
     * @param value the price
     * @return this builder
     */
    public Builder bookLossPrice(long value) {
      this.bookLossPrice = PriceText.fromLong(value);
      return this;
    }

    /**
     * Sets the cover / bracket stop-loss leg from a {@code double}, converted at once to its
     * shortest decimal (NaN and infinity are refused by the call).
     *
     * @param value the price
     * @return this builder
     */
    public Builder bookLossPrice(double value) {
      this.bookLossPrice = PriceText.fromDouble(value);
      return this;
    }

    /**
     * Sets the bracket target leg.
     *
     * @param value the price
     * @return this builder
     */
    public Builder bookProfitPrice(@Nullable BigDecimal value) {
      this.bookProfitPrice = value;
      return this;
    }

    /**
     * Sets the bracket target leg as decimal text.
     *
     * @param value the price
     * @return this builder
     */
    public Builder bookProfitPrice(@Nullable String value) {
      this.bookProfitPrice = value;
      return this;
    }

    /**
     * Sets a whole-number bracket target leg.
     *
     * @param value the price
     * @return this builder
     */
    public Builder bookProfitPrice(long value) {
      this.bookProfitPrice = PriceText.fromLong(value);
      return this;
    }

    /**
     * Sets the bracket target leg from a {@code double}, converted at once to its shortest decimal
     * (NaN and infinity are refused by the call).
     *
     * @param value the price
     * @return this builder
     */
    public Builder bookProfitPrice(double value) {
      this.bookProfitPrice = PriceText.fromDouble(value);
      return this;
    }

    /**
     * Sets the cover / bracket trailing value.
     *
     * @param value the value
     * @return this builder
     */
    public Builder trailPrice(@Nullable BigDecimal value) {
      this.trailPrice = value;
      return this;
    }

    /**
     * Sets the cover / bracket trailing value as decimal text.
     *
     * @param value the value
     * @return this builder
     */
    public Builder trailPrice(@Nullable String value) {
      this.trailPrice = value;
      return this;
    }

    /**
     * Sets a whole-number cover / bracket trailing value.
     *
     * @param value the value
     * @return this builder
     */
    public Builder trailPrice(long value) {
      this.trailPrice = PriceText.fromLong(value);
      return this;
    }

    /**
     * Sets the cover / bracket trailing value from a {@code double}, converted at once to its
     * shortest decimal (NaN and infinity are refused by the call).
     *
     * @param value the value
     * @return this builder
     */
    public Builder trailPrice(double value) {
      this.trailPrice = PriceText.fromDouble(value);
      return this;
    }

    /**
     * Sets the algo ID for this call, overriding {@code ClientConfig.algoId()}.
     *
     * @param value the algo ID, or {@code null} for the configured one
     * @return this builder
     */
    public Builder algoId(@Nullable String value) {
      this.algoId = value;
      return this;
    }

    /**
     * Builds the parameters; nothing is validated here.
     *
     * @return the parameters
     */
    public ModifyOrderParams build() {
      return new ModifyOrderParams(this);
    }
  }
}
