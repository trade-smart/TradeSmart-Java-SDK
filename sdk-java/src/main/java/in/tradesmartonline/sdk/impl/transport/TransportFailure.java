package in.tradesmartonline.sdk.impl.transport;

import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.transport.FailureKinds.Kind;
import in.tradesmartonline.sdk.impl.transport.FailureKinds.Phase;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * A failed send, as the transport reports it (checked; never leaves {@code impl}). Not API.
 *
 * <p>It keeps only the {@link Kind}, whether the request may have reached the server, and the
 * underlying exception's type name: never its message or the exception itself, which can hold the
 * URL, the request headers or a raw body (sdk-behaviour.md §4.1, §13). An SDK exception raised by
 * the caller's own HTTP client is kept, because a read passes it through unchanged (§5.1).
 */
public final class TransportFailure extends Exception {

  private static final long serialVersionUID = 1L;

  /** What went wrong. */
  private final Kind kind;

  /** Whether the request may have reached the server. */
  private final boolean sent;

  /** The underlying exception's simple type name (for {@code BUILD_ERROR}: a fixed reason). */
  private final String typeName;

  /** An SDK exception raised by the caller's own HTTP client, else {@code null}. */
  private final @Nullable TradeSmartException sdkError;

  /** Whether the same request would fail the same way: never retried (§5.1). */
  private final boolean deterministic;

  /** The {@code max_response_bytes} a body exceeded, or {@code -1}. */
  private final long tooLargeLimit;

  /**
   * Creates the failure.
   *
   * @param kind what went wrong
   * @param handedOver whether the request had been handed to the HTTP client
   * @param typeName the underlying type name, or a fixed reason for {@code BUILD_ERROR}; never a
   *     value
   * @param sdkError an SDK exception raised by the caller's own HTTP client, else {@code null}
   */
  public TransportFailure(
      Kind kind, boolean handedOver, String typeName, @Nullable TradeSmartException sdkError) {
    this(kind, handedOver, typeName, sdkError, kind.isHook(), -1);
  }

  private TransportFailure(
      Kind kind,
      boolean handedOver,
      String typeName,
      @Nullable TradeSmartException sdkError,
      boolean deterministic,
      long tooLargeLimit) {
    super(
        "transport failure: " + kind.name().toLowerCase(Locale.ROOT) + " (" + typeName + ")",
        null,
        false,
        false);
    this.kind = kind;
    this.sent = handedOver && !kind.provesNotSent();
    this.typeName = typeName;
    this.sdkError = sdkError;
    this.deterministic = deterministic;
    this.tooLargeLimit = tooLargeLimit;
  }

  /**
   * Classifies {@code failure} seen in {@code phase} ({@link FailureKinds#classify}).
   *
   * @param failure what the HTTP client (or the SDK's own wait) raised
   * @param phase where the transport was; {@code POOL} means nothing was handed over
   * @return the failure
   */
  public static TransportFailure of(Throwable failure, Phase phase) {
    Throwable t = FailureKinds.unwrap(failure);
    Kind kind = FailureKinds.classify(t, phase);
    // An oversized body would come again (max_response_bytes): not transient. Looked for in the
    // whole cause chain: a JDK may wrap the body subscriber's error.
    ResponseTooLargeException tooLarge = FailureKinds.cause(t, ResponseTooLargeException.class);
    return new TransportFailure(
        kind,
        phase != Phase.POOL,
        FailureKinds.typeName(t),
        t instanceof TradeSmartException e ? e : null,
        kind.isHook() || tooLarge != null,
        tooLarge == null ? -1 : tooLarge.limit());
  }

  /**
   * Whether a read may be retried after this failure (§5.1): not when the caller's own HTTP client
   * raised it, nor for a body longer than {@code max_response_bytes}, which the same request would
   * get again.
   *
   * @return {@code false} for a deterministic failure
   */
  public boolean retryable() {
    return !deterministic;
  }

  /**
   * What went wrong.
   *
   * @return the kind
   */
  public Kind kind() {
    return kind;
  }

  /**
   * Whether the request may have reached the server: it was handed to the HTTP client and the kind
   * does not prove otherwise.
   *
   * @return {@code true} when the request may have been sent
   */
  public boolean sent() {
    return sent;
  }

  /**
   * The underlying exception's simple type name (for {@code BUILD_ERROR}: a fixed reason).
   *
   * @return the type name; never a value
   */
  public String typeName() {
    return typeName;
  }

  /**
   * The SDK exception raised by the caller's own HTTP client.
   *
   * @return the exception, or {@code null}
   */
  public @Nullable TradeSmartException sdkError() {
    return sdkError;
  }

  /**
   * The SDK exception for this failure (sdk-behaviour.md §5.1, §5.2; {@code
   * transport_failures.json}). A read returns the caller's own SDK exception unchanged.
   *
   * @param stateChanging whether the call is state-changing
   * @param endpoint the endpoint name, such as {@code PlaceOrder}
   * @return the exception to throw
   */
  public TradeSmartException toException(boolean stateChanging, String endpoint) {
    TradeSmartException own = sdkError;
    if (kind == Kind.HOOK_SDK_ERROR && !stateChanging && own != null) {
      return own;
    }
    if (tooLargeLimit >= 0 && !kind.isHook()) {
      return FailureKinds.tooLarge(stateChanging, endpoint, tooLargeLimit);
    }
    return FailureKinds.toException(kind, stateChanging, endpoint, typeName);
  }
}
