package in.tradesmartonline.sdk.params;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The options of the low-level {@code request(endpoint, payload, params)} (sdk-behaviour.md §2.5):
 * whether the call is state-changing (required) and the success shape (default {@link
 * Expect#OBJECT}). Immutable and reusable.
 *
 * <pre>{@code
 * RequestParams.builder().stateChanging(false).expect(Expect.LIST).build()
 * }</pre>
 *
 * <p>{@link Builder#build()} does not validate: a missing {@code stateChanging} is refused by
 * {@code request()} itself, with {@code IllegalArgumentException}, before anything is sent. A call
 * is state-changing when this flag is set <b>or</b> its name is one the safety rules know ({@code
 * PlaceOrder}, the GTT writes, ...): such a call is sent at most once, never retried, and an
 * ambiguous outcome is {@code OrderStatusUnknownException}.
 *
 * @since 2.1.0
 */
public final class RequestParams {

  private final @Nullable Boolean stateChanging;
  private final Expect expect;

  private RequestParams(Builder builder) {
    this.stateChanging = builder.stateChanging;
    this.expect = builder.expect;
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
   * Whether the caller marked the call state-changing.
   *
   * @return the flag, or {@code null} when it was not set ({@code request()} refuses that)
   */
  public @Nullable Boolean stateChanging() {
    return stateChanging;
  }

  /**
   * The success shape.
   *
   * @return {@link Expect#OBJECT} unless set
   */
  public Expect expect() {
    return expect;
  }

  @Override
  public boolean equals(@Nullable Object other) {
    return other instanceof RequestParams p
        && Objects.equals(stateChanging, p.stateChanging)
        && expect == p.expect;
  }

  @Override
  public int hashCode() {
    return Objects.hash(stateChanging, expect);
  }

  @Override
  public String toString() {
    return "RequestParams[stateChanging=" + stateChanging + ", expect=" + expect + "]";
  }

  /** Builds {@link RequestParams}. */
  public static final class Builder {

    private @Nullable Boolean stateChanging;
    private Expect expect = Expect.OBJECT;

    private Builder() {}

    /**
     * Sets whether the call is state-changing (required).
     *
     * @param value true for a call that must never be retried
     * @return this builder
     */
    public Builder stateChanging(boolean value) {
      this.stateChanging = value;
      return this;
    }

    /**
     * Sets the success shape.
     *
     * @param value {@link Expect#OBJECT} or {@link Expect#LIST}
     * @return this builder
     * @throws NullPointerException when {@code value} is {@code null}
     */
    public Builder expect(Expect value) {
      this.expect = Objects.requireNonNull(value, "expect");
      return this;
    }

    /**
     * Builds the parameters; nothing is validated here.
     *
     * @return the parameters
     */
    public RequestParams build() {
      return new RequestParams(this);
    }
  }
}
