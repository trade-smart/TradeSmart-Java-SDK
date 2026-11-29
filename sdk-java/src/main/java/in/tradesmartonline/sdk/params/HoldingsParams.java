package in.tradesmartonline.sdk.params;

import in.tradesmartonline.sdk.enums.Product;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The options of {@code holdings(params)} (sdk-behaviour.md §2.3): the product, {@link Product#CNC}
 * unless set. Immutable and reusable.
 *
 * <pre>{@code
 * client.holdings(HoldingsParams.builder().product(Product.NRML).build())
 * }</pre>
 *
 * <p>{@link Builder#build()} does not validate: a product that is not one of {@link Product}'s
 * members ({@code "DELIVERY"}) is refused by the call with {@code RequestValidationException} on
 * field {@code prd}, and nothing is sent.
 *
 * @since 2.1.0
 */
public final class HoldingsParams {

  private final Product product;

  private HoldingsParams(Builder builder) {
    this.product = builder.product;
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
   * The product.
   *
   * @return {@link Product#CNC} unless set
   */
  public Product product() {
    return product;
  }

  @Override
  public boolean equals(@Nullable Object other) {
    return other instanceof HoldingsParams p && product.equals(p.product);
  }

  @Override
  public int hashCode() {
    return product.hashCode();
  }

  @Override
  public String toString() {
    return "HoldingsParams[product=" + product.name() + "]";
  }

  /** Builds {@link HoldingsParams}. */
  public static final class Builder {

    private Product product = Product.CNC;

    private Builder() {}

    /**
     * Sets the product.
     *
     * @param value the product
     * @return this builder
     * @throws NullPointerException when {@code value} is {@code null}
     */
    public Builder product(Product value) {
      this.product = Objects.requireNonNull(value, "product");
      return this;
    }

    /**
     * Sets the product by its member name or wire code, in any case ({@code "NRML"}, {@code "nrml"}
     * and {@code "M"} are the same, §7.3).
     *
     * @param value the name or code
     * @return this builder
     * @throws NullPointerException when {@code value} is {@code null}
     */
    public Builder product(String value) {
      this.product = Product.of(Objects.requireNonNull(value, "product"));
      return this;
    }

    /**
     * Builds the parameters; nothing is validated here.
     *
     * @return the parameters
     */
    public HoldingsParams build() {
      return new HoldingsParams(this);
    }
  }
}
