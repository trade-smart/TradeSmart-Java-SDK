package in.tradesmartonline.sdk.impl.call;

import in.tradesmartonline.sdk.impl.wire.RequestNames;
import in.tradesmartonline.sdk.params.Expect;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * One REST call, fully described before anything is sent (sdk-behaviour.md §2.5, §4.2, §5): what
 * {@link CallEngine} executes for every client method. Not API.
 *
 * <p>The guards cannot be bypassed by a spec either: the endpoint takes its documented spelling, a
 * name the safety rules know is state-changing whatever {@code stateChanging} says (as is an
 * endpoint with its own success words, §4.2.1), and a name with a rate group keeps it.
 *
 * @param endpoint the endpoint name, sent to {@code {base_url}/{endpoint}}
 * @param payload the wire payload in wire key order: each value a string, or a nested map or list
 *     of them (the OCO bodies, §2.9, §3.2); copied (the top level)
 * @param stateChanging never retried; an ambiguous outcome is {@code OrderStatusUnknownException}
 * @param expect the success shape
 * @param allowEmpty whether a {@code Not_Ok} "no data" reply is the empty signal (§4.3)
 * @param rateGroup the client-side rate group (§3.4), or {@code null}; a name with a group of its
 *     own ({@code PlaceOrder}, {@code GetQuotes}, {@code TPSeries}, ...) always gets that group
 * @param authenticated whether {@code Authorization: Bearer <token>} is sent (false only for {@code
 *     GenAcsTok} through {@code generateSession})
 * @param decoder turns the classified success into the method's result; may throw an SDK exception
 *     (an unparseable order acknowledgement: {@code OrderStatusUnknownException})
 * @param ackId the result's order id (GTT writes: alert id) for the outcome line (§5.6), or {@code
 *     null} to use the payload's
 * @param <T> the result type
 */
public record CallSpec<T>(
    String endpoint,
    Map<String, Object> payload,
    boolean stateChanging,
    Expect expect,
    boolean allowEmpty,
    @Nullable String rateGroup,
    boolean authenticated,
    Decoder<T> decoder,
    AckId<T> ackId) {

  /**
   * Turns a success into the result.
   *
   * @param <T> the result type
   */
  @FunctionalInterface
  public interface Decoder<T> {
    /**
     * Decodes {@code result}.
     *
     * @param result a {@link Classifier.Ok} or {@link Classifier.Empty}
     * @return the method's result
     */
    T decode(Classifier.Classified result);
  }

  /**
   * The acknowledged id of a result.
   *
   * @param <T> the result type
   */
  @FunctionalInterface
  public interface AckId<T> {
    /**
     * The id {@code result} carries.
     *
     * @param result the decoded result
     * @return the id (a non-blank string is used), or {@code null}
     */
    @Nullable Object of(T result);
  }

  /** Normalises the endpoint and applies the name's guards. */
  public CallSpec {
    RequestNames.CanonicalName name = RequestNames.canonical(endpoint);
    endpoint = name.endpoint();
    stateChanging =
        stateChanging || name.stateChanging() || SuccessWords.hasOwnWords(name.endpoint());
    String own = name.rateGroup();
    if (own != null) {
      rateGroup = own; // a known name keeps its own group, whatever the spec says
    }
    payload = Collections.unmodifiableMap(new LinkedHashMap<>(payload));
    Objects.requireNonNull(expect, "expect");
    Objects.requireNonNull(decoder, "decoder");
    Objects.requireNonNull(ackId, "ackId");
  }

  /**
   * A builder for a read: not state-changing, an object, no empty signal, no rate group,
   * authenticated, the outcome id from the payload.
   *
   * @param endpoint the endpoint name
   * @param payload the wire payload
   * @param decoder the result decoder
   * @param <T> the result type
   * @return the builder
   */
  public static <T> Builder<T> builder(
      String endpoint, Map<String, ?> payload, Decoder<T> decoder) {
    return new Builder<>(endpoint, payload, decoder);
  }

  /**
   * Builds a {@link CallSpec}.
   *
   * @param <T> the result type
   */
  public static final class Builder<T> {
    private final String endpoint;
    private final Map<String, ?> payload;
    private final Decoder<T> decoder;
    private boolean stateChanging;
    private Expect expect = Expect.OBJECT;
    private boolean allowEmpty;
    private @Nullable String rateGroup;
    private boolean authenticated = true;
    private AckId<T> ackId = result -> null;

    private Builder(String endpoint, Map<String, ?> payload, Decoder<T> decoder) {
      this.endpoint = endpoint;
      this.payload = payload;
      this.decoder = decoder;
    }

    /**
     * Sets whether the call is state-changing.
     *
     * @param value the flag
     * @return this builder
     */
    public Builder<T> stateChanging(boolean value) {
      this.stateChanging = value;
      return this;
    }

    /**
     * Sets the success shape.
     *
     * @param value the shape
     * @return this builder
     */
    public Builder<T> expect(Expect value) {
      this.expect = value;
      return this;
    }

    /**
     * Sets whether a {@code Not_Ok} "no data" reply is the empty signal.
     *
     * @param value the flag
     * @return this builder
     */
    public Builder<T> allowEmpty(boolean value) {
      this.allowEmpty = value;
      return this;
    }

    /**
     * Sets the rate group.
     *
     * @param value the group, or {@code null}
     * @return this builder
     */
    public Builder<T> rateGroup(@Nullable String value) {
      this.rateGroup = value;
      return this;
    }

    /**
     * Sets whether the bearer token is sent.
     *
     * @param value the flag
     * @return this builder
     */
    public Builder<T> authenticated(boolean value) {
      this.authenticated = value;
      return this;
    }

    /**
     * Sets how the outcome line finds the acknowledged id.
     *
     * @param value the function
     * @return this builder
     */
    public Builder<T> ackId(AckId<T> value) {
      this.ackId = value;
      return this;
    }

    /**
     * Builds the spec.
     *
     * @return the spec
     */
    public CallSpec<T> build() {
      return new CallSpec<>(
          endpoint,
          new LinkedHashMap<String, Object>(payload),
          stateChanging,
          expect,
          allowEmpty,
          rateGroup,
          authenticated,
          decoder,
          ackId);
    }
  }
}
