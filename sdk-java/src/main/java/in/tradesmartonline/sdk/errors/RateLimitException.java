package in.tradesmartonline.sdk.errors;

import java.time.Duration;
import org.jspecify.annotations.Nullable;

/**
 * The rate limit was exceeded: a server 429, or the client-side limiter (no HTTP status then;
 * {@link #endpoint()} is still the endpoint name, the limiter group appears only in the message).
 *
 * @since 2.1.0
 */
public class RateLimitException extends APIException {

  private static final long serialVersionUID = 1L;

  /** How long to wait, or {@code null}. */
  private final @Nullable Duration retryAfter;

  /**
   * Creates the exception.
   *
   * @param message the message; it is redacted
   * @param endpoint the endpoint name, such as {@code PlaceOrder}
   * @param httpStatus the HTTP status, or {@code null} for the client limiter
   * @param emsg the server's {@code emsg} as it is, or {@code null}
   * @param requestTime the server's {@code request_time}, when present
   * @param raw the response body (parsed JSON or text); it is redacted
   * @param retryAfter how long to wait, when known
   */
  public RateLimitException(
      String message,
      String endpoint,
      @Nullable Integer httpStatus,
      @Nullable String emsg,
      @Nullable String requestTime,
      @Nullable Object raw,
      @Nullable Duration retryAfter) {
    super(message, endpoint, httpStatus, emsg, requestTime, raw);
    this.retryAfter = retryAfter;
  }

  /**
   * How long to wait before trying again.
   *
   * @return the wait, or {@code null} when not known
   */
  public @Nullable Duration retryAfter() {
    return retryAfter;
  }
}
