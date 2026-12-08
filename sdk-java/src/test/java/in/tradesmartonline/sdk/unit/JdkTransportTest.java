package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.NetworkException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.RequestTimeoutException;
import in.tradesmartonline.sdk.impl.transport.FailureKinds.Kind;
import in.tradesmartonline.sdk.impl.transport.JdkTransport;
import in.tradesmartonline.sdk.impl.transport.PreparedRequest;
import in.tradesmartonline.sdk.impl.transport.RawResponse;
import in.tradesmartonline.sdk.impl.transport.Transport.SendOptions;
import in.tradesmartonline.sdk.impl.transport.TransportFailure;
import in.tradesmartonline.sdk.impl.wire.UserAgent;
import in.tradesmartonline.sdk.support.NetworkGuard;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;

/**
 * The JDK HTTP transport (sdk-behaviour.md §3.1, §3.3, §5.2) against a real loopback HTTP/1.1
 * server: redirects never followed, the injected client, connection permits (the pool-wait
 * timeout), the User-Agent, failure kinds and phases, timeouts, interruption, the async path,
 * threads, closing and the idle-close proof.
 */
class JdkTransportTest {

  private static final String TOKEN = "tradesmart-java/2.2.0";
  private static final byte[] BODY = "jData={\"uid\":\"TEST123\"}".getBytes(StandardCharsets.UTF_8);

  private static ClientConfig config(double connect, double read, int maxConnections) {
    return ClientConfig.builder()
        .connectTimeout(connect)
        .readTimeout(read)
        .maxConnections(maxConnections)
        .maxKeepaliveConnections(1)
        .build();
  }

  private static ClientConfig relaxed() {
    return config(2.0, 5.0, 10);
  }

  /**
   * The child JVMs' configuration ({@link RetryPropertyChild}): nothing there is about time, but
   * their requests are the first in a cold JVM (class loading, interpreted code), which a loaded
   * machine slows by seconds, so the read timeout is far above what a request there can take.
   */
  private static ClientConfig childConfig() {
    return config(10.0, 60.0, 10);
  }

  private static PreparedRequest post(URI uri) {
    return new PreparedRequest(uri, Map.of("Authorization", "Bearer test-token"), BODY);
  }

  private static SendOptions write() {
    return new SendOptions(true, () -> {});
  }

  private static SendOptions read() {
    return new SendOptions(false, () -> {});
  }

  private static TransportFailure failure(JdkTransport t, PreparedRequest r, SendOptions o) {
    try {
      RawResponse response = t.send(r, o);
      throw new AssertionError("expected a TransportFailure, got HTTP " + response.status());
    } catch (TransportFailure f) {
      return f;
    }
  }

  // ---------------------------------------------------------------- redirects, injected client

  @Test
  void a307ToAnotherHostIsReturnedAsItIsAndTheOtherHostIsNeverCalled() throws Exception {
    try (RawServer other = new RawServer(RawServer.ok("{\"stat\":\"Ok\"}"));
        RawServer server =
            new RawServer(
                (req, socket, out) -> {
                  RawServer.respond(
                      out,
                      307,
                      Map.of("Location", other.uri("/NorenWClientAPIv2/PlaceOrder").toString()),
                      "moved".getBytes(StandardCharsets.UTF_8));
                  return true;
                });
        JdkTransport transport = new JdkTransport(relaxed(), null)) {
      RawResponse response = transport.send(post(server.uri("/PlaceOrder")), write());
      assertThat(response.status()).isEqualTo(307);
      assertThat(response.bodyText()).isEqualTo("moved");
      assertThat(response.headers().get("location")).hasSize(1);
      assertThat(server.seen).hasSize(1);
      assertThat(other.seen).isEmpty();
      assertThat(other.connections.get()).isZero();
    }
  }

  @Test
  void anInjectedClientThatFollowsRedirectsIsRefused() {
    for (HttpClient.Redirect policy :
        List.of(HttpClient.Redirect.NORMAL, HttpClient.Redirect.ALWAYS)) {
      HttpClient client = HttpClient.newBuilder().followRedirects(policy).build();
      try {
        assertThatThrownBy(() -> new JdkTransport(relaxed(), client))
            .isInstanceOf(ConfigurationException.class)
            .hasMessage("http_client must not follow redirects");
      } finally {
        closeClient(client);
      }
    }
  }

  @Test
  void anInjectedClientIsUsedAsItIsAndNeverClosed() throws Exception {
    HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    try (RawServer server = new RawServer(RawServer.ok("{\"stat\":\"Ok\"}"))) {
      JdkTransport transport = new JdkTransport(relaxed(), client);
      assertThat(transport.send(post(server.uri("/Limits")), read()).status()).isEqualTo(200);
      assertThat(server.seen.get(0).header("user-agent")).isEqualTo(TOKEN);
      transport.close();
      assertThatThrownBy(() -> transport.send(post(server.uri("/Limits")), read()))
          .isInstanceOf(ConfigurationException.class)
          .hasMessage("client is closed; create a new client");
      // Still usable by its owner: the transport did not close it.
      HttpResponse<String> direct =
          client.send(
              HttpRequest.newBuilder(server.uri("/Direct")).build(),
              HttpResponse.BodyHandlers.ofString());
      assertThat(direct.statusCode()).isEqualTo(200);
      assertThat(server.seen).hasSize(2);
    } finally {
      closeClient(client);
    }
  }

  // ---------------------------------------------------------------- connection permits

  @Test
  void aStateChangingCallWaitsTheConnectTimeoutForAPermitAndSendsNothing() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    try (RawServer server = new RawServer(RawServer.holdUntil(release));
        JdkTransport transport = new JdkTransport(config(0.3, 10.0, 1), null)) {
      CompletableFuture<RawResponse> first =
          transport.sendAsync(post(server.uri("/OrderBook")), read());
      server.awaitRequests(1);
      AtomicInteger onSent = new AtomicInteger();
      long start = System.nanoTime();
      TransportFailure f =
          failure(
              transport,
              post(server.uri("/PlaceOrder")),
              new SendOptions(true, onSent::incrementAndGet));
      long elapsed = System.nanoTime() - start;
      assertThat(f.kind()).isEqualTo(Kind.POOL_TIMEOUT);
      assertThat(f.sent()).isFalse();
      assertThat(onSent.get()).isZero();
      assertThat(elapsed).isBetween(ms(280), ms(8000));
      assertThat(f.toException(true, "PlaceOrder")).isInstanceOf(RequestTimeoutException.class);
      assertThat(server.seen).hasSize(1);
      release.countDown();
      assertThat(first.get(5, TimeUnit.SECONDS).status()).isEqualTo(200);
      assertThat(server.seen).hasSize(1);
    }
  }

  @Test
  void aReadWaitsLongerThanTheConnectTimeoutForAPermit() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    try (RawServer server = new RawServer(RawServer.holdUntil(release));
        JdkTransport transport = new JdkTransport(config(0.2, 5.0, 1), null)) {
      CompletableFuture<RawResponse> first =
          transport.sendAsync(post(server.uri("/OrderBook")), read());
      server.awaitRequests(1);
      CompletableFuture.runAsync(
          () -> {
            sleep(700);
            release.countDown();
          });
      long start = System.nanoTime();
      RawResponse second = transport.send(post(server.uri("/Limits")), read());
      long elapsed = System.nanoTime() - start;
      assertThat(second.status()).isEqualTo(200);
      assertThat(elapsed).isGreaterThan(ms(500));
      assertThat(first.get(5, TimeUnit.SECONDS).status()).isEqualTo(200);
      assertThat(server.seen).hasSize(2);
    }
  }

  // ---------------------------------------------------------------- request building, User-Agent

  @Test
  void theUserAgentIsTheSdkTokenAndAConfiguredValueIsPrefixed() throws Exception {
    assertThat(UserAgent.of(ClientConfig.defaults())).isEqualTo(TOKEN);
    assertThat(UserAgent.of(ClientConfig.builder().userAgent("MyApp/1.0").build()))
        .isEqualTo("MyApp/1.0 " + TOKEN);
    assertThat(UserAgent.of(ClientConfig.builder().userAgent("MyApp/1.0 " + TOKEN + " x").build()))
        .isEqualTo("MyApp/1.0 " + TOKEN + " x");
    try (RawServer server = new RawServer(RawServer.ok("{}"));
        JdkTransport transport =
            new JdkTransport(ClientConfig.builder().userAgent("MyApp/1.0").build(), null)) {
      Map<String, String> headers = new LinkedHashMap<>();
      headers.put("user-agent", "ignored/1.0");
      headers.put("Authorization", "Bearer test-token");
      transport.send(new PreparedRequest(server.uri("/Limits"), headers, BODY), read());
      RawServer.Seen seen = server.seen.get(0);
      assertThat(seen.header("user-agent")).isEqualTo("MyApp/1.0 " + TOKEN);
      assertThat(seen.headers().get("user-agent")).hasSize(1);
      assertThat(seen.header("authorization")).isEqualTo("Bearer test-token");
      assertThat(seen.method()).isEqualTo("POST");
      assertThat(seen.target()).isEqualTo("/Limits");
      assertThat(seen.body()).isEqualTo(BODY);
    }
  }

  @Test
  void aHeaderThatCannotBeSentIsABuildErrorAndNothingIsSent() throws Exception {
    try (RawServer server = new RawServer(RawServer.ok("{}"));
        JdkTransport transport = new JdkTransport(relaxed(), null)) {
      for (String value : List.of("Bearer a\r\nX-Injected: 1", "Bearer café", "a\u0000b")) {
        AtomicInteger onSent = new AtomicInteger();
        TransportFailure f =
            failure(
                transport,
                new PreparedRequest(
                    server.uri("/PlaceOrder"), Map.of("Authorization", value), BODY),
                new SendOptions(true, onSent::incrementAndGet));
        assertThat(f.kind()).isEqualTo(Kind.BUILD_ERROR);
        assertThat(f.sent()).isFalse();
        assertThat(onSent.get()).isZero();
        assertThat(f.toException(true, "PlaceOrder"))
            .isInstanceOf(ConfigurationException.class)
            .hasMessageContaining("nothing was sent")
            .hasMessageNotContaining("Bearer");
      }
      TransportFailure badName =
          failure(
              transport,
              new PreparedRequest(server.uri("/PlaceOrder"), Map.of("Bad Name", "x"), BODY),
              write());
      assertThat(badName.kind()).isEqualTo(Kind.BUILD_ERROR);
      TransportFailure restricted =
          failure(
              transport,
              new PreparedRequest(server.uri("/PlaceOrder"), Map.of("Host", "example"), BODY),
              write());
      assertThat(restricted.kind()).isEqualTo(Kind.BUILD_ERROR);
      assertThat(server.seen).isEmpty();
      assertThat(server.connections.get()).isZero();
    }
  }

  // ---------------------------------------------------------------- failure kinds and phases

  @Test
  void aResetAfterTheServerReadTheBodyIsASentFailure() throws Exception {
    try (RawServer server =
            new RawServer(
                (req, socket, out) -> {
                  socket.setSoLinger(true, 0);
                  socket.close();
                  return false;
                });
        JdkTransport transport = new JdkTransport(relaxed(), null)) {
      AtomicInteger onSent = new AtomicInteger();
      TransportFailure f =
          failure(
              transport,
              post(server.uri("/PlaceOrder")),
              new SendOptions(true, onSent::incrementAndGet));
      // The no-resend guard: the server read the whole POST once, and the JDK did not send it
      // again on a new connection (a POST is not retried under default JVM settings).
      assertThat(server.seen).hasSize(1);
      assertThat(server.seen.get(0).body()).isEqualTo(BODY);
      assertThat(f.kind()).isEqualTo(Kind.CONNECTION_RESET);
      assertThat(f.kind().provesNotSent()).isFalse();
      assertThat(f.sent()).isTrue();
      assertThat(onSent.get()).isEqualTo(1);
      assertThat(f.toException(true, "PlaceOrder")).isInstanceOf(OrderStatusUnknownException.class);
      assertThat(f.toException(false, "Limits")).isInstanceOf(NetworkException.class);
    }
  }

  @Test
  void aRefusedPortIsAConnectFailureThatSentNothing() throws Exception {
    int port;
    try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      port = s.getLocalPort();
    }
    try (JdkTransport transport = new JdkTransport(relaxed(), null)) {
      TransportFailure f =
          failure(
              transport,
              post(NetworkGuard.checkedUri("http://127.0.0.1:" + port + "/PlaceOrder")),
              write());
      assertThat(f.kind()).isEqualTo(Kind.CONNECT_ERROR);
      assertThat(f.kind().provesNotSent()).isTrue();
      assertThat(f.sent()).isFalse();
      assertThat(f.toException(true, "PlaceOrder")).isInstanceOf(NetworkException.class);
    }
  }

  @Test
  void aServerThatNeverAnswersTimesOutAfterTheReadTimeout() throws Exception {
    try (RawServer server = new RawServer(RawServer.neverAnswer());
        JdkTransport transport = new JdkTransport(config(2.0, 0.6, 10), null)) {
      long start = System.nanoTime();
      TransportFailure f = failure(transport, post(server.uri("/PlaceOrder")), write());
      long elapsed = System.nanoTime() - start;
      assertThat(f.kind()).isEqualTo(Kind.READ_TIMEOUT);
      assertThat(f.sent()).isTrue();
      assertThat(elapsed).isBetween(ms(550), ms(6000));
      assertThat(f.toException(true, "PlaceOrder")).isInstanceOf(OrderStatusUnknownException.class);
      assertThat(f.toException(false, "Limits")).isInstanceOf(RequestTimeoutException.class);
      assertThat(server.seen).hasSize(1);
    }
  }

  /**
   * Headers after 2.4 s, then 10 of 100 body bytes and a stall: the reply of a slow server. {@code
   * written} gets the moment just before the server wrote the headers (it stays 0 until then).
   */
  private static RawServer.Handler lateHeadersThenStall(AtomicLong written) {
    return (req, socket, out) -> {
      Thread.sleep(2400);
      written.set(System.nanoTime());
      out.write(
          "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n0123456789"
              .getBytes(StandardCharsets.US_ASCII));
      out.flush();
      return RawServer.neverAnswer().handle(req, socket, out);
    };
  }

  /**
   * Asserts that a call to {@link #lateHeadersThenStall} that ended at {@code end} did not get a
   * fresh read timeout for the body: that would end it no earlier than the read timeout after the
   * server wrote the headers (they reach the client after that). A call that ended before the
   * server wrote them (a loaded machine) is fine too.
   */
  private static void endedBeforeAFreshReadTimeout(long end, AtomicLong written, long readMillis) {
    long headers = written.get();
    if (headers != 0) {
      assertThat(end - headers).isLessThan(ms(readMillis));
    }
  }

  @Test
  void theBodyIsReadUnderTheSameDeadline() throws Exception {
    // Read timeout 3 s, headers at 2.4 s: the same deadline ends the call at about 3 s; a fresh
    // read timeout for the body would end it at least 3 s after the headers were written (about
    // 5.4 s). That moment is the bound, which leaves a loaded machine about 2.4 s to be late.
    AtomicLong written = new AtomicLong();
    try (RawServer server = new RawServer(lateHeadersThenStall(written));
        JdkTransport transport = new JdkTransport(config(2.0, 3.0, 10), null)) {
      long start = System.nanoTime();
      TransportFailure f = failure(transport, post(server.uri("/Limits")), read());
      long end = System.nanoTime();
      assertThat(f.kind()).isEqualTo(Kind.READ_TIMEOUT);
      assertThat(f.sent()).isTrue();
      assertThat(end - start).isGreaterThan(ms(2900));
      endedBeforeAFreshReadTimeout(end, written, 3000);
    }
  }

  @Test
  void anAsyncCallToAServerThatNeverAnswersTimesOutAndFreesThePermit() throws Exception {
    try (RawServer server =
            new RawServer(
                (req, socket, out) ->
                    req.target().equals("/Hang")
                        ? RawServer.neverAnswer().handle(req, socket, out)
                        : RawServer.ok("{}").handle(req, socket, out));
        JdkTransport transport = new JdkTransport(config(2.0, 0.8, 1), null)) {
      long start = System.nanoTime();
      CompletableFuture<RawResponse> f = transport.sendAsync(post(server.uri("/Hang")), write());
      TransportFailure failure = asyncFailure(f);
      long elapsed = System.nanoTime() - start;
      assertThat(failure.kind()).isEqualTo(Kind.READ_TIMEOUT);
      assertThat(failure.sent()).isTrue();
      assertThat(elapsed).isBetween(ms(750), ms(6000));
      // The only permit is free again.
      assertThat(transport.send(post(server.uri("/Limits")), read()).status()).isEqualTo(200);
      assertThat(server.seen).hasSize(2);
    }
  }

  @Test
  void anAsyncCallWhoseBodyStallsTimesOutAtTheSameDeadlineAndFreesThePermit() throws Exception {
    AtomicLong written = new AtomicLong();
    try (RawServer server =
            new RawServer(
                (req, socket, out) ->
                    req.target().equals("/Slow")
                        ? lateHeadersThenStall(written).handle(req, socket, out)
                        : RawServer.ok("{}").handle(req, socket, out));
        JdkTransport transport = new JdkTransport(config(2.0, 3.0, 1), null)) {
      long start = System.nanoTime();
      CompletableFuture<RawResponse> f = transport.sendAsync(post(server.uri("/Slow")), write());
      TransportFailure failure = asyncFailure(f);
      long end = System.nanoTime();
      assertThat(failure.kind()).isEqualTo(Kind.READ_TIMEOUT);
      assertThat(failure.sent()).isTrue();
      assertThat(end - start).isGreaterThan(ms(2900));
      endedBeforeAFreshReadTimeout(end, written, 3000);
      assertThat(transport.send(post(server.uri("/Limits")), read()).status()).isEqualTo(200);
      assertThat(server.seen).hasSize(2);
    }
  }

  // ---------------------------------------------------------------- idle body timeout (downloads)

  private static SendOptions idleRead() {
    return new SendOptions(false, () -> {}, true);
  }

  private static PreparedRequest get(URI uri) {
    return new PreparedRequest(uri, Map.of(), null);
  }

  // The server shares this JVM: when a loaded machine stalls the JVM, the server's next part is
  // late while the client's clock runs on, so a gap looks as long as the stall. Each wait below
  // (100 ms) is far below the read timeout (3 s): only a stall of about 2.9 s can make a part late.

  /** Headers at once, then {@code parts} body parts of 10 bytes, {@code gapMillis} apart. */
  private static RawServer.Handler slowBody(int parts, long gapMillis) {
    return (req, socket, out) -> {
      out.write(
          ("HTTP/1.1 200 OK\r\nContent-Length: " + parts * 10 + "\r\n\r\n")
              .getBytes(StandardCharsets.US_ASCII));
      out.flush();
      for (int i = 0; i < parts; i++) {
        Thread.sleep(gapMillis);
        out.write("0123456789".getBytes(StandardCharsets.US_ASCII));
        out.flush();
      }
      return true;
    };
  }

  @Test
  void anIdleTimedBodyIsReadWhileEachPartArrivesInTime() throws Exception {
    // Read timeout 3 s; 35 parts 100 ms apart take at least 3.5 s in all, longer than the read
    // timeout (on JDK 26+ too, where the JDK's own request timeout also covers the body).
    try (RawServer server = new RawServer(slowBody(35, 100));
        JdkTransport transport = JdkTransport.forSingleDownload(config(2.0, 3.0, 1))) {
      long start = System.nanoTime();
      RawResponse r = transport.send(get(server.uri("/NSE_symbols.txt.zip")), idleRead());
      assertThat(r.status()).isEqualTo(200);
      assertThat(r.bodyBytes()).hasSize(350);
      assertThat(System.nanoTime() - start).isGreaterThan(ms(3000));
    }
  }

  @Test
  void anAsyncIdleTimedBodyIsReadWhileEachPartArrivesInTime() throws Exception {
    try (RawServer server = new RawServer(slowBody(35, 100));
        JdkTransport transport = new JdkTransport(config(2.0, 3.0, 1), null)) {
      long start = System.nanoTime();
      RawResponse r =
          transport
              .sendAsync(get(server.uri("/NSE_symbols.txt.zip")), idleRead())
              .get(30, TimeUnit.SECONDS);
      assertThat(r.status()).isEqualTo(200);
      assertThat(r.bodyBytes()).hasSize(350);
      assertThat(System.nanoTime() - start).isGreaterThan(ms(3000));
    }
  }

  @Test
  void anIdleTimedCallStillTimesOutWaitingForTheHeaders() throws Exception {
    // The header phase is unchanged: a read timeout after the read timeout, sent.
    try (RawServer server = new RawServer(RawServer.neverAnswer());
        JdkTransport transport = JdkTransport.forSingleDownload(config(2.0, 0.8, 1))) {
      long start = System.nanoTime();
      TransportFailure f = failure(transport, get(server.uri("/NSE_symbols.txt.zip")), idleRead());
      long elapsed = System.nanoTime() - start;
      assertThat(f.kind()).isEqualTo(Kind.READ_TIMEOUT);
      assertThat(f.sent()).isTrue();
      assertThat(elapsed).isBetween(ms(750), ms(6000));
      assertThat(f.toException(false, "script_master")).isInstanceOf(RequestTimeoutException.class);
    }
  }

  /**
   * Headers at once, then {@code parts} body parts of 10 bytes {@code gapMillis} apart (of 1000
   * declared), then a stall. {@code lastPart} gets the moment just before each write.
   */
  private static RawServer.Handler partsThenStall(int parts, long gapMillis, AtomicLong lastPart) {
    return (req, socket, out) -> {
      lastPart.set(System.nanoTime());
      out.write(
          "HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      out.flush();
      for (int i = 0; i < parts; i++) {
        Thread.sleep(gapMillis);
        lastPart.set(System.nanoTime());
        out.write("0123456789".getBytes(StandardCharsets.US_ASCII));
        out.flush();
      }
      return RawServer.neverAnswer().handle(req, socket, out);
    };
  }

  @Test
  void anIdleTimedBodyThatStallsTimesOutAfterTheReadTimeout() throws Exception {
    // Headers, then 10 parts 100 ms apart, then a stall: with a 3 s idle timeout the call ends 3 s
    // after the last part (about 4 s in), not at the 3 s whole-response deadline. The SDK counts
    // the wait from when the last part reached it, never earlier than the server wrote it, so the
    // call ends at least the read timeout after that write; the upper bound (twice the read
    // timeout) leaves a loaded machine 3 s to be late.
    AtomicLong lastPart = new AtomicLong();
    try (RawServer server = new RawServer(partsThenStall(10, 100, lastPart));
        JdkTransport transport = new JdkTransport(config(2.0, 3.0, 2), null)) {
      TransportFailure f = failure(transport, get(server.uri("/NSE_symbols.txt.zip")), idleRead());
      assertThat(f.kind()).isEqualTo(Kind.READ_TIMEOUT);
      assertThat(System.nanoTime() - lastPart.get()).isBetween(ms(3000), ms(6000));
      TransportFailure a =
          asyncFailure(transport.sendAsync(get(server.uri("/NSE_symbols.txt.zip")), idleRead()));
      assertThat(a.kind()).isEqualTo(Kind.READ_TIMEOUT);
      assertThat(System.nanoTime() - lastPart.get()).isBetween(ms(3000), ms(6000));
    }
  }

  // ---------------------------------------------------------------- total deadline (downloads)

  /**
   * Headers at once, then one body byte every 100 ms, {@code bytes} in all; counts each written
   * byte in {@code written} and counts {@code aborted} down when a write fails (the client closed
   * the connection).
   */
  private static RawServer.Handler trickle(
      int bytes, AtomicInteger written, CountDownLatch aborted) {
    return (req, socket, out) -> {
      out.write(
          ("HTTP/1.1 200 OK\r\nContent-Length: " + bytes + "\r\n\r\n")
              .getBytes(StandardCharsets.US_ASCII));
      out.flush();
      try {
        for (int i = 0; i < bytes; i++) {
          Thread.sleep(100);
          out.write('x');
          out.flush();
          written.incrementAndGet();
        }
      } catch (IOException e) {
        aborted.countDown();
        throw e;
      }
      return true;
    };
  }

  private static SendOptions idleRead(@Nullable Duration total) {
    return new SendOptions(false, () -> {}, true, total);
  }

  // The trickle below lasts 5 s; the total deadline (1 s) ends the call long before. A loaded
  // machine can only make the call end later (never earlier than 1 s after the hand-over), and the
  // 100 ms gaps keep the idle timeout (1 s) from ending it first unless the JVM stalls, which ends
  // it as read_timeout as well.

  @Test
  void idleTrickleStopsAtTotalTimeout() throws Exception {
    AtomicInteger written = new AtomicInteger();
    CountDownLatch aborted = new CountDownLatch(1);
    try (RawServer server = new RawServer(trickle(50, written, aborted));
        JdkTransport transport = JdkTransport.forSingleDownload(config(2.0, 1.0, 1))) {
      long start = System.nanoTime();
      TransportFailure f =
          failure(
              transport, get(server.uri("/NSE_symbols.txt.zip")), idleRead(Duration.ofSeconds(1)));
      long elapsed = System.nanoTime() - start;
      assertThat(f.kind()).isEqualTo(Kind.READ_TIMEOUT);
      assertThat(f.sent()).isTrue();
      assertThat(elapsed).isBetween(ms(950), ms(3000));
      assertThat(f.toException(false, "script_master")).isInstanceOf(RequestTimeoutException.class);
      // The exchange was cancelled: the server's writes fail long before the 50th byte.
      assertThat(aborted.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(written.get()).isLessThan(50);
    }
  }

  @Test
  void anAsyncIdleTrickleStopsAtTotalTimeout() throws Exception {
    AtomicInteger written = new AtomicInteger();
    CountDownLatch aborted = new CountDownLatch(1);
    try (RawServer server = new RawServer(trickle(50, written, aborted));
        JdkTransport transport = new JdkTransport(config(2.0, 1.0, 1), null)) {
      long start = System.nanoTime();
      TransportFailure f =
          asyncFailure(
              transport.sendAsync(
                  get(server.uri("/NSE_symbols.txt.zip")), idleRead(Duration.ofSeconds(1))));
      long elapsed = System.nanoTime() - start;
      assertThat(f.kind()).isEqualTo(Kind.READ_TIMEOUT);
      assertThat(f.sent()).isTrue();
      assertThat(elapsed).isBetween(ms(950), ms(3000));
      assertThat(aborted.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(written.get()).isLessThan(50);
    }
  }

  @Test
  void idleTrickleWithoutTotalRunsOn() throws Exception {
    // 15 bytes 100 ms apart (1.5 s): without a total deadline, and with one longer than the body,
    // the body is read to its end. Read timeout 3 s, so only a 2.9 s stall can make a part late.
    for (@Nullable Duration total : new @Nullable Duration[] {null, Duration.ofSeconds(10)}) {
      AtomicInteger written = new AtomicInteger();
      try (RawServer server = new RawServer(trickle(15, written, new CountDownLatch(1)));
          JdkTransport transport = JdkTransport.forSingleDownload(config(2.0, 3.0, 1))) {
        long start = System.nanoTime();
        RawResponse r = transport.send(get(server.uri("/NSE_symbols.txt.zip")), idleRead(total));
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.bodyBytes()).hasSize(15);
        assertThat(System.nanoTime() - start).isGreaterThan(ms(1400));
      }
    }
  }

  @Test
  void anAsyncIdleTrickleWithoutTotalRunsOn() throws Exception {
    for (@Nullable Duration total : new @Nullable Duration[] {null, Duration.ofSeconds(10)}) {
      AtomicInteger written = new AtomicInteger();
      try (RawServer server = new RawServer(trickle(15, written, new CountDownLatch(1)));
          JdkTransport transport = new JdkTransport(config(2.0, 3.0, 1), null)) {
        long start = System.nanoTime();
        RawResponse r =
            transport
                .sendAsync(get(server.uri("/NSE_symbols.txt.zip")), idleRead(total))
                .get(30, TimeUnit.SECONDS);
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.bodyBytes()).hasSize(15);
        assertThat(System.nanoTime() - start).isGreaterThan(ms(1400));
      }
    }
  }

  // A script-master-style exchange: read (idle) timeout 1 s, total 10 s, and a body that trickles
  // for 1.6 s, longer than the read timeout, each part within it (100 ms gaps): the read timeout
  // is an idle timeout, so the body is read to its end and the total is not reached.
  @Test
  void anIdleTimedBodyLongerThanTheReadTimeoutCompletesInsideTheTotal() throws Exception {
    AtomicInteger written = new AtomicInteger();
    try (RawServer server = new RawServer(trickle(16, written, new CountDownLatch(1)));
        JdkTransport transport = JdkTransport.forSingleDownload(config(2.0, 1.0, 1))) {
      long start = System.nanoTime();
      RawResponse r =
          transport.send(get(server.uri("/NSE_symbols.txt.zip")), idleRead(Duration.ofSeconds(10)));
      assertThat(r.status()).isEqualTo(200);
      assertThat(r.bodyBytes()).hasSize(16);
      assertThat(System.nanoTime() - start).isGreaterThan(ms(1500));
    }
  }

  @Test
  void anAsyncIdleTimedBodyLongerThanTheReadTimeoutCompletesInsideTheTotal() throws Exception {
    AtomicInteger written = new AtomicInteger();
    try (RawServer server = new RawServer(trickle(16, written, new CountDownLatch(1)));
        JdkTransport transport = new JdkTransport(config(2.0, 1.0, 1), null)) {
      long start = System.nanoTime();
      RawResponse r =
          transport
              .sendAsync(get(server.uri("/NSE_symbols.txt.zip")), idleRead(Duration.ofSeconds(10)))
              .get(30, TimeUnit.SECONDS);
      assertThat(r.status()).isEqualTo(200);
      assertThat(r.bodyBytes()).hasSize(16);
      assertThat(System.nanoTime() - start).isGreaterThan(ms(1500));
    }
  }

  private static TransportFailure asyncFailure(CompletableFuture<RawResponse> f) throws Exception {
    try {
      RawResponse r = f.get(15, TimeUnit.SECONDS);
      throw new AssertionError("expected a TransportFailure, got HTTP " + r.status());
    } catch (ExecutionException e) {
      assertThat(e.getCause()).isInstanceOf(TransportFailure.class);
      return (TransportFailure) e.getCause();
    }
  }

  // ---------------------------------------------------------------- responses

  @Test
  void anyStatusIsAResponseWithItsHeadersAndBody() throws Exception {
    byte[] body = {'{', '}', (byte) 0xff};
    try (RawServer server =
            new RawServer(
                (req, socket, out) -> {
                  RawServer.respond(out, 503, Map.of("Retry-After", "2"), body);
                  return true;
                });
        JdkTransport transport = new JdkTransport(relaxed(), null)) {
      RawResponse r = transport.send(post(server.uri("/Limits")), read());
      assertThat(r.status()).isEqualTo(503);
      assertThat(r.headers().get("retry-after")).containsExactly("2");
      assertThat(r.headers().get("RETRY-AFTER")).containsExactly("2");
      assertThat(r.bodyBytes()).isEqualTo(body);
      assertThat(r.bodyText()).isEqualTo("{}�");
      assertThat(r.toString()).doesNotContain("{}");
    }
  }

  @Test
  void onSentRunsOnceBeforeTheRequestReachesTheServer() throws Exception {
    try (RawServer server = new RawServer(RawServer.ok("{\"stat\":\"Ok\"}"));
        JdkTransport transport = new JdkTransport(relaxed(), null)) {
      List<Integer> seenAtOnSent = new CopyOnWriteArrayList<>();
      transport.send(
          post(server.uri("/PlaceOrder")),
          new SendOptions(true, () -> seenAtOnSent.add(server.seen.size())));
      assertThat(seenAtOnSent).containsExactly(0);
      assertThat(server.seen).hasSize(1);
    }
  }

  // ---------------------------------------------------------------- interruption

  @Test
  void anInterruptWhileWaitingForAPermitSendsNothingAndKeepsTheFlag() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    try (RawServer server = new RawServer(RawServer.holdUntil(release));
        JdkTransport transport = new JdkTransport(config(5.0, 5.0, 1), null)) {
      CompletableFuture<RawResponse> first =
          transport.sendAsync(post(server.uri("/OrderBook")), read());
      server.awaitRequests(1);
      AtomicInteger onSent = new AtomicInteger();
      Outcome outcome =
          runInterrupted(
              () ->
                  transport.send(
                      post(server.uri("/PlaceOrder")),
                      new SendOptions(true, onSent::incrementAndGet)),
              () -> sleep(300));
      assertThat(outcome.error).isInstanceOf(CancellationException.class);
      assertThat(outcome.interruptedAfter).isTrue();
      assertThat(onSent.get()).isZero();
      release.countDown();
      first.get(5, TimeUnit.SECONDS);
      assertThat(server.seen).hasSize(1);
    }
  }

  @Test
  void anInterruptAfterSendingThrowsCancellationAndKeepsTheFlag() throws Exception {
    try (RawServer server = new RawServer(RawServer.neverAnswer());
        JdkTransport transport = new JdkTransport(config(5.0, 10.0, 10), null)) {
      AtomicInteger onSent = new AtomicInteger();
      long start = System.nanoTime();
      Outcome outcome =
          runInterrupted(
              () ->
                  transport.send(
                      post(server.uri("/PlaceOrder")),
                      new SendOptions(true, onSent::incrementAndGet)),
              () -> server.awaitRequests(1));
      assertThat(outcome.error).isInstanceOf(CancellationException.class);
      assertThat(outcome.interruptedAfter).isTrue();
      assertThat(onSent.get()).isEqualTo(1);
      assertThat(System.nanoTime() - start).isLessThan(ms(8000));
      assertThat(server.seen).hasSize(1);
    }
  }

  @Test
  void aThreadInterruptedBeforeTheCallSendsNothing() throws Exception {
    try (RawServer server = new RawServer(RawServer.ok("{}"));
        JdkTransport transport = new JdkTransport(relaxed(), null)) {
      AtomicInteger onSent = new AtomicInteger();
      Outcome outcome =
          runInterrupted(
              () -> {
                Thread.currentThread().interrupt();
                return transport.send(
                    post(server.uri("/PlaceOrder")),
                    new SendOptions(true, onSent::incrementAndGet));
              },
              () -> {});
      assertThat(outcome.error).isInstanceOf(CancellationException.class);
      assertThat(outcome.interruptedAfter).isTrue();
      assertThat(onSent.get()).isZero();
      assertThat(server.seen).isEmpty();
    }
  }

  // ---------------------------------------------------------------- async

  @Test
  void sendAsyncCompletesWithTheResponseOrTheFailure() throws Exception {
    try (RawServer server = new RawServer(RawServer.ok("{\"stat\":\"Ok\"}"));
        JdkTransport transport = new JdkTransport(relaxed(), null)) {
      AtomicInteger onSent = new AtomicInteger();
      RawResponse r =
          transport
              .sendAsync(
                  post(server.uri("/Limits")), new SendOptions(false, onSent::incrementAndGet))
              .get(5, TimeUnit.SECONDS);
      assertThat(r.bodyText()).isEqualTo("{\"stat\":\"Ok\"}");
      assertThat(onSent.get()).isEqualTo(1);
    }
    int port;
    try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      port = s.getLocalPort();
    }
    JdkTransport transport = new JdkTransport(relaxed(), null);
    CompletableFuture<RawResponse> f =
        transport.sendAsync(
            post(NetworkGuard.checkedUri("http://127.0.0.1:" + port + "/PlaceOrder")), write());
    assertThatThrownBy(() -> f.get(5, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .cause()
        .isInstanceOf(TransportFailure.class)
        .satisfies(e -> assertThat(((TransportFailure) e).kind()).isEqualTo(Kind.CONNECT_ERROR));
    transport.close();
    CompletableFuture<RawResponse> closed =
        transport.sendAsync(post(NetworkGuard.checkedUri("http://127.0.0.1:1/x")), write());
    assertThatThrownBy(closed::join)
        .cause()
        .isInstanceOf(ConfigurationException.class)
        .hasMessage("client is closed; create a new client");
  }

  @Test
  void anAsyncPoolTimeoutFailsTheFutureAndSendsNothing() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    try (RawServer server = new RawServer(RawServer.holdUntil(release));
        JdkTransport transport = new JdkTransport(config(0.3, 5.0, 1), null)) {
      CompletableFuture<RawResponse> first =
          transport.sendAsync(post(server.uri("/OrderBook")), read());
      server.awaitRequests(1);
      AtomicInteger onSent = new AtomicInteger();
      CompletableFuture<RawResponse> second =
          transport.sendAsync(
              post(server.uri("/PlaceOrder")), new SendOptions(true, onSent::incrementAndGet));
      assertThatThrownBy(() -> second.get(5, TimeUnit.SECONDS))
          .cause()
          .isInstanceOf(TransportFailure.class)
          .satisfies(e -> assertThat(((TransportFailure) e).kind()).isEqualTo(Kind.POOL_TIMEOUT));
      assertThat(onSent.get()).isZero();
      release.countDown();
      first.get(5, TimeUnit.SECONDS);
      assertThat(server.seen).hasSize(1);
    }
  }

  @Test
  void cancellingAnAsyncCallCancelsTheExchangeAndFreesThePermit() throws Exception {
    try (RawServer server =
            new RawServer(
                (req, socket, out) ->
                    req.target().equals("/Hang")
                        ? RawServer.neverAnswer().handle(req, socket, out)
                        : RawServer.ok("{}").handle(req, socket, out));
        JdkTransport transport = new JdkTransport(config(2.0, 5.0, 1), null)) {
      CompletableFuture<RawResponse> hanging =
          transport.sendAsync(post(server.uri("/Hang")), read());
      server.awaitRequests(1);
      assertThat(hanging.cancel(true)).isTrue();
      // The only permit is free again: a state-changing call (connect-timeout pool wait) goes out.
      RawResponse next = transport.send(post(server.uri("/PlaceOrder")), write());
      assertThat(next.status()).isEqualTo(200);
      assertThat(server.seen).hasSize(2);
    }
  }

  @Test
  void cancellingAnAsyncCallWaitingForAPermitSendsNothing() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    try (RawServer server = new RawServer(RawServer.holdUntil(release));
        JdkTransport transport = new JdkTransport(config(5.0, 5.0, 1), null)) {
      CompletableFuture<RawResponse> first =
          transport.sendAsync(post(server.uri("/OrderBook")), read());
      server.awaitRequests(1);
      AtomicInteger onSent = new AtomicInteger();
      CompletableFuture<RawResponse> waiting =
          transport.sendAsync(
              post(server.uri("/PlaceOrder")), new SendOptions(true, onSent::incrementAndGet));
      assertThat(waiting.cancel(true)).isTrue();
      release.countDown();
      first.get(5, TimeUnit.SECONDS);
      // The permit went back to the pool, not to the cancelled call.
      assertThat(transport.send(post(server.uri("/Limits")), read()).status()).isEqualTo(200);
      assertThat(onSent.get()).isZero();
      assertThat(server.seen)
          .extracting(RawServer.Seen::target)
          .containsExactly("/OrderBook", "/Limits");
    }
  }

  // ---------------------------------------------------------------- threads and closing

  @Test
  void theSdkThreadsAreNamedDaemons() throws Exception {
    try (RawServer server = new RawServer(RawServer.delayedOk(200));
        JdkTransport transport = new JdkTransport(relaxed(), null)) {
      Thread worker =
          transport
              .sendAsync(post(server.uri("/Limits")), read())
              .thenApply(r -> Thread.currentThread())
              .get(5, TimeUnit.SECONDS);
      assertThat(worker.getName()).matches("tradesmart-http-\\d+");
      assertThat(worker.isDaemon()).isTrue();
    }
  }

  @Test
  @EnabledForJreRange(min = JRE.JAVA_21)
  void closeEndsTheSdkThreadsOnJdk21AndLater() throws Exception {
    Thread worker;
    try (RawServer server = new RawServer(RawServer.delayedOk(200))) {
      JdkTransport transport = new JdkTransport(relaxed(), null);
      worker =
          transport
              .sendAsync(post(server.uri("/Limits")), read())
              .thenApply(r -> Thread.currentThread())
              .get(5, TimeUnit.SECONDS);
      transport.close();
    }
    worker.join(5000);
    assertThat(worker.isAlive()).isFalse();
  }

  @Test
  void closeWaitsForAnInFlightCall() throws Exception {
    try (RawServer server = new RawServer(RawServer.delayedOk(500))) {
      JdkTransport transport = new JdkTransport(relaxed(), null);
      CompletableFuture<RawResponse> inFlight =
          transport.sendAsync(post(server.uri("/Limits")), read());
      server.awaitRequests(1);
      transport.close();
      assertThat(inFlight).isDone();
      assertThat(inFlight.get().status()).isEqualTo(200);
      transport.close(); // idempotent
    }
  }

  @Test
  void closeFromACompletionCallbackReturnsPromptly() throws Exception {
    try (RawServer server = new RawServer(RawServer.delayedOk(200))) {
      JdkTransport transport = new JdkTransport(relaxed(), null);
      CompletableFuture<Long> closeNanos = new CompletableFuture<>();
      CompletableFuture<RawResponse> call =
          transport.sendAsync(post(server.uri("/Limits")), read());
      call.whenComplete(
          (r, e) -> {
            long start = System.nanoTime();
            transport.close(); // on the SDK thread that completes this very call
            closeNanos.complete(System.nanoTime() - start);
          });
      assertThat(call.get(10, TimeUnit.SECONDS).status()).isEqualTo(200);
      // Without the fix it waited for its own call (read timeout + 2 s), then for its own thread.
      assertThat(closeNanos.get(30, TimeUnit.SECONDS)).isLessThan(ms(3000));
      assertThatThrownBy(() -> transport.send(post(server.uri("/Limits")), read()))
          .isInstanceOf(ConfigurationException.class);
    }
  }

  @Test
  void closeFromACompletionCallbackWaitsOnlyUntilTheOtherCallEnds() throws Exception {
    try (RawServer server =
        new RawServer(
            (req, socket, out) -> {
              Thread.sleep(req.target().equals("/Slow") ? 600 : 100);
              RawServer.respond(out, 200, Map.of(), "{}".getBytes(StandardCharsets.UTF_8));
              return true;
            })) {
      JdkTransport transport = new JdkTransport(relaxed(), null); // read 5 s: close waits <= 7 s
      CompletableFuture<RawResponse> slow = transport.sendAsync(post(server.uri("/Slow")), read());
      CompletableFuture<Long> closeNanos = new CompletableFuture<>();
      CompletableFuture<RawResponse> fast = transport.sendAsync(post(server.uri("/Fast")), read());
      fast.whenComplete(
          (r, e) -> {
            long start = System.nanoTime();
            transport.close(); // waits for the slow call only, not for this one
            closeNanos.complete(System.nanoTime() - start);
          });
      // About 0.5 s (the slow call's remainder); a missed wake-up waits the full 7 s.
      assertThat(closeNanos.get(30, TimeUnit.SECONDS)).isLessThan(ms(3000));
      assertThat(slow).isDone();
      assertThat(slow.get().status()).isEqualTo(200);
      assertThat(fast.get().status()).isEqualTo(200);
    }
  }

  // ---------------------------------------------------------------- single download (GET)

  @Test
  void aSingleDownloadGetMayBeResentByTheJdkWhenTheServerClosesBeforeAnswering(
      TestReporter reporter) throws Exception {
    try (RawServer server =
        new RawServer(
            (req, socket, out) -> {
              socket.setSoLinger(true, 0);
              socket.close(); // read the GET, reset without one response byte
              return false;
            })) {
      try (JdkTransport download = JdkTransport.forSingleDownload(relaxed())) {
        TransportFailure f =
            failure(
                download,
                new PreparedRequest(server.uri("/NSE_symbols.txt.zip"), Map.of(), null),
                read());
        assertThat(f.sent()).isTrue();
      }
      sleep(300);
      // Documents the JDK, not a contract: even on a fresh client the JDK resends a GET whose
      // connection closed before the first response byte (measured: 2 sends on JDK 17 and 25, 5
      // on JDK 27). A duplicate script-master GET changes no state; the SDK's request counts are
      // taken above the JDK (a deviation, docs/deviations.md). Not asserted to be 1.
      int sends = server.seen.size();
      reporter.publishEntry("jdk-get-sends", Integer.toString(sends));
      assertThat(sends).isBetween(1, 5);
      assertThat(server.seen).allMatch(s -> s.method().equals("GET"));
    }
  }

  @Test
  void aSingleDownloadTransportSendsOneGetAndNeverFollowsARedirect() throws Exception {
    try (RawServer other = new RawServer(RawServer.ok("zip"));
        RawServer server =
            new RawServer(
                (req, socket, out) -> {
                  RawServer.respond(
                      out,
                      302,
                      Map.of("Location", other.uri("/NSE_symbols.txt.zip").toString()),
                      new byte[0]);
                  return true;
                })) {
      try (JdkTransport download = JdkTransport.forSingleDownload(relaxed())) {
        RawResponse r =
            download.send(
                new PreparedRequest(
                    server.uri("/NSE_symbols.txt.zip"),
                    Map.of("If-Modified-Since", "Wed, 18 Nov 2026 01:30:00 GMT"),
                    null),
                read());
        assertThat(r.status()).isEqualTo(302);
        assertThatThrownBy(
                () ->
                    download.send(
                        new PreparedRequest(server.uri("/NSE_symbols.txt.zip"), Map.of(), null),
                        read()))
            .isInstanceOf(IllegalStateException.class);
      }
      assertThat(server.seen).hasSize(1);
      RawServer.Seen seen = server.seen.get(0);
      assertThat(seen.method()).isEqualTo("GET");
      assertThat(seen.body()).isEmpty();
      assertThat(seen.header("user-agent")).isEqualTo(TOKEN);
      assertThat(seen.header("if-modified-since")).isEqualTo("Wed, 18 Nov 2026 01:30:00 GMT");
      assertThat(other.seen).isEmpty();
    }
  }

  // ---------------------------------------------------------------- HTTP/1.1 on every request

  @Test
  void anInjectedHttp2ClientStillSendsHttp11() throws Exception {
    HttpClient client =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_2)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    try (RawServer server = new RawServer(RawServer.ok("{}"))) {
      JdkTransport transport = new JdkTransport(relaxed(), client);
      try {
        assertThat(transport.send(post(server.uri("/PlaceOrder")), write()).status())
            .isEqualTo(200);
      } finally {
        transport.close();
      }
      RawServer.Seen seen = server.seen.get(0);
      // An HTTP/2 client would ask to upgrade a cleartext connection (h2c).
      assertThat(seen.headers()).doesNotContainKeys("upgrade", "http2-settings");
      assertThat(seen.protocol()).isEqualTo("HTTP/1.1");
    } finally {
      closeClient(client);
    }
  }

  // ----------------------------------------------------------------
  // jdk.httpclient.enableAllMethodRetry

  private static final String ALL_METHOD_RETRY = "jdk.httpclient.enableAllMethodRetry";

  @Test
  void theAllMethodRetryPropertyIsParsedAsTheJdkParsesIt() {
    assertThat(JdkTransport.allMethodRetryOn(null)).isFalse();
    assertThat(JdkTransport.allMethodRetryOn("")).isTrue();
    assertThat(JdkTransport.allMethodRetryOn("true")).isTrue();
    assertThat(JdkTransport.allMethodRetryOn("TRUE")).isTrue();
    assertThat(JdkTransport.allMethodRetryOn("false")).isFalse();
    assertThat(JdkTransport.allMethodRetryOn("yes")).isFalse();
    assertThat(JdkTransport.allMethodRetryOn(" true")).isFalse();
  }

  @Test
  void withAllMethodRetryOnAStateChangingCallIsRefusedAndNothingIsSent() throws Exception {
    // The JDK reads the property once per JVM, so each case runs in a child JVM.
    for (String flag : List.of("-D" + ALL_METHOD_RETRY + "=true", "-D" + ALL_METHOD_RETRY)) {
      Child child = runChild(flag, "refuse");
      assertThat(child.stdout())
          .as(flag)
          .contains("write=refused seenAfterWrite=0 read=200 seen=1");
      assertThat(child.stderr())
          .as(flag)
          .contains("WARN tradesmart.transport")
          .contains(ALL_METHOD_RETRY);
      // Four transports were built in the child; the WARN is logged once per JVM.
      assertThat(child.stderr().split("WARN tradesmart.transport", -1)).as(flag).hasSize(2);
    }
    Child off = runChild("-D" + ALL_METHOD_RETRY + "=false", "refuse");
    assertThat(off.stdout()).contains("write=sent seenAfterWrite=1 read=200 seen=2");
    assertThat(off.stderr()).doesNotContain(ALL_METHOD_RETRY);
  }

  @Test
  void aJdkResendOfAStateChangingRequestNeverReachesTheServerTwice() throws Exception {
    // The JDK reads the property (on) at the child's first request; the child then clears it,
    // so the refusal above no longer applies and only the once-only request body stands
    // between a JDK resend and a second order.
    Child child = runChild("-D" + ALL_METHOD_RETRY + "=true", "resend");
    assertThat(child.stdout())
        .contains("complete=1 ")
        .contains("kind=TRANSPORT_ERROR") // the once-only body cut the resend (not the reset)
        .contains("sent=true")
        .contains("unknown=true");
  }

  @Test
  void aJdkResendThatEndsInAConnectErrorIsStillAnUnknownOutcome() throws Exception {
    // The server reads the order, stops listening and resets: the JDK's resend cannot connect, so
    // its final error is a ConnectException, which alone would read as "nothing was sent".
    Child child = runChild("-D" + ALL_METHOD_RETRY + "=true", "resend-refused");
    assertThat(child.stdout())
        .contains("complete=1 ")
        .contains("kind=TRANSPORT_ERROR")
        .contains("sent=true")
        .contains("unknown=true");
  }

  private record Child(String stdout, String stderr) {}

  private static Child runChild(String flag, String mode) throws Exception {
    List<String> command =
        List.of(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Xmx128m",
            flag,
            "-cp",
            System.getProperty("java.class.path"),
            RetryPropertyChild.class.getName(),
            mode);
    Process process = new ProcessBuilder(command).start();
    CompletableFuture<String> out = readAll(process.getInputStream());
    CompletableFuture<String> err = readAll(process.getErrorStream());
    if (!process.waitFor(180, TimeUnit.SECONDS)) {
      process.destroyForcibly();
      throw new AssertionError("child JVM did not finish: " + err.getNow(""));
    }
    Child child = new Child(out.get(10, TimeUnit.SECONDS), err.get(10, TimeUnit.SECONDS));
    assertThat(process.exitValue()).as("child exit; stderr: %s", child.stderr()).isZero();
    return child;
  }

  private static CompletableFuture<String> readAll(InputStream in) {
    CompletableFuture<String> text = new CompletableFuture<>();
    Thread t =
        new Thread(
            () -> {
              try (in) {
                text.complete(new String(in.readAllBytes(), StandardCharsets.UTF_8));
              } catch (IOException e) {
                text.completeExceptionally(e);
              }
            },
            "test-child-output");
    t.setDaemon(true);
    t.start();
    return text;
  }

  /**
   * Runs in a child JVM started by the tests above (with the property set on its command line):
   * {@code refuse} sends a state-changing call and a read; {@code resend} lets the JDK read the
   * property, clears it, and sends a state-changing call to a server that reads it and resets.
   */
  public static final class RetryPropertyChild {

    private RetryPropertyChild() {}

    public static void main(String[] args) throws Exception {
      AtomicReference<@Nullable RawServer> self = new AtomicReference<>();
      try (RawServer server =
              new RawServer(
                  (req, socket, out) -> {
                    if (req.target().equals("/Reset")) {
                      RawServer me = self.get();
                      if (me != null && args[0].equals("resend-refused")) {
                        me.stopAccepting(); // a resend's connect is refused
                      }
                      socket.setSoLinger(true, 0);
                      socket.close();
                      return false;
                    }
                    RawServer.respond(out, 200, Map.of(), "{}".getBytes(StandardCharsets.UTF_8));
                    return true;
                  });
          JdkTransport transport = new JdkTransport(childConfig(), null)) {
        self.set(server);
        if (args[0].equals("refuse")) {
          String write;
          try {
            transport.send(post(server.uri("/PlaceOrder")), write());
            write = "sent";
          } catch (ConfigurationException e) {
            write = "refused";
          }
          int seenAfterWrite = server.seen.size();
          int read = transport.send(post(server.uri("/Limits")), read()).status();
          // More transports in the same JVM (a client and downloads): the WARN is not repeated.
          JdkTransport.forSingleDownload(childConfig()).close();
          JdkTransport.forSingleDownload(childConfig()).close();
          new JdkTransport(childConfig(), null).close();
          System.out.println(
              "write="
                  + write
                  + " seenAfterWrite="
                  + seenAfterWrite
                  + " read="
                  + read
                  + " seen="
                  + server.seen.size());
        } else {
          transport.send(post(server.uri("/Limits")), read()); // the JDK reads the property now
          System.clearProperty(ALL_METHOD_RETRY);
          TransportFailure f = failure(transport, post(server.uri("/Reset")), write());
          Thread.sleep(500); // let any JDK resend reach the server
          long complete =
              server.seen.stream().filter(s -> s.target().equals("/Reset") && s.complete()).count();
          long partial =
              server.seen.stream()
                  .filter(s -> s.target().equals("/Reset") && !s.complete())
                  .count();
          System.out.println(
              "complete="
                  + complete
                  + " partial="
                  + partial
                  + " kind="
                  + f.kind()
                  + " sent="
                  + f.sent()
                  + " unknown="
                  + (f.toException(true, "PlaceOrder") instanceof OrderStatusUnknownException));
        }
      }
      System.exit(0);
    }
  }

  // ---------------------------------------------------------------- idle-close proof

  @Test
  void anIdleConnectionClosedByTheServerIsNotReusedForTheNextPost() throws Exception {
    try (RawServer server = new RawServer(RawServer.ok("{\"stat\":\"Ok\"}"), 1000);
        JdkTransport transport = new JdkTransport(ClientConfig.defaults(), null)) {
      RawResponse first = transport.send(post(server.uri("/PlaceOrder")), write());
      assertThat(first.status()).isEqualTo(200);
      sleep(3000);
      RawResponse second = transport.send(post(server.uri("/PlaceOrder")), write());
      assertThat(second.status()).isEqualTo(200);
      assertThat(server.seen).hasSize(2);
      assertThat(server.connections.get()).isEqualTo(2);
      assertThat(server.seen.get(0).connection()).isEqualTo(1);
      assertThat(server.seen.get(1).connection()).isEqualTo(2);
    }
  }

  // ---------------------------------------------------------------- helpers

  private static long ms(long millis) {
    return TimeUnit.MILLISECONDS.toNanos(millis);
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private static void closeClient(HttpClient client) {
    // HttpClient implements AutoCloseable from JDK 21.
    if (client instanceof AutoCloseable closeable) {
      try {
        closeable.close();
      } catch (Exception e) {
        throw new AssertionError(e);
      }
    }
  }

  private interface Call {
    Object run() throws Exception;
  }

  private interface Step {
    void run() throws Exception;
  }

  private record Outcome(@Nullable Throwable error, boolean interruptedAfter) {}

  /** Runs {@code call} on a new thread, interrupts it once {@code before} returns. */
  private static Outcome runInterrupted(Call call, Step before) throws Exception {
    AtomicReference<@Nullable Throwable> error = new AtomicReference<>();
    AtomicReference<Boolean> flag = new AtomicReference<>(false);
    Thread t =
        new Thread(
            () -> {
              try {
                call.run();
              } catch (Throwable e) {
                error.set(e);
              }
              flag.set(Thread.currentThread().isInterrupted());
            },
            "test-interrupted-caller");
    t.setDaemon(true);
    t.start();
    before.run();
    t.interrupt();
    t.join(10_000);
    assertThat(t.isAlive()).isFalse();
    return new Outcome(error.get(), flag.get());
  }

  /**
   * A minimal HTTP/1.1 server on the loopback address: it records every request with the connection
   * it came on, keeps connections alive and closes one that is idle for {@code idleCloseMillis}
   * between requests.
   */
  static final class RawServer implements AutoCloseable {

    /** One request as received. Header names are lower case. */
    record Seen(
        int connection,
        String method,
        String target,
        String protocol,
        Map<String, List<String>> headers,
        byte[] body,
        boolean complete) {
      @Nullable String header(String name) {
        List<String> values = headers.get(name);
        return values == null ? null : values.get(0);
      }
    }

    /** Answers one request; returns whether to keep the connection open for the next one. */
    interface Handler {
      boolean handle(Seen request, Socket socket, OutputStream out) throws Exception;
    }

    final List<Seen> seen = new CopyOnWriteArrayList<>();
    final AtomicInteger connections = new AtomicInteger();
    private final ServerSocket listener;
    private final Handler handler;
    private final int idleCloseMillis;
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private final CountDownLatch closed = new CountDownLatch(1);

    RawServer(Handler handler) throws IOException {
      this(handler, 30_000);
    }

    RawServer(Handler handler, int idleCloseMillis) throws IOException {
      this.handler = handler;
      this.idleCloseMillis = idleCloseMillis;
      this.listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
      Thread acceptor = new Thread(this::accept, "test-raw-server-accept");
      acceptor.setDaemon(true);
      acceptor.start();
    }

    URI uri(String path) {
      return NetworkGuard.checkedUri("http://127.0.0.1:" + listener.getLocalPort() + path);
    }

    void awaitRequests(int count) {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (seen.size() < count) {
        if (System.nanoTime() - deadline > 0) {
          throw new AssertionError("server saw " + seen.size() + " requests, not " + count);
        }
        sleep(10);
      }
    }

    static Handler ok(String body) {
      return (req, socket, out) -> {
        respond(out, 200, Map.of("Content-Type", "application/json"), utf8(body));
        return true;
      };
    }

    static Handler delayedOk(long millis) {
      return (req, socket, out) -> {
        Thread.sleep(millis);
        respond(out, 200, Map.of(), utf8("{}"));
        return true;
      };
    }

    static Handler holdUntil(CountDownLatch release) {
      return (req, socket, out) -> {
        assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
        respond(out, 200, Map.of(), utf8("{}"));
        return true;
      };
    }

    /** Never answers: reads until the client or the server closes the connection. */
    static Handler neverAnswer() {
      return (req, socket, out) -> {
        socket.setSoTimeout(0);
        InputStream raw = socket.getInputStream();
        while (raw.read() != -1) {
          // discard
        }
        return false;
      };
    }

    static void respond(OutputStream out, int status, Map<String, String> headers, byte[] body)
        throws IOException {
      StringBuilder head = new StringBuilder("HTTP/1.1 ").append(status).append(" X\r\n");
      for (Map.Entry<String, String> h : headers.entrySet()) {
        head.append(h.getKey()).append(": ").append(h.getValue()).append("\r\n");
      }
      head.append("Content-Length: ").append(body.length).append("\r\n\r\n");
      out.write(head.toString().getBytes(StandardCharsets.US_ASCII));
      out.write(body);
      out.flush();
    }

    private static byte[] utf8(String s) {
      return s.getBytes(StandardCharsets.UTF_8);
    }

    private void accept() {
      while (!listener.isClosed()) {
        Socket socket;
        try {
          socket = listener.accept();
        } catch (IOException e) {
          return;
        }
        int id = connections.incrementAndGet();
        open.add(socket);
        Thread t = new Thread(() -> serve(socket, id), "test-raw-server-" + id);
        t.setDaemon(true);
        t.start();
      }
    }

    private void serve(Socket socket, int id) {
      try (socket) {
        socket.setSoTimeout(idleCloseMillis);
        InputStream in = new BufferedInputStream(socket.getInputStream());
        OutputStream out = socket.getOutputStream();
        while (true) {
          String requestLine;
          try {
            requestLine = readLine(in);
          } catch (SocketTimeoutException idle) {
            return; // idle keep-alive connection: close it
          }
          if (requestLine == null || requestLine.isEmpty()) {
            return;
          }
          String[] parts = requestLine.split(" ", 3);
          Map<String, List<String>> headers = new LinkedHashMap<>();
          String line;
          while ((line = readLine(in)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            headers
                .computeIfAbsent(
                    line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                    k -> new ArrayList<>())
                .add(line.substring(colon + 1).trim());
          }
          List<String> length = headers.get("content-length");
          int declared = length == null ? 0 : Integer.parseInt(length.get(0));
          byte[] body = in.readNBytes(declared); // fewer bytes when the client gave up
          boolean complete = body.length == declared;
          Seen request =
              new Seen(
                  id,
                  parts[0],
                  parts[1],
                  parts.length > 2 ? parts[2] : "",
                  headers,
                  body,
                  complete);
          seen.add(request);
          if (!complete || !handler.handle(request, socket, out)) {
            return; // a cut-short request is never answered (no server would process it)
          }
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } catch (Exception e) {
        // the connection ended
      } finally {
        open.remove(socket);
      }
    }

    private static @Nullable String readLine(InputStream in) throws IOException {
      ByteArrayOutputStream line = new ByteArrayOutputStream();
      int b;
      while ((b = in.read()) != -1) {
        if (b == '\n') {
          String s = line.toString(StandardCharsets.ISO_8859_1);
          return s.endsWith("\r") ? s.substring(0, s.length() - 1) : s;
        }
        line.write(b);
      }
      return line.size() == 0 ? null : line.toString(StandardCharsets.ISO_8859_1);
    }

    /** Closes the listening socket only: new connections are refused, open ones stay. */
    void stopAccepting() throws IOException {
      listener.close();
    }

    @Override
    public void close() throws IOException {
      closed.countDown();
      listener.close();
      for (Socket s : open) {
        s.close();
      }
    }
  }
}
