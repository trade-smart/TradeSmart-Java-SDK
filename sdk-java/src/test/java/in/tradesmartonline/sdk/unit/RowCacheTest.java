package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.impl.instruments.Parser;
import in.tradesmartonline.sdk.impl.instruments.RowCache;
import in.tradesmartonline.sdk.support.Poll;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The parsed-row cache (sdk-behaviour.md §8.4): option rows by upper-cased {@code TradingSymbol},
 * future rows by upper-cased ({@code Symbol}, {@code Exchange}), the first row of every instrument
 * by trimmed upper-cased {@code TradingSymbol}, all in file order; one entry per exchange keyed by
 * (path, mtime in ns, size); concurrent first calls parse once.
 */
@Timeout(30)
class RowCacheTest {

  private static final String NFO =
      "Exchange,Token,LotSize,Symbol,TradingSymbol,Expiry,Instrument,OptionType,StrikePrice,TickSize,\n"
          + "NFO,1,75,NIFTY,NIFTY25NOV26F,25-NOV-2026,FUTIDX,XX,0,0.05,\n"
          + "NFO,2,75,NIFTY,NIFTY25NOV26C24000,25-NOV-2026,OPTIDX,CE,24000,0.05,\n"
          + "NFO,3,75,NIFTY,NIFTY30DEC26F,30-DEC-2026,FUTIDX,XX,0,0.05,\n"
          + "nfo,4,75,nifty,nifty25nov26c24000,25-NOV-2026,optidx,CE,24000,0.05,\n"
          + "NFO,5,1,RELIANCE, RELIANCE-EQ ,,EQ,,,0.05,\n";

  @TempDir Path dir;

  private Path write(String text) throws Exception {
    Path file = dir.resolve("NFO_symbols.txt");
    Files.writeString(file, text, StandardCharsets.UTF_8);
    return file;
  }

  @Test
  void indexesOptionsFuturesAndInstrumentsInFileOrder() throws Exception {
    RowCache cache = new RowCache();
    RowCache.Index index = cache.get("NFO", write(NFO));

    assertThat(index.rows()).hasSize(5);
    assertThat(index.optionRows(" nifty25nov26c24000 "))
        .extracting(r -> r.get("Token"))
        .containsExactly("2", "4");
    assertThat(index.futureRows("nifty", "NFO"))
        .extracting(r -> r.get("Token"))
        .containsExactly("1", "3");
    assertThat(index.futureRows("NIFTY", "nfo"))
        .extracting(r -> r.get("Token"))
        .containsExactly("1", "3");
    assertThat(index.futureRows("BANKNIFTY", "NFO")).isEmpty();
    assertThat(index.optionSeries(" Nifty ", "NFO"))
        .extracting(r -> r.get("Token"))
        .containsExactly("2", "4");
    assertThat(index.optionSeries("NIFTY", "BFO")).isEmpty();
    assertThat(index.optionRows("NOPE")).isEmpty();
    assertThat(index.instrumentRow("reliance-eq")).containsEntry("Token", "5");
    assertThat(index.instrumentRow("NIFTY25NOV26C24000")).containsEntry("Token", "2");
    assertThat(index.instrumentRow("missing")).isNull();
    assertThatThrownBy(() -> index.rows().add(Map.of()))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void theSameIndexIsReturnedUntilTheFileChanges() throws Exception {
    AtomicInteger parses = new AtomicInteger();
    RowCache cache =
        new RowCache(
            path -> {
              parses.incrementAndGet();
              return Parser.load(path);
            });
    Path file = write(NFO);
    RowCache.Index first = cache.get("NFO", file);
    assertThat(cache.get("NFO", file)).isSameAs(first);
    assertThat(parses).hasValue(1);

    Files.writeString(file, NFO + "NFO,6,1,TCS,TCS-EQ,,EQ,,,0.05,\n", StandardCharsets.UTF_8);
    RowCache.Index second = cache.get("NFO", file);
    assertThat(second).isNotSameAs(first);
    assertThat(second.rows()).hasSize(6);
    assertThat(parses).hasValue(2);

    // Same size, new modification time: parsed again.
    Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2026-11-10T01:30:00Z")));
    assertThat(cache.get("NFO", file)).isNotSameAs(second);
    assertThat(parses).hasValue(3);
  }

  @Test
  void aMissingFileIsNoSuchFile() {
    RowCache cache = new RowCache();
    assertThatThrownBy(() -> cache.get("NFO", dir.resolve("NFO_symbols.txt")))
        .isInstanceOf(NoSuchFileException.class);
  }

  @Test
  void concurrentFirstCallsParseOnce() throws Exception {
    AtomicInteger parses = new AtomicInteger();
    CountDownLatch inParse = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    RowCache cache =
        new RowCache(
            path -> {
              parses.incrementAndGet();
              inParse.countDown();
              try {
                release.await(10, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return Parser.load(path);
            });
    Path file = write(NFO);
    List<Thread> callers = new java.util.concurrent.CopyOnWriteArrayList<>();
    ExecutorService pool =
        Executors.newFixedThreadPool(
            4,
            task -> {
              Thread thread = new Thread(task);
              callers.add(thread);
              return thread;
            });
    try {
      List<Future<RowCache.Index>> results = new ArrayList<>();
      results.add(pool.submit(() -> cache.get("NFO", file)));
      assertThat(inParse.await(10, TimeUnit.SECONDS)).isTrue();
      for (int i = 0; i < 3; i++) {
        results.add(pool.submit(() -> cache.get("NFO", file)));
      }
      // The other callers have reached the wait once all four threads are parked (no fixed sleep).
      Poll.until(
          () ->
              callers.size() == 4
                  && callers.stream()
                      .allMatch(
                          t ->
                              t.getState() == Thread.State.WAITING
                                  || t.getState() == Thread.State.TIMED_WAITING
                                  || t.getState() == Thread.State.BLOCKED),
          java.time.Duration.ofSeconds(10),
          () -> "the callers never all waited: " + callers.stream().map(Thread::getState).toList());
      release.countDown();
      RowCache.Index first = results.get(0).get(10, TimeUnit.SECONDS);
      for (Future<RowCache.Index> f : results) {
        assertThat(f.get(10, TimeUnit.SECONDS)).isSameAs(first);
      }
      assertThat(parses).hasValue(1);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void aFailedParseIsRetriedByTheNextCall() throws Exception {
    AtomicInteger parses = new AtomicInteger();
    RowCache cache =
        new RowCache(
            path -> {
              if (parses.incrementAndGet() == 1) {
                throw new IllegalStateException("first parse fails");
              }
              return Parser.load(path);
            });
    Path file = write(NFO);
    assertThatThrownBy(() -> cache.get("NFO", file)).isInstanceOf(IllegalStateException.class);
    assertThat(cache.get("NFO", file).rows()).hasSize(5);
  }
}
