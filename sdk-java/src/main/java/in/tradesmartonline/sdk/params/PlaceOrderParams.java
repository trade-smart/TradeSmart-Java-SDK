package in.tradesmartonline.sdk.params;

import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.enums.Validity;
import in.tradesmartonline.sdk.impl.wire.PriceText;
import java.math.BigDecimal;
import org.jspecify.annotations.Nullable;

/**
 * The parameters of {@code placeOrder(params)} ({@code PlaceOrder}, sdk-behaviour.md §2.4).
 * Immutable and reusable.
 *
 * <pre>{@code
 * PlaceOrderParams.builder()
 *     .exchange(Exchange.NSE)
 *     .tradingsymbol("INFY-EQ")
 *     .quantity(1)
 *     .transactionType(TransactionType.BUY)
 *     .product(Product.CNC)
 *     .orderType(OrderType.LIMIT)
 *     .price("1500.05")
 *     .build()
 * }</pre>
 *
 * <p>{@code exchange}, {@code tradingsymbol}, {@code quantity}, {@code transactionType}, {@code
 * product} and {@code orderType} are required; {@code price} too, except for {@code MARKET} and
 * {@code SL_M} orders, which are sent with a price of {@code 0} when none is set. {@code validity}
 * defaults to {@code DAY} and {@code amo} to {@code false}; every other option is sent only when
 * set. {@code algoId} overrides {@code ClientConfig.algoId()} for this call.
 *
 * <p>Each enum option takes the constant or its text (a member name or wire code, in any case).
 * Each price takes a {@code BigDecimal} (sent with its own digits), decimal text, a {@code long}
 * (sent as the integer) or a {@code double} (sent as its shortest round-trip text: {@code 101.1} is
 * {@code "101.1"}). {@link Builder#build()} does not validate: the call does, and refuses invalid
 * parameters with a {@code RequestValidationException} that names the wire keys, before anything is
 * sent.
 *
 * @since 2.1.0
 */
public final class PlaceOrderParams {

  private final @Nullable Exchange exchange;
  private final @Nullable String tradingsymbol;
  private final @Nullable Long quantity;
  private final @Nullable TransactionType transactionType;
  private final @Nullable Product product;
  private final @Nullable OrderType orderType;
  private final @Nullable Object price;
  private final @Nullable Object triggerPrice;
  private final @Nullable Validity validity;
  private final @Nullable Long disclosedQuantity;
  private final boolean amo;
  private final @Nullable String tag;
  private final @Nullable Object bookLossPrice;
  private final @Nullable Object bookProfitPrice;
  private final @Nullable Object trailPrice;
  private final @Nullable Object marketProtection;
  private final @Nullable String algoId;

  private PlaceOrderParams(Builder b) {
    this.exchange = b.exchange;
    this.tradingsymbol = b.tradingsymbol;
    this.quantity = b.quantity;
    this.transactionType = b.transactionType;
    this.product = b.product;
    this.orderType = b.orderType;
    this.price = b.price;
    this.triggerPrice = b.triggerPrice;
    this.validity = b.validity;
    this.disclosedQuantity = b.disclosedQuantity;
    this.amo = b.amo;
    this.tag = b.tag;
    this.bookLossPrice = b.bookLossPrice;
    this.bookProfitPrice = b.bookProfitPrice;
    this.trailPrice = b.trailPrice;
    this.marketProtection = b.marketProtection;
    this.algoId = b.algoId;
  }

  /** A copy of {@code o} with another quantity (one slice of a sliced order). */
  private PlaceOrderParams(PlaceOrderParams o, long quantity) {
    this.exchange = o.exchange;
    this.tradingsymbol = o.tradingsymbol;
    this.quantity = quantity;
    this.transactionType = o.transactionType;
    this.product = o.product;
    this.orderType = o.orderType;
    this.price = o.price;
    this.triggerPrice = o.triggerPrice;
    this.validity = o.validity;
    this.disclosedQuantity = o.disclosedQuantity;
    this.amo = o.amo;
    this.tag = o.tag;
    this.bookLossPrice = o.bookLossPrice;
    this.bookProfitPrice = o.bookProfitPrice;
    this.trailPrice = o.trailPrice;
    this.marketProtection = o.marketProtection;
    this.algoId = o.algoId;
  }

  /**
   * The same order with another quantity, every other option unchanged ({@link
   * PlaceSlicedOrderParams#withQuantity(long)}).
   */
  PlaceOrderParams withQuantity(long quantity) {
    return new PlaceOrderParams(this, quantity);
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
   * The quantity in the exchange's trade units ({@code qty}).
   *
   * @return the quantity, or {@code null} when not set
   */
  public @Nullable Long quantity() {
    return quantity;
  }

  /**
   * Buy or sell ({@code trantype}).
   *
   * @return the side, or {@code null} when not set
   */
  public @Nullable TransactionType transactionType() {
    return transactionType;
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
   * The order type ({@code prctyp}).
   *
   * @return the type, or {@code null} when not set
   */
  public @Nullable OrderType orderType() {
    return orderType;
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
   * The order's validity ({@code ret}); {@code DAY} unless set.
   *
   * @return the validity, or {@code null} when set to {@code null}
   */
  public @Nullable Validity validity() {
    return validity;
  }

  /**
   * The disclosed quantity ({@code dscqty}).
   *
   * @return the quantity, or {@code null} when not set
   */
  public @Nullable Long disclosedQuantity() {
    return disclosedQuantity;
  }

  /**
   * Whether this is an after-market order ({@code amo}, always sent as {@code Yes} or {@code No}).
   *
   * @return {@code true} for an AMO
   */
  public boolean amo() {
    return amo;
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
   * The market protection ({@code mkt_protection}) as set.
   *
   * @return a {@code BigDecimal} (set as a {@code BigDecimal}, {@code long} or finite {@code
   *     double}), the {@code String} as given, an opaque value for a NaN or infinite {@code double}
   *     (the call refuses it), or {@code null}; never a {@code Double}
   */
  public @Nullable Object marketProtection() {
    return marketProtection;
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
    // Prices and symbols are not shown (§13: never in an exception or a log line).
    return "PlaceOrderParams[exchange="
        + exchange
        + ", quantity="
        + quantity
        + ", transactionType="
        + transactionType
        + ", product="
        + product
        + ", orderType="
        + orderType
        + ", validity="
        + validity
        + ", amo="
        + amo
        + "]";
  }

  /** Builds {@link PlaceOrderParams}. */
  public static final class Builder {

    private @Nullable Exchange exchange;
    private @Nullable String tradingsymbol;
    private @Nullable Long quantity;
    private @Nullable TransactionType transactionType;
    private @Nullable Product product;
    private @Nullable OrderType orderType;
    private @Nullable Object price;
    private @Nullable Object triggerPrice;
    private @Nullable Validity validity = Validity.DAY;
    private @Nullable Long disclosedQuantity;
    private boolean amo;
    private @Nullable String tag;
    private @Nullable Object bookLossPrice;
    private @Nullable Object bookProfitPrice;
    private @Nullable Object trailPrice;
    private @Nullable Object marketProtection;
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
     * @param value the code (an unknown one is refused by the call on {@code exch})
     * @return this builder
     */
    public Builder exchange(@Nullable String value) {
      this.exchange = value == null ? null : Exchange.of(value);
      return this;
    }

    /**
     * Sets the trading symbol.
     *
     * @param value the symbol, such as {@code "INFY-EQ"}
     * @return this builder
     */
    public Builder tradingsymbol(@Nullable String value) {
      this.tradingsymbol = value;
      return this;
    }

    /**
     * Sets the quantity in the exchange's trade units (at least 1).
     *
     * @param value the quantity
     * @return this builder
     */
    public Builder quantity(long value) {
      this.quantity = value;
      return this;
    }

    /**
     * Sets buy or sell.
     *
     * @param value the side
     * @return this builder
     */
    public Builder transactionType(@Nullable TransactionType value) {
      this.transactionType = value;
      return this;
    }

    /**
     * Sets buy or sell by its word or code ({@code "BUY"}, {@code "B"}), in any case.
     *
     * @param value the side
     * @return this builder
     */
    public Builder transactionType(@Nullable String value) {
      this.transactionType = value == null ? null : TransactionType.of(value);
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
     * Sets the product by its name or code ({@code "CNC"}, {@code "C"}), in any case.
     *
     * @param value the product
     * @return this builder
     */
    public Builder product(@Nullable String value) {
      this.product = value == null ? null : Product.of(value);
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
     * Sets the order type by its word or code ({@code "LIMIT"}, {@code "LMT"}), in any case.
     *
     * @param value the type
     * @return this builder
     */
    public Builder orderType(@Nullable String value) {
      this.orderType = value == null ? null : OrderType.of(value);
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
     * @param value the price, such as {@code "1500.05"}
     * @return this builder
     */
    public Builder price(@Nullable String value) {
      this.price = value;
      return this;
    }

    /**
     * Sets a whole-number price.
     *
     * @param value the price, sent as the integer's text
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
     * @param value the price, sent as its shortest round-trip text
     * @return this builder
     */
    public Builder price(double value) {
      this.price = PriceText.fromDouble(value);
      return this;
    }

    /**
     * Sets the stop-loss trigger price ({@code SL} and {@code SL_M} orders only).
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
     * Sets the order's validity (default {@code DAY}).
     *
     * @param value the validity
     * @return this builder
     */
    public Builder validity(@Nullable Validity value) {
      this.validity = value;
      return this;
    }

    /**
     * Sets the order's validity by its code ({@code "DAY"}, {@code "IOC"}, {@code "EOS"}).
     *
     * @param value the validity
     * @return this builder
     */
    public Builder validity(@Nullable String value) {
      this.validity = value == null ? null : Validity.of(value);
      return this;
    }

    /**
     * Sets the disclosed quantity (0 to the quantity).
     *
     * @param value the disclosed quantity
     * @return this builder
     */
    public Builder disclosedQuantity(long value) {
      this.disclosedQuantity = value;
      return this;
    }

    /**
     * Marks the order as an after-market order (default {@code false}).
     *
     * @param value {@code true} for an AMO
     * @return this builder
     */
    public Builder amo(boolean value) {
      this.amo = value;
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
     * Sets the cover / bracket stop-loss leg (required for {@code CO} and {@code BO}).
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
     * Sets the bracket target leg (required for {@code BO}, refused otherwise).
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
     * Sets the market protection.
     *
     * @param value the value
     * @return this builder
     */
    public Builder marketProtection(@Nullable BigDecimal value) {
      this.marketProtection = value;
      return this;
    }

    /**
     * Sets the market protection as decimal text.
     *
     * @param value the value
     * @return this builder
     */
    public Builder marketProtection(@Nullable String value) {
      this.marketProtection = value;
      return this;
    }

    /**
     * Sets a whole-number market protection.
     *
     * @param value the value
     * @return this builder
     */
    public Builder marketProtection(long value) {
      this.marketProtection = PriceText.fromLong(value);
      return this;
    }

    /**
     * Sets the market protection from a {@code double}, converted at once to its shortest decimal
     * (NaN and infinity are refused by the call).
     *
     * @param value the value
     * @return this builder
     */
    public Builder marketProtection(double value) {
      this.marketProtection = PriceText.fromDouble(value);
      return this;
    }

    /**
     * Sets the exchange-approved algo ID for this call (a non-blank string), overriding {@code
     * ClientConfig.algoId()}.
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
    public PlaceOrderParams build() {
      return new PlaceOrderParams(this);
    }
  }
}
