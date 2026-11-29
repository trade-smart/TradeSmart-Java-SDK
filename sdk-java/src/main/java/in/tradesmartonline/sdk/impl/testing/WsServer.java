package in.tradesmartonline.sdk.impl.testing;

import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.json.JsonWriter;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import org.jspecify.annotations.Nullable;

/**
 * The offline broker's stream endpoint: a minimal RFC 6455 WebSocket server on {@code 127.0.0.1}
 * and a free port (sdk-behaviour.md §16 "Isolation"), speaking the protocol of {@link
 * StreamRoutes}. Each connection has a reader thread (handshake, masked client frames, text,
 * ping/pong, close) and a writer thread draining one ordered queue, so replies and state events
 * ({@code om}, {@code pm}, {@code tf}, {@code df}) reach a connection in order and a state change
 * never waits for a client. Every thread is a named daemon ({@code tradesmart-offline-stream-*}).
 * It holds the broker's state, never the broker. Not API.
 */
public final class WsServer {

  private static final AtomicInteger IDS = new AtomicInteger();

  private static final byte[] IPV4_LOOPBACK = {127, 0, 0, 1};

  /** How long a new connection may take to send its opening handshake. */
  private static final Duration HANDSHAKE_TIMEOUT = Duration.ofSeconds(10);

  /** Tells a writer thread to close the socket and stop. */
  private static final byte[] END = new byte[0];

  /** What the server answers to a client message (the routes; a test replaces it). */
  @FunctionalInterface
  interface Answers {
    List<Map<String, @Nullable Object>> answer(
        StreamRoutes.Session session, Map<String, ?> message);
  }

  private final BrokerState state;
  private final StreamRoutes routes;
  private final Answers answers;
  private final SdkLog log;
  private final int handshakeTimeoutMillis;
  private final Set<Peer> peers = ConcurrentHashMap.newKeySet();
  private final ReentrantLock lifecycle = new ReentrantLock();

  // Guarded by lifecycle.
  private @Nullable ServerSocket listener;
  private volatile boolean closed;

  /**
   * A server for {@code state}; nothing listens before {@link #start()}.
   *
   * @param state the broker's state
   */
  public WsServer(BrokerState state) {
    this(state, SdkLog.of("tradesmart"), HANDSHAKE_TIMEOUT, null);
  }

  /** A server with its logger, handshake timeout and, for a test, other answers. */
  WsServer(BrokerState state, SdkLog log, Duration handshakeTimeout, @Nullable Answers answers) {
    this.state = Objects.requireNonNull(state, "state");
    this.routes = new StreamRoutes(state);
    this.answers = answers != null ? answers : routes::answer;
    this.log = Objects.requireNonNull(log, "log");
    this.handshakeTimeoutMillis = (int) Math.max(1, handshakeTimeout.toMillis());
  }

  /**
   * Listens on {@code 127.0.0.1} and a free port (the first call), and returns the URL.
   *
   * @return {@code ws://127.0.0.1:<port>/NorenWSAPI/}
   * @throws IllegalStateException once closed
   * @throws UncheckedIOException when no loopback port can be bound
   */
  public String start() {
    lifecycle.lock();
    try {
      if (closed) {
        throw new IllegalStateException("OfflineBroker is closed; create a new one");
      }
      ServerSocket socket = listener;
      if (socket == null) {
        try {
          // 127.0.0.1 itself: getLoopbackAddress() is ::1 when IPv6 addresses are preferred.
          socket = new ServerSocket(0, 50, InetAddress.getByAddress(IPV4_LOOPBACK));
        } catch (IOException e) {
          throw new UncheckedIOException("could not bind a loopback port for the stream", e);
        }
        listener = socket;
        state.addListener(this::push);
        ServerSocket bound = socket;
        daemon("tradesmart-offline-stream-accept-" + IDS.incrementAndGet(), () -> accept(bound))
            .start();
      }
      return "ws://127.0.0.1:" + socket.getLocalPort() + "/NorenWSAPI/";
    } finally {
      lifecycle.unlock();
    }
  }

  /** Answers the next connect frame with {@code s="Not_Ok"} (once). */
  public void refuseNextLogin() {
    routes.refuseNextLogin();
  }

  /**
   * Stops or resumes answering heartbeats.
   *
   * @param value {@code true} to stop answering
   */
  public void silence(boolean value) {
    routes.silence(value);
  }

  /** Cuts every open connection at once (no closing handshake); the clients reconnect. */
  public void dropAll() {
    for (Peer peer : peers) {
      peer.abort();
    }
  }

  /** Stops listening and cuts every connection; its threads end. Idempotent; never blocks. */
  public void close() {
    ServerSocket socket;
    lifecycle.lock();
    try {
      if (closed) {
        return;
      }
      closed = true;
      socket = listener;
    } finally {
      lifecycle.unlock();
    }
    if (socket != null) {
      closeQuietly(socket);
    }
    dropAll();
  }

  /**
   * The reader threads of this server's own connections that are waiting for their opening
   * handshake (a test of the handshake timeout and of {@code close()} reads it; other servers'
   * threads in the same JVM are not counted).
   */
  List<Thread> readersInHandshake() {
    List<Thread> out = new ArrayList<>();
    for (Peer peer : peers) {
      Thread reader = peer.handshakeReader;
      if (reader != null) {
        out.add(reader);
      }
    }
    return out;
  }

  @Override
  public String toString() {
    ServerSocket socket = listener;
    return "WsServer["
        + (closed ? "closed" : socket == null ? "not started" : "port " + socket.getLocalPort())
        + "]";
  }

  // ------------------------------------------------------------------ server threads

  /** A state listener: hands the event to the connections that want it; never blocks. */
  private void push(Map<String, @Nullable Object> event) {
    if (closed) {
      return;
    }
    String text = JsonWriter.write(event);
    for (Peer peer : peers) {
      peer.push(event, text);
    }
  }

  private void accept(ServerSocket socket) {
    while (!closed) {
      Socket connection;
      try {
        connection = socket.accept();
      } catch (IOException e) {
        if (!closed) {
          // Not a close(): the stream server stops accepting; say so (the type only), and close
          // the listener so new clients are refused rather than left waiting.
          log.warn("offline stream server stopped: accept failed ({})", e.getClass().getName());
          closeQuietly(socket);
        }
        return;
      }
      int id = IDS.incrementAndGet();
      daemon("tradesmart-offline-stream-read-" + id, () -> serve(connection, id)).start();
    }
  }

  private void serve(Socket socket, int id) {
    // Registered at once, before the handshake is read or answered: a drop or close() reaches a
    // connection at every step (a client that never speaks too), and a cut fails the read or the
    // write below.
    Peer peer = new Peer(socket);
    peers.add(peer);
    boolean writing = false;
    try {
      if (closed) {
        return; // closed while this connection was accepted
      }
      socket.setTcpNoDelay(true);
      InputStream in = new BufferedInputStream(socket.getInputStream());
      OutputStream out = socket.getOutputStream();
      socket.setSoTimeout(handshakeTimeoutMillis); // a client that never sends its request
      peer.handshakeReader = Thread.currentThread();
      String head = WsFrames.readHandshake(in);
      peer.handshakeReader = null;
      socket.setSoTimeout(0); // once connected, silence is the client's to detect
      String key = WsFrames.header(head, "Sec-WebSocket-Key");
      if (!WsFrames.isUpgrade(head) || key == null) {
        out.write(WsFrames.badRequest());
        out.flush();
        return;
      }
      out.write(WsFrames.switchingProtocols(key));
      out.flush();
      daemon("tradesmart-offline-stream-write-" + id, () -> peer.write(out)).start();
      writing = true;
      read(peer, in);
    } catch (IOException e) {
      // the connection ended, was cut or timed out in its handshake
    } catch (RuntimeException e) {
      // A bug in the server (routes, replies, JSON): never silent, but the type only, since the
      // message could carry a payload, token, price or symbol.
      log.warn(
          "offline stream server: a connection failed ({}); it is closed", e.getClass().getName());
    } finally {
      peers.remove(peer);
      if (writing) {
        peer.end(); // the writer flushes what is queued, then closes the socket
      } else {
        closeQuietly(socket); // no writer runs
      }
    }
  }

  private void read(Peer peer, InputStream in) throws IOException {
    ByteArrayOutputStream message = new ByteArrayOutputStream();
    boolean inMessage = false;
    while (true) {
      WsFrames.Frame frame;
      try {
        frame = WsFrames.read(in);
      } catch (WsFrames.ProtocolError e) {
        peer.enqueue(WsFrames.close(e.code));
        return;
      }
      switch (frame.opcode()) {
        case WsFrames.TEXT, WsFrames.BINARY, WsFrames.CONTINUATION -> {
          boolean continuation = frame.opcode() == WsFrames.CONTINUATION;
          if (continuation != inMessage) {
            peer.enqueue(WsFrames.close(WsFrames.PROTOCOL_ERROR));
            return;
          }
          if (message.size() + frame.payload().length > WsFrames.MAX_PAYLOAD) {
            peer.enqueue(WsFrames.close(WsFrames.TOO_BIG));
            return;
          }
          message.write(frame.payload(), 0, frame.payload().length);
          inMessage = !frame.fin();
          if (frame.fin()) {
            String text = message.toString(StandardCharsets.UTF_8);
            message.reset();
            handle(peer, text);
          }
        }
        case WsFrames.CLOSE -> {
          byte[] payload = frame.payload();
          peer.enqueue(
              payload.length >= 2
                  ? WsFrames.frame(WsFrames.CLOSE, new byte[] {payload[0], payload[1]})
                  : WsFrames.close(WsFrames.NORMAL));
          return;
        }
        case WsFrames.PING -> peer.enqueue(WsFrames.frame(WsFrames.PONG, frame.payload()));
        case WsFrames.PONG -> {
          // nothing to do
        }
        default -> {
          peer.enqueue(WsFrames.close(WsFrames.PROTOCOL_ERROR));
          return;
        }
      }
    }
  }

  private void handle(Peer peer, String text) {
    Object message;
    try {
      message = JsonReader.parse(text);
    } catch (RuntimeException e) {
      return; // not JSON: ignored
    }
    if (message instanceof Map<?, ?> map) {
      @SuppressWarnings("unchecked") // JsonReader objects have text keys
      Map<String, ?> fields = (Map<String, ?>) map;
      peer.answer(fields);
    }
  }

  private static Thread daemon(String name, Runnable body) {
    Thread thread = new Thread(body, name);
    thread.setDaemon(true);
    return thread;
  }

  private static void closeQuietly(AutoCloseable closeable) {
    try {
      closeable.close();
    } catch (Exception e) {
      // already closed
    }
  }

  /** One client connection: its subscriptions and its ordered outgoing queue. */
  private final class Peer {

    private final Socket socket;
    private final StreamRoutes.Session session = new StreamRoutes.Session();
    private final BlockingQueue<byte[]> outbox = new LinkedBlockingQueue<>();

    /**
     * Makes a subscription change and its replies one step for {@link #push}. Never held on I/O.
     */
    private final ReentrantLock lock = new ReentrantLock();

    private volatile boolean ended;

    /** The reader thread while it waits for the opening handshake, else {@code null}. */
    private volatile @Nullable Thread handshakeReader;

    Peer(Socket socket) {
      this.socket = socket;
    }

    /** Applies a client message and queues its replies. */
    void answer(Map<String, ?> message) {
      lock.lock();
      try {
        List<Map<String, @Nullable Object>> replies = answers.answer(session, message);
        for (Map<String, @Nullable Object> reply : replies) {
          enqueue(WsFrames.text(JsonWriter.write(reply)));
        }
      } finally {
        lock.unlock();
      }
    }

    /** Queues a state event when the connection subscribed to it. */
    void push(Map<String, @Nullable Object> event, String text) {
      lock.lock();
      try {
        if (session.wants(event)) {
          enqueue(WsFrames.text(text));
        }
      } finally {
        lock.unlock();
      }
    }

    void enqueue(byte[] frame) {
      if (!ended) {
        outbox.add(frame);
      }
    }

    /** No more frames: the writer sends what is queued, then closes the socket. */
    void end() {
      ended = true;
      outbox.add(END);
    }

    /** Cuts the connection now, without a closing handshake (a reset, as a dropped network). */
    void abort() {
      ended = true;
      try {
        socket.setSoLinger(true, 0);
      } catch (IOException e) {
        // closing anyway
      }
      closeQuietly(socket);
      outbox.add(END);
    }

    /** The writer thread: sends the queued frames in order. */
    void write(OutputStream out) {
      try {
        while (true) {
          byte[] frame = outbox.take();
          if (frame.length == 0) { // END: every real frame has at least a 2-byte header
            return;
          }
          out.write(frame);
          out.flush();
        }
      } catch (IOException e) {
        log.debug("offline stream connection ended while sending");
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } finally {
        ended = true;
        closeQuietly(socket);
      }
    }
  }
}
