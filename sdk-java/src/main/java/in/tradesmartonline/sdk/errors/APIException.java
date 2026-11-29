package in.tradesmartonline.sdk.errors;

import in.tradesmartonline.sdk.impl.log.Redactor;
import org.jspecify.annotations.Nullable;

/**
 * The API answered with an error: a {@code stat} other than the endpoint's success word, or an HTTP
 * error status. Definite: the request was not executed.
 *
 * <p>The message is {@code "<Endpoint> failed: <emsg>"}, {@code "<Endpoint> failed (no error
 * message from the server)"} or {@code "<Endpoint> failed: HTTP <status>"} (sdk-behaviour.md §4.2).
 *
 * @since 2.1.0
 */
public class APIException extends TradeSmartException {

  private static final long serialVersionUID = 1L;

  /** The endpoint name. */
  private final String endpoint;

  /** The HTTP status, or {@code null}. */
  private final @Nullable Integer httpStatus;

  /** The server's {@code emsg}, or {@code null}. */
  private final @Nullable String emsg;

  /** The server's {@code request_time}, or {@code null}. */
  private final @Nullable String requestTime;

  /** The redacted response body, or {@code null}. */
  // Serializable: unmodifiable LinkedHashMap/ArrayList copies of strings, BigDecimals, booleans.
  @SuppressWarnings("serial")
  private final @Nullable Object raw;

  /**
   * Creates the exception.
   *
   * @param message the message; it is redacted
   * @param endpoint the endpoint name, such as {@code UserDetails}
   * @param httpStatus the HTTP status, when a response was received
   * @param emsg the server's {@code emsg} as it is, or {@code null} when missing or not a string
   * @param requestTime the server's {@code request_time}, when present
   * @param raw the response body: the parsed JSON object or array, or the text when it is not JSON;
   *     it is redacted
   */
  public APIException(
      String message,
      String endpoint,
      @Nullable Integer httpStatus,
      @Nullable String emsg,
      @Nullable String requestTime,
      @Nullable Object raw) {
    super(message);
    this.endpoint = endpoint;
    this.httpStatus = httpStatus;
    this.emsg = emsg;
    this.requestTime = requestTime;
    this.raw = Redactor.redactValue(raw);
  }

  /**
   * The endpoint name.
   *
   * @return the endpoint name, such as {@code UserDetails}
   */
  public String endpoint() {
    return endpoint;
  }

  /**
   * The HTTP status.
   *
   * @return the HTTP status, or {@code null} when there was no response (the client rate limiter)
   */
  public @Nullable Integer httpStatus() {
    return httpStatus;
  }

  /**
   * The server's {@code emsg}.
   *
   * @return the server's {@code emsg} as it is (possibly blank), or {@code null}
   */
  public @Nullable String emsg() {
    return emsg;
  }

  /**
   * The server's {@code request_time}.
   *
   * @return the server's {@code request_time}, or {@code null}
   */
  public @Nullable String requestTime() {
    return requestTime;
  }

  /**
   * The response body, redacted.
   *
   * @return an unmodifiable {@code Map<String, Object>} for a JSON object (in wire order; a JSON
   *     number is an exact {@code java.math.BigDecimal} with its scale kept, a string a {@code
   *     String}, {@code true}/{@code false} a {@code Boolean}, {@code null} a {@code null}), an
   *     unmodifiable {@code List<Object>} for a JSON array, a {@code String} for a body that is not
   *     JSON (or a fixed text for one nested too deeply to show), or {@code null}
   */
  public @Nullable Object raw() {
    return raw;
  }
}
