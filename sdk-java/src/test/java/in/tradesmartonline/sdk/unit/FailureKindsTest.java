package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.conformance.VectorFiles;
import in.tradesmartonline.sdk.conformance.VectorFiles.VectorCase;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.NetworkException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.RequestTimeoutException;
import in.tradesmartonline.sdk.errors.ServerException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.transport.FailureKinds;
import in.tradesmartonline.sdk.impl.transport.FailureKinds.Kind;
import in.tradesmartonline.sdk.impl.transport.FailureKinds.Phase;
import in.tradesmartonline.sdk.impl.transport.TransportFailure;
import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.ProtocolException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.MalformedInputException;
import java.security.cert.CertificateException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.Test;

/**
 * The JDK exception → failure kind table of {@link FailureKinds}, every row checked against {@code
 * transport_failures.json}: the kind each JDK failure maps to gives the error the vector expects
 * for every call kind (an order, a GTT write, a state-changing {@code request()}, a read).
 */
class FailureKindsTest {

  /** A JDK (or caller) failure and the phase the transport saw it in. */
  private record Row(String label, Supplier<Throwable> failure, Phase phase, Kind kind) {}

  /** The vector's failure word → the table rows that produce it. */
  private static final Map<String, List<Row>> ROWS = rows();

  private static Map<String, List<Row>> rows() {
    Map<String, List<Row>> rows = new LinkedHashMap<>();
    add(rows, "connect_error", "ConnectException", ConnectException::new, Kind.CONNECT_ERROR);
    add(
        rows,
        "connect_error",
        "ConnectException caused by UnresolvedAddressException (DNS)",
        () -> withCause(new ConnectException(), new UnresolvedAddressException()),
        Kind.CONNECT_ERROR);
    add(
        rows,
        "connect_error",
        "UnknownHostException (DNS)",
        () -> new UnknownHostException("host"),
        Kind.CONNECT_ERROR);
    add(
        rows,
        "connect_error",
        "NoRouteToHostException",
        () -> new NoRouteToHostException("no route"),
        Kind.CONNECT_ERROR);
    add(
        rows,
        "connect_error",
        "SSLHandshakeException from certificate verification",
        () ->
            withCause(
                new SSLHandshakeException("PKIX path building failed"),
                new CertificateException("bad certificate")),
        Kind.CONNECT_ERROR);
    add(
        rows,
        "connect_timeout",
        "HttpConnectTimeoutException",
        () -> new HttpConnectTimeoutException("HTTP connect timed out"),
        Kind.CONNECT_TIMEOUT);
    rows.computeIfAbsent("pool_timeout", k -> new ArrayList<>())
        .add(
            new Row(
                "TimeoutException waiting for a permit",
                TimeoutException::new,
                Phase.POOL,
                Kind.POOL_TIMEOUT));
    add(
        rows,
        "read_timeout",
        "HttpTimeoutException",
        () -> new HttpTimeoutException("request timed out"),
        Kind.READ_TIMEOUT);
    add(
        rows,
        "read_timeout",
        "TimeoutException of the SDK's own response deadline",
        TimeoutException::new,
        Kind.READ_TIMEOUT);
    add(
        rows,
        "connection_reset",
        "IOException \"connection reset\"",
        () -> new IOException("Connection reset by peer"),
        Kind.CONNECTION_RESET);
    add(
        rows,
        "connection_reset",
        "SocketException",
        () -> new SocketException("Connection reset"),
        Kind.CONNECTION_RESET);
    add(
        rows,
        "connection_reset",
        "IOException wrapping SocketException",
        () -> new IOException("closed", new SocketException("Broken pipe")),
        Kind.CONNECTION_RESET);
    add(
        rows,
        "connection_reset",
        "EOFException",
        () -> new EOFException("EOF reached while reading"),
        Kind.CONNECTION_RESET);
    add(
        rows,
        "connection_reset",
        "IOException wrapping EOFException",
        () -> new IOException("HTTP/1.1 header parser received no bytes", new EOFException()),
        Kind.CONNECTION_RESET);
    add(
        rows,
        "remote_protocol_error",
        "ProtocolException",
        () -> new ProtocolException("Invalid status line"),
        Kind.REMOTE_PROTOCOL_ERROR);
    add(
        rows,
        "remote_protocol_error",
        "IOException wrapping ProtocolException",
        () -> new IOException("bad chunk", new ProtocolException("Invalid chunk header")),
        Kind.REMOTE_PROTOCOL_ERROR);
    add(
        rows,
        "decoding_error",
        "CharacterCodingException",
        () -> new MalformedInputException(1),
        Kind.DECODING_ERROR);
    add(
        rows,
        "hook_exception",
        "RuntimeException from the caller's own client",
        () -> new IllegalStateException("from the caller's client"),
        Kind.HOOK_EXCEPTION);
    add(
        rows,
        "hook_exception",
        "checked non-IO exception from the caller's own client",
        () -> new Exception("from the caller's client"),
        Kind.HOOK_EXCEPTION);
    add(
        rows,
        "hook_sdk_error",
        "SDK exception from the caller's own client",
        FailureKindsTest::serverError,
        Kind.HOOK_SDK_ERROR);
    return rows;
  }

  private static void add(
      Map<String, List<Row>> rows,
      String vectorKind,
      String label,
      Supplier<Throwable> failure,
      Kind kind) {
    // CONNECT and SENT (after the request was handed to the JDK client) classify identically.
    List<Row> list = rows.computeIfAbsent(vectorKind, k -> new ArrayList<>());
    list.add(new Row(label + " (connect)", failure, Phase.CONNECT, kind));
    list.add(new Row(label + " (sent)", failure, Phase.SENT, kind));
  }

  private static Throwable withCause(Throwable t, Throwable cause) {
    t.initCause(cause);
    return t;
  }

  private static ServerException serverError() {
    return new ServerException("Limits failed: HTTP 503", "Limits", 503, null, null, null);
  }

  /** The vector's {@code input.call} → (endpoint, state-changing). */
  private static final Map<String, Map.Entry<String, Boolean>> CALLS =
      Map.of(
          "place_order", Map.entry("PlaceOrder", true),
          "cancel_order", Map.entry("CancelOrder", true),
          "place_gtt", Map.entry("PlaceGTTOrder", true),
          "modify_gtt", Map.entry("ModifyGTTOrder", true),
          "cancel_gtt", Map.entry("CancelGTTOrder", true),
          "request_order_book_state_changing", Map.entry("OrderBook", true),
          "limits", Map.entry("Limits", false));

  private static final Map<String, Class<? extends TradeSmartException>> ERRORS =
      Map.of(
          "NetworkError", NetworkException.class,
          "RequestTimeoutError", RequestTimeoutException.class,
          "OrderStatusUnknownError", OrderStatusUnknownException.class,
          "ServerError", ServerException.class);

  /**
   * Failures the transport handles before classification: an interrupt becomes {@code
   * CancellationException} with the flag restored (tested in JdkTransportTest).
   */
  private static final Set<String> NOT_CLASSIFIED = Set.of("keyboard_interrupt");

  /**
   * {@code write_timeout}: the JDK has no separate write timeout (its request timeout covers it).
   */
  private static final Set<String> NO_JDK_EXCEPTION = Set.of("write_timeout");

  @Test
  void everyTableRowMapsToTheErrorTheVectorExpects() {
    int checked = 0;
    List<String> failures = new ArrayList<>();
    for (VectorCase c : VectorFiles.load("transport_failures.json").cases()) {
      Map<?, ?> input = (Map<?, ?>) c.input();
      Map<?, ?> expected = (Map<?, ?>) c.expected();
      String failure = (String) input.get("failure");
      if (NOT_CLASSIFIED.contains(failure)) {
        assertThat(expected.get("error")).isEqualTo("KeyboardInterrupt");
        continue;
      }
      Map.Entry<String, Boolean> call = CALLS.get((String) input.get("call"));
      assertThat(call).as("call of %s", c.name()).isNotNull();
      Class<? extends TradeSmartException> want = ERRORS.get((String) expected.get("error"));
      assertThat(want).as("error of %s", c.name()).isNotNull();
      if (NO_JDK_EXCEPTION.contains(failure)) {
        Kind kind = Kind.valueOf(failure.toUpperCase(java.util.Locale.ROOT));
        TradeSmartException got =
            FailureKinds.toException(kind, call.getValue(), call.getKey(), "HttpTimeoutException");
        if (!want.isInstance(got)) {
          failures.add(c.name() + ": " + got.getClass().getSimpleName());
        }
        checked++;
        continue;
      }
      List<Row> rows = ROWS.get(failure);
      assertThat(rows).as("table rows for %s", failure).isNotNull().isNotEmpty();
      for (Row row : rows) {
        Throwable thrown = row.failure().get();
        Kind kind = FailureKinds.classify(thrown, row.phase());
        if (kind != row.kind()) {
          failures.add(c.name() + " / " + row.label() + ": classified " + kind);
          continue;
        }
        assertThat(kind.name()).isEqualTo(failure.toUpperCase(java.util.Locale.ROOT));
        TransportFailure tf = TransportFailure.of(thrown, row.phase());
        TradeSmartException got = tf.toException(call.getValue(), call.getKey());
        if (!want.isInstance(got)) {
          failures.add(c.name() + " / " + row.label() + ": " + got.getClass().getName());
        }
        checked++;
      }
    }
    assertThat(failures).isEmpty();
    assertThat(checked).isGreaterThan(100);
  }

  @Test
  void ambiguousAndUnclassifiableFailuresOnAWriteAreTheSaferUnknownOutcome() {
    // Not provably before sending: an SSLException other than a certificate failure, a plain
    // IOException, a ConnectException only as a deeper cause, an unmapped throwable.
    List<Throwable> ambiguous =
        List.of(
            new SSLException("record overflow"),
            new SSLHandshakeException("Received fatal alert: handshake_failure"),
            new IOException("something else"),
            new IOException("wrapped", new ConnectException("refused")),
            new UnsupportedOperationException(),
            new Exception("checked"));
    for (Throwable t : ambiguous) {
      TransportFailure f = TransportFailure.of(t, Phase.SENT);
      assertThat(f.sent()).as("%s", t).isTrue();
      assertThat(f.toException(true, "PlaceOrder"))
          .as("%s", t)
          .isInstanceOf(OrderStatusUnknownException.class);
      assertThat(f.toException(true, "PlaceGTTOrder").getMessage()).contains("pending_gtts()");
    }
    assertThat(FailureKinds.classify(new SSLException("x"), Phase.SENT))
        .isEqualTo(Kind.TRANSPORT_ERROR);
    assertThat(FailureKinds.classify(new IOException("x"), Phase.SENT))
        .isEqualTo(Kind.TRANSPORT_ERROR);
  }

  @Test
  void completionWrappersAreLookedThrough() {
    assertThat(
            FailureKinds.classify(
                new CompletionException(new ConnectException("refused")), Phase.SENT))
        .isEqualTo(Kind.CONNECT_ERROR);
    assertThat(
            FailureKinds.classify(
                new ExecutionException(new HttpTimeoutException("request timed out")), Phase.SENT))
        .isEqualTo(Kind.READ_TIMEOUT);
  }

  @Test
  void onlyConnectKindsProveThatNothingWasSent() {
    Set<Kind> notSent =
        EnumSet.of(Kind.BUILD_ERROR, Kind.POOL_TIMEOUT, Kind.CONNECT_ERROR, Kind.CONNECT_TIMEOUT);
    for (Kind kind : Kind.values()) {
      assertThat(kind.provesNotSent()).as("%s", kind).isEqualTo(notSent.contains(kind));
      TransportFailure handedOver = new TransportFailure(kind, true, "X", null);
      assertThat(handedOver.sent()).as("%s", kind).isEqualTo(!notSent.contains(kind));
      assertThat(new TransportFailure(kind, false, "X", null).sent()).isFalse();
    }
    assertThat(TransportFailure.of(new ConnectException(), Phase.SENT).sent()).isFalse();
    assertThat(TransportFailure.of(new TimeoutException(), Phase.POOL).sent()).isFalse();
    assertThat(TransportFailure.of(new IOException("reset"), Phase.SENT).sent()).isTrue();
  }

  @Test
  void anSdkErrorFromTheCallersClientPassesThroughOnAReadOnly() {
    ServerException original = serverError();
    TransportFailure f = TransportFailure.of(original, Phase.SENT);
    assertThat(f.kind()).isEqualTo(Kind.HOOK_SDK_ERROR);
    assertThat(f.toException(false, "Limits")).isSameAs(original);
    TradeSmartException write = f.toException(true, "PlaceOrder");
    assertThat(write).isInstanceOf(OrderStatusUnknownException.class);
    assertThat(write.getMessage())
        .isEqualTo(
            "PlaceOrder: order status unknown: ServerException during the request;"
                + " check orders() before retrying");
  }

  @Test
  void messagesNameTheEndpointAndTypeOnlyAndNothingIsChained() {
    String secret = "Bearer secret-token-value https://example.invalid/?code=abc";
    Throwable[] failures = {
      new ConnectException(secret),
      new HttpConnectTimeoutException(secret),
      new HttpTimeoutException(secret),
      new IOException(secret),
      new ProtocolException(secret),
      new IllegalStateException(secret),
    };
    for (Throwable t : failures) {
      for (boolean stateChanging : new boolean[] {true, false}) {
        TradeSmartException e =
            TransportFailure.of(t, Phase.SENT).toException(stateChanging, "PlaceOrder");
        assertThat(e.getMessage()).doesNotContain("secret").doesNotContain("example.invalid");
        assertThat(e.getMessage()).startsWith("PlaceOrder: ");
        assertThat(e.getCause()).isNull();
      }
    }
    TransportFailure f = TransportFailure.of(new IOException(secret), Phase.SENT);
    assertThat(f.getMessage()).doesNotContain("secret");
    assertThat(f.getCause()).isNull();
  }

  @Test
  void exactMessagesFollowThePythonReference() {
    assertThat(
            FailureKinds.toException(Kind.CONNECT_ERROR, true, "PlaceOrder", "ConnectException")
                .getMessage())
        .isEqualTo("PlaceOrder: could not connect (ConnectException)");
    assertThat(FailureKinds.toException(Kind.CONNECT_TIMEOUT, true, "PlaceOrder", "X").getMessage())
        .isEqualTo("PlaceOrder: connect timed out");
    assertThat(FailureKinds.toException(Kind.POOL_TIMEOUT, true, "PlaceOrder", "X").getMessage())
        .isEqualTo("PlaceOrder: timed out waiting for a free connection; nothing was sent");
    assertThat(
            FailureKinds.toException(
                    Kind.READ_TIMEOUT, true, "CancelGTTOrder", "HttpTimeoutException")
                .getMessage())
        .isEqualTo(
            "CancelGTTOrder: order status unknown: HttpTimeoutException after the request may"
                + " have been sent; check pending_gtts() before retrying");
    assertThat(FailureKinds.toException(Kind.READ_TIMEOUT, false, "Limits", "X").getMessage())
        .isEqualTo("Limits: request timed out");
    assertThat(
            FailureKinds.toException(Kind.CONNECTION_RESET, false, "Limits", "SocketException")
                .getMessage())
        .isEqualTo("Limits: network error (SocketException)");
    assertThat(
            FailureKinds.toException(Kind.HOOK_EXCEPTION, false, "Limits", "IllegalStateException")
                .getMessage())
        .isEqualTo("Limits: unexpected error (IllegalStateException)");
    TradeSmartException build =
        FailureKinds.toException(
            Kind.BUILD_ERROR, true, "PlaceOrder", "a header value is not printable ASCII");
    assertThat(build).isInstanceOf(ConfigurationException.class);
    assertThat(build.getMessage())
        .isEqualTo(
            "PlaceOrder: the request could not be built (a header value is not printable"
                + " ASCII); check the access token, user_agent and the http_client's headers;"
                + " nothing was sent");
  }

  @Test
  void typeNamesAreSimpleNamesAndAnonymousClassesUseTheirParent() {
    assertThat(FailureKinds.typeName(new ConnectException())).isEqualTo("ConnectException");
    assertThat(FailureKinds.typeName(new IllegalStateException() {}))
        .isEqualTo("IllegalStateException");
  }
}
