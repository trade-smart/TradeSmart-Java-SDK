package in.tradesmartonline.sdk.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.errors.RequestTimeoutException;
import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.errors.ServerException;
import in.tradesmartonline.sdk.params.DownloadInstrumentsParams;
import in.tradesmartonline.sdk.support.NetworkGuard;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The script-master download end to end (sdk-behaviour.md §8.1, §8.2) against a loopback server:
 * the file and its {@code .checked} sidecar are written into the configured folder; a redirect is
 * not followed; a failed download is not retried; a second call within the re-check window sends
 * nothing; both clients.
 */
@Timeout(60)
class InstrumentsTest {

  private static final String TEXT =
      "Exchange,Token,LotSize,Symbol,TradingSymbol,Instrument,TickSize,\n"
          + "NSE,22,1,ACC,ACC-EQ,EQ,0.05,\n";

  private static final DateTimeFormatter HTTP_DATE =
      DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
          .withZone(ZoneOffset.UTC);

  /** One request as the server saw it. */
  record Seen(
      String method,
      String path,
      @Nullable String ifModifiedSince,
      @Nullable String auth,
      @Nullable String userAgent,
      int clientPort) {}

  /** One answer. */
  record Reply(int status, byte[] body, Map<String, String> headers) {}

  /** Body pieces and the pause before each piece after the first ({@code 0}: all at once). */
  private volatile int pieces = 1;

  private volatile long gapMillis;

  /** The read timeout of the clients ({@link #config()}). */
  private volatile double readTimeout = 10;

  @TempDir Path dir;

  private final List<Seen> seen = new CopyOnWriteArrayList<>();
  private volatile Reply reply = new Reply(500, new byte[0], Map.of());
  private HttpServer server;
  private ExecutorService executor;
  private String base;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    executor =
        Executors.newCachedThreadPool(
            r -> {
              Thread t = new Thread(r, "test-script-master");
              t.setDaemon(true);
              return t;
            });
    server.setExecutor(executor);
    server.createContext("/", this::handle);
    server.start();
    base =
        NetworkGuard.checkedUri("http://127.0.0.1:" + server.getAddress().getPort() + "/files")
            .toString();
  }

  @AfterEach
  void stop() {
    server.stop(0);
    executor.shutdownNow();
  }

  private void handle(HttpExchange exchange) throws IOException {
    try {
      exchange.getRequestBody().readAllBytes();
      var h = exchange.getRequestHeaders();
      seen.add(
          new Seen(
              exchange.getRequestMethod(),
              exchange.getRequestURI().getPath(),
              h.getFirst("If-Modified-Since"),
              h.getFirst("Authorization"),
              h.getFirst("User-Agent"),
              exchange.getRemoteAddress().getPort()));
      Reply r = reply;
      r.headers().forEach((k, v) -> exchange.getResponseHeaders().add(k, v));
      exchange.sendResponseHeaders(r.status(), r.body().length == 0 ? -1 : r.body().length);
      if (r.body().length > 0) {
        try (OutputStream os = exchange.getResponseBody()) {
          int n = pieces;
          int size = (r.body().length + n - 1) / n;
          for (int i = 0; i < n; i++) {
            if (i > 0) {
              Thread.sleep(gapMillis);
            }
            int from = Math.min(i * size, r.body().length);
            os.write(r.body(), from, Math.min(size, r.body().length - from));
            os.flush();
          }
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    } finally {
      exchange.close();
    }
  }

  private ClientConfig config() {
    return ClientConfig.builder()
        .scriptMasterBaseUrl(base + "/")
        .instrumentsDir(dir.toString())
        .readTimeout(readTimeout)
        .build();
  }

  private TradeSmart.Options options() {
    return TradeSmart.Options.builder().accessToken("synthetic-token").config(config()).build();
  }

  private static byte[] zip(String name, String text) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(out)) {
      zip.putNextEntry(new ZipEntry(name));
      zip.write(text.getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
    }
    return out.toByteArray();
  }

  /** A 200 with the zip, last modified three days ago (older than the last daily refresh). */
  private Reply olderFile() throws IOException {
    Instant modified =
        Instant.now().minus(Duration.ofDays(3)).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    return new Reply(
        200, zip("NSE_symbols.txt", TEXT), Map.of("Last-Modified", HTTP_DATE.format(modified)));
  }

  @Test
  void aDownloadWritesTheFileAndTheSidecar() throws Exception {
    reply = olderFile();
    try (TradeSmart ts = new TradeSmart("TEST123", options())) {
      Path path = ts.downloadInstruments(Exchange.NSE);
      assertThat(path).isEqualTo(dir.resolve("NSE_symbols.txt"));
      assertThat(Files.readString(path, StandardCharsets.UTF_8)).isEqualTo(TEXT);
      String stamp =
          Files.readString(dir.resolve("NSE_symbols.txt.checked"), StandardCharsets.US_ASCII);
      assertThat(Instant.parse(stamp.replace("+00:00", "Z")))
          .isBetween(Instant.now().minusSeconds(60), Instant.now());
      assertThat(Files.getLastModifiedTime(path).toInstant())
          .isBefore(Instant.now().minus(Duration.ofDays(2)));
    }
    assertThat(seen).hasSize(1);
    Seen request = seen.get(0);
    assertThat(request.method()).isEqualTo("GET");
    assertThat(request.path()).isEqualTo("/files/NSE_symbols.txt.zip");
    assertThat(request.ifModifiedSince()).isNull();
    assertThat(request.auth()).isNull();
    assertThat(request.userAgent()).startsWith("tradesmart-java/");
  }

  @Test
  void aSecondCallWithinTheRecheckWindowSendsNothing() throws Exception {
    reply = olderFile();
    try (TradeSmart ts = new TradeSmart("TEST123", options());
        AsyncTradeSmart async = new AsyncTradeSmart("TEST123", options())) {
      List<Map<String, String>> rows = ts.instruments("NSE");
      assertThat(rows).hasSize(1);
      assertThat(rows.get(0)).containsEntry("TradingSymbol", "ACC-EQ").containsEntry("", "");
      assertThat(ts.instruments("NSE")).isEqualTo(rows);
      assertThat(async.instruments(Exchange.NSE).get(10, TimeUnit.SECONDS)).isEqualTo(rows);
      assertThat(
              async
                  .downloadInstruments("NSE", DownloadInstrumentsParams.builder().build())
                  .get(10, TimeUnit.SECONDS))
          .isEqualTo(dir.resolve("NSE_symbols.txt"));
    }
    assertThat(seen).hasSize(1);
  }

  @Test
  void aForcedDownloadIsSentAgain() throws Exception {
    reply = olderFile();
    try (TradeSmart ts = new TradeSmart("TEST123", options())) {
      ts.downloadInstruments("NSE");
      ts.downloadInstruments("NSE", DownloadInstrumentsParams.builder().force(true).build());
    }
    assertThat(seen).hasSize(2);
    assertThat(seen.get(1).ifModifiedSince()).isNull();
  }

  @Test
  void eachDownloadUsesAFreshConnection() throws Exception {
    // A fresh HTTP client per download: no pooled connection is ever reused, so a
    // stale one cannot make the JDK resend the GET hidden from the SDK.
    reply = olderFile();
    try (TradeSmart ts = new TradeSmart("TEST123", options())) {
      DownloadInstrumentsParams force = DownloadInstrumentsParams.builder().force(true).build();
      ts.downloadInstruments("NSE", force);
      ts.downloadInstruments("NSE", force);
      ts.downloadInstruments("NSE", force);
    }
    assertThat(seen).hasSize(3);
    assertThat(seen).extracting(Seen::clientPort).doesNotHaveDuplicates();
  }

  @Test
  void aSlowBodyWithShortGapsIsReadInFull() throws Exception {
    // read_timeout is the longest wait for the next part of the body (Python, JavaScript), not a
    // limit on the whole download: 35 pieces 100 ms apart take at least 3.4 s with a 3 s read
    // timeout. The server shares this JVM, so a stall of the loaded machine delays its next piece
    // while the client's clock runs on: each wait is far below the read timeout, so only a stall
    // of about 2.9 s can make a piece late.
    reply = olderFile();
    readTimeout = 3;
    pieces = 35;
    gapMillis = 100;
    try (TradeSmart ts = new TradeSmart("TEST123", options());
        AsyncTradeSmart async = new AsyncTradeSmart("TEST123", options())) {
      long start = System.nanoTime();
      Path path = ts.downloadInstruments("NSE");
      assertThat(System.nanoTime() - start).isGreaterThan(TimeUnit.SECONDS.toNanos(3));
      assertThat(Files.readString(path, StandardCharsets.UTF_8)).isEqualTo(TEXT);
      DownloadInstrumentsParams force = DownloadInstrumentsParams.builder().force(true).build();
      start = System.nanoTime();
      assertThat(async.downloadInstruments("NSE", force).get(30, TimeUnit.SECONDS)).isEqualTo(path);
      assertThat(System.nanoTime() - start).isGreaterThan(TimeUnit.SECONDS.toNanos(3));
    }
    assertThat(seen).hasSize(2);
  }

  @Test
  void aGapLongerThanTheReadTimeoutTimesOut() throws Exception {
    reply = olderFile();
    readTimeout = 1;
    pieces = 2;
    gapMillis = 3000;
    try (TradeSmart ts = new TradeSmart("TEST123", options())) {
      assertThatThrownBy(() -> ts.downloadInstruments("NSE"))
          .isInstanceOf(RequestTimeoutException.class);
    }
    assertThat(seen).as("never retried").hasSize(1);
    assertThat(dir.resolve("NSE_symbols.txt")).doesNotExist();
  }

  @Test
  void aRedirectIsNotFollowed() throws Exception {
    reply = new Reply(302, new byte[0], Map.of("Location", base + "/elsewhere.zip"));
    try (TradeSmart ts = new TradeSmart("TEST123", options())) {
      assertThatThrownBy(() -> ts.downloadInstruments("NSE"))
          .isInstanceOfSatisfying(
              ResponseParseException.class,
              e -> {
                assertThat(e.httpStatus()).isEqualTo(302);
                assertThat(e.getMessage()).contains("redirects are never followed");
              });
    }
    assertThat(seen).extracting(Seen::path).containsExactly("/files/NSE_symbols.txt.zip");
    assertThat(dir.resolve("NSE_symbols.txt")).doesNotExist();
  }

  @Test
  void aFailedDownloadIsNotRetried() throws Exception {
    reply = new Reply(503, "busy".getBytes(StandardCharsets.UTF_8), Map.of());
    try (TradeSmart ts = new TradeSmart("TEST123", options());
        AsyncTradeSmart async = new AsyncTradeSmart("TEST123", options())) {
      assertThatThrownBy(() -> ts.downloadInstruments("NSE")).isInstanceOf(ServerException.class);
      assertThat(seen).hasSize(1);
      assertThatThrownBy(() -> async.downloadInstruments("NSE").get(10, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(ServerException.class);
    }
    assertThat(seen).hasSize(2);
    assertThat(dir.resolve("NSE_symbols.txt")).doesNotExist();
  }
}
