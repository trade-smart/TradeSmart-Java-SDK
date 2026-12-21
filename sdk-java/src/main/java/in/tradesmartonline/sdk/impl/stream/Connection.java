package in.tradesmartonline.sdk.impl.stream;

import in.tradesmartonline.sdk.errors.NetworkException;
import in.tradesmartonline.sdk.impl.call.Scheduler;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.models.ConnectAck;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;

/**
 * One WebSocket of a stream ({@code java.net.http.WebSocket}) and what is known about it: the
 * connect acknowledgement, whether it is lost, and when its last frame arrived.
 *
 * <p>The listener only assembles frames and hands each complete one to {@link Events#onFrame},
 * which parses and enqueues (the reader is never blocked by user code); then it asks for the next
 * frame. Sends are queued in order on one chain (the JDK allows one outstanding send) and every JDK
 * send call is made on the stream's executor ({@code thenComposeAsync}), never on the caller's
 * thread and never under a lock. A send that fails because the socket is gone is skipped with a
 * DEBUG line. No frame is ever logged.
 *
 * <p>Closing: {@link #closeGracefully} lets the sends already queued go first, then sends the close
 * frame; new sends are refused from then on. A close frame from the server is answered by the JDK
 * once {@link #onClose} returns, so that path does not abort the socket at once ({@link
 * #closedByPeer()}).
 */
final class Connection implements WebSocket.Listener {

  /** What the connection reports to the engine. */
  interface Events {
    /** One complete text frame (a binary one decoded as UTF-8), on the listener's thread. */
    void onFrame(Connection connection, String text);

    /**
     * The socket was closed by the peer or failed; not called after {@link #abort()} or {@link
     * #closeGracefully}. Called on the listener's thread: the engine must not abort a socket the
     * peer closed before the JDK has answered its close frame.
     */
    void onLost(Connection connection);
  }

  private final Events events;
  private final SdkLog log;
  private final Executor executor;
  private final ReentrantLock sendLock = new ReentrantLock();
  private final CompletableFuture<ConnectAck> ack = new CompletableFuture<>();
  private final CompletableFuture<Void> lost = new CompletableFuture<>();
  private final AtomicBoolean dropped = new AtomicBoolean();
  private final StringBuilder text = new StringBuilder(); // listener thread only
  private final ByteArrayOutputStream bytes = new ByteArrayOutputStream(); // listener thread only
  private final long maxMessageBytes;
  private long messageBytes; // UTF-8 bytes of the message being assembled; listener thread only
  private CompletableFuture<?> tail = CompletableFuture.completedFuture(null); // under sendLock
  private volatile boolean closing; // a graceful close started; written under sendLock
  private volatile boolean closedByPeer;
  private volatile boolean closedNormally;
  private volatile boolean oversized;
  private volatile @Nullable WebSocket socket;
  private final LongSupplier ticker;
  private volatile long lastFrameNanos;

  /**
   * @param maxMessageBytes {@code max_stream_message_bytes}: a message (all its fragments) of more
   *     UTF-8 bytes than this drops the connection ({@link #oversized()})
   * @param ticker the monotonic time ({@link Scheduler#nanoTime()} of the engine) of {@link
   *     #lastFrameNanos()}
   */
  Connection(
      Events events, SdkLog log, Executor executor, int maxMessageBytes, LongSupplier ticker) {
    this.events = events;
    this.log = log;
    this.executor = executor;
    this.maxMessageBytes = maxMessageBytes;
    this.ticker = ticker;
    this.lastFrameNanos = ticker.getAsLong();
  }

  /**
   * Opens the socket: the handshake carries {@code User-Agent}, and fails after {@code timeout}.
   *
   * @return completes with the socket once open (an exception from the JDK otherwise)
   */
  CompletableFuture<WebSocket> open(HttpClient http, URI uri, String userAgent, Duration timeout) {
    return http.newWebSocketBuilder()
        .header("User-Agent", userAgent)
        .connectTimeout(timeout)
        .buildAsync(uri, this);
  }

  /**
   * Records the socket the handshake produced (the JDK also hands it to {@link #onOpen}, which
   * normally runs first); a socket of a connection dropped meanwhile is aborted.
   */
  void attach(WebSocket webSocket) {
    socket = webSocket;
    if (dropped.get()) {
      webSocket.abort();
      lost.complete(null);
    }
  }

  /** The {@code ak} received on this socket, or else lost: fails with {@link NetworkException}. */
  CompletableFuture<ConnectAck> ackOrLost() {
    CompletableFuture<ConnectAck> out = new CompletableFuture<>();
    CompletableFuture<?> unusedAck = ack.thenAccept(out::complete); // never fails
    CompletableFuture<?> unusedLost =
        lost.thenRun(
            () ->
                out.completeExceptionally(
                    new NetworkException("WebSocket closed during authentication")));
    return out;
  }

  /** Records the {@code ak}; a later one is ignored. */
  void acknowledge(ConnectAck message) {
    ack.complete(message);
  }

  /** Whether the socket is gone (closed by either side, failed or aborted). */
  boolean isLost() {
    return lost.isDone();
  }

  /**
   * Whether the server sent a close frame that this side had not asked for: the JDK answers it
   * after {@link #onClose} returns, so the socket must not be aborted at once.
   */
  boolean closedByPeer() {
    return closedByPeer;
  }

  /** Whether the close frame of {@link #closedByPeer()} had the code 1000, a normal close. */
  boolean closedNormally() {
    return closedNormally;
  }

  /**
   * Whether this connection was dropped for a message over {@code max_stream_message_bytes}: it
   * never counts as a connection that held (the reconnect budget is not refilled).
   */
  boolean oversized() {
    return oversized;
  }

  /** Runs {@code action} once the socket is gone (at once when it already is). */
  void whenLost(Runnable action) {
    CompletableFuture<?> unused = lost.thenRun(action);
  }

  /** When the last complete data frame arrived (the ticker's nanoseconds). */
  long lastFrameNanos() {
    return lastFrameNanos;
  }

  /** Restarts the silence clock (when the connection becomes CONNECTED). */
  void markFrame(long nanos) {
    lastFrameNanos = nanos;
  }

  /**
   * Queues {@code frame} after every earlier send; never blocks and never throws. Refused (DEBUG)
   * once a graceful close started or the socket was dropped.
   */
  void send(String frame) {
    sendLock.lock();
    try {
      if (closing || dropped.get()) {
        log.debug("send skipped: connection closing");
        return;
      }
      tail =
          tail.handle((ignored, error) -> null)
              .thenComposeAsync(ignored -> sendNow(frame), executor)
              .whenComplete(
                  (ignored, error) -> {
                    if (error != null) {
                      log.debug("send skipped: connection closed");
                    }
                  });
    } finally {
      sendLock.unlock();
    }
  }

  /** The JDK send, on the executor; a dropped socket fails it. */
  private CompletableFuture<?> sendNow(String frame) {
    WebSocket ws = socket;
    if (ws == null || dropped.get()) {
      return CompletableFuture.failedFuture(new IOException("not open"));
    }
    return ws.sendText(frame, true);
  }

  /**
   * Closes the socket with a closing handshake (status 1000) after the sends already queued (they
   * go first); a peer that does not answer within {@code timeout} is disconnected (§9.7, {@code
   * CLOSE_TIMEOUT}). No send is accepted afterwards.
   *
   * @return completes once the socket is gone
   */
  CompletableFuture<Void> closeGracefully(Duration timeout, Scheduler scheduler) {
    WebSocket ws = socket;
    if (ws == null || lost.isDone()) {
      abort(); // not open (yet): nothing to say goodbye to
      return lost.thenApply(ignored -> null);
    }
    sendLock.lock();
    try {
      if (closing || dropped.get()) {
        return lost.thenApply(ignored -> null); // already closing (or aborted)
      }
      closing = true;
      tail =
          tail.handle((ignored, error) -> null)
              .thenComposeAsync(ignored -> ws.sendClose(WebSocket.NORMAL_CLOSURE, ""), executor)
              .whenComplete(
                  (ignored, error) -> {
                    if (error != null) {
                      abort();
                    }
                  });
    } finally {
      sendLock.unlock();
    }
    Future<?> timer = null;
    try {
      timer = scheduler.schedule(this::abort, timeout.toNanos());
    } catch (RejectedExecutionException e) {
      abort(); // the scheduler has stopped: no time to wait
    }
    Future<?> scheduled = timer;
    return lost.whenComplete(
            (ignored, error) -> {
              if (scheduled != null) {
                scheduled.cancel(false);
              }
              WebSocket current = socket;
              if (current != null) {
                current.abort(); // both closes are done: release the TCP connection at once
              }
            })
        .thenApply(ignored -> null);
  }

  /** Drops the socket at once (idempotent); the engine is not told. */
  void abort() {
    dropped.set(true);
    WebSocket ws = socket;
    if (ws != null) {
      ws.abort();
    }
    lost.complete(null);
  }

  // --- WebSocket.Listener (called one at a time by the JDK)

  @Override
  public void onOpen(WebSocket webSocket) {
    socket = webSocket;
    if (dropped.get()) {
      webSocket.abort(); // closed while the handshake was running
      lost.complete(null);
      return;
    }
    webSocket.request(1);
  }

  @Override
  public @Nullable CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
    if (oversized || tooLarge(utf8Length(data))) {
      return null; // dropped: nothing more is read
    }
    text.append(data);
    if (last) {
      String frame = text.toString();
      text.setLength(0);
      messageBytes = 0;
      deliver(frame);
    }
    webSocket.request(1);
    return null;
  }

  @Override
  public @Nullable CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
    if (oversized || tooLarge(data.remaining())) {
      return null; // dropped: nothing more is read
    }
    byte[] chunk = new byte[data.remaining()];
    data.get(chunk);
    bytes.write(chunk, 0, chunk.length);
    if (last) {
      String frame = bytes.toString(StandardCharsets.UTF_8); // invalid bytes become U+FFFD
      bytes.reset();
      messageBytes = 0;
      deliver(frame);
    }
    webSocket.request(1);
    return null;
  }

  /**
   * Counts {@code more} bytes of the message being assembled; past {@code max_stream_message_bytes}
   * the part kept is discarded, one WARN names the limit (never the content), and the connection is
   * reported lost (the engine reconnects as after any loss) and dropped.
   *
   * @return whether the message is too large
   */
  private boolean tooLarge(long more) {
    messageBytes += more;
    if (messageBytes <= maxMessageBytes) {
      return false;
    }
    oversized = true;
    text.setLength(0);
    text.trimToSize();
    bytes.reset();
    log.warn(
        "WebSocket message over max_stream_message_bytes ({} bytes); closing the connection",
        maxMessageBytes);
    lose(); // tells the engine first (it is not told once the socket is dropped)
    abort();
    return true;
  }

  /** The UTF-8 length of {@code data} (a surrogate pair is 4 bytes), without encoding it. */
  private static long utf8Length(CharSequence data) {
    long n = 0;
    for (int i = 0; i < data.length(); i++) {
      char c = data.charAt(i);
      n += c < 0x80 ? 1 : c < 0x800 || Character.isSurrogate(c) ? 2 : 3;
    }
    return n;
  }

  @Override
  public @Nullable CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
    log.debug("WebSocket closed by the server (status {})", statusCode);
    if (!closing) {
      closedNormally = statusCode == WebSocket.NORMAL_CLOSURE;
      closedByPeer = true; // not the answer to our own close
    }
    lose();
    return null; // the JDK answers the close frame once this returns
  }

  @Override
  public void onError(WebSocket webSocket, Throwable error) {
    log.debug("WebSocket failed: {}", error.getClass().getSimpleName());
    lose();
  }

  private void deliver(String frame) {
    if (dropped.get()) {
      return;
    }
    lastFrameNanos = ticker.getAsLong();
    try {
      events.onFrame(this, frame);
    } catch (RuntimeException e) {
      log.error("stream reader failed: {}", e.getClass().getSimpleName());
    }
  }

  private void lose() {
    lost.complete(null);
    if (!closing && !dropped.get()) {
      events.onLost(this);
    }
  }
}
