package in.tradesmartonline.sdk.impl.instruments;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Script-master freshness (sdk-behaviour.md §8.2; Python {@code instruments._request_headers}): the
 * last daily refresh, the {@code .checked} sidecar and the decision whether a request is due; also
 * the HTTP dates and the atomic file writer the download uses. Not API.
 *
 * <ul>
 *   <li>No file, or {@code force}: a full download.
 *   <li>A file modified at or after the last daily refresh ({@code script_master_refresh_time} IST
 *       today, or yesterday before that time): used, no request.
 *   <li>An older file whose server check (the sidecar) is less than {@code
 *       script_master_recheck_minutes} old: used, no request.
 *   <li>Otherwise a conditional GET with {@code If-Modified-Since} = the file's modification time.
 * </ul>
 */
public final class Freshness {

  /** India Standard Time, where the daily refresh time is given. */
  private static final ZoneOffset IST = ZoneOffset.ofHoursMinutes(5, 30);

  /** {@code Mon, 09 Nov 2026 01:30:00 GMT} (two-digit day, as Python's {@code format_datetime}). */
  private static final DateTimeFormatter HTTP_DATE =
      DateTimeFormatter.ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US)
          .withZone(ZoneOffset.UTC);

  /**
   * A sidecar stamp: ISO 8601 date and time (seconds and a fraction optional, {@code T} or a space)
   * with a zone ({@code Z} or {@code ±HH[:MM]}); a stamp without a zone is no stamp.
   */
  private static final Pattern STAMP =
      Pattern.compile(
          "(\\d{4}-\\d{2}-\\d{2})[T ](\\d{2}:\\d{2})(?::(\\d{2})(?:\\.(\\d{1,9}))?)?"
              + "(Z|z|[+-]\\d{2}(?::?\\d{2})?)");

  private Freshness() {}

  /** What a download call does. */
  public sealed interface Decision permits Full, UseCached, Conditional {}

  /** Download the file in full (no file, or {@code force}). */
  public record Full() implements Decision {}

  /** Use the saved file; send nothing. */
  public record UseCached() implements Decision {}

  /**
   * Ask the server whether the file changed.
   *
   * @param ifModifiedSince the {@code If-Modified-Since} value: the file's modification time
   */
  public record Conditional(String ifModifiedSince) implements Decision {}

  /**
   * Whether a request is due for {@code file} at {@code now}.
   *
   * @param file the saved script master
   * @param force the caller's {@code force}
   * @param config the refresh time and the re-check window
   * @param now the clock's instant
   * @return the decision
   */
  public static Decision decide(Path file, boolean force, ClientConfig config, Instant now) {
    Instant modified = modifiedTime(file);
    if (force || modified == null) {
      return new Full();
    }
    if (!modified.isBefore(lastRefresh(now, config.scriptMasterRefreshTime()))) {
      return new UseCached();
    }
    Instant checked = lastChecked(file);
    if (checked != null) {
      Duration age = Duration.between(checked, now);
      if (!age.isNegative()
          && age.compareTo(Duration.ofMinutes(config.scriptMasterRecheckMinutes())) < 0) {
        return new UseCached();
      }
    }
    return new Conditional(httpDate(modified));
  }

  /**
   * The most recent daily refresh at or before {@code now}.
   *
   * @param now the instant
   * @param refreshTime {@code HH:MM}, IST
   * @return the refresh instant
   */
  public static Instant lastRefresh(Instant now, String refreshTime) {
    LocalTime at = LocalTime.parse(refreshTime);
    OffsetDateTime today =
        now.atOffset(IST)
            .truncatedTo(ChronoUnit.DAYS)
            .withHour(at.getHour())
            .withMinute(at.getMinute());
    return now.isBefore(today.toInstant()) ? today.minusDays(1).toInstant() : today.toInstant();
  }

  /**
   * The modification time of {@code file} when it is a regular file.
   *
   * @param file the file
   * @return the time, or {@code null} when there is no regular file
   */
  public static @Nullable Instant modifiedTime(Path file) {
    try {
      BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
      return attributes.isRegularFile() ? attributes.lastModifiedTime().toInstant() : null;
    } catch (IOException e) {
      return null;
    }
  }

  /** {@code file}'s sidecar: {@code <file>.checked}. */
  static Path checkedPath(Path file) {
    return file.resolveSibling(file.getFileName() + ".checked");
  }

  /**
   * When the server was last checked for {@code file}.
   *
   * @param file the saved script master
   * @return the instant, or {@code null} when the sidecar is missing, unreadable, not ASCII, not an
   *     ISO 8601 stamp, or has no zone
   */
  public static @Nullable Instant lastChecked(Path file) {
    byte[] bytes;
    try {
      bytes = Files.readAllBytes(checkedPath(file));
    } catch (IOException | RuntimeException e) {
      return null; // missing, a folder, unreadable
    }
    for (byte b : bytes) {
      if (b < 0) {
        return null; // not ASCII
      }
    }
    Matcher m = STAMP.matcher(new String(bytes, StandardCharsets.US_ASCII).strip());
    if (!m.matches()) {
      return null;
    }
    String zone = m.group(5);
    if (zone.equalsIgnoreCase("z")) {
      zone = "Z";
    } else if (zone.length() == 3) {
      zone = zone + ":00";
    } else if (zone.length() == 5) {
      zone = zone.substring(0, 3) + ":" + zone.substring(3);
    }
    String seconds = m.group(3) == null ? "00" : m.group(3);
    String fraction = m.group(4) == null ? "" : "." + m.group(4);
    try {
      return OffsetDateTime.parse(m.group(1) + "T" + m.group(2) + ":" + seconds + fraction + zone)
          .toInstant();
    } catch (DateTimeException e) {
      return null; // such as month 13
    }
  }

  /**
   * {@code now} as the sidecar writes it: UTC ISO 8601 with a {@code +00:00} zone, and six fraction
   * digits only when there is a fraction (Python's {@code isoformat()}).
   *
   * @param now the instant
   * @return the stamp, such as {@code 2026-11-10T04:30:00+00:00}
   */
  public static String formatStamp(Instant now) {
    OffsetDateTime t = now.atOffset(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    String base = t.format(DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss", Locale.ROOT));
    int micros = t.getNano() / 1000;
    return base + (micros == 0 ? "" : String.format(Locale.ROOT, ".%06d", micros)) + "+00:00";
  }

  /**
   * Records {@code now} as the last server check of {@code file}; never fails the call.
   *
   * @param file the saved script master
   * @param now the instant
   * @param log where a failure is noted (DEBUG)
   */
  public static void markChecked(Path file, Instant now, SdkLog log) {
    try {
      writeAtomic(checkedPath(file), formatStamp(now).getBytes(StandardCharsets.US_ASCII));
    } catch (IOException | RuntimeException e) {
      log.debug("Could not record the check time of {}", file.getFileName());
    }
  }

  /**
   * An HTTP date ({@code If-Modified-Since}).
   *
   * @param instant the instant (whole seconds are used)
   * @return such as {@code Mon, 09 Nov 2026 01:30:00 GMT}
   */
  public static String httpDate(Instant instant) {
    return HTTP_DATE.format(instant.truncatedTo(ChronoUnit.SECONDS));
  }

  /**
   * A {@code Last-Modified} value.
   *
   * @param text the header value, or {@code null}
   * @return the instant, or {@code null} when absent or not an RFC 1123 date
   */
  public static @Nullable Instant parseHttpDate(@Nullable String text) {
    if (text == null || text.isBlank()) {
      return null;
    }
    try {
      return ZonedDateTime.parse(text.strip(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
    } catch (DateTimeException e) {
      return null;
    }
  }

  /**
   * Writes {@code data} to {@code target} atomically: a temp file in the same folder, then a move
   * over the target. The folder is created when needed; no partial file is left on failure.
   *
   * @param target the file
   * @param data the content
   * @throws IOException when it cannot be written
   */
  public static void writeAtomic(Path target, byte[] data) throws IOException {
    writeAtomic(target, temp -> Files.write(temp, data));
  }

  /** Writes a temp file's content. */
  @FunctionalInterface
  public interface Content {
    /**
     * Writes the content to {@code temp} (an empty file).
     *
     * @param temp the temp file
     * @throws IOException when it cannot be written
     */
    void writeTo(Path temp) throws IOException;
  }

  /**
   * Writes {@code content} to {@code target} atomically, as {@link #writeAtomic(Path, byte[])}: a
   * temp file in the same folder, then a move over the target. The temp file is removed on any
   * failure, also an unchecked one thrown by {@code content}.
   *
   * @param target the file
   * @param content writes the temp file
   * @throws IOException when it cannot be written
   */
  public static void writeAtomic(Path target, Content content) throws IOException {
    Path folder = target.toAbsolutePath().getParent();
    Files.createDirectories(folder);
    Path temp = Files.createTempFile(folder, target.getFileName().toString(), ".tmp");
    try {
      content.writeTo(temp);
      try {
        Files.move(
            temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
      }
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  /**
   * Whether {@code file} is a regular file now (not following a vanished file).
   *
   * @param file the file
   * @return {@code true} when it exists as a regular file
   */
  static boolean isFile(Path file) {
    return Files.isRegularFile(file);
  }
}
