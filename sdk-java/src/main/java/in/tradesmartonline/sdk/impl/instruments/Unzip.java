package in.tradesmartonline.sdk.impl.instruments;

import in.tradesmartonline.sdk.errors.ResponseParseException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * The text member of a downloaded script-master zip (sdk-behaviour.md §8.1): the first {@code .txt}
 * member whose base name starts with the exchange code, else the first {@code .txt} member (both
 * matched ignoring case). Member paths are never used for writing: only the bytes are written, to a
 * {@link Sink}. The member is copied as it is inflated, and the archive is refused once the members
 * read so far (the skipped ones included: they are inflated to reach the next one) inflate past
 * {@link #MAX_INFLATED_BYTES} (a zip bomb: a small download that inflates to gigabytes). Not API.
 */
public final class Unzip {

  /**
   * The most bytes the members read may inflate to, together: 512 MiB, many times the largest real
   * file (an NFO master is tens of MB). Past this is a {@link ResponseParseException}.
   */
  public static final long MAX_INFLATED_BYTES = 512L * 1024 * 1024;

  /** Inflated bytes copied at once. */
  private static final int CHUNK = 1 << 16;

  /** Where the chosen member is written. */
  @FunctionalInterface
  public interface Sink {
    /**
     * Opens the destination, empty: called again (and the earlier content dropped) when a later
     * member replaces the one written first. The stream is closed after each member.
     *
     * @return the stream
     * @throws IOException when it cannot be opened
     */
    OutputStream open() throws IOException;
  }

  private Unzip() {}

  /**
   * Writes the chosen {@code .txt} member to {@code sink}, as it is inflated.
   *
   * @param zip the response body
   * @param code the exchange code, such as {@code NSE}
   * @param sink where the member goes
   * @throws IOException when the sink fails (never for a bad zip)
   * @throws ResponseParseException when the body is not a valid zip, holds no {@code .txt} member
   *     or the members read inflate past {@link #MAX_INFLATED_BYTES}
   */
  public static void extractTextMember(byte[] zip, String code, Sink sink) throws IOException {
    extractTextMember(zip, code, sink, MAX_INFLATED_BYTES);
  }

  /**
   * As {@link #extractTextMember(byte[], String, Sink)}, with {@code limit} in place of {@link
   * #MAX_INFLATED_BYTES} (tests: a zip bomb without writing 512 MiB).
   *
   * @param zip the response body
   * @param code the exchange code
   * @param sink where the member goes
   * @param limit the most bytes the members read may inflate to, together
   * @throws IOException when the sink fails
   */
  static void extractTextMember(byte[] zip, String code, Sink sink, long limit) throws IOException {
    String prefix = code.toUpperCase(Locale.ROOT);
    boolean written = false;
    boolean anyEntry = false;
    Budget budget = new Budget(limit);
    ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip));
    try {
      while (true) {
        ZipEntry entry;
        try {
          entry = in.getNextEntry();
        } catch (IOException | IllegalArgumentException e) {
          throw notAZip();
        }
        if (entry == null) {
          break;
        }
        anyEntry = true;
        if (entry.isDirectory()) {
          continue;
        }
        String base = baseName(entry.getName());
        boolean text = base.toLowerCase(Locale.ROOT).endsWith(".txt");
        boolean matches = text && base.toUpperCase(Locale.ROOT).startsWith(prefix);
        if (matches || (text && !written)) {
          copy(in, sink, budget);
          if (matches) {
            return;
          }
          written = true;
        } else {
          skip(in, budget); // inflated to reach the next member: counted too
        }
      }
    } finally {
      close(in);
    }
    if (written) {
      return;
    }
    if (!anyEntry && !isEmptyZip(zip)) {
      throw notAZip(); // ZipInputStream reads any other bytes as a zip with no entries
    }
    throw ScriptMaster.parseError("script master zip contains no .txt file");
  }

  /** The inflated bytes of the whole archive so far, against the limit. */
  private static final class Budget {
    private final long limit;
    private final byte[] chunk = new byte[CHUNK];
    private long total;

    Budget(long limit) {
      this.limit = limit;
    }

    /** Inflates the next chunk of the current member into {@link #chunk}; -1 at its end. */
    int read(ZipInputStream in) {
      int n;
      try {
        n = in.read(chunk, 0, chunk.length);
      } catch (IOException | IllegalArgumentException e) {
        throw notAZip();
      }
      if (n > 0) {
        total += n;
        if (total > limit) {
          throw ScriptMaster.parseError(
              "script master zip is larger than the "
                  + limit
                  + "-byte limit once unzipped; nothing was saved");
        }
      }
      return n;
    }
  }

  /** Copies the current member to a fresh sink, counting the inflated bytes. */
  private static void copy(ZipInputStream in, Sink sink, Budget budget) throws IOException {
    try (OutputStream out = sink.open()) {
      for (int n; (n = budget.read(in)) >= 0; ) {
        out.write(budget.chunk, 0, n);
      }
    }
  }

  /** Inflates and drops the current member, counting its bytes. */
  private static void skip(ZipInputStream in, Budget budget) {
    while (budget.read(in) >= 0) {
      // dropped
    }
  }

  /**
   * Releases the inflater; closing a stream over a byte array cannot fail in a way that matters.
   */
  private static void close(ZipInputStream in) {
    try {
      in.close();
    } catch (IOException e) {
      // Nothing to release beyond the inflater, which close() ended before any failure.
    }
  }

  /** The name after the last {@code /} or {@code \}. */
  private static String baseName(String name) {
    int cut = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
    return name.substring(cut + 1);
  }

  /** Whether {@code zip} starts with a zip signature (an empty archive has only its end record). */
  private static boolean isEmptyZip(byte[] zip) {
    return zip.length >= 4 && zip[0] == 'P' && zip[1] == 'K' && zip[2] == 5 && zip[3] == 6;
  }

  private static RuntimeException notAZip() {
    return ScriptMaster.parseError("script master response is not a valid zip file");
  }
}
