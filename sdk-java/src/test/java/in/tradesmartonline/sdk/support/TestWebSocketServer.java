package in.tradesmartonline.sdk.support;

import in.tradesmartonline.sdk.impl.json.JsonReader;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * A minimal loopback WebSocket server (RFC 6455) for the stream tests: the opening handshake (every
 * header value recorded), text and binary frames (fragmented ones too), ping/pong, the closing
 * handshake (one close frame per side), and scripted replies. Server frames are unmasked; a client
 * frame must be masked, and an unmasked one ends the connection and counts in {@link
 * #protocolErrors()}. It binds {@code 127.0.0.1} on a free port and its URL goes through {@link
 * NetworkGuard#checkedUri}. Every thread it starts is a daemon.
 *
 * <p>Typical use: {@code server.onText(TestWebSocketServer.autoAck())} answers the connect frame
 * with {@code {"t":"ak","s":"Ok"}} and each heartbeat with {@code {"t":"hk"}}; a test then inspects
 * {@link #peer(int)} (one per accepted connection, in order) for the handshake headers and the text
 * messages it received.
 */
public final class TestWebSocketServer implements AutoCloseable {

  private static final String ACCEPT_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
  private static final int MAX_HANDSHAKE = 64 * 1024;

  /** The default wait: generous, since a loaded host can stall these threads for seconds. */
  private static final Duration WAIT = Duration.ofSeconds(20);

  private static final AtomicInteger THREADS = new AtomicInteger();

  private final ServerSocket server;
  private final List<Peer> peers = new CopyOnWriteArrayList<>();
  private final List<Socket> sockets = new CopyOnWriteArrayList<>();
  private final ReentrantLock lock = new ReentrantLock();
  private final Condition changed = lock.newCondition();
  private final AtomicInteger handshakes = new AtomicInteger();
  private final AtomicInteger protocolErrors = new AtomicInteger();
  private volatile BiConsumer<Peer, String> onText = (peer, text) -> {};
  private volatile Consumer<Peer> onConnect = peer -> {};
  private volatile int refuseStatus;
  private volatile boolean answerClose = true;
  private volatile boolean closed;

  private TestWebSocketServer(ServerSocket server) {
    this.server = server;
  }

  /** Starts a server on {@code 127.0.0.1} and a free port. */
  public static TestWebSocketServer start() {
    try {
      ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
      TestWebSocketServer server = new TestWebSocketServer(socket);
      daemon("test-ws-accept", server::acceptLoop).start();
      return server;
    } catch (IOException e) {
      throw new IllegalStateException("could not start the test WebSocket server", e);
    }
  }

  /** The URL to connect to: {@code ws://127.0.0.1:<port>/NorenWSAPI/}. */
  public URI uri() {
    return NetworkGuard.checkedUri(url());
  }

  /** {@link #uri()} as text. */
  public String url() {
    return "ws://127.0.0.1:" + server.getLocalPort() + "/NorenWSAPI/";
  }

  /** The port bound. */
  public int port() {
    return server.getLocalPort();
  }

  /** Called with every text message received (on the connection's thread), after it is recorded. */
  public TestWebSocketServer onText(BiConsumer<Peer, String> handler) {
    this.onText = handler;
    return this;
  }

  /** Called once per accepted connection, after the handshake and before any frame is read. */
  public TestWebSocketServer onConnect(Consumer<Peer> handler) {
    this.onConnect = handler;
    return this;
  }

  /**
   * Answers later handshakes with {@code status} (and closes the connection) instead of {@code
   * 101}; {@code 0} accepts them again.
   */
  public void refuseHandshakes(int status) {
    this.refuseStatus = status;
  }

  /** Whether a client's close frame is answered (default) or ignored (the client must time out). */
  public void answerCloseFrames(boolean answer) {
    this.answerClose = answer;
  }

  /** Handshake requests seen, refused ones included. */
  public int handshakeCount() {
    return handshakes.get();
  }

  /** Client frames that broke RFC 6455 (an unmasked frame); each ended its connection. */
  public int protocolErrors() {
    return protocolErrors.get();
  }

  /** The accepted connections so far, in order. */
  public List<Peer> peers() {
    return List.copyOf(peers);
  }

  /** The {@code index}-th accepted connection (0-based), waiting up to 20 s for it. */
  public Peer peer(int index) {
    return peer(index, WAIT);
  }

  /** The {@code index}-th accepted connection (0-based), waiting up to {@code timeout}. */
  public Peer peer(int index, Duration timeout) {
    await(() -> peers.size() > index, timeout, "connection " + index);
    return peers.get(index);
  }

  /** Waits until {@code condition} holds (re-checked on every server event and every 20 ms). */
  public void await(BooleanSupplier condition, Duration timeout, String what) {
    long deadline = System.nanoTime() + timeout.toNanos();
    lock.lock();
    try {
      while (!condition.getAsBoolean()) {
        long left = deadline - System.nanoTime();
        if (left <= 0) {
          throw new AssertionError(
              "timed out waiting for "
                  + what
                  + "; peers "
                  + peers.stream().map(Peer::describe).toList()
                  + "\nthreads:\n"
                  + threadDump());
        }
        changed.awaitNanos(Math.min(left, TimeUnit.MILLISECONDS.toNanos(20)));
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted waiting for " + what, e);
    } finally {
      lock.unlock();
    }
  }

  @Override
  public void close() {
    closed = true;
    try {
      server.close();
    } catch (IOException ignored) {
      // closing anyway
    }
    for (Socket socket : sockets) {
      closeQuietly(socket);
    }
  }

  /**
   * The stacks of the JDK WebSocket ({@code HttpClient-*}), SDK ({@code tradesmart-*}) and
   * test-server ({@code test-ws-*}) threads, for a timeout message.
   */
  public static String threadDump() {
    StringBuilder out = new StringBuilder();
    for (Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
      String name = entry.getKey().getName();
      if (name.startsWith("HttpClient")
          || name.startsWith("tradesmart")
          || name.startsWith("test-ws")) {
        out.append(name).append(' ').append(entry.getKey().getState()).append('\n');
        StackTraceElement[] stack = entry.getValue();
        for (int i = 0; i < Math.min(stack.length, 14); i++) {
          out.append("    at ").append(stack[i]).append('\n');
        }
      }
    }
    return out.toString();
  }

  /** Replies {@code ak} with {@code s = "Ok"} to the connect frame and {@code hk} to heartbeats. */
  public static BiConsumer<Peer, String> autoAck() {
    return ackWith("Ok");
  }

  /**
   * Replies {@code ak} with the given {@code s} to the connect frame and {@code hk} to heartbeats.
   */
  public static BiConsumer<Peer, String> ackWith(String status) {
    return (peer, text) -> {
      String t = typeOf(text);
      if ("a".equals(t)) {
        peer.send("{\"t\":\"ak\",\"uid\":\"TEST1\",\"s\":\"" + status + "\"}");
      } else if ("h".equals(t)) {
        peer.send("{\"t\":\"hk\",\"ft\":\"1730966400\"}");
      }
    };
  }

  /** The {@code t} of a JSON object message, or {@code null}. */
  public static @Nullable String typeOf(String text) {
    try {
      Object parsed = JsonReader.parse(text);
      if (parsed instanceof Map<?, ?> map && map.get("t") instanceof String t) {
        return t;
      }
    } catch (RuntimeException ignored) {
      // not JSON
    }
    return null;
  }

  private void signal() {
    lock.lock();
    try {
      changed.signalAll();
    } finally {
      lock.unlock();
    }
  }

  private void acceptLoop() {
    while (!closed) {
      Socket socket;
      try {
        socket = server.accept();
      } catch (IOException e) {
        return; // closed
      }
      sockets.add(socket);
      daemon("test-ws-peer-" + THREADS.incrementAndGet(), () -> serve(socket)).start();
    }
  }

  private void serve(Socket socket) {
    Peer peer = null;
    try {
      socket.setTcpNoDelay(true);
      InputStream in = new BufferedInputStream(socket.getInputStream());
      OutputStream out = socket.getOutputStream();
      String request = readHandshake(in);
      handshakes.incrementAndGet();
      List<String> lines = List.of(request.split("\r\n"));
      Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
      for (String line : lines.subList(1, lines.size())) {
        int colon = line.indexOf(':');
        if (colon > 0) {
          headers
              .computeIfAbsent(line.substring(0, colon).trim(), name -> new ArrayList<>())
              .add(line.substring(colon + 1).trim());
        }
      }
      int refuse = refuseStatus;
      if (refuse != 0) {
        out.write(
            ("HTTP/1.1 " + refuse + " Refused\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        out.flush();
        signal();
        return;
      }
      List<String> keys = headers.getOrDefault("Sec-WebSocket-Key", List.of());
      String key = keys.isEmpty() ? "" : keys.get(0);
      out.write(
          ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                  + "Sec-WebSocket-Accept: "
                  + accept(key)
                  + "\r\n\r\n")
              .getBytes(StandardCharsets.US_ASCII));
      out.flush();
      peer = new Peer(socket, out, lines.get(0), headers);
      peers.add(peer);
      signal();
      onConnect.accept(peer);
      peer.readLoop(in);
    } catch (IOException | RuntimeException e) {
      // the connection ended
    } finally {
      if (peer != null) {
        peer.note("ended");
        peer.ended = true;
      }
      closeQuietly(socket);
      signal();
    }
  }

  private static String readHandshake(InputStream in) throws IOException {
    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    int matched = 0;
    byte[] end = {'\r', '\n', '\r', '\n'};
    while (matched < 4) {
      int b = in.read();
      if (b < 0) {
        throw new EOFException("handshake ended early");
      }
      buffer.write(b);
      matched = b == end[matched] ? matched + 1 : (b == '\r' ? 1 : 0);
      if (buffer.size() > MAX_HANDSHAKE) {
        throw new IOException("handshake too long");
      }
    }
    return buffer.toString(StandardCharsets.ISO_8859_1);
  }

  private static String accept(String key) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-1")
              .digest((key + ACCEPT_GUID).getBytes(StandardCharsets.US_ASCII));
      return Base64.getEncoder().encodeToString(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static Thread daemon(String name, Runnable body) {
    Thread thread = new Thread(body, name);
    thread.setDaemon(true);
    return thread;
  }

  private static void closeQuietly(Socket socket) {
    try {
      socket.close();
    } catch (IOException ignored) {
      // already closed
    }
  }

  /** One accepted connection. Thread-safe. */
  public final class Peer {

    private final Socket socket;
    private final OutputStream out;
    private final String requestLine;
    private final Map<String, List<String>> headers;
    private final ReentrantLock writeLock = new ReentrantLock();
    private final List<String> texts = new CopyOnWriteArrayList<>();
    private final long openedNanos = System.nanoTime();
    private final List<String> timeline = new CopyOnWriteArrayList<>(); // for timeout messages
    private final AtomicInteger pongs = new AtomicInteger();
    private volatile @Nullable Integer closeCode;
    private volatile boolean closeReceived;
    private volatile boolean closeSent;
    private volatile boolean ended;

    Peer(Socket socket, OutputStream out, String requestLine, Map<String, List<String>> headers) {
      this.socket = socket;
      this.out = out;
      this.requestLine = requestLine;
      this.headers = headers;
    }

    /** The request line, such as {@code GET /NorenWSAPI/ HTTP/1.1}. */
    public String requestLine() {
      return requestLine;
    }

    /** The first value of a handshake header (any case), or {@code null}. */
    public @Nullable String header(String name) {
      List<String> values = headers.get(name);
      return values == null || values.isEmpty() ? null : values.get(0);
    }

    /** Every value of a handshake header (any case), in order; empty when absent. */
    public List<String> headers(String name) {
      return List.copyOf(headers.getOrDefault(name, List.of()));
    }

    /** The text messages received so far, in order. */
    public List<String> texts() {
      return List.copyOf(texts);
    }

    /** The text messages received so far whose {@code t} is {@code type}. */
    public List<String> textsOfType(String type) {
      List<String> out = new ArrayList<>();
      for (String text : texts) {
        if (type.equals(typeOf(text))) {
          out.add(text);
        }
      }
      return out;
    }

    /** Waits up to 20 s until at least {@code count} text messages were received; returns them. */
    public List<String> awaitTexts(int count) {
      return awaitTexts(count, WAIT);
    }

    /** Waits until at least {@code count} text messages were received; returns them. */
    public List<String> awaitTexts(int count, Duration timeout) {
      await(() -> texts.size() >= count, timeout, count + " text message(s)");
      return texts();
    }

    /** Waits up to 20 s until the TCP connection has ended. */
    public void awaitEnded() {
      await(() -> ended, WAIT, "the connection to end");
    }

    /** Whether the TCP connection has ended. */
    public boolean ended() {
      return ended;
    }

    /** Whether the client sent a close frame. */
    public boolean closeReceived() {
      return closeReceived;
    }

    /** The status code of the client's close frame, or {@code null}. */
    public @Nullable Integer closeCode() {
      return closeCode;
    }

    /** Pong frames received. */
    public int pongs() {
      return pongs.get();
    }

    /** Sends a text frame (unless the connection has ended). */
    public void send(String text) {
      note("sent " + typeOf(text));
      write(0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * What happened on this connection, in order, with the milliseconds since the handshake: each
     * text received or sent (by its {@code t}), close frames and the end. For timeout messages, so
     * that a flaky wait shows which side was late.
     */
    public String describe() {
      return toString() + (ended ? " ended" : " open") + " " + timeline;
    }

    private void note(String what) {
      timeline.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - openedNanos) + "ms " + what);
    }

    /** Sends a text message as two frames: a text frame and a continuation frame. */
    public void sendFragmented(String first, String second) {
      writeFrame(false, 0x1, first.getBytes(StandardCharsets.UTF_8));
      writeFrame(true, 0x0, second.getBytes(StandardCharsets.UTF_8));
    }

    /** Sends a binary frame holding {@code text} as UTF-8. */
    public void sendBinary(String text) {
      write(0x2, text.getBytes(StandardCharsets.UTF_8));
    }

    /** Sends a ping frame. */
    public void ping() {
      write(0x9, "probe".getBytes(StandardCharsets.US_ASCII));
    }

    /**
     * Sends a close frame with {@code code} (once); the connection ends when the client answers.
     */
    public void sendClose(int code) {
      if (!closeSent) {
        closeSent = true;
        write(0x8, new byte[] {(byte) (code >>> 8), (byte) code});
      }
    }

    /** Drops the TCP connection without a close frame. */
    public void drop() {
      closeQuietly(socket);
    }

    private void write(int opcode, byte[] payload) {
      writeFrame(true, opcode, payload);
    }

    private void writeFrame(boolean fin, int opcode, byte[] payload) {
      writeLock.lock();
      try {
        if (ended) {
          return;
        }
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write((fin ? 0x80 : 0) | opcode);
        int length = payload.length;
        if (length < 126) {
          frame.write(length);
        } else if (length < 65536) {
          frame.write(126);
          frame.write(length >>> 8);
          frame.write(length);
        } else {
          frame.write(127);
          for (int shift = 56; shift >= 0; shift -= 8) {
            frame.write((int) ((long) length >>> shift));
          }
        }
        frame.write(payload, 0, length);
        out.write(frame.toByteArray());
        out.flush();
      } catch (IOException e) {
        // the connection is gone; the test sees it through ended()
      } finally {
        writeLock.unlock();
      }
    }

    private void readLoop(InputStream in) throws IOException {
      ByteArrayOutputStream message = new ByteArrayOutputStream();
      while (true) {
        int first = readByte(in);
        int second = readByte(in);
        boolean fin = (first & 0x80) != 0;
        int opcode = first & 0x0f;
        boolean masked = (second & 0x80) != 0;
        long length = second & 0x7f;
        if (length == 126) {
          length = ((long) readByte(in) << 8) | readByte(in);
        } else if (length == 127) {
          length = 0;
          for (int i = 0; i < 8; i++) {
            length = (length << 8) | readByte(in);
          }
        }
        if (!masked) {
          // RFC 6455 5.1: a client must mask every frame; the server closes the connection.
          protocolErrors.incrementAndGet();
          throw new IOException("unmasked client frame");
        }
        byte[] mask = new byte[4];
        readFully(in, mask);
        byte[] payload = new byte[Math.toIntExact(length)];
        readFully(in, payload);
        for (int i = 0; i < payload.length; i++) {
          payload[i] ^= mask[i % 4];
        }
        switch (opcode) {
          case 0x0, 0x1, 0x2 -> {
            message.write(payload, 0, payload.length);
            if (fin) {
              String text = message.toString(StandardCharsets.UTF_8);
              message.reset();
              note("received " + typeOf(text));
              texts.add(text);
              signal();
              try {
                onText.accept(this, text);
              } catch (RuntimeException e) {
                // a scripted reply failed; keep reading
              }
            }
          }
          case 0x8 -> {
            note("received close");
            closeReceived = true;
            if (payload.length >= 2) {
              closeCode = ((payload[0] & 0xff) << 8) | (payload[1] & 0xff);
            }
            signal();
            if (closeSent) {
              return; // the client answered our close: the handshake is complete
            }
            if (answerClose) {
              closeSent = true;
              write(0x8, payload.length >= 2 ? new byte[] {payload[0], payload[1]} : new byte[0]);
              return;
            }
          }
          case 0x9 -> write(0xA, payload);
          case 0xA -> {
            pongs.incrementAndGet();
            signal();
          }
          default -> throw new IOException("unexpected opcode " + opcode);
        }
      }
    }

    private int readByte(InputStream in) throws IOException {
      int b = in.read();
      if (b < 0) {
        throw new EOFException();
      }
      return b;
    }

    private void readFully(InputStream in, byte[] into) throws IOException {
      int done = 0;
      while (done < into.length) {
        int n = in.read(into, done, into.length - done);
        if (n < 0) {
          throw new EOFException();
        }
        done += n;
      }
    }

    @Override
    public String toString() {
      return "Peer[" + requestLine.toLowerCase(Locale.ROOT) + ", texts=" + texts.size() + "]";
    }
  }
}
