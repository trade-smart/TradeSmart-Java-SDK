package in.tradesmartonline.sdk.params;

import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.GttAlertType;
import in.tradesmartonline.sdk.enums.GttValidity;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.enums.Validity;
import in.tradesmartonline.sdk.impl.wire.PriceText;
import java.math.BigDecimal;
import org.jspecify.annotations.Nullable;

/**
 * The parameters of {@code placeGtt(params)} ({@code PlaceGTTOrder}, sdk-behaviour.md §2.8).
 * Immutable and reusable.
 *
 * <p>A GTT is held on the server until the value chosen by {@code alertType} crosses {@code
 * triggerValue}; then the order described by the other fields is sent. <b>A GTT whose condition is
 * already true when it is placed fires at once.</b>
 *
 * <pre>{@code
 * PlaceGttParams.builder()
 *     .exchange(Exchange.NSE)
 *     .tradingsymbol("INFY-EQ")
 *     .alertType(GttAlertType.LTP_BELOW)
 *     .triggerValue("1500")
 *     .quantity(1)
 *     .transactionType(TransactionType.BUY)
 *     .product(Product.CNC)
 *     .orderType(OrderType.LIMIT)
 *     .price("1500")
 *     .tag("buy-infy-1500")
 *     .build()
 * }</pre>
 *
 * <p>Required: {@code exchange} (NSE, NFO, BSE, BFO or MCX), {@code tradingsymbol}, {@code
 * alertType} (not an OCO type: an OCO is placed with {@code placeOco}), {@code triggerValue},
 * {@code quantity}, {@code transactionType}, {@code product} (CNC, NRML or CO), {@code orderType}
 * and {@code tag} (a non-blank text, the key to find the GTT in {@code pendingGtts()}); {@code
 * price} too, except for {@code MARKET} and {@code SL_M} orders (sent as {@code 0}). {@code
 * validity} (the order's, sent as {@code ret}) defaults to {@code DAY} and {@code alertValidity}
 * (the GTT's own, sent as {@code validity}) to {@code GTT}. {@code triggerPrice} and {@code
 * disclosedQuantity} are sent only when set. No {@code algo_id} is sent. Enums and prices take the
 * same forms as {@link PlaceOrderParams}; {@code triggerValue} may be negative (a % change). {@link
 * Builder#build()} does not validate: the call does, before anything is sent.
 *
 * @since 2.1.0
 */
public final class PlaceGttParams {

  private final @Nullable Exchange exchange;
  private final @Nullable String tradingsymbol;
  private final @Nullable GttAlertType alertType;
  private final @Nullable Object triggerValue;
  private final @Nullable Long quantity;
  private final @Nullable TransactionType transactionType;
  private final @Nullable Product product;
  private final @Nullable OrderType orderType;
  private final @Nullable String tag;
  private final @Nullable Object price;
  private final @Nullable Object triggerPrice;
  private final @Nullable Validity validity;
  private final @Nullable GttValidity alertValidity;
  private final @Nullable Long disclosedQuantity;

  private PlaceGttParams(Builder b) {
    this.exchange = b.exchange;
    this.tradingsymbol = b.tradingsymbol;
    this.alertType = b.alertType;
    this.triggerValue = b.triggerValue;
    this.quantity = b.quantity;
    this.transactionType = b.transactionType;
    this.product = b.product;
    this.orderType = b.orderType;
    this.tag = b.tag;
    this.price = b.price;
    this.triggerPrice = b.triggerPrice;
    this.validity = b.validity;
    this.alertValidity = b.alertValidity;
    this.disclosedQuantity = b.disclosedQuantity;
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
   * The alert type ({@code ai_t}).
   *
   * @return the type, or {@code null} when not set
   */
  public @Nullable GttAlertType alertType() {
    return alertType;
  }

  /**
   * The trigger value ({@code d}) as set.
   *
   * @return a {@code BigDecimal} (set as a {@code BigDecimal}, {@code long} or finite {@code
   *     double}), the {@code String} as given, an opaque value for a NaN or infinite {@code double}
   *     (the call refuses it), or {@code null}; never a {@code Double}
   */
  public @Nullable Object triggerValue() {
    return triggerValue;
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
   * The tag ({@code remarks}).
   *
   * @return the tag, or {@code null} when not set
   */
  public @Nullable String tag() {
    return tag;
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
   * The order's stop-loss trigger price ({@code trgprc}) as set.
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
   * The GTT's own validity (wire {@code validity}); {@code GTT} unless set.
   *
   * @return the validity, or {@code null} when set to {@code null}
   */
  public @Nullable GttValidity alertValidity() {
    return alertValidity;
  }

  /**
   * The disclosed quantity ({@code dscqty}).
   *
   * @return the quantity, or {@code null} when not set
   */
  public @Nullable Long disclosedQuantity() {
    return disclosedQuantity;
  }

  @Override
  public String toString() {
    // Prices, symbols and the tag are not shown (§13).
    return "PlaceGttParams[exchange="
        + exchange
        + ", alertType="
        + alertType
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
        + ", alertValidity="
        + alertValidity
        + "]";
  }

  /** Builds {@link PlaceGttParams}. */
  public static final class Builder {

    private @Nullable Exchange exchange;
    private @Nullable String tradingsymbol;
    private @Nullable GttAlertType alertType;
    private @Nullable Object triggerValue;
    private @Nullable Long quantity;
    private @Nullable TransactionType transactionType;
    private @Nullable Product product;
    private @Nullable OrderType orderType;
    private @Nullable String tag;
    private @Nullable Object price;
    private @Nullable Object triggerPrice;
    private @Nullable Validity validity = Validity.DAY;
    private @Nullable GttValidity alertValidity = GttValidity.GTT;
    private @Nullable Long disclosedQuantity;

    private Builder() {}

    /**
     * Sets the exchange (NSE, NFO, BSE, BFO or MCX).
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
     * Sets the alert type (not {@code OCO_BUY} or {@code OCO_SELL}).
     *
     * @param value the type
     * @return this builder
     */
    public Builder alertType(@Nullable GttAlertType value) {
      this.alertType = value;
      return this;
    }

    /**
     * Sets the alert type by its member name or code ({@code "LTP_ABOVE"}, {@code "LTP_A_O"}), in
     * any case.
     *
     * @param value the type
     * @return this builder
     */
    public Builder alertType(@Nullable String value) {
      this.alertType = value == null ? null : GttAlertType.of(value);
      return this;
    }

    /**
     * Sets the trigger value.
     *
     * @param value the value, sent with its own digits
     * @return this builder
     */
    public Builder triggerValue(@Nullable BigDecimal value) {
      this.triggerValue = value;
      return this;
    }

    /**
     * Sets the trigger value as decimal text.
     *
     * @param value the value
     * @return this builder
     */
    public Builder triggerValue(@Nullable String value) {
      this.triggerValue = value;
      return this;
    }

    /**
     * Sets a whole-number trigger value.
     *
     * @param value the value
     * @return this builder
     */
    public Builder triggerValue(long value) {
      this.triggerValue = PriceText.fromLong(value);
      return this;
    }

    /**
     * Sets the trigger value from a {@code double}, converted at once to its shortest decimal (NaN
     * and infinity are refused by the call).
     *
     * @param value the value
     * @return this builder
     */
    public Builder triggerValue(double value) {
      this.triggerValue = PriceText.fromDouble(value);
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
     * Sets buy or sell by its word or code, in any case.
     *
     * @param value the side
     * @return this builder
     */
    public Builder transactionType(@Nullable String value) {
      this.transactionType = value == null ? null : TransactionType.of(value);
      return this;
    }

    /**
     * Sets the product (CNC, NRML or CO).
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
     * Sets the tag (a non-blank text, sent as {@code remarks}).
     *
     * @param value the tag
     * @return this builder
     */
    public Builder tag(@Nullable String value) {
      this.tag = value;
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
     * Sets the order's stop-loss trigger price ({@code SL} and {@code SL_M} orders only).
     *
     * @param value the trigger price
     * @return this builder
     */
    public Builder triggerPrice(@Nullable BigDecimal value) {
      this.triggerPrice = value;
      return this;
    }

    /**
     * Sets the order's stop-loss trigger price as decimal text.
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
     * Sets the order's validity, sent as {@code ret} (DAY, IOC or EOS).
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
     * Sets the GTT's own validity, sent as {@code validity} ({@code GTT} or {@code DAY}).
     *
     * @param value the validity
     * @return this builder
     */
    public Builder alertValidity(@Nullable GttValidity value) {
      this.alertValidity = value;
      return this;
    }

    /**
     * Sets the GTT's own validity by its code.
     *
     * @param value the validity
     * @return this builder
     */
    public Builder alertValidity(@Nullable String value) {
      this.alertValidity = value == null ? null : GttValidity.of(value);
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
     * Builds the parameters; nothing is validated here.
     *
     * @return the parameters
     */
    public PlaceGttParams build() {
      return new PlaceGttParams(this);
    }
  }
}
