package in.tradesmartonline.sdk.impl.transport;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.errors.NetworkException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.impl.transport.FailureKinds.Kind;
import in.tradesmartonline.sdk.impl.transport.FailureKinds.Phase;
import java.io.IOException;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;

/**
 * Which transport failures a read may retry (sdk-behaviour.md §5.1): an oversized body is
 * deterministic wherever it sits in the cause chain (a JDK may wrap the body subscriber's error in
 * an {@link IOException}), and an ordinary transport error stays retryable.
 */
class TransportFailureRetryTest {

  @Test
  void anOversizedBodyIsNotRetryable() {
    TransportFailure f = TransportFailure.of(new ResponseTooLargeException(1024), Phase.SENT);
    assertThat(f.kind()).isEqualTo(Kind.TRANSPORT_ERROR);
    assertThat(f.retryable()).isFalse();
  }

  @Test
  void aWrappedOversizedBodyIsNotRetryable() {
    IOException wrapped = new IOException("body failed", new ResponseTooLargeException(1024));
    TransportFailure f =
        TransportFailure.of(new CompletionException(new IOException(wrapped)), Phase.SENT);
    assertThat(f.kind()).isEqualTo(Kind.TRANSPORT_ERROR);
    assertThat(f.sent()).isTrue();
    assertThat(f.retryable()).isFalse();
  }

  @Test
  void anOversizedBodyNamesTheSettingForReadsAndWrites() {
    IOException wrapped = new IOException("body failed", new ResponseTooLargeException(1024));
    TransportFailure f = TransportFailure.of(new CompletionException(wrapped), Phase.SENT);
    assertThat(f.toException(false, "Quote"))
        .isInstanceOf(NetworkException.class)
        .hasMessage(
            "Quote: the response body exceeded max_response_bytes (1024 bytes); not retried");
    assertThat(f.toException(true, "PlaceOrder"))
        .isInstanceOf(OrderStatusUnknownException.class)
        .hasMessageContaining("the response body exceeded max_response_bytes (1024 bytes)")
        .hasMessageContaining("before retrying");
  }

  @Test
  void anOtherTransportErrorStaysRetryable() {
    TransportFailure f = TransportFailure.of(new IOException("broken"), Phase.SENT);
    assertThat(f.kind()).isEqualTo(Kind.TRANSPORT_ERROR);
    assertThat(f.retryable()).isTrue();
  }
}
