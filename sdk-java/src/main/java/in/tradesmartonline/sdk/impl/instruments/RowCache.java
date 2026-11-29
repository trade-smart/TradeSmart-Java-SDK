package in.tradesmartonline.sdk.impl.instruments;

import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.jspecify.annotations.Nullable;

/**
 * The parsed-row cache of one client (sdk-behaviour.md §8.4; Python {@code _contract_cache.py}),
 * used by {@code optionGreeks} and {@code placeSlicedOrder}; {@code instruments()} does not use it.
 * Not API.
 *
 * <p>One entry per exchange, keyed by the file's path, modification time (ns) and size: a refreshed
 * file is parsed again and the old entry dropped. Concurrent first calls for one exchange parse
 * once (the others wait for it, on a per-exchange lock; nothing waits on network I/O here). A
 * failed parse reaches the caller that ran it and is retried by the next call. Thread-safe; the
 * async client calls it from its own threads.
 */
public final class RowCache {

  /** Reads and parses a file; {@link NoSuchFileException} when it is gone. */
  @FunctionalInterface
  public interface FileParser {
    /**
     * The rows of {@code file}.
     *
     * @param file the script master
     * @return the rows
     * @throws NoSuchFileException when the file does not exist
     */
    List<Map<String, String>> parse(Path file) throws NoSuchFileException;
  }

  /**
   * The future rows of one ({@code Symbol}, {@code Exchange}), both trimmed and upper-cased.
   *
   * @param symbol the {@code Symbol}
   * @param exchange the {@code Exchange}
   */
  public record FutureKey(String symbol, String exchange) {
    /**
     * The key of {@code symbol} and {@code exchange} as given (trimmed and upper-cased here).
     *
     * @param symbol the {@code Symbol}
     * @param exchange the {@code Exchange}
     * @return the key
     */
    public static FutureKey of(String symbol, String exchange) {
      return new FutureKey(normal(symbol), normal(exchange));
    }
  }

  /**
   * The indexes of one parsed script master (§8.4), each keeping the file's row order. Shared by
   * every caller: the lists and maps are unmodifiable.
   *
   * @param rows every row, in file order
   * @param options option rows ({@code Instrument} starting {@code OPT}) by trimmed, upper-cased
   *     {@code TradingSymbol}
   * @param futures future rows ({@code Instrument} starting {@code FUT}) by {@link FutureKey}
   * @param instruments the first row of every instrument (equity, future, option, any other) by
   *     trimmed, upper-cased {@code TradingSymbol}: the contract {@code placeSlicedOrder} resolves
   *     (§5.7)
   * @param optionSeries option rows ({@code Instrument} starting {@code OPT}) by {@link FutureKey}
   *     of their {@code Symbol} and {@code Exchange}: one series per underlying, for the live
   *     option chain (§9.9)
   */
  public record Index(
      List<Map<String, String>> rows,
      Map<String, List<Map<String, String>>> options,
      Map<FutureKey, List<Map<String, String>>> futures,
      Map<String, Map<String, String>> instruments,
      Map<FutureKey, List<Map<String, String>>> optionSeries) {

    /**
     * The option rows with this {@code TradingSymbol} (trimmed, any case), in file order.
     *
     * @param tradingsymbol the trading symbol
     * @return the rows, empty when there is none
     */
    public List<Map<String, String>> optionRows(String tradingsymbol) {
      return options.getOrDefault(normal(tradingsymbol), List.of());
    }

    /**
     * The future rows of one {@code Symbol} on one {@code Exchange} (trimmed, any case), in file
     * order. A caller that needs §10.4's {@code OPT}→{@code FUT} fallback asks for each symbol in
     * turn.
     *
     * @param symbol the {@code Symbol}
     * @param exchange the {@code Exchange}
     * @return the rows, empty when there is none
     */
    public List<Map<String, String>> futureRows(String symbol, String exchange) {
      return futures.getOrDefault(FutureKey.of(symbol, exchange), List.of());
    }

    /**
     * The first row of any instrument with this {@code TradingSymbol} (trimmed, any case).
     *
     * @param tradingsymbol the trading symbol
     * @return the row, or {@code null} when there is none
     */
    public @Nullable Map<String, String> instrumentRow(String tradingsymbol) {
      return instruments.get(normal(tradingsymbol));
    }

    /**
     * The option rows of one {@code Symbol} on one {@code Exchange} (trimmed, any case), every
     * expiry, in file order.
     *
     * @param symbol the {@code Symbol}
     * @param exchange the {@code Exchange}
     * @return the rows, empty when there is none
     */
    public List<Map<String, String>> optionSeries(String symbol, String exchange) {
      return optionSeries.getOrDefault(FutureKey.of(symbol, exchange), List.of());
    }
  }

  /** A cached index and the file version it was built from. */
  private record Entry(FileKey key, Index index) {}

  /** The file's path, modification time (ns) and size. */
  private record FileKey(String path, long mtimeNanos, long size) {}

  private final FileParser parser;
  private final Map<String, Entry> entries = new ConcurrentHashMap<>();
  private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();

  /** A cache parsing with {@link Parser#load}. */
  public RowCache() {
    this(Parser::load);
  }

  /**
   * A cache parsing with {@code parser} (tests count the parses).
   *
   * @param parser reads and parses a file
   */
  public RowCache(FileParser parser) {
    this.parser = parser;
  }

  /**
   * The index of {@code file}, the script master of {@code exchange}: the cached one while the file
   * is unchanged, else parsed now (once, however many callers ask at the same time).
   *
   * @param exchange the exchange code (one entry each)
   * @param file the downloaded file
   * @return the index
   * @throws NoSuchFileException when the file does not exist (the caller downloads it once more)
   * @throws in.tradesmartonline.sdk.errors.ResponseParseException when it is not a valid script
   *     master
   */
  public Index get(String exchange, Path file) throws NoSuchFileException {
    // The key is read before the file: content newer than its key only costs a re-parse.
    FileKey key = key(file);
    Entry entry = entries.get(exchange);
    if (entry != null && entry.key().equals(key)) {
      return entry.index();
    }
    ReentrantLock lock = locks.computeIfAbsent(exchange, e -> new ReentrantLock());
    lock.lock();
    try {
      entry = entries.get(exchange);
      if (entry != null && entry.key().equals(key)) {
        return entry.index();
      }
      entries.remove(exchange); // never hold two copies of one exchange
      Index index = build(parser.parse(file));
      entries.put(exchange, new Entry(key, index));
      return index;
    } finally {
      lock.unlock();
    }
  }

  private static FileKey key(Path file) throws NoSuchFileException {
    try {
      BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
      long nanos = attributes.lastModifiedTime().to(TimeUnit.NANOSECONDS);
      return new FileKey(file.toAbsolutePath().toString(), nanos, attributes.size());
    } catch (NoSuchFileException e) {
      throw e;
    } catch (IOException e) {
      throw new UncheckedIOException(
          "could not read the script master file " + file.getFileName(), e);
    }
  }

  /** Builds the §8.4 indexes of {@code rows}. */
  static Index build(List<Map<String, String>> rows) {
    Map<String, List<Map<String, String>>> options = new HashMap<>();
    Map<FutureKey, List<Map<String, String>>> futures = new HashMap<>();
    Map<String, Map<String, String>> instruments = new HashMap<>();
    Map<FutureKey, List<Map<String, String>>> optionSeries = new HashMap<>();
    for (Map<String, String> row : rows) {
      String name = normal(row.getOrDefault("TradingSymbol", ""));
      if (!name.isEmpty()) {
        instruments.putIfAbsent(name, row);
      }
      String instrument = row.getOrDefault("Instrument", "").toUpperCase(Locale.ROOT);
      if (instrument.startsWith("OPT")) {
        if (!name.isEmpty()) {
          options.computeIfAbsent(name, k -> new ArrayList<>()).add(row);
        }
        FutureKey series =
            FutureKey.of(row.getOrDefault("Symbol", ""), row.getOrDefault("Exchange", ""));
        optionSeries.computeIfAbsent(series, k -> new ArrayList<>()).add(row);
      } else if (instrument.startsWith("FUT")) {
        FutureKey key =
            FutureKey.of(row.getOrDefault("Symbol", ""), row.getOrDefault("Exchange", ""));
        futures.computeIfAbsent(key, k -> new ArrayList<>()).add(row);
      }
    }
    return new Index(
        Collections.unmodifiableList(rows), // the parser's list is already unmodifiable: no copy
        frozen(options),
        frozen(futures),
        Collections.unmodifiableMap(instruments),
        frozen(optionSeries));
  }

  private static <K> Map<K, List<Map<String, String>>> frozen(
      Map<K, List<Map<String, String>>> buckets) {
    Map<K, List<Map<String, String>>> out = new HashMap<>();
    buckets.forEach((k, v) -> out.put(k, Collections.unmodifiableList(v)));
    return Collections.unmodifiableMap(out);
  }

  /** Trimmed (Python {@code str.strip()}) and upper-cased. */
  private static String normal(String text) {
    return Whitespace.strip(text).toUpperCase(Locale.ROOT);
  }
}
