package in.tradesmartonline.sdk.params;

import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.enums.Validity;
import java.math.BigDecimal;
import org.jspecify.annotations.Nullable;

/**
 * The parameters of {@code placeSlicedOrder(params)} (sdk-behaviour.md §5.7): every option of
 * {@link PlaceOrderParams}, with the same meaning and sent unchanged on every slice except {@code
 * quantity}, plus {@code maxSliceQuantity} and {@code maxSlices}. Immutable and reusable.
 *
 * <pre>{@code
 * PlaceSlicedOrderParams.builder()
 *     .exchange(Exchange.NFO)
 *     .tradingsymbol("NIFTY26NOV24000CE")
 *     .quantity(3965) // 61 lots of 65: slices 1755, 1755, 455
 *     .transactionType(TransactionType.BUY)
 *     .product(Product.NRML)
 *     .orderType(OrderType.LIMIT)
 *     .price("101.5")
 *     .build()
 * }</pre>
 *
 * <p>{@code quantity} and {@code maxSliceQuantity} are in the exchange's trade units on every
 * exchange, MCX included: a whole multiple of the lot size (2 CRUDEOIL lots of 100 are 200). {@code
 * maxSliceQuantity} lowers the slice size the freeze quantity allows, never raises it; {@code
 * maxSlices} (default 25) is the most slices the order may need. {@link Builder#build()} does not
 * validate: the call does, before anything is sent.
 *
 * @since 2.1.0
 */
public final class PlaceSlicedOrderParams {

  /** The default {@code maxSlices}. */
  public static final int DEFAULT_MAX_SLICES = 25;

  /** The order as set, with the whole quantity; each slice is a copy with its own quantity. */
  private final PlaceOrderParams order;

  private final @Nullable Long maxSliceQuantity;
  private final int maxSlices;

  private PlaceSlicedOrderParams(Builder b) {
    // A double price was converted to its shortest decimal by the setter: none is held here.
    this.order = b.order.build();
    this.maxSliceQuantity = b.maxSliceQuantity;
    this.maxSlices = b.maxSlices;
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
   * The order as set, with the whole {@code quantity}.
   *
   * @return the order options
   */
  public PlaceOrderParams order() {
    return order;
  }

  /**
   * The same order with another quantity: what one slice sends.
   *
   * @param quantity the slice's quantity
   * @return the order options of the slice
   */
  public PlaceOrderParams withQuantity(long quantity) {
    return order.withQuantity(quantity);
  }

  /**
   * The largest slice the caller allows, in trade units.
   *
   * @return the cap, or {@code null} when not set
   */
  public @Nullable Long maxSliceQuantity() {
    return maxSliceQuantity;
  }

  /**
   * The most slices the order may need.
   *
   * @return the limit; 25 unless set
   */
  public int maxSlices() {
    return maxSlices;
  }

  @Override
  public String toString() {
    // Prices and symbols are not shown (§13).
    return "PlaceSlicedOrderParams[order="
        + order
        + ", maxSliceQuantity="
        + maxSliceQuantity
        + ", maxSlices="
        + maxSlices
        + "]";
  }

  /** Builds {@link PlaceSlicedOrderParams}. */
  public static final class Builder {

    /** The order options, set on the {@link PlaceOrderParams} builder as they are given. */
    private final PlaceOrderParams.Builder order = PlaceOrderParams.builder();

    private @Nullable Long maxSliceQuantity;
    private int maxSlices = DEFAULT_MAX_SLICES;

    private Builder() {}

    /**
     * As {@link PlaceOrderParams.Builder#exchange(Exchange)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder exchange(@Nullable Exchange value) {
      order.exchange(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#exchange(String)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder exchange(@Nullable String value) {
      order.exchange(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#tradingsymbol(String)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder tradingsymbol(@Nullable String value) {
      order.tradingsymbol(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#quantity(long)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder quantity(long value) {
      order.quantity(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#transactionType(TransactionType)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder transactionType(@Nullable TransactionType value) {
      order.transactionType(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#transactionType(String)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder transactionType(@Nullable String value) {
      order.transactionType(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#product(Product)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder product(@Nullable Product value) {
      order.product(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#product(String)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder product(@Nullable String value) {
      order.product(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#orderType(OrderType)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder orderType(@Nullable OrderType value) {
      order.orderType(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#orderType(String)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder orderType(@Nullable String value) {
      order.orderType(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#price(BigDecimal)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder price(@Nullable BigDecimal value) {
      order.price(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#price(String)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder price(@Nullable String value) {
      order.price(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#price(long)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder price(long value) {
      order.price(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#price(double)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder price(double value) {
      order.price(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#triggerPrice(BigDecimal)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder triggerPrice(@Nullable BigDecimal value) {
      order.triggerPrice(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#triggerPrice(String)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder triggerPrice(@Nullable String value) {
      order.triggerPrice(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#triggerPrice(long)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder triggerPrice(long value) {
      order.triggerPrice(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#triggerPrice(double)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder triggerPrice(double value) {
      order.triggerPrice(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#validity(Validity)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder validity(@Nullable Validity value) {
      order.validity(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#validity(String)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder validity(@Nullable String value) {
      order.validity(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#disclosedQuantity(long)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder disclosedQuantity(long value) {
      order.disclosedQuantity(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#amo(boolean)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder amo(boolean value) {
      order.amo(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#tag(String)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder tag(@Nullable String value) {
      order.tag(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#bookLossPrice(BigDecimal)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder bookLossPrice(@Nullable BigDecimal value) {
      order.bookLossPrice(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#bookLossPrice(String)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder bookLossPrice(@Nullable String value) {
      order.bookLossPrice(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#bookLossPrice(long)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder bookLossPrice(long value) {
      order.bookLossPrice(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#bookLossPrice(double)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder bookLossPrice(double value) {
      order.bookLossPrice(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#bookProfitPrice(BigDecimal)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder bookProfitPrice(@Nullable BigDecimal value) {
      order.bookProfitPrice(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#bookProfitPrice(String)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder bookProfitPrice(@Nullable String value) {
      order.bookProfitPrice(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#bookProfitPrice(long)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder bookProfitPrice(long value) {
      order.bookProfitPrice(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#bookProfitPrice(double)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder bookProfitPrice(double value) {
      order.bookProfitPrice(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#trailPrice(BigDecimal)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder trailPrice(@Nullable BigDecimal value) {
      order.trailPrice(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#trailPrice(String)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder trailPrice(@Nullable String value) {
      order.trailPrice(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#trailPrice(long)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder trailPrice(long value) {
      order.trailPrice(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#trailPrice(double)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder trailPrice(double value) {
      order.trailPrice(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#marketProtection(BigDecimal)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder marketProtection(@Nullable BigDecimal value) {
      order.marketProtection(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#marketProtection(String)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder marketProtection(@Nullable String value) {
      order.marketProtection(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#marketProtection(long)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder marketProtection(long value) {
      order.marketProtection(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#marketProtection(double)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder marketProtection(double value) {
      order.marketProtection(value);
      return this;
    }

    /**
     * As {@link PlaceOrderParams.Builder#algoId(String)}.
     *
     * @param value the value
     * @return this builder
     */
    public Builder algoId(@Nullable String value) {
      order.algoId(value);
      return this;
    }

    /**
     * Sets the largest slice, in trade units: a whole number of lots, at least one lot. It lowers
     * the slice size the freeze quantity allows, never raises it; with an unknown freeze quantity
     * it is required.
     *
     * @param value the cap
     * @return this builder
     */
    public Builder maxSliceQuantity(long value) {
      this.maxSliceQuantity = value;
      return this;
    }

    /**
     * Sets the most slices the order may need (default 25); an order needing more is refused before
     * anything is sent.
     *
     * @param value the limit, at least 1
     * @return this builder
     */
    public Builder maxSlices(int value) {
      this.maxSlices = value;
      return this;
    }

    /**
     * Builds the parameters; nothing is validated here.
     *
     * @return the parameters
     */
    public PlaceSlicedOrderParams build() {
      return new PlaceSlicedOrderParams(this);
    }
  }
}
