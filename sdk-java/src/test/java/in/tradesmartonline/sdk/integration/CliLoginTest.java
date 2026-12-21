package in.tradesmartonline.sdk.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.cli.CallbackServer;
import in.tradesmartonline.sdk.cli.Cli;
import in.tradesmartonline.sdk.cli.CliIo;
import in.tradesmartonline.sdk.impl.auth.Checksum;
import in.tradesmartonline.sdk.impl.auth.KeyFile;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.impl.auth.SavedKeys;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The login command end to end (sdk-behaviour.md §6.6-6.7): {@code login}, {@code token-path} and
 * {@code logout} through {@link Cli#run} with injected input, output, browser and an in-memory
 * transport ({@code GenAcsTok} never reaches a network), and the loopback callback server: a busy
 * port, an IPv6 {@code --listen-host}, a second {@code ?code=}.
 */
class CliLoginTest {

  private static final String ID = "TEST123";
  private static final String APP = "synthetic-app-key";
  private static final String SECRET = "synthetic-secret-key";
  private static final String TOKEN = "synthetic-access-token-0123456789";
  private static final String CODE = "synthetic-auth-code-42";
  private static final String PROG = Cli.PROG;

  /** The environment note of a refusal the production server sent (§4.2). */
  private static final String NOTE = " (this client: production, v2api.tradesmartonline.in)";

  private static final Instant NOW = Instant.parse("2026-11-26T10:00:00Z");
  private static final byte[] LOOPBACK = {127, 0, 0, 1};

  @TempDir Path dir;

  private final Harness h = new Harness();
  private final Map<String, String> env = new HashMap<>();
  private final Deque<@Nullable String> answers = new ArrayDeque<>();
  private final List<String> questions = new ArrayList<>();
  private final List<URI> opened = new CopyOnWriteArrayList<>();
  private final List<Thread> browsers = new CopyOnWriteArrayList<>();
  private final List<String> responses = new CopyOnWriteArrayList<>();
  private final AtomicReference<CallbackServer> started = new AtomicReference<>();
  private final List<String> boundHosts = new CopyOnWriteArrayList<>();
  private Predicate<URI> browser = uri -> false;
  private CallbackServer.Factory factory = this::loopbackAnyPort;
  private Duration timeout = Duration.ofSeconds(120);
  private Platform platform = Platform.POSIX;
  private Lock saveLock = new ReentrantLock();

  private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
  private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

  // ---------------------------------------------------------------- set-up

  private Path home() {
    return dir.resolve("home");
  }

  private Path defaultTokenFile() {
    return dir.resolve("config").resolve("tradesmart").resolve("token.json");
  }

  private Path keysFile() {
    return KeyFile.pathFor(defaultTokenFile());
  }

  private void environment() {
    env.put("HOME", home().toString());
    env.put("XDG_CONFIG_HOME", dir.resolve("config").toString());
  }

  private void allFromEnvironment() {
    env.put("TRADESMART_CLIENT_ID", ID);
    env.put("TRADESMART_APP_KEY", APP);
    env.put("TRADESMART_SECRET_KEY", SECRET);
  }

  /** A real callback server, on loopback and any free port, whatever host and port are asked. */
  private CallbackServer loopbackAnyPort(InetAddress host, int port) throws IOException {
    boundHosts.add(host.getHostAddress() + ":" + port);
    CallbackServer server = CallbackServer.start(InetAddress.getByAddress(LOOPBACK), 0);
    started.set(server);
    return server;
  }

  /** A browser that follows the redirect to {@code target} on the started callback server. */
  private Predicate<URI> redirectTo(String... targets) {
    return uri -> {
      opened.add(uri);
      Thread thread =
          new Thread(
              () -> {
                for (String target : targets) {
                  responses.add(get(started.get().port(), target));
                }
              });
      thread.setDaemon(true);
      browsers.add(thread);
      thread.start();
      return true;
    };
  }

  /**
   * A browser that sends raw requests to the started callback server, in order: each entry is the
   * target, then the header lines to send (none: {@code Host: 127.0.0.1}).
   */
  private Predicate<URI> redirectRaw(String[]... requests) {
    return uri -> {
      opened.add(uri);
      Thread thread =
          new Thread(
              () -> {
                for (String[] request : requests) {
                  String[] headers =
                      request.length > 1
                          ? Arrays.copyOfRange(request, 1, request.length)
                          : new String[] {"Host: 127.0.0.1"};
                  responses.add(getWith(started.get().port(), request[0], headers));
                }
              });
      thread.setDaemon(true);
      browsers.add(thread);
      thread.start();
      return true;
    };
  }

  private static String okSession(String uid) {
    return okSession(uid, "Test User");
  }

  /** A session reply; {@code uname} is put in the JSON as given (escapes are the JSON's own). */
  private static String okSession(String uid, String uname) {
    return "{\"stat\":\"Ok\",\"access_token\":\""
        + TOKEN
        + "\",\"susertoken\":\""
        + TOKEN
        + "\",\"uid\":\""
        + uid
        + "\",\"actid\":\""
        + uid
        + "\",\"uname\":\""
        + uname
        + "\"}";
  }

  private int run(String... argv) throws InterruptedException {
    environment();
    CliIo io =
        CliIo.builder()
            .env(env::get)
            .out(new PrintStream(outBytes, true, StandardCharsets.UTF_8))
            .err(new PrintStream(errBytes, true, StandardCharsets.UTF_8))
            .prompter(
                (question, echo) -> {
                  questions.add(question + (echo ? "" : " [hidden]"));
                  if (answers.isEmpty()) {
                    return null;
                  }
                  String answer = answers.removeFirst();
                  if ("<cancel>".equals(answer)) {
                    throw new CliIo.Cancelled();
                  }
                  if ("<error>".equals(answer)) {
                    throw new AssertionError("detail " + SECRET);
                  }
                  if ("<vm-error>".equals(answer)) {
                    throw new StackOverflowError();
                  }
                  return answer;
                })
            .browser(uri -> browser.test(uri))
            .clock(Clock.fixed(NOW, ZoneOffset.UTC))
            .platform(platform)
            .cwd(dir.resolve("work"))
            .wiring(h.wiring())
            .callbackServers(factory)
            .callbackTimeout(timeout)
            .saveLock(saveLock)
            .build();
    int status = Cli.run(List.of(argv), io);
    for (Thread thread : browsers) {
      thread.join(10_000);
    }
    return status;
  }

  private String out() {
    return outBytes.toString(StandardCharsets.UTF_8);
  }

  private String err() {
    return errBytes.toString(StandardCharsets.UTF_8);
  }

  private List<String> outLines() {
    return out().lines().toList();
  }

  private List<String> errLines() {
    return err().lines().toList();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> json(Path file) throws IOException {
    return (Map<String, Object>) JsonReader.parse(Files.readString(file, StandardCharsets.UTF_8));
  }

  private static void makePrivate(Path file) throws IOException {
    if (Files.getFileAttributeView(file, PosixFileAttributeView.class) != null) {
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    }
  }

  /** A raw HTTP/1.1 GET on loopback: {@code "<status> <body>"}. */
  private static String get(int port, String target) {
    return getWith(port, target, "Host: 127.0.0.1");
  }

  /** A raw HTTP/1.1 GET with exactly these header lines (and {@code Connection: close}). */
  private static String getWith(int port, String target, String... headerLines) {
    try (Socket socket = new Socket(InetAddress.getByAddress(LOOPBACK), port)) {
      socket.setSoTimeout(10_000);
      OutputStream out = socket.getOutputStream();
      out.write(
          ("GET "
                  + target
                  + " HTTP/1.1\r\n"
                  + String.join("\r\n", headerLines)
                  + "\r\nConnection: close\r\n\r\n")
              .getBytes(StandardCharsets.US_ASCII));
      out.flush();
      String text = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      if (text.length() < 12) {
        return "failed empty response";
      }
      String status = text.substring(9, 12);
      String body = text.substring(text.indexOf("\r\n\r\n") + 4);
      return status + " " + body;
    } catch (IOException e) {
      return "failed " + e.getClass().getSimpleName();
    }
  }

  // ---------------------------------------------------------------- token-path

  @Test
  void tokenPathPrintsTheDefaultFile() throws Exception {
    assertThat(run("token-path")).isZero();
    assertThat(outLines()).containsExactly(defaultTokenFile().toString());
    assertThat(err()).isEmpty();
  }

  @Test
  void tokenPathExpandsTheTildeAndMakesTheOptionAbsolute() throws Exception {
    assertThat(run("token-path", "--token-file", "~/x/t.json")).isZero();
    assertThat(run("token-path", "--token-file=rel/../t2.json")).isZero();
    assertThat(outLines())
        .containsExactly(
            home().resolve("x").resolve("t.json").toString(),
            dir.resolve("work").resolve("t2.json").toString());
  }

  @Test
  void tokenPathFollowsTheEnvironmentVariable() throws Exception {
    env.put("TRADESMART_TOKEN_FILE", "env/tok.json");
    assertThat(run("token-path")).isZero();
    assertThat(outLines())
        .containsExactly(dir.resolve("work").resolve("env").resolve("tok.json").toString());
  }

  @Test
  void helpPrintsTheUsage() throws Exception {
    assertThat(run("--help")).isZero();
    assertThat(outLines().get(0))
        .isEqualTo("Usage: " + PROG + " [login|token-path|logout] [options]");
  }

  @Test
  void aUsageErrorExitsTwo() throws Exception {
    assertThat(run("login", "--port", "0")).isEqualTo(2);
    assertThat(errLines())
        .containsExactly(
            PROG + ": error: --port: port must be 1-65535, not 0",
            "Run `" + PROG + " --help` for the options.");
    assertThat(out()).isEmpty();
  }

  // ---------------------------------------------------------------- the callback login

  @Test
  void theRedirectCompletesTheLoginAndSavesTheToken() throws Exception {
    allFromEnvironment();
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    browser = redirectTo("/callback?code=" + CODE);

    assertThat(run()).isZero();

    assertThat(outLines())
        .containsExactly(
            "Your browser shows the TradeSmart login page; log in there.",
            "Waiting up to 120 s for the redirect to http://127.0.0.1:8080/callback ...",
            "Logged in as Test User (TEST123).",
            "The token is valid until 2026-11-27 06:00 IST"
                + " (TradeSmart tokens expire daily at 06:00 IST).",
            "Saved to " + defaultTokenFile() + "; TradeSmart.fromEnv() uses it.",
            "Remove the saved login with `" + PROG + " logout`.");
    assertThat(err()).isEmpty();
    assertThat(questions).as("nothing asked").isEmpty();
    assertThat(boundHosts).containsExactly("127.0.0.1:8080");
    assertThat(opened)
        .containsExactly(
            URI.create(
                "https://v2api.tradesmartonline.in/OAuthlogin/authorize/oauth?client_id=" + APP));
    assertThat(responses)
        .containsExactly(
            "200 Login complete. You can close this window and return to the terminal.");
    assertThat(h.transport.count()).isOne();
    assertThat(h.transport.body(0))
        .isEqualTo(
            "jData={\"code\":\""
                + CODE
                + "\",\"checksum\":\""
                + Checksum.compute(APP, SECRET, CODE)
                + "\"}");
    Map<String, Object> saved = json(defaultTokenFile());
    assertThat(saved)
        .containsEntry("client_id", ID)
        .containsEntry("access_token", TOKEN)
        .containsEntry("issued_at", "2026-11-26T15:30:00+05:30")
        .containsEntry("expires_at", "2026-11-27T06:00:00+05:30");
    assertThat(keysFile()).as("keys from the environment are never saved").doesNotExist();
  }

  @Test
  void theDefaultWaitIs120Seconds() {
    CliIo io =
        CliIo.builder()
            .env(env::get)
            .out(new PrintStream(outBytes, true, StandardCharsets.UTF_8))
            .err(new PrintStream(errBytes, true, StandardCharsets.UTF_8))
            .prompter((question, echo) -> null)
            .browser(uri -> false)
            .build();
    assertThat(io.callbackTimeout()).isEqualTo(Duration.ofSeconds(120));
  }

  @Test
  void withoutABrowserTheUrlIsPrintedAndTheServerStillListens() throws Exception {
    allFromEnvironment();
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    browser =
        uri -> {
          redirectTo("/callback?code=" + CODE).test(uri);
          return false;
        };

    assertThat(run("--port", "8123")).isZero();

    assertThat(outLines().subList(0, 3))
        .containsExactly(
            "Open this URL in your browser and log in; this window continues by itself after"
                + " the redirect.",
            "https://v2api.tradesmartonline.in/OAuthlogin/authorize/oauth?client_id=" + APP,
            "Waiting up to 120 s for the redirect to http://127.0.0.1:8123/callback ...");
    assertThat(boundHosts).containsExactly("127.0.0.1:8123");
  }

  @Test
  void noBrowserAsksForTheCodeOrTheWholeRedirectUrl() throws Exception {
    allFromEnvironment();
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.add("http://127.0.0.1:8080/callback?code=" + CODE);
    factory =
        (host, port) -> {
          throw new AssertionError("--no-browser must not listen");
        };

    assertThat(run("--no-browser")).isZero();

    assertThat(outLines().subList(0, 3))
        .containsExactly(
            "Open this URL in a browser and log in:",
            "https://v2api.tradesmartonline.in/OAuthlogin/authorize/oauth?client_id=" + APP,
            "Paste the `code` from the address bar after logging in (or the whole URL) and press"
                + " Enter.");
    assertThat(questions).containsExactly("code or URL: ");
    assertThat(opened).isEmpty();
    assertThat(h.transport.body(0)).contains("\"code\":\"" + CODE + "\"");
  }

  @Test
  void aBusyPortOpensNoBrowserAndPastesTheCode() throws Exception {
    allFromEnvironment();
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.add(CODE);
    factory = CallbackServer::start;
    browser =
        uri -> {
          opened.add(uri);
          return true;
        };
    try (ServerSocket busy = new ServerSocket()) {
      busy.bind(new InetSocketAddress(InetAddress.getByAddress(LOOPBACK), 0));
      int port = busy.getLocalPort();

      assertThat(run("--port", String.valueOf(port))).isZero();

      assertThat(errLines())
          .containsExactly(
              "Cannot use port "
                  + port
                  + ": another program is listening on 127.0.0.1:"
                  + port
                  + ", so the redirect after the login would reach it. The browser is not opened."
                  + " Stop that program and run `"
                  + PROG
                  + " login` again, or open the URL below, log in and paste the code from the"
                  + " address bar.");
    }
    assertThat(opened).as("the browser is never opened for a busy port").isEmpty();
    assertThat(outLines().subList(0, 3))
        .containsExactly(
            "Open this URL in a browser and log in:",
            "https://v2api.tradesmartonline.in/OAuthlogin/authorize/oauth?client_id=" + APP,
            "Paste the `code` from the address bar after logging in (or the whole URL) and press"
                + " Enter.");
    assertThat(questions).containsExactly("code or URL: ");
    assertThat(h.transport.body(0)).contains("\"code\":\"" + CODE + "\"");
  }

  @Test
  void anotherBindFailureStillOpensTheBrowser() throws Exception {
    allFromEnvironment();
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.add(CODE);
    factory =
        (host, port) -> {
          throw new IOException("denied");
        };
    browser =
        uri -> {
          opened.add(uri);
          return true;
        };

    assertThat(run()).isZero();

    assertThat(opened).hasSize(1);
    assertThat(errLines()).hasSize(1);
    assertThat(errLines().get(0))
        .startsWith("Cannot listen on 127.0.0.1:8080 (")
        .endsWith("); paste the code instead.");
    assertThat(h.transport.body(0)).contains("\"code\":\"" + CODE + "\"");
  }

  @Test
  void aBindErrorWithNothingListeningKeepsTheGenericLineAndOpensTheBrowser() throws Exception {
    allFromEnvironment();
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.add(CODE);
    int free;
    try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByAddress(LOOPBACK))) {
      free = probe.getLocalPort();
    }
    factory =
        (host, port) -> {
          throw new BindException("Permission denied");
        };
    browser =
        uri -> {
          opened.add(uri);
          return true;
        };

    assertThat(run("--port", String.valueOf(free))).isZero();

    assertThat(opened).as("nothing listens there: the browser is opened as before").hasSize(1);
    assertThat(errLines()).hasSize(1);
    assertThat(errLines().get(0))
        .startsWith("Cannot listen on 127.0.0.1:" + free + " (")
        .endsWith("); paste the code instead.")
        .doesNotContain("another program");
    assertThat(h.transport.body(0)).contains("\"code\":\"" + CODE + "\"");
  }

  @Test
  void aRefusalBeforeTheNoticeSinkIsSetIsStillToldOnce() throws Exception {
    List<String> notices = new CopyOnWriteArrayList<>();
    try (CallbackServer server = CallbackServer.start(InetAddress.getByAddress(LOOPBACK), 0)) {
      assertThat(getWith(server.port(), "/callback?code=x", "Host: evil.test")).startsWith("400 ");
      server.onNotice(notices::add);
      assertThat(getWith(server.port(), "/callback?code=x", "Host: evil.test")).startsWith("400 ");
      assertThat(getWith(server.port(), "/callback?code=x", "Host: evil.test")).startsWith("400 ");
    }
    assertThat(notices).hasSize(1);
  }

  @Test
  void aRequestWithAnotherHostIsRefusedAndTheCodeStaysAvailable() throws Exception {
    allFromEnvironment();
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    String target = "/callback?code=" + CODE;
    browser =
        redirectRaw(
            new String[] {target, "Host: rebind.example.test:8080"},
            new String[] {target, "Host: 127.0.0.1.evil.test"},
            new String[] {target});

    assertThat(run()).isZero();

    assertThat(responses)
        .hasSize(3)
        .satisfiesExactly(
            first -> assertThat(first).isEqualTo("400 Bad request."),
            second -> assertThat(second).isEqualTo("400 Bad request."),
            third -> assertThat(third).startsWith("200 "));
    assertThat(errLines())
        .as("one line per kind and server, never the header value")
        .containsExactly(
            "Refused a callback request with an unexpected Host header; the redirect URL must use"
                + " 127.0.0.1 or localhost.");
    assertThat(err()).doesNotContain("evil.test").doesNotContain("rebind").doesNotContain(CODE);
    assertThat(h.transport.body(0)).contains("\"code\":\"" + CODE + "\"");
  }

  @Test
  void aRequestThatIsNotAPageLoadIsRefusedAndTheCodeStaysAvailable() throws Exception {
    allFromEnvironment();
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    String target = "/callback?code=" + CODE;
    browser =
        redirectRaw(
            new String[] {target, "Host: 127.0.0.1", "Sec-Fetch-Mode: cors"},
            new String[] {target, "Host: 127.0.0.1", "Sec-Fetch-Dest: image"},
            new String[] {
              target, "Host: 127.0.0.1", "Sec-Fetch-Mode: navigate", "Sec-Fetch-Dest: document"
            });

    assertThat(run()).isZero();

    assertThat(responses)
        .hasSize(3)
        .satisfiesExactly(
            first -> assertThat(first).isEqualTo("400 Bad request."),
            second -> assertThat(second).isEqualTo("400 Bad request."),
            third -> assertThat(third).startsWith("200 "));
    assertThat(errLines())
        .containsExactly(
            "Refused a callback request that the browser did not make as a page load (an image,"
                + " script or fetch of a web page); the code must arrive through the browser's"
                + " address bar.");
    assertThat(h.transport.body(0)).contains("\"code\":\"" + CODE + "\"");
  }

  /**
   * A callback server whose JDK logger would print the request line (no {@code java.logging}, its
   * console logger at {@code DEBUG}) is not started: the code is pasted instead, and the reason is
   * named.
   */
  @Test
  void aJdkLoggerThatWouldPrintTheCodeFallsBackToPastingIt() throws Exception {
    allFromEnvironment();
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.add(CODE);
    factory =
        (host, port) -> {
          throw new CallbackServer.LoggerNotSilencedException();
        };

    assertThat(run()).isZero();

    assertThat(errLines())
        .containsExactly(
            "Cannot listen on 127.0.0.1:8080 (the JDK HTTP server would log the login code: its"
                + " logger writes DEBUG lines, as without the java.logging module and with"
                + " -Djdk.system.logger.level=DEBUG); paste the code instead.");
    assertThat(h.transport.body(0)).contains("\"code\":\"" + CODE + "\"");
    assertThat(out() + err()).doesNotContain(CODE);
  }

  @Test
  void noRedirectInTimeFallsBackToPastingTheCode() throws Exception {
    allFromEnvironment();
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.add(CODE);
    browser = uri -> true;
    timeout = Duration.ofMillis(300);

    assertThat(run()).isZero();

    assertThat(errLines())
        .containsExactly(
            "No redirect received in time. If no browser opened, run `"
                + PROG
                + " login --no-browser`.");
    assertThat(questions).containsExactly("code or URL: ");
    assertThat(get(started.get().port(), "/callback?code=late")).startsWith("failed");
  }

  @Test
  void aNonLoopbackListenHostWarnsOnceAndTheRedirectUrlStaysLoopback() throws Exception {
    allFromEnvironment();
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    browser = redirectTo("/callback?code=" + CODE);

    assertThat(run("--listen-host", "0.0.0.0")).isZero();

    assertThat(boundHosts).containsExactly("0.0.0.0:8080");
    assertThat(errLines())
        .containsExactly(
            "Warning: listening on 0.0.0.0:8080. Anyone who can reach that address can deliver a"
                + " login code; use --listen-host only inside a container whose port is published"
                + " to 127.0.0.1 (for example -p 127.0.0.1:8080:8080). The account check still"
                + " refuses a token issued to another account.");
    assertThat(outLines())
        .contains("Waiting up to 120 s for the redirect to http://127.0.0.1:8080/callback ...");
  }

  @Test
  void anotherLoopbackListenHostDoesNotWarn() throws Exception {
    allFromEnvironment();
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    browser = redirectTo("/callback?code=" + CODE);

    assertThat(run("--listen-host", "127.0.0.5")).isZero();

    assertThat(boundHosts).containsExactly("127.0.0.5:8080");
    assertThat(err()).isEmpty();
  }

  @Test
  void anIpv6ListenHostIsAUsageError() throws Exception {
    allFromEnvironment();
    factory =
        (host, port) -> {
          throw new AssertionError("must not listen");
        };

    assertThat(run("--listen-host", "::1")).isEqualTo(2);

    assertThat(errLines().get(0))
        .isEqualTo(
            PROG
                + ": error: --listen-host: '::1' is an IPv6 address; --listen-host accepts IPv4"
                + " addresses only");
    assertThat(h.transport.count()).isZero();
    assertThat(out()).isEmpty();
  }

  // ---------------------------------------------------------------- the callback server

  @Test
  void theCallbackServerAnswersEachRequestAsTheContractSays() throws Exception {
    try (CallbackServer server = CallbackServer.start(InetAddress.getByAddress(LOOPBACK), 0)) {
      int port = server.port();
      assertThat(get(port, "/favicon.ico")).isEqualTo("404 Not found.");
      assertThat(get(port, "/callback")).isEqualTo("400 No authorisation code in the redirect.");
      assertThat(get(port, "/callback?code="))
          .isEqualTo("400 No authorisation code in the redirect.");
      assertThat(get(port, "/callback?code=%20%20"))
          .isEqualTo("400 No authorisation code in the redirect.");
      assertThat(get(port, "/callback/?state=x&code=first"))
          .isEqualTo("200 Login complete. You can close this window and return to the terminal.");
      assertThat(get(port, "/callback?code=second"))
          .isEqualTo("409 Login already received. You can close this window.");
      assertThat(get(port, "/callback?code=first"))
          .isEqualTo("409 Login already received. You can close this window.");
      assertThat(server.awaitCode(Duration.ofSeconds(1))).isEqualTo("first");
    }
  }

  @Test
  void otherMethodsAreNotServed() throws Exception {
    try (CallbackServer server = CallbackServer.start(InetAddress.getByAddress(LOOPBACK), 0);
        Socket socket = new Socket(InetAddress.getByAddress(LOOPBACK), server.port())) {
      socket.setSoTimeout(10_000);
      socket
          .getOutputStream()
          .write(
              "POST /callback?code=x HTTP/1.1\r\nHost: a\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                  .getBytes(StandardCharsets.US_ASCII));
      String text = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      assertThat(text).startsWith("HTTP/1.1 501");
      assertThat(server.awaitCode(Duration.ofMillis(50))).isNull();
    }
  }

  @Test
  void anIdleConnectionNeverBlocksTheRedirect() throws Exception {
    try (CallbackServer server = CallbackServer.start(InetAddress.getByAddress(LOOPBACK), 0);
        Socket silent = new Socket(InetAddress.getByAddress(LOOPBACK), server.port());
        Socket partial = new Socket(InetAddress.getByAddress(LOOPBACK), server.port())) {
      partial.getOutputStream().write("GET /callback?co".getBytes(StandardCharsets.US_ASCII));
      partial.getOutputStream().flush();
      long start = System.nanoTime();
      assertThat(get(server.port(), "/callback?code=" + CODE)).startsWith("200 ");
      assertThat(server.awaitCode(Duration.ofSeconds(5))).isEqualTo(CODE);
      assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start)).isLessThan(5);
      assertThat(silent.isConnected()).isTrue();
    }
  }

  @Test
  void theCallbackThreadsAreNamedDaemons() throws Exception {
    try (CallbackServer server = CallbackServer.start(InetAddress.getByAddress(LOOPBACK), 0)) {
      assertThat(get(server.port(), "/callback?code=x")).startsWith("200 ");
      assertThat(Thread.getAllStackTraces().keySet())
          .filteredOn(t -> t.getName().startsWith("tradesmart-login-callback-"))
          .isNotEmpty()
          .allMatch(Thread::isDaemon);
    }
  }

  // ---------------------------------------------------------------- the exchange and the account

  @Test
  void aRefusedCodeFailsOnceAndIsNeverRetried() throws Exception {
    allFromEnvironment();
    InMemoryTransport.Reply refused =
        InMemoryTransport.ok("{\"stat\":\"Not_Ok\",\"emsg\":\"Invalid code\"}");
    h.transport.reply(refused, refused);
    answers.add(CODE);

    assertThat(run("--no-browser")).isOne();

    assertThat(errLines()).containsExactly("Login failed: GenAcsTok failed: Invalid code" + NOTE);
    assertThat(h.transport.count()).isOne();
    assertThat(defaultTokenFile()).doesNotExist();
  }

  @Test
  void anUnknownOutcomeIsNeverRetried() throws Exception {
    allFromEnvironment();
    InMemoryTransport.Reply timeoutReply = InMemoryTransport.failure("read_timeout");
    h.transport.reply(timeoutReply, timeoutReply);
    answers.add(CODE);

    assertThat(run("--no-browser")).isOne();

    assertThat(errLines())
        .containsExactly(
            "Login failed: GenAcsTok outcome unknown: the authorisation code is single-use;"
                + " restart the login");
    assertThat(h.transport.count()).isOne();
  }

  @Test
  void noCodeAtAllFailsWithoutSending() throws Exception {
    allFromEnvironment();

    assertThat(run("--no-browser")).isOne();

    assertThat(errLines())
        .containsExactly("No authorisation code received; run `" + PROG + " login` again.");
    assertThat(h.transport.count()).isZero();
  }

  @Test
  void aTokenForAnotherAccountIsNotSaved() throws Exception {
    env.put("TRADESMART_CLIENT_ID", ID);
    h.transport.reply(InMemoryTransport.ok(okSession("OTHER9")));
    answers.addAll(List.of(APP, SECRET, CODE));

    assertThat(run("--no-browser")).isOne();

    assertThat(errLines())
        .containsExactly("This login belongs to account OTHER9, not TEST123 - nothing was saved.");
    assertThat(defaultTokenFile()).doesNotExist();
    assertThat(keysFile()).doesNotExist();
  }

  @Test
  void aBidiControlInTheAccountNameIsShownAsASpace() throws Exception {
    allFromEnvironment();
    h.transport.reply(
        InMemoryTransport.ok(okSession(ID, "Ann" + Character.toString(0x202e) + "X")));
    answers.add(CODE);

    assertThat(run("--no-browser")).isZero();

    assertThat(outLines()).contains("Logged in as Ann X (" + ID + ").");
    assertThat(out()).doesNotContain(Character.toString(0x202e));
  }

  @Test
  void aLongAccountNameIsCutAt500CodePoints() throws Exception {
    allFromEnvironment();
    h.transport.reply(InMemoryTransport.ok(okSession(ID, "n".repeat(600))));
    answers.add(CODE);

    assertThat(run("--no-browser")).isZero();

    assertThat(outLines())
        .contains(
            "Logged in as " + "n".repeat(500) + Character.toString(0x2026) + " (" + ID + ").");
  }

  @Test
  void aControlCharacterInAnotherAccountIsShownAsASpace() throws Exception {
    env.put("TRADESMART_CLIENT_ID", ID);
    h.transport.reply(InMemoryTransport.ok(okSession("ab\\u001bc")));
    answers.addAll(List.of(APP, SECRET, CODE));

    assertThat(run("--no-browser")).isOne();

    assertThat(errLines())
        .containsExactly("This login belongs to account ab c, not TEST123 - nothing was saved.");
    assertThat(err()).doesNotContain("\u001b");
  }

  @Test
  void aLongAnotherAccountIsCutAt500CodePoints() throws Exception {
    env.put("TRADESMART_CLIENT_ID", ID);
    h.transport.reply(InMemoryTransport.ok(okSession("z".repeat(600))));
    answers.addAll(List.of(APP, SECRET, CODE));

    assertThat(run("--no-browser")).isOne();

    assertThat(errLines())
        .containsExactly(
            "This login belongs to account "
                + "z".repeat(500)
                + Character.toString(0x2026)
                + ", not TEST123 - nothing was saved.");
  }

  @Test
  void aControlCharacterInTheLoginFailureIsShownAsASpace() throws Exception {
    allFromEnvironment();
    h.transport.reply(
        InMemoryTransport.ok("{\"stat\":\"Not_Ok\",\"emsg\":\"Invalid\\u001b[31mcode\"}"));
    answers.add(CODE);

    assertThat(run("--no-browser")).isOne();

    assertThat(errLines())
        .containsExactly("Login failed: GenAcsTok failed: Invalid [31mcode" + NOTE);
    assertThat(err()).doesNotContain("\u001b");
  }

  @Test
  void theAccountCheckIgnoresCaseAndTheServerSpellingIsSaved() throws Exception {
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.addAll(List.of(APP, SECRET, CODE));

    assertThat(run("--no-browser", "--client-id", "test123")).isZero();

    assertThat(json(defaultTokenFile())).containsEntry("client_id", ID);
    assertThat(KeyFile.clientIds(keysFile())).containsExactly(ID);
  }

  // ---------------------------------------------------------------- prompts and the signup link

  @Test
  void aFirstLoginShowsTheSignupLinkOnceBeforeAskingTheClientId() throws Exception {
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.addAll(List.of(ID, APP, SECRET, CODE));

    assertThat(run("--no-browser")).isZero();

    assertThat(questions)
        .containsExactly(
            "Client id: ", "App key:  [hidden]", "Secret key:  [hidden]", "code or URL: ");
    assertThat(outLines().get(0))
        .isEqualTo(
            "No TradeSmart account yet? Open one at https://signup.tradesmartonline.in/"
                + "?utm_source=JavaSDK&utm_medium=Organic&utm_campaign=SDK_Open_Demat"
                + "&utm_content=cli&channel=Organic&platform=web");
    assertThat(out().split("utm_source=JavaSDK", -1)).hasSize(2);
  }

  @Test
  void aReturningUserIsNotShownTheSignupLink() throws Exception {
    Files.createDirectories(defaultTokenFile().getParent());
    Files.writeString(defaultTokenFile(), "{}");
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.addAll(List.of(ID, APP, SECRET, CODE));

    assertThat(run("--no-browser")).isZero();

    assertThat(out()).doesNotContain("signup");
  }

  @Test
  void theSignupLinkIsNotShownWhenTheClientIdIsGiven() throws Exception {
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.addAll(List.of(APP, SECRET, CODE));

    assertThat(run("--no-browser", "--client-id", ID)).isZero();

    assertThat(out()).doesNotContain("signup");
  }

  @Test
  void noClientIdIsAUsageError() throws Exception {
    assertThat(run()).isEqualTo(2);
    assertThat(errLines())
        .containsExactly("No client id given: pass --client-id or set TRADESMART_CLIENT_ID.");
  }

  @Test
  void noSecretKeyIsAUsageError() throws Exception {
    env.put("TRADESMART_CLIENT_ID", ID);
    env.put("TRADESMART_APP_KEY", APP);

    assertThat(run()).isEqualTo(2);

    assertThat(errLines()).containsExactly("No secret key given: set TRADESMART_SECRET_KEY.");
    assertThat(questions).containsExactly("Secret key:  [hidden]");
  }

  @Test
  void aBlankKeyIsAUsageError() throws Exception {
    env.put("TRADESMART_CLIENT_ID", ID);
    answers.addAll(List.of("  ", SECRET));

    assertThat(run()).isEqualTo(2);

    assertThat(errLines()).containsExactly("The app key must not be empty.");
    assertThat(h.transport.count()).isZero();
  }

  @Test
  void anInterruptedPromptIsCancelled() throws Exception {
    env.put("TRADESMART_CLIENT_ID", ID);
    answers.add("<cancel>");

    assertThat(run()).isOne();

    assertThat(errLines()).containsExactly("Cancelled.");
    assertThat(h.transport.count()).isZero();
  }

  // ---------------------------------------------------------------- saved keys

  @Test
  void typedKeysAreSavedAfterTheToken() throws Exception {
    env.put("TRADESMART_CLIENT_ID", ID);
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.addAll(List.of(APP, SECRET, CODE));

    assertThat(run("--no-browser")).isZero();

    assertThat(outLines())
        .endsWith(
            "Saved the App Key and Secret key for TEST123 to "
                + keysFile()
                + " (readable only by you, not encrypted); the next login uses them.",
            "Forget them with `" + PROG + " logout --forget-keys --client-id TEST123`.");
    Optional<SavedKeys> saved = KeyFile.read(keysFile(), ID);
    assertThat(saved).isPresent();
    assertThat(saved.get().appKey()).isEqualTo(APP);
    assertThat(saved.get().secretKey()).isNotNull();
    assertThat(saved.get().secretKey().reveal()).isEqualTo(SECRET);
  }

  @Test
  void anAppKeyOptionIsSavedButAnEnvironmentSecretIsNot() throws Exception {
    env.put("TRADESMART_CLIENT_ID", ID);
    env.put("TRADESMART_SECRET_KEY", SECRET);
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.add(CODE);

    assertThat(run("--no-browser", "--app-key", APP)).isZero();

    assertThat(out())
        .contains(
            "Saved the App Key for TEST123 to "
                + keysFile()
                + " (readable only by you, not encrypted); the next login uses them.");
    SavedKeys saved = KeyFile.read(keysFile(), ID).orElseThrow();
    assertThat(saved.appKey()).isEqualTo(APP);
    assertThat(saved.secretKey()).isNull();
  }

  @Test
  void noSaveKeysSavesNothing() throws Exception {
    env.put("TRADESMART_CLIENT_ID", ID);
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.addAll(List.of(APP, SECRET, CODE));

    assertThat(run("--no-browser", "--no-save-keys")).isZero();

    assertThat(keysFile()).doesNotExist();
    assertThat(defaultTokenFile()).exists();
  }

  @Test
  void savedKeysAreUsedAndSaid() throws Exception {
    KeyFile.save(keysFile(), ID, APP, SECRET);
    Files.writeString(defaultTokenFile(), "{}");
    env.put("TRADESMART_CLIENT_ID", "test123");
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.add(CODE);

    assertThat(run("--no-browser")).isZero();

    assertThat(questions).containsExactly("code or URL: ");
    assertThat(outLines().get(0))
        .isEqualTo("Using the App Key and Secret key saved for test123 in " + keysFile() + ".");
    assertThat(h.transport.body(0)).contains(Checksum.compute(APP, SECRET, CODE));
    assertThat(out()).doesNotContain("Saved the");
  }

  @Test
  void onlyTheMissingKeyIsTakenFromTheSavedFile() throws Exception {
    KeyFile.save(keysFile(), ID, null, SECRET);
    env.put("TRADESMART_CLIENT_ID", ID);
    env.put("TRADESMART_APP_KEY", APP);
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.add(CODE);

    assertThat(run("--no-browser")).isZero();

    assertThat(outLines().get(0))
        .isEqualTo("Using the Secret key saved for TEST123 in " + keysFile() + ".");
  }

  @Test
  void aFailedLoginWithSavedKeysSaysHowToForgetThem() throws Exception {
    KeyFile.save(keysFile(), ID, APP, SECRET);
    env.put("TRADESMART_CLIENT_ID", ID);
    h.transport.reply(InMemoryTransport.ok("{\"stat\":\"Not_Ok\",\"emsg\":\"Invalid checksum\"}"));
    answers.add(CODE);

    assertThat(run("--no-browser")).isOne();

    assertThat(errLines())
        .containsExactly(
            "Login failed: GenAcsTok failed: Invalid checksum" + NOTE,
            "The keys saved for TEST123 in "
                + keysFile()
                + " were used. If they are wrong or were changed on the API Dashboard, forget"
                + " them with `"
                + PROG
                + " logout --forget-keys --client-id TEST123` and log in again.");
    assertThat(KeyFile.read(keysFile(), ID)).as("the entry is kept").isPresent();
  }

  @Test
  void anUnusableSavedKeysFileStopsTheLoginBeforeAnyRequest() throws Exception {
    Files.createDirectories(keysFile().getParent());
    Files.writeString(keysFile(), "not json");
    makePrivate(keysFile());
    env.put("TRADESMART_CLIENT_ID", ID);

    assertThat(run()).isEqualTo(2);

    assertThat(errLines())
        .containsExactly(
            "Cannot log in with saved keys: the saved keys at "
                + keysFile()
                + " are not valid JSON. Remove that file with `"
                + PROG
                + " logout --forget-keys` (it removes every saved key there and the saved login),"
                + " or set TRADESMART_APP_KEY and TRADESMART_SECRET_KEY.");
    assertThat(h.transport.count()).isZero();
    assertThat(Files.readString(keysFile())).isEqualTo("not json");
  }

  @Test
  void aFailedKeySaveOnlyWarns() throws Exception {
    Files.createDirectories(keysFile());
    env.put("TRADESMART_CLIENT_ID", ID);
    env.put("TRADESMART_SECRET_KEY", SECRET);
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.add(CODE);

    assertThat(run("--no-browser", "--app-key", APP)).isZero();

    assertThat(errLines())
        .containsExactly(
            "The keys could not be saved: the saved keys at "
                + keysFile()
                + " cannot be read; the next login asks for them again.");
    assertThat(defaultTokenFile()).exists();
  }

  @Test
  @DisabledOnOs(OS.WINDOWS) // creating a symbolic link needs a privilege on Windows
  void aKeysFileLinkedToAnotherEnvironmentIsRefused() throws Exception {
    Path other = keysFile().resolveSibling("uat-credentials.json");
    KeyFile.save(other, ID, APP, SECRET);
    byte[] before = Files.readAllBytes(other);
    Files.createSymbolicLink(keysFile(), other.getFileName());
    env.put("TRADESMART_CLIENT_ID", ID);

    assertThat(run()).isEqualTo(2);
    assertThat(errLines())
        .containsExactly(
            "Cannot use the saved keys: "
                + keysFile()
                + " is a link to another environment's saved keys (uat-credentials.json); remove"
                + " the link (each environment keeps its own keys).");
    assertThat(questions).isEmpty();
    assertThat(h.transport.count()).isZero();

    errBytes.reset();
    assertThat(run("logout", "--forget-keys", "--client-id", ID)).isOne();
    assertThat(errLines())
        .containsExactly(
            "Cannot forget the keys of TEST123: "
                + keysFile()
                + " is a link to another environment's saved keys (uat-credentials.json); remove"
                + " the link (each environment keeps its own keys).");
    assertThat(Files.readAllBytes(other)).isEqualTo(before);
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void aDanglingLinkToAnotherEnvironmentIsRefusedToo() throws Exception {
    Files.createDirectories(keysFile().getParent());
    Files.createSymbolicLink(keysFile(), Path.of("dev-credentials.json"));
    env.put("TRADESMART_CLIENT_ID", ID);

    assertThat(run()).isEqualTo(2);
    assertThat(err()).contains("(dev-credentials.json)");
  }

  // ---------------------------------------------------------------- another token file

  @Test
  void anotherTokenFileGetsShellHints() throws Exception {
    allFromEnvironment();
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.add(CODE);
    Path custom = dir.resolve("work").resolve("my token.json");

    assertThat(run("--no-browser", "--token-file", "my token.json")).isZero();

    assertThat(outLines())
        .endsWith(
            "Saved to "
                + custom
                + ". For TradeSmart.fromEnv() to use this file, set TRADESMART_TOKEN_FILE in the"
                + " environment of your scripts:",
            "  export TRADESMART_TOKEN_FILE='" + custom + "'",
            "Remove the saved login with `" + PROG + " logout --token-file '" + custom + "'`.");
    assertThat(json(custom)).containsEntry("client_id", ID);
  }

  @Test
  void aPowerShellOnlyPathIsSaid() throws Exception {
    allFromEnvironment();
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.add(CODE);
    platform = Platform.WINDOWS;
    env.put("APPDATA", dir.resolve("config").toString());
    Path custom = dir.resolve("work").resolve("a$b.json");

    assertThat(run("--no-browser", "--token-file", "a$b.json")).isZero();

    assertThat(outLines())
        .contains(
            "  PowerShell: $env:TRADESMART_TOKEN_FILE = '" + custom + "'",
            "Remove the saved login with `"
                + PROG
                + " logout --token-file '"
                + custom
                + "'` (PowerShell).");
  }

  @Test
  void aTokenFileThatCannotBeWrittenFailsTheLogin() throws Exception {
    env.put("TRADESMART_CLIENT_ID", ID);
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.addAll(List.of(APP, SECRET, CODE));
    Files.createDirectories(dir.resolve("work").resolve("taken.json").resolve("child"));

    assertThat(run("--no-browser", "--token-file", "taken.json")).isOne();

    assertThat(errLines()).hasSize(1);
    assertThat(errLines().get(0))
        .startsWith("Logged in, but the token could not be saved to " + dir.resolve("work"))
        .endsWith(
            "Choose another file with --token-file PATH and run `"
                + PROG
                + " login` again (the login code is single-use).");
    assertThat(KeyFile.pathFor(dir.resolve("work").resolve("taken.json")))
        .as("typed keys are saved only after the token")
        .doesNotExist();
  }

  // ---------------------------------------------------------------- no secret is ever shown

  @Test
  void noOutputLineShowsTheTokenSecretChecksumOrCode() throws Exception {
    String checksum = Checksum.compute(APP, SECRET, CODE);
    // A login with typed keys, a pasted URL and saved keys.
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.addAll(List.of(ID, APP, SECRET, "http://127.0.0.1:8080/callback?code=" + CODE));
    assertThat(run("--no-browser")).isZero();
    // A login through the callback with the saved keys, refused by the server.
    h.transport.reply(InMemoryTransport.ok("{\"stat\":\"Not_Ok\",\"emsg\":\"Invalid code\"}"));
    answers.add(ID);
    browser = redirectTo("/callback?code=" + CODE, "/callback?code=" + CODE);
    assertThat(run()).isOne();
    assertThat(run("logout", "--forget-keys")).isZero();

    String all = out() + err() + String.join("\n", questions);
    for (String secret : List.of(TOKEN, SECRET, checksum, CODE)) {
      assertThat(all).doesNotContain(secret);
    }
    assertThat(all).doesNotContain("synthetic-access").doesNotContain("synthetic-auth");
  }

  // ---------------------------------------------------------------- logout

  @Test
  void logoutRemovesTheTokenOnly() throws Exception {
    KeyFile.save(keysFile(), ID, APP, SECRET);
    Files.writeString(defaultTokenFile(), "{}");

    assertThat(run("logout")).isZero();
    assertThat(run("logout")).isZero();

    assertThat(outLines())
        .containsExactly(
            "Removed the saved login at " + defaultTokenFile() + ".",
            "No saved login at " + defaultTokenFile() + ".");
    assertThat(keysFile()).exists();
  }

  @Test
  void logoutForgetsTheKeysOfOneClientId() throws Exception {
    KeyFile.save(keysFile(), ID, APP, SECRET);
    KeyFile.save(keysFile(), "OTHER9", APP, null);

    assertThat(run("logout", "--forget-keys", "--client-id", "test123")).isZero();
    assertThat(run("logout", "--forget-keys", "--client-id", "test123")).isZero();

    assertThat(outLines())
        .containsExactly(
            "No saved login at " + defaultTokenFile() + ".",
            "Forgot the saved keys for test123 in " + keysFile() + ".",
            "No saved login at " + defaultTokenFile() + ".",
            "No saved keys for test123 in " + keysFile() + ".");
    assertThat(KeyFile.clientIds(keysFile())).containsExactly("OTHER9");
  }

  @Test
  void logoutForgetsEveryClientId() throws Exception {
    KeyFile.save(keysFile(), ID, APP, SECRET);
    KeyFile.save(keysFile(), "OTHER9", APP, null);

    assertThat(run("logout", "--forget-keys")).isZero();
    assertThat(run("logout", "--forget-keys")).isZero();

    assertThat(outLines())
        .containsExactly(
            "No saved login at " + defaultTokenFile() + ".",
            "Forgot the saved keys of every client id (OTHER9, TEST123): removed "
                + keysFile()
                + ".",
            "No saved login at " + defaultTokenFile() + ".",
            "No saved keys at " + keysFile() + ".");
    assertThat(keysFile()).doesNotExist();
  }

  @Test
  void anUnusableKeysFileIsRemovedWholeButNotPerClientId() throws Exception {
    Files.createDirectories(keysFile().getParent());
    Files.writeString(keysFile(), "[]");
    makePrivate(keysFile());

    assertThat(run("logout", "--forget-keys", "--client-id", ID)).isOne();
    assertThat(errLines())
        .containsExactly(
            "Cannot forget the keys of TEST123: the saved keys at "
                + keysFile()
                + " are not a saved-keys file of this SDK. Run `"
                + PROG
                + " logout --forget-keys` (without --client-id) to remove the whole file.");

    assertThat(run("logout", "--forget-keys")).isZero();
    assertThat(outLines()).contains("Removed the unreadable saved keys file " + keysFile() + ".");
    assertThat(keysFile()).doesNotExist();
  }

  @Test
  void aBlankClientIdRemovesNothing() throws Exception {
    Files.createDirectories(defaultTokenFile().getParent());
    Files.writeString(defaultTokenFile(), "{}");

    assertThat(run("logout", "--forget-keys", "--client-id", " ")).isEqualTo(2);

    assertThat(defaultTokenFile()).exists();
    assertThat(out()).isEmpty();
  }

  @Test
  void theForgetCommandNamesAnotherTokenFile() throws Exception {
    Path custom = dir.resolve("work").resolve("t.json");
    KeyFile.save(KeyFile.pathFor(custom), ID, APP, SECRET);
    env.put("TRADESMART_CLIENT_ID", ID);
    h.transport.reply(InMemoryTransport.ok("{\"stat\":\"Not_Ok\",\"emsg\":\"Invalid code\"}"));
    answers.add(CODE);

    assertThat(run("--no-browser", "--token-file", "t.json")).isOne();

    assertThat(err())
        .contains(
            "`"
                + PROG
                + " logout --token-file '"
                + custom
                + "' --forget-keys --client-id TEST123`");
  }

  // ------------------------------------------------ the JDK server's logger and the save lock

  @Test
  void theJdkServerNeverLogsTheRequestLineEvenWithDebugLoggingOn() throws Exception {
    // The JDK's HTTP server logs each reply with its request line (the code) at DEBUG through
    // System.Logger "com.sun.net.httpserver", which defaults to java.util.logging.
    Logger jdk = Logger.getLogger("com.sun.net.httpserver");
    List<String> records = new CopyOnWriteArrayList<>();
    SimpleFormatter formatter = new SimpleFormatter();
    Handler handler =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            records.add(
                record.getMessage()
                    + " "
                    + Arrays.toString(record.getParameters())
                    + " "
                    + formatter.formatMessage(record));
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    handler.setLevel(Level.ALL);
    Level before = jdk.getLevel();
    jdk.setLevel(Level.ALL); // a user's debug logging configuration
    jdk.addHandler(handler);
    try (CallbackServer server = CallbackServer.start(InetAddress.getByAddress(LOOPBACK), 0)) {
      assertThat(get(server.port(), "/callback?code=" + CODE)).startsWith("200 ");
      assertThat(get(server.port(), "/callback?code=" + CODE)).startsWith("409 ");
      assertThat(get(server.port(), "/elsewhere?code=" + CODE)).startsWith("404 ");
      assertThat(get(server.port(), "/callback?nothing=" + CODE)).startsWith("400 ");
    } finally {
      jdk.removeHandler(handler);
      jdk.setLevel(before);
    }
    assertThat(records).noneMatch(line -> line.contains(CODE));
  }

  /** A lock recording, at each lock and unlock, whether the token and keys files exist. */
  private Lock recordingLock(List<String> events, Path token, Path keys) {
    ReentrantLock inner = new ReentrantLock();
    return new Lock() {
      private String state() {
        return "token=" + Files.exists(token) + " keys=" + Files.exists(keys);
      }

      @Override
      public void lock() {
        inner.lock();
        events.add("lock " + state());
      }

      @Override
      public void unlock() {
        events.add("unlock " + state());
        inner.unlock();
      }

      @Override
      public void lockInterruptibly() throws InterruptedException {
        throw new UnsupportedOperationException();
      }

      @Override
      public boolean tryLock() {
        throw new UnsupportedOperationException();
      }

      @Override
      public boolean tryLock(long time, TimeUnit unit) {
        throw new UnsupportedOperationException();
      }

      @Override
      public Condition newCondition() {
        throw new UnsupportedOperationException();
      }
    };
  }

  @Test
  void theTokenAndTheKeysAreWrittenHoldingTheSaveLock() throws Exception {
    List<String> events = new CopyOnWriteArrayList<>();
    saveLock = recordingLock(events, defaultTokenFile(), keysFile());
    env.put("TRADESMART_CLIENT_ID", ID);
    h.transport.reply(InMemoryTransport.ok(okSession(ID)));
    answers.addAll(List.of(APP, SECRET, CODE));

    assertThat(run("--no-browser")).isZero();

    assertThat(events)
        .containsExactly(
            "lock token=false keys=false",
            "unlock token=true keys=false",
            "lock token=true keys=false",
            "unlock token=true keys=true");
  }

  @Test
  void forgettingOneClientIdRewritesTheKeysHoldingTheSaveLock() throws Exception {
    KeyFile.save(keysFile(), ID, APP, SECRET);
    KeyFile.save(keysFile(), "OTHER9", APP, null);
    List<String> events = new CopyOnWriteArrayList<>();
    saveLock = recordingLock(events, defaultTokenFile(), keysFile());

    assertThat(run("logout", "--forget-keys", "--client-id", ID)).isZero();

    assertThat(events)
        .containsExactly("lock token=false keys=true", "unlock token=false keys=true");
    assertThat(KeyFile.clientIds(keysFile())).containsExactly("OTHER9");
  }

  @Test
  void anErrorIsReportedByItsTypeOnly() throws Exception {
    env.put("TRADESMART_CLIENT_ID", ID);
    answers.add("<error>");

    assertThat(run()).isOne();

    assertThat(errLines()).containsExactly("Unexpected error: AssertionError");
  }

  @Test
  void aVirtualMachineErrorIsNotCaught() {
    env.put("TRADESMART_CLIENT_ID", ID);
    answers.add("<vm-error>");

    assertThatThrownBy(this::run).isInstanceOf(StackOverflowError.class);
    assertThat(err()).isEmpty();
  }
}
