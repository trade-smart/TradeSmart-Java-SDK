package in.tradesmartonline.sdk.impl.instruments;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.errors.APIException;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.NetworkException;
import in.tradesmartonline.sdk.errors.NotFoundException;
import in.tradesmartonline.sdk.errors.RateLimitException;
import in.tradesmartonline.sdk.errors.RequestTimeoutException;
import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.errors.ServerException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.impl.log.Redactor;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.impl.transport.JdkTransport;
import in.tradesmartonline.sdk.impl.transport.PreparedRequest;
import in.tradesmartonline.sdk.impl.transport.RawResponse;
import in.tradesmartonline.sdk.impl.transport.Transport;
import in.tradesmartonline.sdk.impl.transport.TransportFailure;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * The script master of one client (sdk-behaviour.md §8; Python {@code instruments.py}; design
 * §7.11): download with the freshness rules of §8.2, unzip, save atomically, parse, and the parsed
 * row cache of §8.4. Shared by {@code TradeSmart} and {@code AsyncTradeSmart} (the async client
 * runs it on its own threads). Not API.
 *
 * <p>The download is a {@code GET {script_master_base_url}/{EXCH}_symbols.txt.zip} with the {@code
 * User-Agent} (and {@code If-Modified-Since} for a re-check), no {@code Authorization}, the REST
 * timeouts, no rate limit, never retried and never redirected (a 3xx is a {@link
 * ResponseParseException}). Each download goes through a transport from {@code transports}, closed
 * afterwards: {@link JdkTransport#forSingleDownload} (a fresh HTTP client, so no stale pooled
 * connection is reused) unless the caller injected its own HTTP client (then that client, as Python
 * uses it) or a test wired a transport.
 */
public final class ScriptMaster {

  /** The endpoint name script-master errors carry. */
  public static final String ENDPOINT = "script_master";

  /**
   * The longest a download may take in all, counted from the hand-over: a server that keeps sending
   * a part now and then (each within the read timeout) cannot hold the call open for ever. A
   * download that runs past it fails as {@link RequestTimeoutException}.
   */
  public static final Duration DOWNLOAD_TOTAL = Duration.ofMinutes(5);

  /** Error bodies are cut to this many characters, after redaction (§8.1). */
  private static final int ERROR_BODY_LIMIT = 500;

  /**
   * The lock of each target file (absolute, normalized), shared by every client and stream of the
   * JVM: one download per file at a time. Never held while waiting for anything but a download of
   * the same file.
   */
  private static final Map<Path, ReentrantLock> DOWNLOADS = new ConcurrentHashMap<>();

  /** Reads a downloaded file; {@link NoSuchFileException} when it was removed meanwhile. */
  @FunctionalInterface
  public interface FileReader<T> {
    /**
     * Reads {@code file}.
     *
     * @param file the downloaded file
     * @return what was read
     * @throws NoSuchFileException when the file does not exist
     */
    T read(Path file) throws NoSuchFileException;
  }

  /** A conditional re-check got 304, but the saved file was deleted meanwhile. */
  private static final class CachedFileGone extends Exception {
    private static final long serialVersionUID = 1L;

    CachedFileGone() {
      super(null, null, false, false);
    }
  }

  private final ClientConfig config;
  private final Supplier<Transport> transports;
  private final Clock clock;
  private final SdkLog log;
  private final Function<String, @Nullable String> env;
  private final Platform platform;
  private final Runnable ensureOpen;
  private final RowCache rowCache = new RowCache();

  /**
   * Creates the script master of a client.
   *
   * @param config the configuration
   * @param transports a transport for one download each; every one is closed after its download
   * @param clock the wall clock (freshness, the sidecar stamp)
   * @param log {@code tradesmart.instruments}
   * @param env the environment (the default folder and {@code ~})
   * @param platform whose folder rules apply
   * @param ensureOpen refuses with {@code ConfigurationException} once the client is closed
   */
  public ScriptMaster(
      ClientConfig config,
      Supplier<Transport> transports,
      Clock clock,
      SdkLog log,
      Function<String, @Nullable String> env,
      Platform platform,
      Runnable ensureOpen) {
    this.config = config;
    this.transports = transports;
    this.clock = clock;
    this.log = log;
    this.env = env;
    this.platform = platform;
    this.ensureOpen = ensureOpen;
  }

  /**
   * Where each download of a client goes: {@code wired} (a test transport, never closed by a
   * download), else a transport over the caller's injected HTTP client (never closed either), else
   * a fresh {@link JdkTransport#forSingleDownload} per download.
   *
   * @param wired the client's test transport, or {@code null}
   * @param config the configuration
   * @param injected the caller's HTTP client, or {@code null}
   * @return a supplier of one transport per download
   */
  public static Supplier<Transport> transports(
      @Nullable Transport wired, ClientConfig config, @Nullable HttpClient injected) {
    if (wired != null) {
      return () -> unclosed(wired);
    }
    if (injected != null) {
      return () -> new JdkTransport(config, injected);
    }
    return () -> JdkTransport.forSingleDownload(config);
  }

  /**
   * {@code transport} with a {@code close()} that does nothing (it belongs to someone else).
   *
   * @param transport the transport
   * @return the view
   */
  public static Transport unclosed(Transport transport) {
    return new Transport() {
      @Override
      public RawResponse send(PreparedRequest request, SendOptions options)
          throws TransportFailure {
        return transport.send(request, options);
      }

      @Override
      public CompletableFuture<RawResponse> sendAsync(
          PreparedRequest request, SendOptions options) {
        return transport.sendAsync(request, options);
      }

      @Override
      public boolean isClosed() {
        return transport.isClosed();
      }

      @Override
      public void close() {}
    };
  }

  /**
   * The upper-case code of an exchange (§2.3): an {@link Exchange} or its code in any case,
   * trimmed.
   *
   * @param exchange the exchange
   * @return the code, such as {@code NSE}
   * @throws IllegalArgumentException for anything else (Python's {@code ValueError}), listing the
   *     allowed codes
   */
  public static String exchangeCode(@Nullable Object exchange) {
    Exchange resolved =
        exchange instanceof Exchange e ? e : exchange instanceof String s ? Exchange.of(s) : null;
    if (resolved == null || !resolved.isKnown()) {
      throw new IllegalArgumentException(
          "unknown exchange; allowed: "
              + Exchange.values().stream().map(Exchange::wire).collect(Collectors.joining(", ")));
    }
    return resolved.wire();
  }

  // ------------------------------------------------------------------ the client methods

  /**
   * {@code downloadInstruments} (§8.1, §8.2): downloads {@code <EXCH>_symbols.txt} unless the saved
   * file is fresh, and returns its path.
   *
   * @param exchange an {@code Exchange} or its code
   * @param destDir the folder, or {@code null} for {@code instruments_dir}, else the cache folder
   * @param force whether to download even a fresh file
   * @return the file's path
   */
  public Path download(@Nullable Object exchange, @Nullable String destDir, boolean force) {
    ensureOpen.run();
    String code = exchangeCode(exchange); // checked before any path is built
    Path target = CacheFolder.target(code, destDir, config, env, platform);
    // One download per file at a time: a caller that waited decides again, and finds the file the
    // other one saved (or re-checked) fresh.
    ReentrantLock lock =
        DOWNLOADS.computeIfAbsent(target.toAbsolutePath().normalize(), p -> new ReentrantLock());
    try {
      lock.lockInterruptibly();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new CancellationException(
          "interrupted while waiting for another download of the same file; nothing was sent");
    }
    try {
      ensureOpen.run(); // the client may have closed while this call waited for the lock
      Instant now = clock.instant();
      Freshness.Decision decision = Freshness.decide(target, force, config, now);
      if (decision instanceof Freshness.UseCached) {
        return target;
      }
      String ifModifiedSince =
          decision instanceof Freshness.Conditional c ? c.ifModifiedSince() : null;
      try {
        return fetch(code, target, ifModifiedSince, now);
      } catch (CachedFileGone e) {
        log.debug("cached {} vanished during the re-check; downloading it", target.getFileName());
        try {
          return fetch(code, target, null, now);
        } catch (CachedFileGone impossible) {
          throw new IllegalStateException("a full download never re-checks", impossible);
        }
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * {@code instruments} (§2.3): the exchange's rows, downloaded at most once per daily refresh and
   * parsed afresh on every call (the row cache is not used).
   *
   * @param exchange an {@code Exchange} or its code
   * @return the rows (unmodifiable)
   */
  public List<Map<String, String>> instruments(@Nullable Object exchange) {
    return withFile(exchange, Parser::load);
  }

  /**
   * The §8.4 indexes of the exchange's script master (downloaded or reused per §8.2, parsed once
   * per file version): what {@code placeSlicedOrder} and {@code optionGreeks} look contracts up in.
   *
   * @param exchange an {@code Exchange} or its code
   * @return the index; the same object until the file changes
   */
  public RowCache.Index index(@Nullable Object exchange) {
    String code = exchangeCode(exchange);
    return withFile(code, file -> rowCache.get(code, file));
  }

  /**
   * Downloads (or reuses) the exchange's file and reads it. A file removed between the download and
   * the read (a cleanup job, another process) is downloaded once more; removed again, {@link
   * ResponseParseException} (§8.2).
   *
   * @param exchange an {@code Exchange} or its code
   * @param read reads the file
   * @param <T> what is read
   * @return what {@code read} returned
   */
  public <T> T withFile(@Nullable Object exchange, FileReader<T> read) {
    Path file = download(exchange, null, false);
    try {
      return read.read(file);
    } catch (NoSuchFileException e) {
      file = download(exchange, null, false);
    }
    try {
      return read.read(file);
    } catch (NoSuchFileException e) {
      throw parseError(
          "script master file "
              + file.getFileName()
              + " was removed before it could be read; download the instruments again");
    }
  }

  // ------------------------------------------------------------------ one request

  /** One GET; conditional when {@code ifModifiedSince} is set. */
  private Path fetch(String code, Path target, @Nullable String ifModifiedSince, Instant now)
      throws CachedFileGone {
    boolean conditional = ifModifiedSince != null;
    URI uri =
        URI.create(trimSlashes(config.scriptMasterBaseUrl()) + "/" + code + "_symbols.txt.zip");
    Map<String, String> headers =
        ifModifiedSince != null ? Map.of("If-Modified-Since", ifModifiedSince) : Map.of();
    RawResponse response;
    try (Transport transport = transports.get()) {
      response =
          transport.send(
              new PreparedRequest(uri, headers, null),
              new Transport.SendOptions(false, () -> {}, true, DOWNLOAD_TOTAL));
    } catch (TransportFailure failure) {
      TradeSmartException error = failure.toException(false, ENDPOINT);
      if ((error instanceof NetworkException || error instanceof RequestTimeoutException)
          && keepCached(target, conditional, error, now)) {
        return target;
      }
      throw error;
    }
    return finish(response, code, target, conditional, now);
  }

  private Path finish(
      RawResponse response, String code, Path target, boolean conditional, Instant now)
      throws CachedFileGone {
    int status = response.status();
    if (conditional && status == 304) {
      if (!Freshness.isFile(target)) {
        throw new CachedFileGone();
      }
      Freshness.markChecked(target, now, log); // not modified: the file is left untouched
      return target;
    }
    if (status >= 500) {
      APIException error = statusError(response);
      if (keepCached(target, conditional, error, now)) {
        return target;
      }
      throw error;
    }
    if (status >= 400) {
      throw statusError(response);
    }
    if (status != 200) {
      String message =
          status >= 300 && status < 400
              ? "script master download was redirected (HTTP "
                  + status
                  + "); redirects are never followed"
              : "script master download returned HTTP " + status + ", not a zip file";
      throw new ResponseParseException(message, ENDPOINT, status, "");
    }
    byte[] zip = response.bodyBytes();
    try {
      // Unzipped straight into the temp file (capped); the temp file goes on any failure.
      Freshness.writeAtomic(
          target, temp -> Unzip.extractTextMember(zip, code, () -> Files.newOutputStream(temp)));
    } catch (IOException e) {
      throw new UncheckedIOException(
          "could not save the script master file " + target.getFileName(), e);
    }
    stampLastModified(target, response, now);
    Freshness.markChecked(target, now, log);
    return target;
  }

  /**
   * A failed re-check (network, timeout, 5xx) of a saved file keeps that file: one WARNING, and the
   * check is recorded, so during an outage the server is asked at most once per re-check window. A
   * first or forced download still fails, and so does any failure once the file has gone.
   */
  private boolean keepCached(
      Path target, boolean conditional, TradeSmartException error, Instant now) {
    if (!conditional || !Freshness.isFile(target)) {
      return false;
    }
    log.warn(
        "using the cached script master; re-check failed: {}", error.getClass().getSimpleName());
    Freshness.markChecked(target, now, log);
    return true;
  }

  /**
   * Stamps the file with the server's {@code Last-Modified}, never later than now (a future-dated
   * header cannot make a stale file look fresh). Without a usable header, or when the stamp cannot
   * be set, the write time stays.
   */
  private void stampLastModified(Path target, RawResponse response, Instant now) {
    List<String> values = response.headers().get("Last-Modified");
    Instant modified =
        Freshness.parseHttpDate(values == null || values.isEmpty() ? null : values.get(0));
    if (modified == null) {
      return;
    }
    Instant stamp = modified.isAfter(now) ? now : modified;
    try {
      Files.setLastModifiedTime(target, FileTime.from(stamp));
    } catch (IOException | RuntimeException e) {
      log.debug(
          "Could not set the modification time of {}; keeping the write time",
          target.getFileName());
    }
  }

  private static APIException statusError(RawResponse response) {
    int status = response.status();
    String message = ENDPOINT + ": HTTP " + status;
    String raw = Redactor.redact(response.bodyText(), ERROR_BODY_LIMIT);
    if (status == 401 || status == 403) {
      return new AuthenticationException(message, ENDPOINT, status, null, null, raw);
    }
    if (status == 404) {
      return new NotFoundException(message, ENDPOINT, status, null, null, raw);
    }
    if (status == 429) {
      return new RateLimitException(message, ENDPOINT, status, null, null, raw, null);
    }
    if (status >= 500) {
      return new ServerException(message, ENDPOINT, status, null, null, raw);
    }
    return new APIException(message, ENDPOINT, status, null, null, raw);
  }

  /**
   * A script-master {@link ResponseParseException}: HTTP status 200, empty body.
   *
   * @param message the message
   * @return the exception
   */
  static ResponseParseException parseError(String message) {
    return new ResponseParseException(message, ENDPOINT, 200, "");
  }

  private static String trimSlashes(String base) {
    int end = base.length();
    while (end > 0 && base.charAt(end - 1) == '/') {
      end--;
    }
    return base.substring(0, end);
  }
}
