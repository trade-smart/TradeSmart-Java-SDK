package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.impl.transport.PreparedRequest;
import in.tradesmartonline.sdk.params.DownloadInstrumentsParams;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import in.tradesmartonline.sdk.support.VectorCalls;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code script_master_freshness.json} (§8.2): {@code downloadInstruments("NSE")} with the cached
 * file in a given state, on both clients, through the client's own script-master download with the
 * in-memory transport (conformance README): the clock pinned to {@code input.now}, the cached
 * file's modification time set to {@code file_mtime}, the {@code .checked} sidecar holding {@code
 * checked}. Checked: each request's {@code If-Modified-Since}, the file afterwards (downloaded or
 * cached, and its modification time) or the error, the sidecar text afterwards, and the WARNING
 * count.
 */
class ScriptMasterFreshnessVectorsTest {

  private static final String FILE = "script_master_freshness.json";

  /** The content of the cached file before the call. */
  private static final String CACHED = "Exchange,Token\nNSE,1\n";

  /** The content of a downloaded file. */
  private static final String DOWNLOADED = "Exchange,Token\nNSE,22\n";

  @TempDir Path dir;

  static Stream<Arguments> cases() {
    List<Arguments> out = new ArrayList<>();
    for (VectorFiles.VectorCase c : VectorFiles.load(FILE).cases()) {
      for (OutcomeWordsVectorsTest.Client client : OutcomeWordsVectorsTest.Client.values()) {
        out.add(Arguments.of(c.name(), client, c));
      }
    }
    return out.stream();
  }

  @ParameterizedTest(name = "{0} [{1}]")
  @MethodSource("cases")
  void vector(String name, OutcomeWordsVectorsTest.Client client, VectorFiles.VectorCase c)
      throws Exception {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    Path target = dir.resolve("NSE_symbols.txt");
    Path sidecar = dir.resolve("NSE_symbols.txt.checked");
    String fileMtime = (String) input.get("file_mtime");
    if (fileMtime != null) {
      Files.writeString(target, CACHED, StandardCharsets.UTF_8);
      Files.setLastModifiedTime(target, time(fileMtime));
    }
    String checked = (String) input.get("checked");
    if (checked != null) {
      Files.writeString(sidecar, checked, StandardCharsets.US_ASCII);
    }

    Harness h = new Harness();
    h.wallClock =
        Clock.fixed(OffsetDateTime.parse((String) input.get("now")).toInstant(), ZoneOffset.UTC);
    List<?> responses = (List<?>) input.get("responses");
    for (Object item : responses) {
      h.transport.reply(reply((Map<?, ?>) item));
    }
    AtomicInteger sent = new AtomicInteger();
    h.transport.afterSent(
        () -> {
          Map<?, ?> response = (Map<?, ?>) responses.get(sent.getAndIncrement());
          if (Boolean.TRUE.equals(response.get("delete_file"))) {
            try {
              Files.deleteIfExists(target);
            } catch (IOException e) {
              throw new AssertionError(e);
            }
          }
        });
    CapturedLog instrumentsLog = CapturedLog.create("tradesmart.instruments");
    ClientCore.Wiring wiring = withInstrumentsLog(h, instrumentsLog);
    DownloadInstrumentsParams params =
        DownloadInstrumentsParams.builder()
            .destDir(dir.toString())
            .force(Boolean.TRUE.equals(input.get("force")))
            .build();
    TradeSmart.Options options =
        TradeSmart.Options.builder().accessToken("synthetic-token").build();

    @Nullable Throwable error;
    @Nullable Object result = null;
    if (client == OutcomeWordsVectorsTest.Client.SYNC) {
      try (TradeSmart ts = TestClients.sync(VectorCalls.CLIENT_ID, options, wiring)) {
        Object[] box = new Object[1];
        error =
            OutcomeWordsVectorsTest.syncError(() -> box[0] = ts.downloadInstruments("NSE", params));
        result = box[0];
      }
    } else {
      try (AsyncTradeSmart ts = TestClients.async(VectorCalls.CLIENT_ID, options, wiring)) {
        var future = ts.downloadInstruments("NSE", params);
        error = OutcomeWordsVectorsTest.asyncError(future);
        if (error == null) {
          result = future.get();
        }
      }
    }

    List<?> expectedRequests = (List<?>) expected.get("requests");
    List<PreparedRequest> requests = h.transport.requests();
    assertThat(requests).hasSameSizeAs(expectedRequests);
    for (int i = 0; i < requests.size(); i++) {
      PreparedRequest request = requests.get(i);
      assertThat(request.method()).isEqualTo("GET");
      assertThat(request.uri().toString())
          .isEqualTo("https://v2api.tradesmartonline.in/NSE_symbols.txt.zip");
      assertThat(request.headers()).doesNotContainKey("Authorization");
      Object ims = ((Map<?, ?>) expectedRequests.get(i)).get("if_modified_since");
      assertThat(request.headers().get("If-Modified-Since")).as("request %d", i).isEqualTo(ims);
    }
    assertThat(h.transport.stateChangingFlags()).doesNotContain(true);

    if (expected.containsKey("error")) {
      String type = ((String) expected.get("error")).replaceFirst("Error$", "Exception");
      assertThat(error).isNotNull();
      assertThat(error.getClass().getSimpleName()).isEqualTo(type);
    } else {
      assertThat(error).isNull();
      assertThat(result).isEqualTo(target);
      String content = Files.readString(target, StandardCharsets.UTF_8);
      assertThat(content)
          .isEqualTo(expected.get("file").equals("downloaded") ? DOWNLOADED : CACHED);
      assertThat(Files.getLastModifiedTime(target).toInstant())
          .isEqualTo(time((String) expected.get("file_mtime")).toInstant());
    }
    String expectedChecked = (String) expected.get("checked");
    if (expectedChecked == null) {
      assertThat(sidecar).doesNotExist();
    } else {
      assertThat(Files.readString(sidecar, StandardCharsets.US_ASCII)).isEqualTo(expectedChecked);
    }
    assertThat(instrumentsLog.messages("WARN"))
        .hasSize(Integer.parseInt(((JsonNumber) expected.get("warnings")).text()));
    try (var files = Files.list(dir)) {
      assertThat(files.map(p -> p.getFileName().toString()))
          .as("no temp file left")
          .allMatch(n -> n.equals("NSE_symbols.txt") || n.equals("NSE_symbols.txt.checked"));
    }
  }

  /** The harness's wiring with the {@code tradesmart.instruments} logger captured. */
  static ClientCore.Wiring withInstrumentsLog(Harness h, CapturedLog instruments) {
    ClientCore.Wiring w = h.wiring();
    return new ClientCore.Wiring(
        w.transport(),
        w.wallClock(),
        w.limiterClock(),
        w.sleeper(),
        w.ordersLog(),
        w.transportLog(),
        w.rootLog(),
        instruments.log(),
        w.timer());
  }

  private static FileTime time(String isoOffset) {
    return FileTime.from(OffsetDateTime.parse(isoOffset).toInstant());
  }

  private static InMemoryTransport.Reply reply(Map<?, ?> response) throws IOException {
    if (response.containsKey("failure")) {
      return InMemoryTransport.failure((String) response.get("failure"));
    }
    int status = Integer.parseInt(((JsonNumber) response.get("status")).text());
    String lastModified = (String) response.get("last_modified");
    Map<String, List<String>> headers =
        lastModified == null ? Map.of() : Map.of("Last-Modified", List.of(lastModified));
    if (status == 200) {
      return InMemoryTransport.binary(200, zip("NSE_symbols.txt", DOWNLOADED), headers);
    }
    return new InMemoryTransport.Answer(status, "", headers);
  }

  /** A zip holding one member {@code name} with {@code text}. */
  static byte[] zip(String name, String text) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(out)) {
      zip.putNextEntry(new ZipEntry(name));
      zip.write(text.getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
    }
    return out.toByteArray();
  }
}
