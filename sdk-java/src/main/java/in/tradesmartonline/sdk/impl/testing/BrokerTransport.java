package in.tradesmartonline.sdk.impl.testing;

import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.transport.FailureKinds.Phase;
import in.tradesmartonline.sdk.impl.transport.JdkTransport;
import in.tradesmartonline.sdk.impl.transport.PreparedRequest;
import in.tradesmartonline.sdk.impl.transport.RawResponse;
import in.tradesmartonline.sdk.impl.transport.Transport;
import in.tradesmartonline.sdk.impl.transport.TransportFailure;
import in.tradesmartonline.sdk.testing.Drill;
import java.net.ConnectException;
import java.net.http.HttpTimeoutException;
import java.util.concurrent.CompletableFuture;

/**
 * The offline broker's {@link Transport}: every request is answered in memory by {@link
 * RestRoutes}; no socket, DNS or TLS. One per client (closing the client closes it); every client
 * of a broker shares its {@link BrokerState}. It keeps the transport rules: a closed transport
 * refuses before anything is sent, {@code onSent} runs once when the request is "handed over", and
 * a drill's failure is the {@link TransportFailure} the JDK client's exception would give. The
 * async path answers on the caller's thread. Not API.
 */
public final class BrokerTransport implements Transport {

  private final RestRoutes routes;

  /** The broker that built the client: a client keeps it alive (sdk-behaviour.md §16). */
  @SuppressWarnings("unused") // held, never read
  private final Object owner;

  private volatile boolean closed;

  /**
   * A transport answering from {@code routes}.
   *
   * @param routes the broker's routes
   * @param owner the broker, kept alive while the client exists
   */
  public BrokerTransport(RestRoutes routes, Object owner) {
    this.routes = routes;
    this.owner = owner;
  }

  @Override
  public RawResponse send(PreparedRequest request, SendOptions options) throws TransportFailure {
    if (closed) {
      throw new ConfigurationException(JdkTransport.CLOSED_MESSAGE);
    }
    options.onSent().run();
    RestRoutes.Reply reply;
    try {
      reply = routes.handle(request.method(), request.uri(), request.body());
    } catch (RestRoutes.DrillFailure failure) {
      throw failure.kind() == Drill.Kind.CONNECT_ERROR
          ? TransportFailure.of(new ConnectException("Connection refused"), Phase.SENT)
          : TransportFailure.of(new HttpTimeoutException("request timed out"), Phase.SENT);
    }
    return RawResponse.of(reply.status(), reply.headers(), reply.body());
  }

  @Override
  public CompletableFuture<RawResponse> sendAsync(PreparedRequest request, SendOptions options) {
    try {
      return CompletableFuture.completedFuture(send(request, options));
    } catch (TransportFailure | RuntimeException e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  @Override
  public boolean isClosed() {
    return closed;
  }

  @Override
  public void close() {
    closed = true;
  }

  @Override
  public String toString() {
    return "BrokerTransport[" + (closed ? "closed" : "open") + "]";
  }
}
