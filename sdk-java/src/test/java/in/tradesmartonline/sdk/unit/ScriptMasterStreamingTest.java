package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.impl.instruments.Parser;
import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.ref.Reference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

/**
 * The script master is parsed streaming (sdk-behaviour.md §8.3): no copy of the whole file's bytes
 * or text, no list of raw records, and compact rows. Measured on a synthetic NFO-shaped master with
 * the heap in use ({@code Runtime}; {@code java.management} is not read by the module) after full
 * collections: a sampler thread collects and reads the heap in a loop while the parse runs, so each
 * sample is the live heap at that moment. Runs alone ({@link Isolated}): no other test allocates
 * meanwhile.
 */
@Tag("perf")
@Isolated
@Timeout(300)
class ScriptMasterStreamingTest {

  /** 100k rows: 200k took over 10 s in a loaded full run (sampling included). */
  private static final int ROWS = 100_000;

  private static final String HEADER =
      "Exchange,Token,LotSize,Symbol,TradingSymbol,Expiry,Instrument,OptionType,StrikePrice,"
          + "TickSize,";

  private static final String[] EXPIRIES = {
    "27-NOV-2026",
    "04-DEC-2026",
    "11-DEC-2026",
    "18-DEC-2026",
    "24-DEC-2026",
    "31-DEC-2026",
    "28-JAN-2027",
    "25-FEB-2027"
  };

  @TempDir Path dir;

  private final Runtime runtime = Runtime.getRuntime();

  /** A master of {@code rows} NFO-like rows (unique tokens and symbols, as in the real file). */
  private Path master(int rows) throws IOException {
    Path file = dir.resolve("NFO_symbols.txt");
    try (BufferedWriter out = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
      out.write(HEADER);
      out.write('\n');
      for (int i = 0; i < rows; i++) {
        String symbol = "SYM" + (i % 200);
        String expiry = EXPIRIES[i % EXPIRIES.length];
        boolean future = i % 50 == 0;
        int strike = 1000 + (i / 400) * 50;
        String type = future ? "XX" : (i % 2 == 0 ? "CE" : "PE");
        out.write(
            "NFO,"
                + (40000 + i)
                + ","
                + (25 + (i % 7) * 25)
                + ","
                + symbol
                + ","
                + symbol
                + expiry.replace("-", "")
                + (future ? "F" : type + strike)
                + ","
                + expiry
                + ","
                + (future ? "FUTSTK" : "OPTSTK")
                + ","
                + type
                + ","
                + (future ? "0" : strike + ".00")
                + ",0.05,\n");
      }
    }
    return file;
  }

  /** The live heap: used bytes right after a full collection. */
  private long liveHeap() {
    System.gc();
    return runtime.totalMemory() - runtime.freeMemory();
  }

  @Test
  void parseStreamsWithoutHoldingWholeText() throws Exception {
    Path file = master(ROWS);
    long fileBytes = Files.size(file);
    long baseline = liveHeap();
    AtomicBoolean parsing = new AtomicBoolean(true);
    AtomicLong peak = new AtomicLong(baseline);
    AtomicLong samples = new AtomicLong();
    Thread sampler =
        new Thread(
            () -> {
              while (parsing.get()) {
                long used = liveHeap();
                peak.accumulateAndGet(used, Math::max);
                samples.incrementAndGet();
                try {
                  Thread.sleep(25); // a full collection each time would slow the parse down a lot
                } catch (InterruptedException e) {
                  return;
                }
              }
            },
            "test-heap-sampler");
    sampler.setDaemon(true);

    long start = System.nanoTime();
    sampler.start();
    List<Map<String, String>> rows;
    try {
      rows = Parser.load(file);
    } finally {
      parsing.set(false);
      sampler.join(TimeUnit.SECONDS.toMillis(60));
    }
    long parseMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    long retained = liveHeap();
    Reference.reachabilityFence(rows);

    assertThat(rows).hasSize(ROWS);
    assertThat(rows.get(1)).containsEntry("Instrument", "OPTSTK").containsEntry("", "");
    long growth = retained - baseline;
    long peakGrowth = Math.max(peak.get(), retained) - baseline;
    String numbers =
        String.format(
            "file %,d B; rows retained %,d B (%,d B/row); peak growth %,d B (%.2fx);"
                + " %d samples; parse with sampling %,d ms",
            fileBytes,
            growth,
            growth / ROWS,
            peakGrowth,
            (double) peakGrowth / growth,
            samples.get(),
            parseMillis);
    System.out.println("ScriptMasterStreamingTest: " + numbers);
    // No whole-file copy (bytes, text) or record list next to the rows while parsing.
    assertThat(peakGrowth).as(numbers).isLessThan(3 * growth);
    // Compact rows: one shared header and a value array per row, repeated values shared.
    assertThat(growth / ROWS).as(numbers).isLessThan(600);
  }
}
