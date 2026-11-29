package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.impl.instruments.ScriptMaster;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.impl.transport.PreparedRequest;
import in.tradesmartonline.sdk.impl.transport.RawResponse;
import in.tradesmartonline.sdk.impl.transport.Transport;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * One download per file however many callers find it stale at once (the lock around the freshness
 * decision and the download), and {@code instruments()} parsing anew on every call, outside the
 * parsed-row cache (sdk-behaviour.md §8.2, §8.4).
 */
@Timeout(60)
class ScriptMasterConcurrencyTest {

  private static final Instant NOW = Instant.parse("2026-11-10T04:30:00Z");
  private static final Map<String, List<String>> LAST_MODIFIED =
      Map.of("Last-Modified", List.of("Tue, 10 Nov 2026 01:30:00 GMT"));

  @TempDir Path dir;

  private final CapturedLog log = CapturedLog.create("tradesmart.instruments");

  /** A transport that answers every download slowly with the exchange's zip, counting by URL. */
  private static final class SlowZips implements Transport {
    final Map<String, AtomicInteger> downloads = new ConcurrentHashMap<>();

    /** When set, each download waits for it instead of the fixed pause. */
    volatile @Nullable CountDownLatch gate;

    @Override
    public RawResponse send(PreparedRequest request, SendOptions options) {
      String path = request.uri().getPath();
      downloads.computeIfAbsent(path, p -> new AtomicInteger()).incrementAndGet();
      String code = path.substring(path.lastIndexOf('/') + 1, path.indexOf('_'));
      try {
        CountDownLatch g = gate;
        if (g != null) {
          assertThat(g.await(30, TimeUnit.SECONDS)).isTrue();
        } else {
          Thread.sleep(300); // long enough for every other caller to arrive meanwhile
        }
        return RawResponse.of(200, LAST_MODIFIED, zip(code + "_symbols.txt", text(code)));
      } catch (InterruptedException | IOException e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    public CompletableFuture<RawResponse> sendAsync(PreparedRequest request, SendOptions options) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean isClosed() {
      return false;
    }

    @Override
    public void close() {}
  }

  private static String text(String code) {
    return "Exchange,Token,TradingSymbol\n" + code + ",22,ACC-EQ\n";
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

  private ScriptMaster scriptMaster(Transport transport) {
    return scriptMaster(transport, () -> {});
  }

  private ScriptMaster scriptMaster(Transport transport, Runnable ensureOpen) {
    return new ScriptMaster(
        ClientConfig.builder().instrumentsDir(dir.toString()).build(),
        () -> ScriptMaster.unclosed(transport),
        Clock.fixed(NOW, ZoneOffset.UTC),
        log.log(),
        name -> null,
        Platform.POSIX,
        ensureOpen);
  }

  /** A saved file older than the last daily refresh and never checked: a conditional GET is due. */
  private void stale(String code) throws IOException {
    Path file = dir.resolve(code + "_symbols.txt");
    Files.writeString(file, text(code), StandardCharsets.UTF_8);
    Files.setLastModifiedTime(file, FileTime.from(NOW.minus(Duration.ofDays(3))));
  }

  @Test
  void concurrentStaleReadsDownloadOnce() throws Exception {
    stale("NSE");
    stale("NFO");
    SlowZips transport = new SlowZips();
    ScriptMaster scriptMaster = scriptMaster(transport);
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<List<Map<String, String>>>> calls = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        String code = i % 2 == 0 ? "NSE" : "NFO";
        calls.add(
            pool.submit(
                () -> {
                  start.await();
                  return scriptMaster.instruments(code);
                }));
      }
      start.countDown();
      for (Future<List<Map<String, String>>> call : calls) {
        assertThat(call.get(30, TimeUnit.SECONDS)).hasSize(1);
      }
    } finally {
      pool.shutdownNow();
    }
    assertThat(transport.downloads)
        .containsOnlyKeys("/NSE_symbols.txt.zip", "/NFO_symbols.txt.zip");
    assertThat(transport.downloads.values()).allSatisfy(n -> assertThat(n).hasValue(1));
  }

  @Test
  void aCallerWhoseClientClosedWhileWaitingGetsTheClosedClientError() throws Exception {
    stale("NSE");
    SlowZips transport = new SlowZips();
    CountDownLatch release = new CountDownLatch(1);
    transport.gate = release;
    AtomicBoolean closed = new AtomicBoolean();
    ScriptMaster scriptMaster =
        scriptMaster(
            transport,
            () -> {
              if (closed.get()) {
                throw new ConfigurationException("client is closed; create a new client");
              }
            });
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Path> first = pool.submit(() -> scriptMaster.download("NSE", null, false));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (transport.downloads.isEmpty() && System.nanoTime() < deadline) {
        Thread.sleep(5);
      }
      assertThat(transport.downloads).isNotEmpty(); // the first caller holds the file's lock
      AtomicReference<@Nullable Thread> waiter = new AtomicReference<>();
      Future<Path> second =
          pool.submit(
              () -> {
                waiter.set(Thread.currentThread());
                return scriptMaster.download("NSE", null, false);
              });
      while ((waiter.get() == null || waiter.get().getState() != Thread.State.WAITING)
          && System.nanoTime() < deadline) {
        Thread.sleep(5);
      }
      assertThat(waiter.get())
          .isNotNull()
          .extracting(Thread::getState)
          .isEqualTo(Thread.State.WAITING);
      closed.set(true); // the client closes while the second caller waits for the lock
      release.countDown();

      assertThat(first.get(30, TimeUnit.SECONDS)).isEqualTo(dir.resolve("NSE_symbols.txt"));
      assertThatThrownBy(() -> second.get(30, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .cause()
          .isInstanceOf(ConfigurationException.class)
          .hasMessage("client is closed; create a new client");
    } finally {
      pool.shutdownNow();
    }
    assertThat(transport.downloads.get("/NSE_symbols.txt.zip")).hasValue(1);
  }

  @Test
  void instrumentsReturnsAFreshListEachCall() throws Exception {
    // sdk-behaviour.md §8.4: instruments() does not use the row cache; each call parses anew.
    stale("NSE");
    SlowZips transport = new SlowZips();
    ScriptMaster scriptMaster = scriptMaster(transport);

    List<Map<String, String>> first = scriptMaster.instruments("NSE");
    List<Map<String, String>> second = scriptMaster.instruments("nse");

    assertThat(first)
        .containsExactly(Map.of("Exchange", "NSE", "Token", "22", "TradingSymbol", "ACC-EQ"));
    assertThat(second).isEqualTo(first).isNotSameAs(first);
    assertThat(scriptMaster.index("NSE").rows()).isEqualTo(first).isNotSameAs(first);
    assertThat(transport.downloads.values()).allSatisfy(n -> assertThat(n).hasValue(1));
  }
}
