package in.tradesmartonline.sdk.testing;

import java.time.Duration;
import java.util.Objects;

/**
 * The REST failure drills (sdk-behaviour.md §16): arm one with {@code broker.failNext("PlaceOrder",
 * Drills.reject("RMS:Margin Exceeds"))}. Each fires once, on the next call of that endpoint; drills
 * armed for one endpoint fire in the order they were armed.
 *
 * @since 2.1.0
 */
public final class Drills {

  private Drills() {}

  /**
   * The server answers {@code Not_Ok} with {@code message} as {@code emsg}; nothing takes effect.
   *
   * @param message the {@code emsg}
   * @return the drill
   */
  public static Drill reject(String message) {
    return new Drill(Drill.Kind.REJECT, Objects.requireNonNull(message, "message"), 0, null, false);
  }

  /**
   * The call takes effect (an order IS placed) but the client gets a read timeout: an order call
   * throws {@code OrderStatusUnknownException}.
   *
   * @return the drill
   */
  public static Drill timeoutAfterSend() {
    return new Drill(Drill.Kind.TIMEOUT_AFTER_SEND, "", 0, null, false);
  }

  /**
   * The connection fails before anything is sent: nothing takes effect and nothing is recorded
   * ({@code NetworkException}).
   *
   * @return the drill
   */
  public static Drill connectError() {
    return new Drill(Drill.Kind.CONNECT_ERROR, "", 0, null, false);
  }

  /**
   * HTTP 429 with a JSON {@code Not_Ok} body (assumed shape) and no {@code Retry-After}.
   *
   * @return the drill
   */
  public static Drill rateLimit() {
    return new Drill(Drill.Kind.RATE_LIMIT, "", 0, null, false);
  }

  /**
   * HTTP 429 with a JSON {@code Not_Ok} body (assumed shape) and a {@code Retry-After} header of
   * {@code retryAfter} in whole seconds (rounded up).
   *
   * @param retryAfter the wait the server asks for (not negative)
   * @return the drill
   */
  public static Drill rateLimit(Duration retryAfter) {
    if (Objects.requireNonNull(retryAfter, "retryAfter").isNegative()) {
      throw new IllegalArgumentException("retryAfter must not be negative");
    }
    return new Drill(Drill.Kind.RATE_LIMIT, "", 0, retryAfter, false);
  }

  /**
   * HTTP 503 with an HTML gateway page, as a real gateway 5xx normally is: on an order the outcome
   * is unknown ({@code OrderStatusUnknownException}), on a read a {@code ServerException}.
   *
   * @return the drill
   */
  public static Drill serverError() {
    return serverError(503, false);
  }

  /**
   * An HTTP server error with this status. With {@code json} false the body is an HTML gateway page
   * (an order's outcome is unknown); with {@code json} true it is a JSON {@code Not_Ok} body
   * (assumed shape: an order gets {@code OrderRejectedException}).
   *
   * @param status the HTTP status, 500 to 599
   * @param json whether the body is a JSON {@code Not_Ok} body
   * @return the drill
   */
  public static Drill serverError(int status, boolean json) {
    if (status < 500 || status > 599) {
      throw new IllegalArgumentException("a server error status is 500 to 599, not " + status);
    }
    return new Drill(Drill.Kind.SERVER_ERROR, "", status, null, json);
  }

  /**
   * A reply body that is not JSON (HTTP 200).
   *
   * @return the drill
   */
  public static Drill badBody() {
    return new Drill(Drill.Kind.BAD_BODY, "", 0, null, false);
  }

  /**
   * {@code Not_Ok} "Session Expired : Invalid Session Key" with HTTP 401: the login is no longer
   * valid ({@code AuthenticationException}).
   *
   * @return the drill
   */
  public static Drill sessionExpired() {
    return new Drill(Drill.Kind.SESSION_EXPIRED, "", 0, null, false);
  }
}
