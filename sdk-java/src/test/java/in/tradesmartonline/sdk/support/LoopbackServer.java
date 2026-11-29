package in.tradesmartonline.sdk.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;

/**
 * A loopback HTTP server (the JDK's {@code HttpServer}) for end-to-end client tests: it records
 * every request and answers through a {@link Responder}, which may block (each request is handled
 * on its own daemon thread {@code test-loopback-N}).
 */
public final class LoopbackServer implements AutoCloseable {

  /**
   * One request as received; header names are lower case.
   *
   * @param method the method
   * @param path the request path
   * @param headers the headers
   * @param body the body as text
   */
  public record Seen(String method, String path, Map<String, List<String>> headers, String body) {
    /** The first value of header {@code name} (any case), or {@code null}. */
    public @Nullable String header(String name) {
      List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
      return values == null || values.isEmpty() ? null : values.get(0);
    }
  }

  /**
   * An answer.
   *
   * @param status the status
   * @param body the body
   */
  public record Answer(int status, String body) {}

  /** Answers one request (may block). */
  @FunctionalInterface
  public interface Responder {
    /** The answer to {@code request}. */
    Answer answer(Seen request) throws Exception;
  }

  private static final AtomicInteger THREADS = new AtomicInteger();

  /** Every request received, in order. */
  public final List<Seen> seen = new CopyOnWriteArrayList<>();

  private final HttpServer server;
  private final ExecutorService executor;

  /** A server answering every request through {@code responder}. */
  public LoopbackServer(Responder responder) throws IOException {
    this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    this.executor =
        Executors.newCachedThreadPool(
            task -> {
              Thread t = new Thread(task, "test-loopback-" + THREADS.incrementAndGet());
              t.setDaemon(true);
              return t;
            });
    server.setExecutor(executor);
    server.createContext("/", exchange -> handle(exchange, responder));
    server.start();
  }

  /** A server answering every request with {@code status} and {@code body}. */
  public static LoopbackServer answering(int status, String body) throws IOException {
    return new LoopbackServer(request -> new Answer(status, body));
  }

  /** The REST base URL on this server. */
  public String baseUrl() {
    return NetworkGuard.checkedUri(
            "http://127.0.0.1:" + server.getAddress().getPort() + "/NorenWClientAPIv2")
        .toString();
  }

  /** Waits (at most 10 s) until {@code count} requests were received. */
  public void awaitRequests(int count) throws InterruptedException {
    Poll.until(
        () -> seen.size() >= count,
        Duration.ofSeconds(10),
        () -> "server saw " + seen.size() + " requests, not " + count);
  }

  @Override
  public void close() {
    server.stop(0);
    executor.shutdownNow();
  }

  private void handle(HttpExchange exchange, Responder responder) throws IOException {
    try {
      byte[] body;
      try (InputStream in = exchange.getRequestBody()) {
        body = in.readAllBytes();
      }
      Map<String, List<String>> headers = new TreeMap<>();
      exchange
          .getRequestHeaders()
          .forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), List.copyOf(v)));
      Seen request =
          new Seen(
              exchange.getRequestMethod(),
              exchange.getRequestURI().getPath(),
              headers,
              new String(body, StandardCharsets.UTF_8));
      seen.add(request);
      Answer answer;
      try {
        answer = responder.answer(request);
      } catch (Exception e) {
        answer = new Answer(500, "test responder failed");
      }
      byte[] out = answer.body().getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(answer.status(), out.length == 0 ? -1 : out.length);
      if (out.length > 0) {
        try (OutputStream os = exchange.getResponseBody()) {
          os.write(out);
        }
      }
    } finally {
      exchange.close(); // HttpExchange is AutoCloseable only from JDK 18
    }
  }
}
