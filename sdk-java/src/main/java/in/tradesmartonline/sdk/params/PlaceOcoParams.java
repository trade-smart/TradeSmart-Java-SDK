package in.tradesmartonline.sdk.params;

import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.GttValidity;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.enums.Validity;
import org.jspecify.annotations.Nullable;

/**
 * The parameters of {@code placeOco(params)} ({@code PlaceOCOOrder}, sdk-behaviour.md §2.9).
 * Immutable and reusable.
 *
 * <p>An OCO (one cancels the other) is a multi-day exit with a stop-loss and a target: two orders
 * wait on TradeSmart's server, each behind its own trigger value; when the last price reaches one
 * trigger, that order is sent and the other is cancelled. <b>A trigger that is already crossed when
 * the OCO is placed may fire at once.</b>
 *
 * <pre>{@code
 * PlaceOcoParams.builder()
 *     .exchange(Exchange.NSE)
 *     .tradingsymbol("RELIANCE-EQ")
 *     .transactionType(TransactionType.SELL) // closes a long position
 *     .quantity(1)
 *     .product(Product.CNC)
 *     .stopLoss(OcoLeg.builder().triggerValue("1170").price("1160").build())
 *     .target(OcoLeg.builder().triggerValue("1430").price("1420").build())
 *     .build()
 * }</pre>
 *
 * <p>Required: {@code exchange} (NSE, NFO, BSE, BFO or MCX), {@code tradingsymbol}, {@code
 * transactionType}, {@code quantity} (trade units), {@code product} (CNC, NRML or CO), {@code
 * stopLoss} and {@code target}. A BUY OCO closes a short: the stop-loss trigger must be above the
 * target trigger; a SELL OCO closes a long: below it; equal triggers are refused. The stop-loss is
 * always sent as {@code x} / {@code place_order_params}, the target as {@code y} / {@code
 * place_order_params_leg2}. {@code validity} (the orders', sent as each leg's {@code ret}) defaults
 * to {@code DAY} and {@code alertValidity} (the OCO's own, sent as {@code validity}) to {@code
 * GTT}. {@code tag}, sent as each leg's {@code remarks}, only when set (non-blank). {@link
 * Builder#build()} does not validate: the call does, before anything is sent.
 *
 * @since 2.1.0
 */
public final class PlaceOcoParams {

  private final @Nullable Exchange exchange;
  private final @Nullable String tradingsymbol;
  private final @Nullable TransactionType transactionType;
  private final @Nullable Long quantity;
  private final @Nullable Product product;
  private final @Nullable OcoLeg stopLoss;
  private final @Nullable OcoLeg target;
  private final @Nullable String tag;
  private final @Nullable Validity validity;
  private final @Nullable GttValidity alertValidity;

  private PlaceOcoParams(Builder b) {
    this.exchange = b.exchange;
    this.tradingsymbol = b.tradingsymbol;
    this.transactionType = b.transactionType;
    this.quantity = b.quantity;
    this.product = b.product;
    this.stopLoss = b.stopLoss;
    this.target = b.target;
    this.tag = b.tag;
    this.validity = b.validity;
    this.alertValidity = b.alertValidity;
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
   * Buy or sell ({@code ai_t} and each leg's {@code trantype}).
   *
   * @return the side, or {@code null} when not set
   */
  public @Nullable TransactionType transactionType() {
    return transactionType;
  }

  /**
   * The quantity of each leg ({@code qty}).
   *
   * @return the quantity, or {@code null} when not set
   */
  public @Nullable Long quantity() {
    return quantity;
  }

  /**
   * The product of each leg ({@code prd}).
   *
   * @return the product, or {@code null} when not set
   */
  public @Nullable Product product() {
    return product;
  }

  /**
   * The stop-loss leg ({@code x}, {@code place_order_params}).
   *
   * @return the leg, or {@code null} when not set
   */
  public @Nullable OcoLeg stopLoss() {
    return stopLoss;
  }

  /**
   * The target leg ({@code y}, {@code place_order_params_leg2}).
   *
   * @return the leg, or {@code null} when not set
   */
  public @Nullable OcoLeg target() {
    return target;
  }

  /**
   * The tag (each leg's {@code remarks}).
   *
   * @return the tag, or {@code null} when not set
   */
  public @Nullable String tag() {
    return tag;
  }

  /**
   * The orders' validity (each leg's {@code ret}); {@code DAY} unless set.
   *
   * @return the validity, or {@code null} when set to {@code null}
   */
  public @Nullable Validity validity() {
    return validity;
  }

  /**
   * The OCO's own validity (wire {@code validity}); {@code GTT} unless set.
   *
   * @return the validity, or {@code null} when set to {@code null}
   */
  public @Nullable GttValidity alertValidity() {
    return alertValidity;
  }

  @Override
  public String toString() {
    // Prices, symbols and the tag are not shown (§13).
    return "PlaceOcoParams[exchange="
        + exchange
        + ", transactionType="
        + transactionType
        + ", quantity="
        + quantity
        + ", product="
        + product
        + ", stopLoss="
        + stopLoss
        + ", target="
        + target
        + ", validity="
        + validity
        + ", alertValidity="
        + alertValidity
        + "]";
  }

  /** Builds {@link PlaceOcoParams}. */
  public static final class Builder {

    private @Nullable Exchange exchange;
    private @Nullable String tradingsymbol;
    private @Nullable TransactionType transactionType;
    private @Nullable Long quantity;
    private @Nullable Product product;
    private @Nullable OcoLeg stopLoss;
    private @Nullable OcoLeg target;
    private @Nullable String tag;
    private @Nullable Validity validity = Validity.DAY;
    private @Nullable GttValidity alertValidity = GttValidity.GTT;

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
     * Sets buy (closes a short) or sell (closes a long).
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
     * Sets the quantity of each leg in the exchange's trade units (at least 1).
     *
     * @param value the quantity
     * @return this builder
     */
    public Builder quantity(long value) {
      this.quantity = value;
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
     * Sets the stop-loss leg (sent as {@code x} / {@code place_order_params}).
     *
     * @param value the leg
     * @return this builder
     */
    public Builder stopLoss(@Nullable OcoLeg value) {
      this.stopLoss = value;
      return this;
    }

    /**
     * Sets the target leg (sent as {@code y} / {@code place_order_params_leg2}).
     *
     * @param value the leg
     * @return this builder
     */
    public Builder target(@Nullable OcoLeg value) {
      this.target = value;
      return this;
    }

    /**
     * Sets the tag (a non-blank text, sent as each leg's {@code remarks}).
     *
     * @param value the tag
     * @return this builder
     */
    public Builder tag(@Nullable String value) {
      this.tag = value;
      return this;
    }

    /**
     * Sets the orders' validity, sent as each leg's {@code ret} (DAY, IOC or EOS).
     *
     * @param value the validity
     * @return this builder
     */
    public Builder validity(@Nullable Validity value) {
      this.validity = value;
      return this;
    }

    /**
     * Sets the orders' validity by its code.
     *
     * @param value the validity
     * @return this builder
     */
    public Builder validity(@Nullable String value) {
      this.validity = value == null ? null : Validity.of(value);
      return this;
    }

    /**
     * Sets the OCO's own validity, sent as {@code validity} ({@code GTT} or {@code DAY}).
     *
     * @param value the validity
     * @return this builder
     */
    public Builder alertValidity(@Nullable GttValidity value) {
      this.alertValidity = value;
      return this;
    }

    /**
     * Sets the OCO's own validity by its code.
     *
     * @param value the validity
     * @return this builder
     */
    public Builder alertValidity(@Nullable String value) {
      this.alertValidity = value == null ? null : GttValidity.of(value);
      return this;
    }

    /**
     * Builds the parameters; nothing is validated here.
     *
     * @return the parameters
     */
    public PlaceOcoParams build() {
      return new PlaceOcoParams(this);
    }
  }
}
