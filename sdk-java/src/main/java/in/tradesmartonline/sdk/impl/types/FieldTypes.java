package in.tradesmartonline.sdk.impl.types;

import in.tradesmartonline.sdk.impl.json.JsonNumber;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The response field types of §7.1 ({@code models.md} "Field types"). Each parser takes a wire
 * value as {@link in.tradesmartonline.sdk.impl.json.JsonReader} produces it and returns the typed
 * value, {@code null} for an absent or blank value, or throws {@link FieldParseException} (whose
 * message never contains the value).
 *
 * <p>Number-like inputs are {@code String}, {@link JsonNumber}, {@code BigDecimal}, {@code Long}
 * and {@code Integer}. A {@code Boolean} is always refused, and so is a {@code double}/{@code
 * float}: no wire number passes through binary floating point.
 */
public final class FieldTypes {

  /** IST is a fixed UTC+05:30 (no daylight saving, no time-zone database lookup). */
  public static final ZoneOffset IST = ZoneOffset.ofHoursMinutes(5, 30);

  /** The stream "price not set" sentinel (an unsigned 32-bit value / 100): ATO, not a price. */
  private static final BigDecimal ATO_PRICE = new BigDecimal("42949672.95");

  /** Epoch seconds of 0001-01-01T00:00:00Z and 9999-12-31T23:59:59Z (Python's datetime range). */
  private static final BigInteger MIN_EPOCH = BigInteger.valueOf(-62135596800L);

  private static final BigInteger MAX_EPOCH = BigInteger.valueOf(253402300799L);

  private static final int MAX_SHAPE_LENGTH = 40;

  // The five documented IST text formats, tried in order (ASCII digits only).
  private static final Pattern TIME_FIRST =
      Pattern.compile(
          "([0-9]{1,2}):([0-9]{1,2}):([0-9]{1,2}) ([0-9]{1,2})-([0-9]{1,2})-([0-9]{4})");
  private static final Pattern DATE_FIRST =
      Pattern.compile(
          "([0-9]{1,2})-([0-9]{1,2})-([0-9]{4}) ([0-9]{1,2}):([0-9]{1,2}):([0-9]{1,2})");
  private static final Pattern SLASH_DATE_FIRST =
      Pattern.compile(
          "([0-9]{1,2})/([0-9]{1,2})/([0-9]{4}) ([0-9]{1,2}):([0-9]{1,2}):([0-9]{1,2})");
  private static final Pattern DATE_ONLY = Pattern.compile("([0-9]{1,2})-([0-9]{1,2})-([0-9]{4})");
  private static final Pattern MONTH_NAME =
      Pattern.compile("([0-9]{1,2})-([A-Za-z]{3})-([0-9]{4})");

  private static final Map<String, Integer> MONTHS =
      Map.ofEntries(
          Map.entry("jan", 1),
          Map.entry("feb", 2),
          Map.entry("mar", 3),
          Map.entry("apr", 4),
          Map.entry("may", 5),
          Map.entry("jun", 6),
          Map.entry("jul", 7),
          Map.entry("aug", 8),
          Map.entry("sep", 9),
          Map.entry("oct", 10),
          Map.entry("nov", 11),
          Map.entry("dec", 12));

  private FieldTypes() {}

  /** A price, money amount or other decimal: blank is {@code null}; non-finite or bool fails. */
  public static @Nullable BigDecimal price(@Nullable Object value) {
    return isBlank(value) ? null : decimal(value, "price");
  }

  /**
   * A stream price: as {@link #price}, and the ATO sentinel {@code 42949672.95} is {@code null}.
   */
  public static @Nullable BigDecimal streamPrice(@Nullable Object value) {
    BigDecimal result = price(value);
    return result != null && result.compareTo(ATO_PRICE) == 0 ? null : result;
  }

  /** A volume or open interest: as {@link #price}. */
  public static @Nullable BigDecimal volume(@Nullable Object value) {
    return price(value);
  }

  /**
   * A quantity: an integral value ({@code "65.0"} is 65; {@code "65.5"}, a bool or a value outside
   * {@code long} fails); blank is {@code null}.
   */
  public static @Nullable Long quantity(@Nullable Object value) {
    if (isBlank(value)) {
      return null;
    }
    if (value instanceof Long l) {
      return l;
    }
    if (value instanceof Integer i) {
      return i.longValue();
    }
    BigDecimal number = decimal(value, "quantity");
    try {
      return number.toBigIntegerExact().longValueExact();
    } catch (ArithmeticException e) {
      throw new FieldParseException("quantity");
    }
  }

  /**
   * An id or text: a JSON number keeps its exact text; a string is kept as is (blank included);
   * {@code null} is {@code null}; a bool or container fails.
   */
  public static @Nullable String str(@Nullable Object value) {
    if (value == null || value instanceof String) {
      return (String) value;
    }
    if (value instanceof JsonNumber n) {
      return n.text();
    }
    if (value instanceof BigDecimal || value instanceof Long || value instanceof Integer) {
      return value.toString();
    }
    throw new FieldParseException("string");
  }

  /**
   * Epoch seconds (text or number; a fraction is truncated toward zero) as an instant at {@code
   * +00:00}; {@code 0} and blank are {@code null}; non-numeric text or a time outside the years
   * 1-9999 fails.
   */
  public static @Nullable OffsetDateTime epochTime(@Nullable Object value) {
    if (isBlank(value)) {
      return null;
    }
    BigInteger seconds = decimal(value, "epoch time").toBigInteger();
    if (seconds.signum() == 0) {
      return null;
    }
    if (seconds.compareTo(MIN_EPOCH) < 0 || seconds.compareTo(MAX_EPOCH) > 0) {
      throw new FieldParseException("epoch time");
    }
    return OffsetDateTime.ofInstant(Instant.ofEpochSecond(seconds.longValue()), ZoneOffset.UTC);
  }

  /**
   * IST text in one of the five documented formats ({@code HH:MM:SS DD-MM-YYYY}, {@code DD-MM-YYYY
   * HH:MM:SS}, {@code DD/MM/YYYY HH:MM:SS}, {@code DD-MM-YYYY}, {@code DD-Mon-YYYY}; surrounding
   * whitespace ignored) as an instant at {@code +05:30}. Blank, non-string and unrecognised values
   * are {@code null}; an unrecognised text's shape (digits as {@code 9}, at most 40 characters,
   * never the value) goes to {@code onUnknownShape} once per shape, for at most {@value
   * UnknownShapes#MAX_SHAPES} shapes per JVM.
   */
  public static @Nullable OffsetDateTime istDateTime(
      @Nullable Object value, Consumer<String> onUnknownShape) {
    return istDateTime(value, UnknownShapes.DEFAULT, onUnknownShape);
  }

  /** As {@link #istDateTime(Object, Consumer)}, with the given registry of reported shapes. */
  public static @Nullable OffsetDateTime istDateTime(
      @Nullable Object value, UnknownShapes shapes, Consumer<String> onUnknownShape) {
    if (!(value instanceof String s)) {
      return null;
    }
    String text = Whitespace.strip(s);
    if (text.isEmpty()) {
      return null;
    }
    OffsetDateTime parsed = parseIst(text);
    if (parsed == null) {
      String shape = shape(text);
      if (shapes.firstReport(shape)) {
        onUnknownShape.accept(shape);
      }
    }
    return parsed;
  }

  private static @Nullable OffsetDateTime parseIst(String text) {
    Matcher m = TIME_FIRST.matcher(text);
    if (m.matches()) {
      return ist(n(m, 6), n(m, 5), n(m, 4), n(m, 1), n(m, 2), n(m, 3));
    }
    m = DATE_FIRST.matcher(text);
    if (!m.matches()) {
      m = SLASH_DATE_FIRST.matcher(text);
    }
    if (m.matches()) {
      return ist(n(m, 3), n(m, 2), n(m, 1), n(m, 4), n(m, 5), n(m, 6));
    }
    m = DATE_ONLY.matcher(text);
    if (m.matches()) {
      return ist(n(m, 3), n(m, 2), n(m, 1), 0, 0, 0);
    }
    m = MONTH_NAME.matcher(text);
    if (m.matches()) {
      Integer month = MONTHS.get(m.group(2).toLowerCase(Locale.ROOT));
      return month == null ? null : ist(n(m, 3), month, n(m, 1), 0, 0, 0);
    }
    return null;
  }

  private static int n(Matcher m, int group) {
    return Integer.parseInt(m.group(group));
  }

  /** The IST instant of a wall-clock time, or {@code null} when the fields do not exist. */
  private static @Nullable OffsetDateTime ist(
      int year, int month, int day, int hour, int minute, int second) {
    if (year < 1 || hour > 23 || minute > 59 || second > 59) {
      return null;
    }
    try {
      LocalDateTime local =
          LocalDateTime.of(LocalDate.of(year, month, day), LocalTime.of(hour, minute, second));
      return OffsetDateTime.of(local, IST);
    } catch (DateTimeException e) {
      return null;
    }
  }

  /** Digits (of any script) as {@code 9}, cut to 40 code points. */
  private static String shape(String text) {
    StringBuilder out = new StringBuilder();
    text.codePoints()
        .limit(MAX_SHAPE_LENGTH)
        .forEach(cp -> out.appendCodePoint(Character.isDigit(cp) ? '9' : cp));
    return out.toString();
  }

  private static boolean isBlank(@Nullable Object value) {
    return value == null || (value instanceof String s && Whitespace.isBlank(s));
  }

  /** A number-like value as a {@code BigDecimal}; anything else fails as {@code reason}. */
  private static BigDecimal decimal(@Nullable Object value, String reason) {
    if (value instanceof BigDecimal d) {
      return d;
    }
    if (value instanceof Long || value instanceof Integer) {
      return BigDecimal.valueOf(((Number) value).longValue());
    }
    String text;
    if (value instanceof String s) {
      text = s;
    } else if (value instanceof JsonNumber n) {
      text = n.text();
    } else {
      throw new FieldParseException(reason);
    }
    try {
      return Decimals.parse(text);
    } catch (NumberFormatException e) {
      throw new FieldParseException(reason);
    }
  }
}
