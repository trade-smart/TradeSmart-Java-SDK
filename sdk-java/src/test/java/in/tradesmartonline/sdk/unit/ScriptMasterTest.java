package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.errors.APIException;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.RateLimitException;
import in.tradesmartonline.sdk.errors.RequestTimeoutException;
import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.instruments.Parser;
import in.tradesmartonline.sdk.impl.instruments.RowCache;
import in.tradesmartonline.sdk.impl.instruments.ScriptMaster;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.impl.transport.PreparedRequest;
import in.tradesmartonline.sdk.impl.transport.RawResponse;
import in.tradesmartonline.sdk.impl.transport.Transport;
import in.tradesmartonline.sdk.impl.transport.TransportFailure;
import in.tradesmartonline.sdk.params.DownloadInstrumentsParams;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import in.tradesmartonline.sdk.support.Poll;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The script-master download and read rules the vectors do not cover (sdk-behaviour.md §8.1, §8.2,
 * §8.4): the zip member choice, bad zips, status errors, the {@code Last-Modified} stamp never
 * later than now, exchange validation, a closed client, the second download of a file removed
 * before it was read, and the row cache on the client.
 */
class ScriptMasterTest {

  private static final Instant NOW = Instant.parse("2026-11-10T04:30:00Z");
  private static final String TEXT = "Exchange,Token,TradingSymbol\nNSE,22,ACC-EQ\n";
  private static final Map<String, List<String>> LAST_MODIFIED =
      Map.of("Last-Modified", List.of("Tue, 10 Nov 2026 01:30:00 GMT"));

  @TempDir Path dir;

  private final Harness h = new Harness();
  private final CapturedLog instrumentsLog = CapturedLog.create("tradesmart.instruments");

  private TradeSmart client() {
    h.wallClock = Clock.fixed(NOW, ZoneOffset.UTC);
    ClientConfig config = ClientConfig.builder().instrumentsDir(dir.toString()).build();
    return TestClients.sync(
        "TEST123",
        TradeSmart.Options.builder().accessToken("synthetic-token").config(config).build(),
        wiring());
  }

  private ClientCore.Wiring wiring() {
    ClientCore.Wiring w = h.wiring();
    return new ClientCore.Wiring(
        w.transport(),
        w.wallClock(),
        w.limiterClock(),
        w.sleeper(),
        w.ordersLog(),
        w.transportLog(),
        w.rootLog(),
        instrumentsLog.log(),
        w.timer());
  }

  /** A zip of {@code (name, text)} pairs, in order. */
  static byte[] zip(String... entries) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(out)) {
      for (int i = 0; i < entries.length; i += 2) {
        zip.putNextEntry(new ZipEntry(entries[i]));
        zip.write(entries[i + 1].getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
      }
    }
    return out.toByteArray();
  }

  private static InMemoryTransport.Reply zipReply(byte[] zip) {
    return InMemoryTransport.binary(200, zip, LAST_MODIFIED);
  }

  @Test
  void theExchangeMemberIsChosenAndMemberPathsAreNotUsed() throws Exception {
    h.transport.reply(
        zipReply(
            zip(
                "readme.TXT", "first",
                "dir/", "",
                "../../evil/nse_symbols.TXT", TEXT,
                "NSE_other.txt", "later")));
    try (TradeSmart ts = client()) {
      Path path = ts.downloadInstruments(Exchange.NSE);
      assertThat(path).isEqualTo(dir.resolve("NSE_symbols.txt"));
      assertThat(Files.readString(path)).isEqualTo(TEXT);
    }
    assertThat(dir.getParent().resolve("evil")).doesNotExist();
  }

  @Test
  void withoutAnExchangeMemberTheFirstTextFileIsUsed() throws Exception {
    h.transport.reply(zipReply(zip("data.bin", "x", "a/first.txt", TEXT, "second.txt", "y")));
    try (TradeSmart ts = client()) {
      assertThat(Files.readString(ts.downloadInstruments("nse"))).isEqualTo(TEXT);
    }
  }

  @Test
  void aZipWithoutATextFileOrNoZipIsAParseError() throws Exception {
    h.transport.reply(zipReply(zip("data.bin", "x")));
    h.transport.reply(
        InMemoryTransport.binary(200, "not a zip".getBytes(StandardCharsets.UTF_8), Map.of()));
    try (TradeSmart ts = client()) {
      assertThatThrownBy(() -> ts.downloadInstruments("NSE"))
          .isInstanceOf(ResponseParseException.class)
          .hasMessageContaining("no .txt file");
      assertThatThrownBy(() -> ts.downloadInstruments("NSE"))
          .isInstanceOf(ResponseParseException.class)
          .hasMessageContaining("not a valid zip file");
    }
    assertThat(dir.resolve("NSE_symbols.txt")).doesNotExist();
    assertThat(dir.resolve("NSE_symbols.txt.checked")).doesNotExist();
  }

  @Test
  void statusErrorsCarryTheRedactedCutBody() throws Exception {
    String body = "{\"susertoken\":\"abc\"," + "\"pad\":\"" + "x".repeat(800) + "\"}";
    h.transport.reply(InMemoryTransport.status(429, body), InMemoryTransport.status(418, "teapot"));
    try (TradeSmart ts = client()) {
      assertThatThrownBy(() -> ts.downloadInstruments("NSE"))
          .isInstanceOfSatisfying(
              RateLimitException.class,
              e -> {
                assertThat(e.httpStatus()).isEqualTo(429);
                assertThat(e.endpoint()).isEqualTo("script_master");
                assertThat(e.getMessage()).isEqualTo("script_master: HTTP 429");
                assertThat((String) e.raw()).doesNotContain("abc").hasSize(500);
              });
      assertThatThrownBy(() -> ts.downloadInstruments("NSE"))
          .isExactlyInstanceOf(APIException.class)
          .hasMessage("script_master: HTTP 418");
    }
    assertThat(h.transport.count()).isEqualTo(2);
  }

  @Test
  void aFutureLastModifiedIsCappedAtNow() throws Exception {
    h.transport.reply(
        InMemoryTransport.binary(
            200,
            zip("NSE_symbols.txt", TEXT),
            Map.of("Last-Modified", List.of("Wed, 11 Nov 2026 01:30:00 GMT"))));
    try (TradeSmart ts = client()) {
      Path path = ts.downloadInstruments("NSE");
      assertThat(Files.getLastModifiedTime(path).toInstant()).isEqualTo(NOW);
      assertThat(Files.readString(dir.resolve("NSE_symbols.txt.checked")))
          .isEqualTo("2026-11-10T04:30:00+00:00");
    }
  }

  @Test
  void anUnknownExchangeIsRefusedBeforeAnything() throws Exception {
    try (TradeSmart ts = client()) {
      assertThatThrownBy(() -> ts.downloadInstruments("XYZ"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("NSE, BSE, NFO, BFO, CDS, BCD, MCX");
      assertThatThrownBy(() -> ts.instruments(Exchange.of("ABC")))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThat(h.transport.calls()).isZero();
  }

  @Test
  void aClosedClientSendsNothing() throws Exception {
    TradeSmart ts = client();
    ts.close();
    assertThatThrownBy(() -> ts.downloadInstruments("NSE"))
        .isInstanceOf(ConfigurationException.class)
        .hasMessage("client is closed; create a new client");
    assertThatThrownBy(() -> ts.instruments("NSE")).isInstanceOf(ConfigurationException.class);
    assertThat(h.transport.calls()).isZero();
  }

  @Test
  void instrumentsParsesAFreshListEveryCall() throws Exception {
    h.transport.reply(zipReply(zip("NSE_symbols.txt", TEXT)));
    try (TradeSmart ts = client()) {
      List<Map<String, String>> first = ts.instruments("NSE");
      List<Map<String, String>> second = ts.instruments(Exchange.NSE);
      assertThat(first)
          .containsExactly(Map.of("Exchange", "NSE", "Token", "22", "TradingSymbol", "ACC-EQ"));
      assertThat(second).isEqualTo(first).isNotSameAs(first);
    }
    assertThat(h.transport.count()).isEqualTo(1);
  }

  @Test
  void asyncClientDownloadsAndParses() throws Exception {
    h.transport.reply(zipReply(zip("NSE_symbols.txt", TEXT)));
    h.wallClock = Clock.fixed(NOW, ZoneOffset.UTC);
    ClientConfig config = ClientConfig.builder().instrumentsDir(dir.toString()).build();
    try (AsyncTradeSmart ts =
        TestClients.async(
            "TEST123",
            TradeSmart.Options.builder().accessToken("synthetic-token").config(config).build(),
            wiring())) {
      Path path =
          ts.downloadInstruments("NSE", DownloadInstrumentsParams.builder().build())
              .get(10, TimeUnit.SECONDS);
      assertThat(path).isEqualTo(dir.resolve("NSE_symbols.txt"));
      assertThat(ts.instruments(Exchange.NSE).get(10, TimeUnit.SECONDS)).hasSize(1);
      assertThatThrownBy(() -> ts.instruments("XYZ").get(10, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(IllegalArgumentException.class);
    }
    assertThat(h.transport.count()).isEqualTo(1);
  }

  @Test
  void cancellingAnAsyncDownloadInterruptsIt() throws Exception {
    h.transport.reply(InMemoryTransport.hang(), zipReply(zip("NSE_symbols.txt", TEXT)));
    h.wallClock = Clock.fixed(NOW, ZoneOffset.UTC);
    ClientConfig config = ClientConfig.builder().instrumentsDir(dir.toString()).build();
    AsyncTradeSmart ts =
        TestClients.async(
            "TEST123",
            TradeSmart.Options.builder().accessToken("synthetic-token").config(config).build(),
            wiring());
    var hung = ts.downloadInstruments("NSE");
    Poll.until(
        () -> h.transport.count() > 0, Duration.ofSeconds(10), () -> "the download never started");
    assertThat(h.transport.count()).isEqualTo(1);
    assertThat(hung.cancel(true)).isTrue();
    // The client stays usable.
    assertThat(ts.downloadInstruments("NSE").get(10, TimeUnit.SECONDS))
        .isEqualTo(dir.resolve("NSE_symbols.txt"));
    // close() waits (up to 5 s) for the client's threads: a download still hanging would hold it.
    long start = System.nanoTime();
    ts.close();
    assertThat(System.nanoTime() - start).isLessThan(TimeUnit.SECONDS.toNanos(3));
    assertThat(h.transport.count()).isEqualTo(2);
  }

  @Test
  void theRowCacheIsPerClientAndKeyedByTheFile() throws Exception {
    h.transport.reply(zipReply(zip("NSE_symbols.txt", TEXT)));
    try (TradeSmart ts = client()) {
      ScriptMaster scriptMaster = TestClients.core(ts).scriptMaster();
      RowCache.Index first = scriptMaster.index("NSE");
      assertThat(scriptMaster.index("nse")).isSameAs(first);
      assertThat(first.instrumentRow("acc-eq")).containsEntry("Token", "22");
    }
    assertThat(h.transport.count()).isEqualTo(1);
  }

  @Test
  void aFileRemovedBeforeItIsReadIsDownloadedOnceMore() throws Exception {
    h.transport.reply(
        zipReply(zip("NSE_symbols.txt", TEXT)), zipReply(zip("NSE_symbols.txt", TEXT)));
    ScriptMaster scriptMaster = directScriptMaster();
    AtomicInteger reads = new AtomicInteger();
    List<Map<String, String>> rows =
        scriptMaster.withFile(
            "NSE",
            file -> {
              if (reads.incrementAndGet() == 1) {
                delete(file);
              }
              return Parser.load(file);
            });
    assertThat(rows).hasSize(1);
    assertThat(reads).hasValue(2);
    assertThat(h.transport.count()).isEqualTo(2);
  }

  @Test
  void aFileRemovedTwiceIsAParseError() throws Exception {
    h.transport.reply(
        zipReply(zip("NSE_symbols.txt", TEXT)), zipReply(zip("NSE_symbols.txt", TEXT)));
    ScriptMaster scriptMaster = directScriptMaster();
    assertThatThrownBy(
            () ->
                scriptMaster.withFile(
                    "NSE",
                    file -> {
                      delete(file);
                      return Parser.load(file);
                    }))
        .isInstanceOfSatisfying(
            ResponseParseException.class,
            e -> {
              assertThat(e.getMessage())
                  .isEqualTo(
                      "script master file NSE_symbols.txt was removed before it could be read;"
                          + " download the instruments again");
              assertThat(e.httpStatus()).isEqualTo(200);
            });
    assertThat(h.transport.count()).isEqualTo(2);
  }

  @Test
  void parserLoadOfAMissingFileIsNoSuchFile() {
    assertThatThrownBy(() -> Parser.load(dir.resolve("NSE_symbols.txt")))
        .isInstanceOf(NoSuchFileException.class);
  }

  private static void delete(Path file) {
    try {
      Files.delete(file);
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  // ---------------------------------------------------------------- total deadline (§8.1)

  @Test
  void theDownloadSendsTheTotalDeadline() throws Exception {
    h.transport.reply(zipReply(zip("NSE_symbols.txt", TEXT)));
    List<Transport.SendOptions> sent = new CopyOnWriteArrayList<>();
    assertThat(recordingScriptMaster(sent).download("NSE", null, false))
        .isEqualTo(dir.resolve("NSE_symbols.txt"));
    assertThat(ScriptMaster.DOWNLOAD_TOTAL).isEqualTo(Duration.ofMinutes(5));
    assertThat(sent).hasSize(1);
    Transport.SendOptions options = sent.get(0);
    assertThat(options.stateChanging()).isFalse();
    assertThat(options.idleBodyTimeout()).isTrue();
    assertThat(options.totalTimeout()).isEqualTo(ScriptMaster.DOWNLOAD_TOTAL);
  }

  @Test
  void aDownloadPastItsTotalDeadlineIsARequestTimeout() throws Exception {
    // What the transport reports when the total deadline ends a download (JdkTransportTest).
    h.transport.reply(InMemoryTransport.failure("read_timeout"));
    List<Transport.SendOptions> sent = new CopyOnWriteArrayList<>();
    ScriptMaster master = recordingScriptMaster(sent);
    assertThatThrownBy(() -> master.download("NSE", null, false))
        .isInstanceOf(RequestTimeoutException.class);
    assertThat(sent)
        .extracting(Transport.SendOptions::totalTimeout)
        .containsExactly(ScriptMaster.DOWNLOAD_TOTAL);
    assertThat(dir.resolve("NSE_symbols.txt")).doesNotExist();
  }

  @Test
  void aReCheckPastItsTotalDeadlineKeepsTheSavedFile() throws Exception {
    // A file saved before today's refresh (07:00 IST; NOW is 10:00 IST) is re-checked.
    Path saved = dir.resolve("NSE_symbols.txt");
    Files.writeString(saved, TEXT);
    Files.setLastModifiedTime(saved, FileTime.from(Instant.parse("2026-11-09T00:00:00Z")));
    h.transport.reply(InMemoryTransport.failure("read_timeout"));
    List<Transport.SendOptions> sent = new CopyOnWriteArrayList<>();
    assertThat(recordingScriptMaster(sent).download("NSE", null, false)).isEqualTo(saved);
    assertThat(h.transport.requests().get(0).headers()).containsKey("If-Modified-Since");
    assertThat(sent)
        .extracting(Transport.SendOptions::totalTimeout)
        .containsExactly(ScriptMaster.DOWNLOAD_TOTAL);
    assertThat(Files.readString(saved)).isEqualTo(TEXT);
    assertThat(instrumentsLog.messages("WARN"))
        .anyMatch(m -> m.contains("re-check failed: RequestTimeoutException"));
  }

  /** A script master on {@link #h}'s transport that records each request's send options. */
  private ScriptMaster recordingScriptMaster(List<Transport.SendOptions> sent) {
    Transport transport = h.transport;
    Transport recording =
        new Transport() {
          @Override
          public RawResponse send(PreparedRequest request, SendOptions options)
              throws TransportFailure {
            sent.add(options);
            return transport.send(request, options);
          }

          @Override
          public CompletableFuture<RawResponse> sendAsync(
              PreparedRequest request, SendOptions options) {
            sent.add(options);
            return transport.sendAsync(request, options);
          }

          @Override
          public boolean isClosed() {
            return transport.isClosed();
          }

          @Override
          public void close() {}
        };
    return new ScriptMaster(
        ClientConfig.builder().instrumentsDir(dir.toString()).build(),
        () -> recording,
        Clock.fixed(NOW, ZoneOffset.UTC),
        instrumentsLog.log(),
        name -> null,
        Platform.POSIX,
        () -> {});
  }

  private ScriptMaster directScriptMaster() {
    Transport transport = h.transport;
    return new ScriptMaster(
        ClientConfig.builder().instrumentsDir(dir.toString()).build(),
        () -> ScriptMaster.unclosed(transport),
        Clock.fixed(NOW, ZoneOffset.UTC),
        instrumentsLog.log(),
        name -> null,
        Platform.POSIX,
        () -> {});
  }
}
