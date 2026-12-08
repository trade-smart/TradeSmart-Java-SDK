package in.tradesmartonline.sdk.impl.transport;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;

/**
 * The seam between the sans-IO core and the HTTP client: {@link JdkTransport} in production, an
 * in-memory transport in the conformance tests. Not API.
 *
 * <p>Every implementation keeps these rules:
 *
 * <ul>
 *   <li>A request is sent at most once; nothing here retries (read retries are the caller's, §5.1).
 *       Redirects are never followed: a 3xx is returned like any other status (§3.1).
 *   <li>{@link SendOptions#onSent()} runs once, on the moment the request is handed to the HTTP
 *       client, and never when a failure proves nothing was handed over (a closed transport, a
 *       request that cannot be built, the pool-wait timeout, an interrupt before handing over).
 *   <li>A closed transport refuses with {@code ConfigurationException("client is closed; create a
 *       new client")}; nothing is sent.
 *   <li>A blocking call whose thread is interrupted restores the interrupt flag and throws {@link
 *       java.util.concurrent.CancellationException}; whether anything was sent is told by {@code
 *       onSent}.
 *   <li>A failure while sending is a {@link TransportFailure} (its kind per {@link FailureKinds}).
 *       An {@link Error} passes through unchanged.
 * </ul>
 */
public interface Transport extends AutoCloseable {

  /**
   * How to send one request.
   *
   * @param stateChanging whether the call is state-changing (§5.2): its pool wait is the connect
   *     timeout instead of the read timeout (§3.3)
   * @param onSent run once when the request is handed to the HTTP client; must not throw
   * @param idleBodyTimeout whether the read timeout is the longest wait for the next part of the
   *     body (the script-master download, as Python and JavaScript read it) instead of a deadline
   *     for the whole response (every REST call); the wait for the response headers is the same
   * @param totalTimeout the longest the whole exchange may take, counted from the hand-over, on top
   *     of the other timeouts (the script-master download), or {@code null} for none; when it ends
   *     the call, the call fails as a {@code read_timeout} and its exchange is cancelled
   */
  record SendOptions(
      boolean stateChanging,
      Runnable onSent,
      boolean idleBodyTimeout,
      @Nullable Duration totalTimeout) {

    /**
     * Options without a total deadline.
     *
     * @param stateChanging whether the call is state-changing
     * @param onSent run once when the request is handed to the HTTP client
     * @param idleBodyTimeout whether the read timeout is the longest wait for the next body part
     */
    public SendOptions(boolean stateChanging, Runnable onSent, boolean idleBodyTimeout) {
      this(stateChanging, onSent, idleBodyTimeout, null);
    }

    /**
     * Options with the whole-response deadline (every REST call).
     *
     * @param stateChanging whether the call is state-changing
     * @param onSent run once when the request is handed to the HTTP client
     */
    public SendOptions(boolean stateChanging, Runnable onSent) {
      this(stateChanging, onSent, false);
    }
  }

  /**
   * Sends {@code request} once and waits for the response.
   *
   * @param request the built request
   * @param options how to send it
   * @return the response, whatever its status
   * @throws TransportFailure when sending failed
   */
  RawResponse send(PreparedRequest request, SendOptions options) throws TransportFailure;

  /**
   * Sends {@code request} once without blocking. The future fails with the same exceptions {@link
   * #send} throws (a {@link TransportFailure} as its direct cause). Cancelling it stops a call that
   * is still waiting for a permit (nothing is sent) and cancels the exchange of one that was handed
   * over. Whether anything may have been sent is decided by {@code onSent} alone, never by when the
   * cancel was made: there is a check-then-act window in which a cancel that races the hand-over
   * lands just after {@code onSent} ran, and the request may then have been sent.
   *
   * @param request the built request
   * @param options how to send it
   * @return the response, whatever its status
   */
  CompletableFuture<RawResponse> sendAsync(PreparedRequest request, SendOptions options);

  /**
   * Whether new calls are refused as closed (sdk-behaviour.md §2.2): this transport was closed, or
   * the caller closed its own injected HTTP client. The client core refuses a call before anything
   * is sent when this is true.
   *
   * @return true once closed
   */
  boolean isClosed();

  /** Releases the transport's resources; idempotent. Never throws. */
  @Override
  void close();
}
