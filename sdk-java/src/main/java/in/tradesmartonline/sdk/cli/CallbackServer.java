package in.tradesmartonline.sdk.cli;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The local server that receives the login redirect {@code GET /callback?code=...}
 * (sdk-behaviour.md §6.6 step 1), on {@code com.sun.net.httpserver}.
 *
 * <p>A request with an unexpected {@code Host} header or marked by the browser as other than a page
 * load ({@code Sec-Fetch-Mode}, {@code Sec-Fetch-Dest}) is answered 400 "Bad request." before it
 * can claim the code, and noted once on the command's standard error. It answers 200 for the first
 * request carrying a code, 409 "Login already received. You can close this window." for every later
 * one (the first code wins), 400 without a code, 404 for any other path and 501 for any other
 * method. Each connection is served on its own daemon thread ({@code tradesmart-login-callback-N}),
 * so an idle connection a browser opens speculatively never delays the real redirect. Nothing is
 * logged: the request line carries the code.
 *
 * <p>The JDK's server itself logs every reply with its request line (so the code) at {@code DEBUG}
 * through the {@code System.Logger} {@code "com.sun.net.httpserver"}. {@link #start} turns that
 * logger off in {@code java.util.logging}, where the JDK's default {@code LoggerFinder} sends it
 * whenever the {@code java.logging} module is present (on the class path, and on the module path of
 * a full JDK, which resolves it by service binding), so no logging configuration can make it write
 * the code. Without {@code java.logging} (a runtime image that leaves it out) the JDK's console
 * logger takes its place and follows {@code -Djdk.system.logger.level}; a custom {@code
 * System.LoggerFinder} bypasses {@code java.util.logging} too. In either case {@link #start}
 * refuses to start the server ({@link LoggerNotSilencedException}) when that logger, asked as the
 * JDK server asks it, would still write a {@code DEBUG} line.
 */
public final class CallbackServer implements AutoCloseable {

  /**
   * The JDK HTTP server's logger would write the request lines (and with them the code) somewhere:
   * the server is not started, and the login command asks for the code to be pasted instead.
   */
  public static final class LoggerNotSilencedException extends IOException {
    private static final long serialVersionUID = 1L;

    /** The message: the cause, never a value. */
    static final String MESSAGE =
        "the JDK HTTP server would log the login code: its logger writes DEBUG lines, as without"
            + " the java.logging module and with -Djdk.system.logger.level=DEBUG";

    /** Creates the exception. */
    public LoggerNotSilencedException() {
      super(MESSAGE);
    }
  }

  /** The path of the redirect URL. */
  public static final String PATH = "/callback";

  /** Starts a callback server; tests replace it. */
  @FunctionalInterface
  public interface Factory {
    /**
     * Starts listening.
     *
     * @param host the address to bind
     * @param port the port to bind
     * @return the listening server
     * @throws IOException when the address cannot be bound (a busy port)
     */
    CallbackServer start(InetAddress host, int port) throws IOException;
  }

  private static final AtomicInteger THREADS = new AtomicInteger();

  /** The JDK HTTP server's logger name (it logs request lines, which carry the code). */
  private static final String JDK_LOGGER = "com.sun.net.httpserver";

  /**
   * A strong reference to the silenced logger: {@code java.util.logging} keeps loggers weakly, and
   * a collected one would come back with its configured level.
   */
  @SuppressWarnings("UnusedVariable") // only held, never read
  private static volatile @Nullable Object silenced;

  /** A {@code Host} header: a name, an IPv4 address or a bracketed IPv6 address, then a port. */
  private static final Pattern HOST_HEADER =
      Pattern.compile("(\\[[0-9A-Fa-f:.]+\\]|[A-Za-z0-9.-]+)(?::[0-9]{1,5})?");

  private static final Set<String> LOOPBACK_NAMES = Set.of("127.0.0.1", "localhost", "[::1]");

  /**
   * The line printed (once per server) for a request with another {@code Host}: never its value.
   */
  static final String REFUSED_HOST =
      "Refused a callback request with an unexpected Host header; the redirect URL must use"
          + " 127.0.0.1 or localhost.";

  /** The line printed (once per server) for a request that is not a page load. */
  static final String REFUSED_NOT_A_PAGE_LOAD =
      "Refused a callback request that the browser did not make as a page load (an image, script"
          + " or fetch of a web page); the code must arrive through the browser's address bar.";

  private final HttpServer server;
  private final ExecutorService executor;
  private final String listenHost;
  private final AtomicBoolean claimed = new AtomicBoolean();
  private final CountDownLatch received = new CountDownLatch(1);
  private final Set<String> told = ConcurrentHashMap.newKeySet();
  private volatile @Nullable Consumer<String> notices;
  private volatile @Nullable String code;

  private CallbackServer(HttpServer server, ExecutorService executor, String listenHost) {
    this.server = server;
    this.executor = executor;
    this.listenHost = listenHost;
  }

  /**
   * Where the one-line notices about refused requests go (the command's standard error). Each
   * notice is passed on once per server.
   *
   * @param sink receives a line, never the refused request's header values
   */
  public void onNotice(Consumer<String> sink) {
    this.notices = sink;
  }

  /**
   * Whether {@code Host} names this computer's loopback or the listen address (any port). Anything
   * else is a page reached under another name (DNS rebinding), never the login redirect. In a
   * container the published port may differ and the listen address is {@code 0.0.0.0} while the
   * browser opens {@code 127.0.0.1}.
   *
   * @param host the {@code Host} header, or {@code null}
   * @param listenHost the address the server listens on
   * @return whether the request may be the login redirect
   */
  public static boolean hostAllowed(@Nullable String host, String listenHost) {
    if (host == null) {
      return false;
    }
    Matcher match = HOST_HEADER.matcher(host);
    if (!match.matches()) {
      return false;
    }
    String name = match.group(1).toLowerCase(Locale.ROOT);
    return LOOPBACK_NAMES.contains(name) || name.equals(listenHost.toLowerCase(Locale.ROOT));
  }

  /**
   * Whether the browser marked the request as other than a top-level page load: an image, script or
   * {@code fetch} of some web page ({@code Sec-Fetch-Mode} not {@code navigate}, or {@code
   * Sec-Fetch-Dest} not {@code document}) must not use up the single code. Without these headers
   * (an older browser, a pasted URL opened by a tool) the request is accepted.
   *
   * @param secFetchMode the {@code Sec-Fetch-Mode} header, or {@code null}
   * @param secFetchDest the {@code Sec-Fetch-Dest} header, or {@code null}
   * @return whether the request is refused
   */
  public static boolean notANavigation(
      @Nullable String secFetchMode, @Nullable String secFetchDest) {
    return (secFetchMode != null && !secFetchMode.strip().equalsIgnoreCase("navigate"))
        || (secFetchDest != null && !secFetchDest.strip().equalsIgnoreCase("document"));
  }

  /** Passes {@code line} on once; before a sink is set nothing is marked, so it is not lost. */
  private void tellOnce(String line) {
    Consumer<String> sink = notices;
    if (sink != null && told.add(line)) {
      sink.accept(line);
    }
  }

  /**
   * Listens on {@code host:port} only.
   *
   * @param host the address to bind ({@code 127.0.0.1} unless {@code --listen-host} says otherwise)
   * @param port the port ({@code 0}: any free port, for tests)
   * @return the listening server
   * @throws LoggerNotSilencedException when the JDK server's logger would write the request lines
   *     (nothing is bound)
   * @throws IOException when the address cannot be bound
   */
  public static CallbackServer start(InetAddress host, int port) throws IOException {
    silenceJdkLogger();
    if (jdkLoggerWritesDebug()) {
      throw new LoggerNotSilencedException();
    }
    HttpServer http = HttpServer.create(new InetSocketAddress(host, port), 0);
    ExecutorService executor =
        Executors.newCachedThreadPool(
            task -> {
              Thread thread =
                  new Thread(task, "tradesmart-login-callback-" + THREADS.incrementAndGet());
              thread.setDaemon(true);
              return thread;
            });
    CallbackServer callback = new CallbackServer(http, executor, host.getHostAddress());
    http.setExecutor(executor);
    http.createContext("/", callback::handle);
    http.start();
    return callback;
  }

  /**
   * Turns the JDK server's logger off. Done on every start, since a logging configuration may have
   * changed the level since. Without {@code java.logging} (a runtime image that leaves it out)
   * there is nothing to turn off here: the JDK's console logger then serves the JDK server, and
   * {@link #jdkLoggerWritesDebug} decides.
   */
  private static void silenceJdkLogger() {
    try {
      Logger logger = Logger.getLogger(JDK_LOGGER);
      logger.setLevel(Level.OFF);
      silenced = logger;
    } catch (LinkageError | RuntimeException e) {
      // java.logging is absent or refuses: the check after this call decides.
    }
  }

  /**
   * Whether the JDK server's logger would write a {@code DEBUG} line (a request line, with the
   * code): asked through the {@code LoggerFinder} for the server's own module, as the server gets
   * it, and as this module gets it.
   */
  private static boolean jdkLoggerWritesDebug() {
    System.Logger.Level debug = System.Logger.Level.DEBUG;
    try {
      if (System.LoggerFinder.getLoggerFinder()
          .getLogger(JDK_LOGGER, HttpServer.class.getModule())
          .isLoggable(debug)) {
        return true;
      }
    } catch (SecurityException e) {
      // Not allowed to ask for another module's logger: this module's view below decides.
    }
    return System.getLogger(JDK_LOGGER).isLoggable(debug);
  }

  /** {@return the port the server listens on} */
  public int port() {
    return server.getAddress().getPort();
  }

  /**
   * Waits for the first code.
   *
   * @param timeout the longest wait
   * @return the code, or {@code null} when none came in time
   * @throws InterruptedException when the waiting thread is interrupted
   */
  public @Nullable String awaitCode(Duration timeout) throws InterruptedException {
    received.await(timeout.toNanos(), TimeUnit.NANOSECONDS);
    return code;
  }

  /** Stops listening and ends the connection threads. */
  @Override
  public void close() {
    server.stop(0);
    executor.shutdownNow();
  }

  private void handle(HttpExchange exchange) {
    try {
      if (!"GET".equals(exchange.getRequestMethod())) {
        reply(exchange, 501, "Unsupported method.");
        return;
      }
      // Both checks run before anything can claim the single code; no header is echoed.
      if (!hostAllowed(exchange.getRequestHeaders().getFirst("Host"), listenHost)) {
        reply(exchange, 400, "Bad request.");
        tellOnce(REFUSED_HOST);
        return;
      }
      if (notANavigation(
          exchange.getRequestHeaders().getFirst("Sec-Fetch-Mode"),
          exchange.getRequestHeaders().getFirst("Sec-Fetch-Dest"))) {
        reply(exchange, 400, "Bad request.");
        tellOnce(REFUSED_NOT_A_PAGE_LOAD);
        return;
      }
      URI target = exchange.getRequestURI();
      String path = target.getRawPath() == null ? "" : target.getRawPath();
      while (path.endsWith("/")) {
        path = path.substring(0, path.length() - 1);
      }
      if (!path.equals(PATH)) {
        reply(exchange, 404, "Not found.");
        return;
      }
      String found = codeOf(target.getRawQuery());
      if (found == null) {
        reply(exchange, 400, "No authorisation code in the redirect.");
      } else if (claimed.compareAndSet(false, true)) {
        try {
          reply(
              exchange,
              200,
              "Login complete. You can close this window and return to the terminal.");
        } finally {
          // Published only after the reply is written (the command may stop the server at once),
          // and also when the browser went away mid-reply.
          code = found;
          received.countDown();
        }
      } else {
        reply(exchange, 409, "Login already received. You can close this window.");
      }
    } catch (IOException | RuntimeException e) {
      // A browser closing its connection early is not worth a message (and nothing is logged).
    } finally {
      exchange.close();
    }
  }

  private static void reply(HttpExchange exchange, int status, String text) throws IOException {
    byte[] body = text.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
    exchange.getResponseHeaders().set("Connection", "close");
    exchange.sendResponseHeaders(status, body.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(body);
    }
  }

  // ---- the code in a query or a pasted text ---------------------------------------------------

  /**
   * The first non-empty {@code code} value of a raw query string, decoded ({@code +} is a space)
   * and stripped; {@code null} when there is none or it is blank.
   *
   * @param rawQuery the query, without {@code ?}, or {@code null}
   * @return the code, or {@code null}
   */
  static @Nullable String codeOf(@Nullable String rawQuery) {
    if (rawQuery == null) {
      return null;
    }
    for (String pair : rawQuery.split("&", -1)) {
      int equals = pair.indexOf('=');
      String name = decode(equals < 0 ? pair : pair.substring(0, equals));
      String value = equals < 0 ? "" : decode(pair.substring(equals + 1));
      if (name.equals("code") && !value.isEmpty()) {
        String stripped = Whitespace.strip(value);
        return stripped.isEmpty() ? null : stripped;
      }
    }
    return null;
  }

  /** Form decoding; a malformed escape is kept as written. */
  private static String decode(String text) {
    try {
      return URLDecoder.decode(text, StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      return text.replace('+', ' ');
    }
  }

  /**
   * The code from a pasted redirect URL ({@code http://...?code=...}, {@code /callback?code=...},
   * {@code ?code=...} or {@code code=...}), or the pasted text itself when it is a bare code.
   *
   * @param pasted what the user pasted
   * @return the code, or {@code null} when there is none
   */
  public static @Nullable String extractCode(String pasted) {
    String text = Whitespace.strip(pasted);
    if (text.isEmpty()) {
      return null;
    }
    if (text.contains("://")
        || text.startsWith("?")
        || text.startsWith("/")
        || text.contains("code=")) {
      int mark = text.indexOf('?');
      String query = mark >= 0 ? text.substring(mark + 1) : text;
      int hash = query.indexOf('#');
      return codeOf(hash >= 0 ? query.substring(0, hash) : query);
    }
    return text;
  }
}
