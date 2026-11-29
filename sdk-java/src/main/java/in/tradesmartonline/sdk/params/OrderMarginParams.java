package in.tradesmartonline.sdk.params;

import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.impl.wire.PriceText;
import java.math.BigDecimal;
import org.jspecify.annotations.Nullable;

/**
 * The parameters of {@code orderMargin(params)} ({@code GetOrderMargin}, sdk-behaviour.md §2.3): a
 * read, retried like every read. Immutable and reusable.
 *
 * <p>{@code exchange}, {@code tradingsymbol}, {@code quantity}, {@code price} (no market default
 * here), {@code product}, {@code transactionType} and {@code orderType} are required; {@code
 * triggerPrice}, {@code bookLossPrice}, {@code orderId} and {@code snoNumber} are sent only when
 * set. Every order type is accepted. Enums and prices take the same forms as {@link
 * PlaceOrderParams}. {@link Builder#build()} does not validate: the call does, before anything is
 * sent.
 *
 * @since 2.1.0
 */
public final class OrderMarginParams {

  private final @Nullable Exchange exchange;
  private final @Nullable String tradingsymbol;
  private final @Nullable Long quantity;
  private final @Nullable Object price;
  private final @Nullable Product product;
  private final @Nullable TransactionType transactionType;
  private final @Nullable OrderType orderType;
  private final @Nullable Object triggerPrice;
  private final @Nullable Object bookLossPrice;
  private final @Nullable String orderId;
  private final @Nullable String snoNumber;

  private OrderMarginParams(Builder b) {
    this.exchange = b.exchange;
    this.tradingsymbol = b.tradingsymbol;
    this.quantity = b.quantity;
    this.price = b.price;
    this.product = b.product;
    this.transactionType = b.transactionType;
    this.orderType = b.orderType;
    this.triggerPrice = b.triggerPrice;
    this.bookLossPrice = b.bookLossPrice;
    this.orderId = b.orderId;
    this.snoNumber = b.snoNumber;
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
   * The product ({@code prd}).
   *
   * @return the product, or {@code null} when not set
   */
  public @Nullable Product product() {
    return product;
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
   * The order type ({@code prctyp}).
   *
   * @return the type, or {@code null} when not set
   */
  public @Nullable OrderType orderType() {
    return orderType;
  }

  /**
   * The trigger price ({@code trgprc}) as set.
   *
   * @return a {@code BigDecimal} (set as a {@code BigDecimal}, {@code long} or finite {@code
   *     double}), the {@code String} as given, an opaque value for a NaN or infinite {@code double}
   *     (the call refuses it), or {@code null}; never a {@code Double}
   */
  public @Nullable Object triggerPrice() {
    return triggerPrice;
  }

  /**
   * The book-loss price ({@code blprc}) as set.
   *
   * @return a {@code BigDecimal} (set as a {@code BigDecimal}, {@code long} or finite {@code
   *     double}), the {@code String} as given, an opaque value for a NaN or infinite {@code double}
   *     (the call refuses it), or {@code null}; never a {@code Double}
   */
  public @Nullable Object bookLossPrice() {
    return bookLossPrice;
  }

  /**
   * The order id of an order being modified ({@code norenordno}).
   *
   * @return the id, or {@code null} when not set
   */
  public @Nullable String orderId() {
    return orderId;
  }

  /**
   * The SNO number ({@code snonum}).
   *
   * @return the number, or {@code null} when not set
   */
  public @Nullable String snoNumber() {
    return snoNumber;
  }

  @Override
  public String toString() {
    // Prices and symbols are not shown (§13).
    return "OrderMarginParams[exchange="
        + exchange
        + ", quantity="
        + quantity
        + ", product="
        + product
        + ", transactionType="
        + transactionType
        + ", orderType="
        + orderType
        + "]";
  }

  /** Builds {@link OrderMarginParams}. */
  public static final class Builder {

    private @Nullable Exchange exchange;
    private @Nullable String tradingsymbol;
    private @Nullable Long quantity;
    private @Nullable Object price;
    private @Nullable Product product;
    private @Nullable TransactionType transactionType;
    private @Nullable OrderType orderType;
    private @Nullable Object triggerPrice;
    private @Nullable Object bookLossPrice;
    private @Nullable String orderId;
    private @Nullable String snoNumber;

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
     * Sets the trigger price.
     *
     * @param value the trigger price
     * @return this builder
     */
    public Builder triggerPrice(@Nullable BigDecimal value) {
      this.triggerPrice = value;
      return this;
    }

    /**
     * Sets the trigger price as decimal text.
     *
     * @param value the trigger price
     * @return this builder
     */
    public Builder triggerPrice(@Nullable String value) {
      this.triggerPrice = value;
      return this;
    }

    /**
     * Sets a whole-number trigger price.
     *
     * @param value the trigger price
     * @return this builder
     */
    public Builder triggerPrice(long value) {
      this.triggerPrice = PriceText.fromLong(value);
      return this;
    }

    /**
     * Sets the trigger price from a {@code double}, converted at once to its shortest decimal (NaN
     * and infinity are refused by the call).
     *
     * @param value the trigger price
     * @return this builder
     */
    public Builder triggerPrice(double value) {
      this.triggerPrice = PriceText.fromDouble(value);
      return this;
    }

    /**
     * Sets the book-loss price.
     *
     * @param value the price
     * @return this builder
     */
    public Builder bookLossPrice(@Nullable BigDecimal value) {
      this.bookLossPrice = value;
      return this;
    }

    /**
     * Sets the book-loss price as decimal text.
     *
     * @param value the price
     * @return this builder
     */
    public Builder bookLossPrice(@Nullable String value) {
      this.bookLossPrice = value;
      return this;
    }

    /**
     * Sets a whole-number book-loss price.
     *
     * @param value the price
     * @return this builder
     */
    public Builder bookLossPrice(long value) {
      this.bookLossPrice = PriceText.fromLong(value);
      return this;
    }

    /**
     * Sets the book-loss price from a {@code double}, converted at once to its shortest decimal
     * (NaN and infinity are refused by the call).
     *
     * @param value the price
     * @return this builder
     */
    public Builder bookLossPrice(double value) {
      this.bookLossPrice = PriceText.fromDouble(value);
      return this;
    }

    /**
     * Sets the order id of an order being modified.
     *
     * @param value the id
     * @return this builder
     */
    public Builder orderId(@Nullable String value) {
      this.orderId = value;
      return this;
    }

    /**
     * Sets the SNO number.
     *
     * @param value the number
     * @return this builder
     */
    public Builder snoNumber(@Nullable String value) {
      this.snoNumber = value;
      return this;
    }

    /**
     * Builds the parameters; nothing is validated here.
     *
     * @return the parameters
     */
    public OrderMarginParams build() {
      return new OrderMarginParams(this);
    }
  }
}
