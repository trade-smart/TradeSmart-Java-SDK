package in.tradesmartonline.sdk.impl.transport;

import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.NetworkException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.RequestTimeoutException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.call.SuccessWords;
import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.ProtocolException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.CharacterCodingException;
import java.security.cert.CertificateException;
import java.util.Locale;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLHandshakeException;
import org.jspecify.annotations.Nullable;

/*
 * JDK exception and phase -> failure kind (sdk-behaviour.md §5.1, §5.2; vector
 * transport_failures.json, whose failure words are the kind names in lower case).
 *
 * The exception is the one HttpClient.sendAsync completes with (CompletionException and
 * ExecutionException are looked through), or the SDK's own wait. "top": only the outermost
 * exception counts, because only the type the JDK itself raises proves the phase; "chain": the
 * exception or any of its causes. Rows are tried in this order; the first match wins. "Sent?" is
 * whether the request may have reached the server once it was handed to the JDK client.
 *
 *  # | Exception                                                  | Where | Phase  | Kind                  | Sent?
 * ---+------------------------------------------------------------+-------+--------+-----------------------+------
 *  1 | TimeoutException (the SDK's own wait for a permit)         | top   | POOL   | pool_timeout          | no
 *  2 | TimeoutException (the SDK's own response deadline)         | top   | other  | read_timeout          | maybe
 *  3 | TradeSmartException (raised by the caller's own client)    | top   | any    | hook_sdk_error        | maybe
 *  4 | HttpConnectTimeoutException                                | top   | any    | connect_timeout       | no
 *  5 | ConnectException (refused; also the JDK's DNS failure),    | top   | any    | connect_error         | no
 *    | UnknownHostException, NoRouteToHostException              |       |        |                       |
 *  6 | SSLHandshakeException caused by a CertificateException     | top + | any    | connect_error         | no
 *    | (certificate verification: the initial handshake only)    | chain |        |                       |
 *  7 | HttpTimeoutException (the request timeout: after connect)  | top   | any    | read_timeout          | maybe
 *  8 | any other non-IOException (the caller's own client, e.g. a | top   | any    | hook_exception        | maybe
 *    | RuntimeException from its sendAsync)                       |       |        |                       |
 *  9 | ProtocolException (malformed status line, chunk, header)   | chain | any    | remote_protocol_error | maybe
 * 10 | CharacterCodingException                                   | chain | any    | decoding_error        | maybe
 * 11 | EOFException; SocketException other than row 5's; an       | chain | any    | connection_reset      | maybe
 *    | IOException whose message says "connection reset"          |       |        |                       |
 * 12 | any other IOException (other SSLException and other        | top   | any    | transport_error       | maybe
 *    | SSLHandshakeException, a ConnectException only as a cause) |       |        |                       |
 *  - | InterruptedException                                       |       | any    | (none) the transport restores the interrupt flag and
 *    |                                                            |       |        | throws CancellationException
 *  - | Error                                                      |       | any    | (none) passes through unchanged (§5.2 last row)
 *  - | (no JDK exception: the request timeout covers sending)     |       |        | write_timeout (kept for the vector)
 *  - | a URL, header name or value the SDK or HttpRequest.Builder |       | before | build_error           | no
 *    | refuses (JdkTransport, before the permit)                  |       |        |                       |
 *
 * Why rows 4 to 6 prove nothing was sent: the JDK client writes no request byte before the TCP
 * connect, a proxy tunnel and the TLS handshake have finished (HTTP/1.1, no 0-RTT), and it raises
 * these types only from those steps (HttpConnectTimeoutException only when the connection was not
 * established; a server certificate is only verified in the handshake). Its hidden connect retry
 * (the JDK client's own) happens before any byte too. Everything else, including an SSLHandshakeException
 * without a certificate cause (a post-handshake message or renegotiation can raise it after the
 * request), cannot be told apart from a failure after sending, so it gets the safer outcome:
 * OrderStatusUnknownException for a state-changing call. CONNECT and SENT classify identically:
 * JdkTransport reports SENT for everything after handing over, because the JDK client does not
 * report its progress; the exception type alone decides.
 *
 * Residual risk of row 6: a TLS 1.2 server that renegotiates after it has received the request
 * (servers have done so to ask for a client certificate for one path) and then presents a
 * certificate that fails verification would be reported as connect_error although the request was
 * sent. It needs a server that renegotiates mid-request with a different, invalid certificate (the
 * JDK also refuses a changed server certificate during renegotiation by default); TLS 1.3 has no
 * renegotiation, and certificates are only verified in its initial handshake.
 *
 * Rows 4 and 5 assume the JDK did not resend the request on a new connection; with the JVM property
 * jdk.httpclient.enableAllMethodRetry on it may, so JdkTransport refuses state-changing calls then,
 * and reports any "nothing sent" kind as transport_error once the JDK has taken the request body.
 */

/**
 * The transport's failure kinds: which JDK exception means what, and the SDK exception each kind
 * becomes (sdk-behaviour.md §5.1, §5.2; {@code transport_failures.json}). Not API. The table is in
 * the comment at the top of this file.
 */
public final class FailureKinds {

  /** Where the transport was when the failure was seen. */
  public enum Phase {
    /** Waiting for a connection permit: nothing was handed to the HTTP client. */
    POOL,
    /** Handed over and known to be connecting (classified like {@link #SENT}). */
    CONNECT,
    /** Handed to the HTTP client: the exception type decides whether anything was sent. */
    SENT
  }

  /**
   * What went wrong. The names in lower case are the failure words of {@code
   * transport_failures.json}, plus {@code build_error} (§5.2 "build before send") and {@code
   * transport_error} (any other HTTP-library transport error).
   */
  public enum Kind {
    /** The request could not be built (a header that cannot be sent). Nothing was sent. */
    BUILD_ERROR(true),
    /** No connection permit within the pool-wait timeout (§3.3). Nothing was sent. */
    POOL_TIMEOUT(true),
    /** The connection was refused or the name did not resolve. Nothing was sent. */
    CONNECT_ERROR(true),
    /** The connection was not established in time. Nothing was sent. */
    CONNECT_TIMEOUT(true),
    /** No (complete) response in time. */
    READ_TIMEOUT(false),
    /** Sending timed out (no separate JDK exception; kept for the vector). */
    WRITE_TIMEOUT(false),
    /** The connection broke after the request was handed over. */
    CONNECTION_RESET(false),
    /** The response broke the HTTP protocol. */
    REMOTE_PROTOCOL_ERROR(false),
    /** The response body could not be decoded. */
    DECODING_ERROR(false),
    /** Any other HTTP-library transport error. */
    TRANSPORT_ERROR(false),
    /** A non-SDK exception from the caller's own HTTP client: deterministic, never retried. */
    HOOK_EXCEPTION(false),
    /** An SDK exception from the caller's own HTTP client: deterministic, never retried. */
    HOOK_SDK_ERROR(false);

    private final boolean provesNotSent;

    Kind(boolean provesNotSent) {
      this.provesNotSent = provesNotSent;
    }

    /**
     * Whether this kind proves that nothing reached the server (definitive for an order, §5.2).
     *
     * @return {@code true} for the build, pool and connect kinds
     */
    public boolean provesNotSent() {
      return provesNotSent;
    }

    /**
     * Whether the failure came from the caller's own HTTP client: deterministic, so a read is not
     * retried (§5.1).
     *
     * @return {@code true} for the two hook kinds
     */
    public boolean isHook() {
      return this == HOOK_EXCEPTION || this == HOOK_SDK_ERROR;
    }
  }

  /**
   * How many causes a chain search follows (a cause chain may loop through overridden getCause).
   */
  private static final int MAX_CAUSES = 32;

  private FailureKinds() {}

  /**
   * Classifies a failure by the table at the top of this file. {@link InterruptedException} and
   * {@link Error} are handled by the transport before this is called.
   *
   * @param failure what was raised (completion wrappers are looked through)
   * @param phase where the transport was
   * @return the kind
   */
  public static Kind classify(Throwable failure, Phase phase) {
    Throwable t = unwrap(failure);
    if (t instanceof TimeoutException) {
      return phase == Phase.POOL ? Kind.POOL_TIMEOUT : Kind.READ_TIMEOUT; // rows 1, 2
    }
    if (t instanceof TradeSmartException) {
      return Kind.HOOK_SDK_ERROR; // row 3
    }
    if (t instanceof HttpConnectTimeoutException) {
      return Kind.CONNECT_TIMEOUT; // row 4
    }
    if (t instanceof ConnectException
        || t instanceof UnknownHostException
        || t instanceof NoRouteToHostException) {
      return Kind.CONNECT_ERROR; // row 5
    }
    if (t instanceof SSLHandshakeException && causedBy(t, CertificateException.class)) {
      return Kind.CONNECT_ERROR; // row 6
    }
    if (t instanceof HttpTimeoutException) {
      return Kind.READ_TIMEOUT; // row 7
    }
    if (!(t instanceof IOException)) {
      return Kind.HOOK_EXCEPTION; // row 8
    }
    @Nullable Throwable c = t;
    for (int i = 0; c != null && i < MAX_CAUSES; i++, c = c.getCause()) {
      if (c instanceof ProtocolException) {
        return Kind.REMOTE_PROTOCOL_ERROR; // row 9
      }
      if (c instanceof CharacterCodingException) {
        return Kind.DECODING_ERROR; // row 10
      }
      if (isReset(c)) {
        return Kind.CONNECTION_RESET; // row 11
      }
    }
    return Kind.TRANSPORT_ERROR; // row 12
  }

  /**
   * The SDK exception for a failure of {@code kind} (sdk-behaviour.md §5.1, §5.2; {@code
   * transport_failures.json}). Messages name the endpoint and the underlying type only, and nothing
   * is chained (§4.1, §13). An SDK exception raised by the caller's own client is passed through on
   * a read by {@link TransportFailure#toException}, not here.
   *
   * @param kind what went wrong
   * @param stateChanging whether the call is state-changing
   * @param endpoint the endpoint name, such as {@code PlaceOrder}
   * @param typeName the underlying exception's type name (for {@code BUILD_ERROR}: the reason)
   * @return the exception
   */
  public static TradeSmartException toException(
      Kind kind, boolean stateChanging, String endpoint, String typeName) {
    String hint = SuccessWords.checkHint(endpoint);
    return switch (kind) {
      case BUILD_ERROR ->
          new ConfigurationException(
              endpoint
                  + ": the request could not be built ("
                  + typeName
                  + "); check the access token, user_agent and the http_client's headers;"
                  + " nothing was sent");
      case POOL_TIMEOUT ->
          new RequestTimeoutException(
              endpoint + ": timed out waiting for a free connection; nothing was sent");
      case CONNECT_TIMEOUT -> new RequestTimeoutException(endpoint + ": connect timed out");
      case CONNECT_ERROR ->
          new NetworkException(endpoint + ": could not connect (" + typeName + ")");
      case HOOK_EXCEPTION, HOOK_SDK_ERROR ->
          stateChanging
              ? new OrderStatusUnknownException(
                  endpoint, typeName + " during the request; check " + hint + " before retrying")
              : new NetworkException(endpoint + ": unexpected error (" + typeName + ")");
      case READ_TIMEOUT, WRITE_TIMEOUT ->
          stateChanging
              ? unknownAfterSend(endpoint, typeName, hint)
              : new RequestTimeoutException(endpoint + ": request timed out");
      case CONNECTION_RESET, REMOTE_PROTOCOL_ERROR, DECODING_ERROR, TRANSPORT_ERROR ->
          stateChanging
              ? unknownAfterSend(endpoint, typeName, hint)
              : new NetworkException(endpoint + ": network error (" + typeName + ")");
    };
  }

  /**
   * The simple type name of {@code t} for messages (an anonymous class gives its parent's name).
   *
   * @param t the exception
   * @return a class name; never the exception's message
   */
  public static String typeName(Throwable t) {
    for (Class<?> c = t.getClass(); c != null; c = c.getSuperclass()) {
      String name = c.getSimpleName();
      if (!name.isEmpty()) {
        return name;
      }
    }
    return "Throwable";
  }

  /**
   * {@code failure} without its {@link CompletionException} / {@link ExecutionException} wrappers.
   */
  static Throwable unwrap(Throwable failure) {
    Throwable t = failure;
    for (int i = 0; i < MAX_CAUSES; i++) {
      Throwable cause = t.getCause();
      if (!(t instanceof CompletionException || t instanceof ExecutionException) || cause == null) {
        break;
      }
      t = cause;
    }
    return t;
  }

  private static OrderStatusUnknownException unknownAfterSend(
      String endpoint, String typeName, String hint) {
    return new OrderStatusUnknownException(
        endpoint,
        typeName + " after the request may have been sent; check " + hint + " before retrying");
  }

  /** Whether {@code t} or one of its causes (at most {@link #MAX_CAUSES}) is a {@code type}. */
  static boolean causedBy(Throwable t, Class<? extends Throwable> type) {
    return cause(t, type) != null;
  }

  /** {@code t} or its first cause (at most {@link #MAX_CAUSES}) that is a {@code type}, or null. */
  static <T extends Throwable> @Nullable T cause(Throwable t, Class<T> type) {
    @Nullable Throwable c = t;
    for (int i = 0; c != null && i < MAX_CAUSES; i++, c = c.getCause()) {
      if (type.isInstance(c)) {
        return type.cast(c);
      }
    }
    return null;
  }

  /**
   * The exception for a body longer than {@code max_response_bytes}: the setting and its value,
   * never the body. A write is unknown (it may have been executed); a read is a network error that
   * is not retried.
   */
  static TradeSmartException tooLarge(boolean stateChanging, String endpoint, long limit) {
    String what = "the response body exceeded max_response_bytes (" + limit + " bytes)";
    return stateChanging
        ? new OrderStatusUnknownException(
            endpoint,
            what
                + " after the request may have been sent; check "
                + SuccessWords.checkHint(endpoint)
                + " before retrying")
        : new NetworkException(endpoint + ": " + what + "; not retried");
  }

  private static boolean isReset(Throwable c) {
    if (c instanceof EOFException) {
      return true;
    }
    if (c instanceof SocketException) {
      return !(c instanceof ConnectException || c instanceof NoRouteToHostException);
    }
    String message = c.getMessage();
    return c instanceof IOException
        && message != null
        && message.toLowerCase(Locale.ROOT).contains("connection reset");
  }
}
