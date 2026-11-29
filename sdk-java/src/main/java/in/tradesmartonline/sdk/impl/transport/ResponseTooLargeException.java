package in.tradesmartonline.sdk.impl.transport;

import java.io.IOException;

/**
 * A response body longer than {@code max_response_bytes} ({@link JdkTransport} abandons it while it
 * is read). Classified as {@code transport_error}, but deterministic: a read is not retried ({@link
 * TransportFailure#retryable()}). Not API.
 */
final class ResponseTooLargeException extends IOException {

  private static final long serialVersionUID = 1L;

  /** The {@code max_response_bytes} that was exceeded. */
  private final long limit;

  ResponseTooLargeException(long limit) {
    super("the response body is longer than max_response_bytes (" + limit + ")");
    this.limit = limit;
  }

  /** {@return the {@code max_response_bytes} that was exceeded} */
  long limit() {
    return limit;
  }
}
