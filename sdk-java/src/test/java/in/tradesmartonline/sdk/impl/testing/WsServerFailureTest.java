package in.tradesmartonline.sdk.impl.testing;

import static in.tradesmartonline.sdk.impl.testing.WsServerProtocolTest.RFC_KEY;
import static in.tradesmartonline.sdk.impl.testing.WsServerProtocolTest.assertEnds;
import static in.tradesmartonline.sdk.impl.testing.WsServerProtocolTest.handshake;
import static in.tradesmartonline.sdk.impl.testing.WsServerProtocolTest.head;
import static in.tradesmartonline.sdk.impl.testing.WsServerProtocolTest.masked;
import static in.tradesmartonline.sdk.impl.testing.WsServerProtocolTest.read;
import static in.tradesmartonline.sdk.impl.testing.WsServerProtocolTest.send;
import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.support.NetworkGuard;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The offline broker's stream server when something goes wrong: a failing handler or accept is
 * logged (type only), the listener is bound to {@code 127.0.0.1}, a client that never sends its
 * handshake is cut by a timeout or by {@code close()}, and the Cleaner stops the server.
 */
@Timeout(60)
class WsServerFailureTest {

  private final List<AutoCloseable> open = new ArrayList<>();

  @AfterEach
  void tearDown() throws Exception {
    for (int i = open.size() - 1; i >= 0; i--) {
      open.get(i).close();
    }
  }

  // ------------------------------------------------------------------ helpers

  private WsServer server(CapturedLog log, Duration handshakeTimeout, WsServer.Answers answers) {
    WsServer server =
        new WsServer(new BrokerState("OFFLINE01"), log.log(), handshakeTimeout, answers);
    open.add(server::close);
    return server;
  }

  private WsServer server(CapturedLog log) {
    WsServer server =
        new WsServer(new BrokerState("OFFLINE01"), log.log(), Duration.ofSeconds(10), null);
    open.add(server::close);
    return server;
  }

  private Socket connect(WsServer server) throws IOException {
    URI uri = NetworkGuard.checkedUri(server.start().replace("ws://", "http://"));
    Socket socket = new Socket(uri.getHost(), uri.getPort());
    socket.setSoTimeout(5_000);
    open.add(socket);
    return socket;
  }

  private Socket open(WsServer server) throws IOException {
    Socket socket = connect(server);
    send(socket, handshake(RFC_KEY));
    assertThat(head(socket.getInputStream())).startsWith("HTTP/1.1 101 ");
    return socket;
  }

  private static ServerSocket listener(WsServer server) throws ReflectiveOperationException {
    Field field = WsServer.class.getDeclaredField("listener");
    field.setAccessible(true);
    return (ServerSocket) field.get(server);
  }

  private static void await(BooleanSupplier condition, String what) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for " + what);
      }
      pause(10);
    }
  }

  private static void pause(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  /**
   * The reader threads of {@code server}'s own connections that are blocked in the opening
   * handshake (never another server's: test classes run in parallel in one JVM).
   */
  private static List<Thread> readersInHandshake(WsServer server) {
    List<Thread> out = new ArrayList<>();
    for (Thread reader : server.readersInHandshake()) {
      for (StackTraceElement frame : reader.getStackTrace()) {
        if (frame.getClassName().equals(WsFrames.class.getName())
            && frame.getMethodName().equals("readHandshake")) {
          out.add(reader);
          break;
        }
      }
    }
    return out;
  }

  // ------------------------------------------------------------------ failures are logged

  @Test
  void aFailingHandlerIsLoggedAtWarnWithItsTypeOnlyAndEndsTheConnection() throws IOException {
    CapturedLog log = CapturedLog.create("tradesmart");
    WsServer server =
        server(
            log,
            Duration.ofSeconds(10),
            (session, message) -> {
              throw new IllegalStateException("offline-token-abc123 SBIN-EQ 801.25");
            });
    Socket socket = open(server);
    send(socket, masked(WsFrames.TEXT, true, "{\"t\":\"h\"}"));
    assertEnds(socket.getInputStream());
    await(() -> !log.messages("WARN").isEmpty(), "the WARN line");
    String line = log.messages("WARN").get(0);
    assertThat(line).contains("IllegalStateException");
    assertThat(line).doesNotContain("offline-token").doesNotContain("SBIN").doesNotContain("801");
  }

  @Test
  void anAcceptFailureWhileTheServerIsOpenIsLogged() throws Exception {
    CapturedLog log = CapturedLog.create("tradesmart");
    WsServer server = server(log);
    server.start();
    listener(server).close(); // the accept loop fails while the server is still open
    await(() -> !log.messages("WARN").isEmpty(), "the WARN line");
    assertThat(log.messages("WARN").get(0)).contains("accept").contains("SocketException");
  }

  /**
   * An accept that fails while the listener is still bound (here a timeout set on it) stops the
   * accept loop and closes the listener, so later clients are refused instead of left unanswered.
   *
   * <p>{@code accept()} reads the timeout once, as it starts, and {@code start()} returns as soon
   * as the accept thread is started, so the test cannot know whether that thread already waits in
   * {@code accept()}. If it does (without a timeout), the knock ends that wait and the next {@code
   * accept()} times out; if not, its first {@code accept()} reads the 1 ms timeout and fails
   * before, during or after the knock (which is then refused, reset or accepted). Every order ends
   * in the same failure and the same close.
   */
  @Test
  void aRealAcceptFailureClosesTheListener() throws Exception {
    CapturedLog log = CapturedLog.create("tradesmart");
    WsServer server = server(log);
    URI uri = NetworkGuard.checkedUri(server.start().replace("ws://", "http://"));
    ServerSocket listener = listener(server);
    listener.setSoTimeout(1);
    knock(uri);
    await(() -> !log.messages("WARN").isEmpty(), "the WARN line");
    assertThat(log.messages("WARN").get(0)).contains("accept").contains("SocketTimeoutException");
    await(listener::isClosed, "the listener to close");
  }

  /**
   * Connects and hangs up at once (no handshake). Refused or reset is fine: the listener may close
   * before or during the connect.
   */
  private static void knock(URI uri) throws IOException {
    try {
      new Socket(uri.getHost(), uri.getPort()).close();
    } catch (SocketException e) {
      // ConnectException (refused) or "Connection reset by peer": the accept failed first
    }
  }

  @Test
  void aNormalCloseLogsNoWarning() throws IOException {
    CapturedLog log = CapturedLog.create("tradesmart");
    WsServer server = server(log);
    Socket socket = open(server);
    send(socket, masked(WsFrames.TEXT, true, "{\"t\":\"h\"}"));
    assertThat(read(socket.getInputStream()).text()).contains("hk");
    server.close();
    assertEnds(socket.getInputStream());
    pause(300);
    assertThat(log.messages("WARN")).isEmpty();
  }

  // ------------------------------------------------------------------ 127.0.0.1 only

  @Test
  void theListenerIsBoundTo127001() throws Exception {
    WsServer server = server(CapturedLog.create("tradesmart"));
    String url = server.start();
    InetAddress bound = listener(server).getInetAddress();
    assertThat(bound).isInstanceOf(Inet4Address.class);
    assertThat(bound.getHostAddress()).isEqualTo("127.0.0.1");
    assertThat(url).startsWith("ws://127.0.0.1:" + listener(server).getLocalPort() + "/");
  }

  // ------------------------------------------------------------------ a client that never speaks

  @Test
  void aClientThatNeverSendsItsHandshakeIsCutByCloseAndItsReaderEnds() throws IOException {
    WsServer server = server(CapturedLog.create("tradesmart"));
    Socket silent = connect(server);
    await(() -> readersInHandshake(server).size() == 1, "the reader waiting for the handshake");
    List<Thread> readers = readersInHandshake(server);
    assertThat(readers).hasSize(1);
    server.close();
    assertEnds(silent.getInputStream()); // within the client's 5 s, far below the 10 s timeout
    for (Thread reader : readers) {
      await(() -> !reader.isAlive(), "the reader thread " + reader.getName() + " to end");
    }
  }

  @Test
  void aClientThatNeverSendsItsHandshakeIsCutAfterTheTimeoutAndTheServerStaysOpen()
      throws IOException {
    WsServer server =
        new WsServer(
            new BrokerState("OFFLINE01"),
            CapturedLog.create("tradesmart").log(),
            Duration.ofMillis(200),
            null);
    open.add(server::close);
    Socket silent = connect(server);
    long start = System.nanoTime();
    assertEnds(silent.getInputStream());
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
    Socket speaking = open(server);
    send(speaking, masked(WsFrames.TEXT, true, "{\"t\":\"h\"}"));
    assertThat(read(speaking.getInputStream()).text()).contains("hk");
  }

  @Test
  void theHandshakeTimeoutDoesNotApplyOnceConnected() throws IOException {
    WsServer server =
        new WsServer(
            new BrokerState("OFFLINE01"),
            CapturedLog.create("tradesmart").log(),
            Duration.ofMillis(200),
            null);
    open.add(server::close);
    Socket socket = open(server);
    pause(600); // three handshake timeouts of silence after the 101
    send(socket, masked(WsFrames.TEXT, true, "{\"t\":\"h\"}"));
    assertThat(read(socket.getInputStream()).text()).contains("hk");
  }

  // ------------------------------------------------------------------ the Cleaner

  /** Registers the cleanup of an owner nothing else refers to. */
  private static void registerForAnUnreachableOwner(Path folder, WsServer server) {
    BrokerCleanup.register(new Object(), folder, server);
  }

  @Test
  void theCleanerStopsTheServerAndDeletesTheFolderOnceTheOwnerIsGone() throws IOException {
    Path folder = Files.createTempDirectory("tradesmart-offline-test-");
    Files.writeString(folder.resolve("NSE_symbols.txt"), "synthetic");
    WsServer server = server(CapturedLog.create("tradesmart"));
    Socket connected = open(server);
    registerForAnUnreachableOwner(folder, server);
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (Files.exists(folder) || !server.toString().contains("closed")) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("the Cleaner did not run: " + server + ", " + folder);
      }
      System.gc();
      pause(50);
    }
    assertEnds(connected.getInputStream()); // the server's connections were cut too
  }
}
