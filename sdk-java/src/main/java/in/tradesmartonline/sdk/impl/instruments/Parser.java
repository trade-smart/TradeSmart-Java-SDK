package in.tradesmartonline.sdk.impl.instruments;

import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * Script-master parsing (sdk-behaviour.md §8.3; Python {@code instruments.load}). Header-based
 * only: no column name is assumed. The CSV rules are those of Python's {@code csv} module (RFC 4180
 * style, not strict): a field that starts with {@code "} is quoted ({@code ""} inside it is one
 * quote; the delimiter and line breaks inside it are literal; text after its closing quote up to
 * the next delimiter is appended), a quote anywhere else is literal, and {@code \n}, {@code \r} and
 * {@code \r\n} end a record. Not API.
 *
 * <p>A file that is not UTF-8 text, or not valid CSV (a NUL character, a field longer than {@value
 * #FIELD_LIMIT} characters, Python's default limit), is a {@link ResponseParseException} (HTTP
 * status 200, empty body) that asks for the file to be deleted and downloaded again; the same on
 * every JDK. A file that is not UTF-8 text is reported as such even when its CSV error comes first,
 * and a NUL character before a long field, as when the whole file is checked first.
 *
 * <p>The file is read streaming, through a small buffer: neither its bytes nor its text nor a list
 * of its raw records is ever held whole. Each row is compact: the header's names, shared by every
 * row, and one array of values; a value repeated in its column (the exchange, the expiry, the lot
 * size) is one shared string.
 */
public final class Parser {

  /** Python's {@code csv.field_size_limit()} default. */
  static final int FIELD_LIMIT = 131_072;

  /** The delimiter is chosen from the first non-blank line within this many characters. */
  private static final int SAMPLE_CODE_POINTS = 4096;

  /** The delimiter candidates, in tie-break order. */
  private static final char[] DELIMITERS = {',', '|', '\t', ';'};

  private static final char BOM = '﻿';

  /** The characters read at once. */
  private static final int BUFFER_CHARS = 1 << 16;

  /** Distinct values shared per column; a column with more (tokens, symbols) shares only these. */
  private static final int SHARED_VALUES_PER_COLUMN = 4096;

  private Parser() {}

  /** Not valid CSV for the parser. */
  private static final class CsvException extends Exception {
    private static final long serialVersionUID = 1L;

    CsvException(String message) {
      super(message, null, false, false);
    }
  }

  /**
   * Reads and parses the script-master file at {@code file}.
   *
   * @param file the file
   * @return the data rows in file order: unmodifiable insertion-ordered maps of trimmed header cell
   *     to trimmed value, in an unmodifiable list
   * @throws NoSuchFileException when the file does not exist (the callers download it once more,
   *     §8.2)
   * @throws ResponseParseException when it is not UTF-8 text or not valid CSV
   * @throws UncheckedIOException when it cannot be read for another reason
   */
  public static List<Map<String, String>> load(Path file) throws NoSuchFileException {
    String name = String.valueOf(file.getFileName());
    try (InputStream in = Files.newInputStream(file)) {
      return parse(in, name);
    } catch (NoSuchFileException e) {
      throw e;
    } catch (IOException e) {
      throw new UncheckedIOException("could not read the script master file " + name, e);
    }
  }

  /**
   * Parses a script-master file's bytes: UTF-8 with an optional byte-order mark, then CSV.
   *
   * @param bytes the file content
   * @param fileName the file's name, for the error message only
   * @return the data rows, as {@link #load} returns them
   * @throws ResponseParseException when the bytes are not UTF-8 text or not valid CSV
   */
  public static List<Map<String, String>> parse(byte[] bytes, String fileName) {
    try {
      return parse(new ByteArrayInputStream(bytes), fileName);
    } catch (IOException e) {
      throw new UncheckedIOException(e); // a byte array cannot fail to read
    }
  }

  /**
   * Parses a script master from {@code in}, streaming.
   *
   * @throws IOException when {@code in} fails (not a decoding error: that is a parse error)
   */
  private static List<Map<String, String>> parse(InputStream in, String fileName)
      throws IOException {
    CharsetDecoder decoder =
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
    Source source = new Source(new InputStreamReader(in, decoder));
    try {
      try {
        return rows(source);
      } catch (CsvException e) {
        // Checked in the order of a whole-file check: UTF-8 first, then a NUL, then the CSV.
        boolean nul = source.drainSeesNul();
        throw ScriptMaster.parseError(
            "script master file "
                + fileName
                + " is not a valid script master ("
                + (nul ? "line contains NUL" : e.getMessage())
                + "); delete it and download the instruments again");
      }
    } catch (CharacterCodingException e) {
      throw ScriptMaster.parseError(
          "script master file "
              + fileName
              + " is not valid UTF-8 text; delete it and download the instruments again");
    }
  }

  private static List<Map<String, String>> rows(Source source) throws IOException, CsvException {
    source.ensure(1);
    if (source.peek() == BOM) {
      source.next(); // one byte-order mark never becomes part of the first header
    }
    char delimiter = delimiter(source.head(2 * SAMPLE_CODE_POINTS));
    @Nullable RowBuilder builder = null;
    ArrayList<Map<String, String>> rows = new ArrayList<>();
    List<String> raw = new ArrayList<>();
    StringBuilder field = new StringBuilder();
    while (source.peek() >= 0) {
      raw.clear();
      record(source, delimiter, raw, field);
      if (allBlank(raw)) {
        continue;
      }
      if (builder == null) {
        builder = new RowBuilder(raw);
        continue;
      }
      rows.add(builder.row(raw));
    }
    rows.trimToSize();
    return Collections.unmodifiableList(rows);
  }

  private static boolean allBlank(List<String> raw) {
    for (String cell : raw) {
      if (!Whitespace.isBlank(cell)) {
        return false;
      }
    }
    return true;
  }

  /**
   * The delimiter: whichever of {@code , | TAB ;} occurs most in the first non-blank line of the
   * first {@value #SAMPLE_CODE_POINTS} characters; a tie goes to the first in that order; {@code ,}
   * when none occurs.
   */
  static char delimiter(String text) {
    String sample =
        text.codePointCount(0, text.length()) <= SAMPLE_CODE_POINTS
            ? text
            : text.substring(0, text.offsetByCodePoints(0, SAMPLE_CODE_POINTS));
    String first = "";
    for (String line : splitLines(sample)) {
      if (!Whitespace.isBlank(line)) {
        first = line;
        break;
      }
    }
    char best = ',';
    int bestCount = 0;
    for (char d : DELIMITERS) {
      int count = 0;
      for (int i = 0; i < first.length(); i++) {
        if (first.charAt(i) == d) {
          count++;
        }
      }
      if (count > bestCount) {
        best = d;
        bestCount = count;
      }
    }
    return best;
  }

  /** The lines of {@code text} at the breaks Python's {@code str.splitlines()} knows. */
  private static List<String> splitLines(String text) {
    List<String> lines = new ArrayList<>();
    int start = 0;
    int i = 0;
    while (i < text.length()) {
      char c = text.charAt(i);
      if (isLineBreak(c)) {
        lines.add(text.substring(start, i));
        i += c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n' ? 2 : 1;
        start = i;
      } else {
        i++;
      }
    }
    if (start < text.length()) {
      lines.add(text.substring(start));
    }
    return lines;
  }

  private static boolean isLineBreak(char c) {
    return switch (c) {
      case '\n', '\r', '\u000B', '\u000C', '\u001C', '\u001D', '\u001E', '\u0085', ' ', ' ' -> true;
      default -> false;
    };
  }

  /**
   * Reads one record into {@code row}, split as Python's {@code csv.reader} splits it; the source
   * is not at its end.
   */
  private static void record(Source in, char delimiter, List<String> row, StringBuilder value)
      throws IOException, CsvException {
    while (true) {
      value.setLength(0);
      if (in.peek() == '"') {
        in.next();
        while (true) {
          int c = in.peek();
          if (c < 0) {
            break; // an unterminated quoted field ends with the text (not strict)
          }
          in.next();
          if (c != '"') {
            append(value, (char) c);
            continue;
          }
          if (in.peek() == '"') {
            in.next();
            append(value, '"');
            continue;
          }
          // The closing quote: the rest up to a delimiter or a line break is literal.
          while ((c = in.peek()) >= 0 && !endsField(c, delimiter)) {
            in.next();
            append(value, (char) c);
          }
          break;
        }
      } else {
        int c;
        while ((c = in.peek()) >= 0 && !endsField(c, delimiter)) {
          in.next();
          append(value, (char) c);
        }
      }
      row.add(value.toString());
      int c = in.next();
      if (c < 0) {
        return;
      }
      if (c == delimiter) {
        if (in.peek() < 0) {
          row.add(""); // a delimiter at the very end opens one more (empty) field
          return;
        }
        continue;
      }
      if (c == '\r' && in.peek() == '\n') {
        in.next();
      }
      return;
    }
  }

  /** Appends {@code c}, refusing a field past {@link #FIELD_LIMIT} before it grows further. */
  private static void append(StringBuilder value, char c) throws CsvException {
    if (value.length() >= FIELD_LIMIT) {
      throw new CsvException("field larger than field limit (" + FIELD_LIMIT + ")");
    }
    value.append(c);
  }

  private static boolean endsField(int c, char delimiter) {
    return c == delimiter || c == '\n' || c == '\r';
  }

  // ------------------------------------------------------------------ the character source

  /**
   * The decoded text, read through one buffer. A NUL character anywhere is refused as soon as it is
   * read; a decoding error is a {@link CharacterCodingException} from the reader.
   */
  private static final class Source {
    private final Reader in;
    private final char[] buffer = new char[BUFFER_CHARS];
    private int pos;
    private int limit;
    private boolean end;

    Source(Reader in) {
      this.in = in;
    }

    /** The next character, or -1 at the end. */
    int peek() throws IOException, CsvException {
      if (pos == limit && !fill()) {
        return -1;
      }
      return buffer[pos];
    }

    /** Takes the next character, or -1 at the end. */
    int next() throws IOException, CsvException {
      int c = peek();
      if (c >= 0) {
        pos++;
      }
      return c;
    }

    /** Buffers at least {@code count} characters ({@code <=} the buffer), unless the text ends. */
    void ensure(int count) throws IOException, CsvException {
      while (limit - pos < count && fill()) {
        // reading
      }
    }

    /** The next {@code count} characters (fewer at the end), without taking them. */
    String head(int count) throws IOException, CsvException {
      ensure(count);
      return new String(buffer, pos, Math.min(count, limit - pos));
    }

    /**
     * Reads the rest of the text after a CSV error, so that a decoding error later in the file
     * still wins.
     *
     * @return whether a NUL character was read
     */
    boolean drainSeesNul() throws IOException {
      boolean nul = false;
      while (true) {
        int n = in.read(buffer, 0, buffer.length);
        if (n < 0) {
          return nul;
        }
        for (int i = 0; i < n && !nul; i++) {
          nul = buffer[i] == '\0';
        }
      }
    }

    /** Reads more; {@code false} at the end. Keeps the characters not yet taken. */
    private boolean fill() throws IOException, CsvException {
      if (end) {
        return false;
      }
      if (pos > 0) {
        System.arraycopy(buffer, pos, buffer, 0, limit - pos);
        limit -= pos;
        pos = 0;
      }
      int n = in.read(buffer, limit, buffer.length - limit);
      if (n < 0) {
        end = true;
        return false;
      }
      for (int i = limit; i < limit + n; i++) {
        if (buffer[i] == '\0') {
          throw new CsvException("line contains NUL");
        }
      }
      limit += n;
      return true;
    }
  }

  // ------------------------------------------------------------------ compact rows

  /** The header of one file: its distinct names in order of first appearance. Shared by rows. */
  private static final class Layout {
    final String[] keys;
    final Map<String, Integer> slots;

    Layout(String[] keys, Map<String, Integer> slots) {
      this.keys = keys;
      this.slots = slots;
    }
  }

  /** Builds the rows of one file, sharing the repeated values of each column while parsing. */
  private static final class RowBuilder {
    private final Layout layout;

    /** The slot (index into {@code layout.keys}) of each header column. */
    private final int[] slotOfColumn;

    /**
     * Per slot: the values seen so far, each kept once (at most {@link #SHARED_VALUES_PER_COLUMN}).
     */
    private final List<Map<String, String>> shared;

    RowBuilder(List<String> header) {
      Map<String, Integer> slots = new LinkedHashMap<>();
      slotOfColumn = new int[header.size()];
      for (int k = 0; k < header.size(); k++) {
        String name = Whitespace.strip(header.get(k));
        Integer slot = slots.get(name);
        if (slot == null) {
          slot = slots.size();
          slots.put(name, slot);
        }
        slotOfColumn[k] = slot;
      }
      String[] keys = slots.keySet().toArray(new String[0]);
      this.layout = new Layout(keys, Collections.unmodifiableMap(new HashMap<>(slots)));
      this.shared = new ArrayList<>();
      for (int s = 0; s < keys.length; s++) {
        shared.add(new HashMap<>());
      }
    }

    /**
     * The row of {@code raw}: a row shorter than the header has no key for the missing columns, the
     * extra cells of a longer one are dropped, and with duplicate names the last column wins.
     */
    Map<String, String> row(List<String> raw) {
      @Nullable String[] cells = new String[layout.keys.length];
      int width = Math.min(slotOfColumn.length, raw.size());
      for (int k = 0; k < width; k++) {
        int slot = slotOfColumn[k];
        cells[slot] = share(slot, Whitespace.strip(raw.get(k)));
      }
      int size = 0;
      for (String cell : cells) {
        if (cell != null) {
          size++;
        }
      }
      return new Row(layout, cells, size);
    }

    private String share(int slot, String value) {
      Map<String, String> pool = shared.get(slot);
      String kept = pool.get(value);
      if (kept != null) {
        return kept;
      }
      if (pool.size() < SHARED_VALUES_PER_COLUMN) {
        pool.put(value, value);
      }
      return value;
    }
  }

  /**
   * One row: an unmodifiable map over the shared {@link Layout} and this row's values ({@code null}
   * for a column the row does not have), in header order.
   */
  private static final class Row extends AbstractMap<String, String> {
    private final Layout layout;
    private final @Nullable String[] cells;
    private final int size;

    Row(Layout layout, @Nullable String[] cells, int size) {
      this.layout = layout;
      this.cells = cells;
      this.size = size;
    }

    @Override
    public int size() {
      return size;
    }

    @Override
    public boolean isEmpty() {
      return size == 0;
    }

    @Override
    public @Nullable String get(@Nullable Object key) {
      Integer slot = layout.slots.get(key);
      return slot == null ? null : cells[slot];
    }

    @Override
    public boolean containsKey(@Nullable Object key) {
      return get(key) != null;
    }

    @Override
    public String getOrDefault(@Nullable Object key, String fallback) {
      String value = get(key);
      return value != null ? value : fallback;
    }

    @Override
    public Set<Map.Entry<String, String>> entrySet() {
      return new AbstractSet<>() {
        @Override
        public Iterator<Map.Entry<String, String>> iterator() {
          return new Iterator<>() {
            private int next = advance(0);

            private int advance(int from) {
              int i = from;
              while (i < cells.length && cells[i] == null) {
                i++;
              }
              return i;
            }

            @Override
            public boolean hasNext() {
              return next < cells.length;
            }

            @Override
            public Map.Entry<String, String> next() {
              if (next >= cells.length) {
                throw new NoSuchElementException();
              }
              String value = Objects.requireNonNull(cells[next]);
              Map.Entry<String, String> entry =
                  new AbstractMap.SimpleImmutableEntry<>(layout.keys[next], value);
              next = advance(next + 1);
              return entry;
            }
          };
        }

        @Override
        public int size() {
          return size;
        }
      };
    }

    // Unmodifiable, as Collections.unmodifiableMap: every mutator refuses.

    @Override
    public String put(String key, String value) {
      throw new UnsupportedOperationException();
    }

    @Override
    public String remove(@Nullable Object key) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void putAll(Map<? extends String, ? extends String> m) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void clear() {
      throw new UnsupportedOperationException();
    }

    @Override
    public @Nullable String putIfAbsent(String key, String value) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean remove(@Nullable Object key, @Nullable Object value) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean replace(String key, String oldValue, String newValue) {
      throw new UnsupportedOperationException();
    }

    @Override
    public @Nullable String replace(String key, String value) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void replaceAll(BiFunction<? super String, ? super String, ? extends String> f) {
      throw new UnsupportedOperationException();
    }

    @Override
    public @Nullable String computeIfAbsent(
        String key, Function<? super String, ? extends String> f) {
      throw new UnsupportedOperationException();
    }

    @Override
    public @Nullable String computeIfPresent(
        String key, BiFunction<? super String, ? super String, ? extends String> f) {
      throw new UnsupportedOperationException();
    }

    @Override
    public @Nullable String compute(
        String key, BiFunction<? super String, ? super String, ? extends String> f) {
      throw new UnsupportedOperationException();
    }

    @Override
    public @Nullable String merge(
        String key, String value, BiFunction<? super String, ? super String, ? extends String> f) {
      throw new UnsupportedOperationException();
    }
  }
}
