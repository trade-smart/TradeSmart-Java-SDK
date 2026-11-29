package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.types.FieldParseException;
import in.tradesmartonline.sdk.impl.types.FieldTypes;
import in.tradesmartonline.sdk.impl.types.UnknownShapes;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FieldTypesTest {

  /**
   * Equal local date-time and offset, as {@code OffsetDateTime.equals}. AssertJ compares {@code
   * OffsetDateTime} by instant only (even after {@code usingDefaultComparator()}), so an IST/UTC
   * mix-up would pass without this.
   */
  private static final Comparator<OffsetDateTime> SAME_OFFSET =
      Comparator.comparing(OffsetDateTime::toLocalDateTime)
          .thenComparing(OffsetDateTime::getOffset);

  // ---- price, stream price, volume ----

  @Test
  void priceParsesDecimalText() {
    BigDecimal price = FieldTypes.price("101.10");
    assertThat(price).isNotNull();
    assertThat(price.compareTo(new BigDecimal("101.10"))).isZero();
    assertThat(price.toPlainString()).isEqualTo("101.10");
    assertThat(FieldTypes.price(" 12.5 ")).isEqualByComparingTo("12.5");
  }

  @Test
  void priceReadsAJsonNumberFromItsExactText() {
    BigDecimal price = FieldTypes.price(new JsonNumber("1E+2"));
    assertThat(price).isNotNull();
    assertThat(price.toPlainString()).isEqualTo("100");
    assertThat(FieldTypes.price(new JsonNumber("0.1"))).isEqualByComparingTo("0.1");
  }

  @Test
  void priceAcceptsDecimalsAndIntegers() {
    assertThat(FieldTypes.price(new BigDecimal("2.50"))).isEqualTo(new BigDecimal("2.50"));
    assertThat(FieldTypes.price(7L)).isEqualByComparingTo("7");
    assertThat(FieldTypes.price(7)).isEqualByComparingTo("7");
  }

  @Test
  void blankPriceIsNull() {
    assertThat(FieldTypes.price("")).isNull();
    assertThat(FieldTypes.price("  ")).isNull();
    assertThat(FieldTypes.price(null)).isNull();
  }

  @Test
  void badPricesThrow() {
    for (Object bad :
        Arrays.asList(
            "NaN",
            "Infinity",
            "-Infinity",
            "0x10",
            "abc",
            "1_000",
            "١٢",
            "1e1001",
            true,
            false,
            1.5d,
            Map.of(),
            List.of(),
            new JsonNumber("1e-1001"))) {
      assertThatThrownBy(() -> FieldTypes.price(bad))
          .as("%s", bad)
          .isInstanceOf(FieldParseException.class);
    }
  }

  @Test
  void parseErrorsNeverContainTheValue() {
    assertThatThrownBy(() -> FieldTypes.price("12abc34"))
        .isInstanceOf(FieldParseException.class)
        .satisfies(e -> assertThat(e.getMessage()).doesNotContain("12abc34"));
    assertThatThrownBy(() -> FieldTypes.quantity("65.5"))
        .satisfies(e -> assertThat(e.getMessage()).doesNotContain("65.5"));
  }

  @Test
  void streamPriceTurnsTheAtoSentinelIntoNull() {
    assertThat(FieldTypes.streamPrice("42949672.95")).isNull();
    assertThat(FieldTypes.streamPrice(new JsonNumber("42949672.950"))).isNull();
    assertThat(FieldTypes.streamPrice("42949672.96")).isEqualByComparingTo("42949672.96");
    assertThat(FieldTypes.streamPrice("")).isNull();
  }

  @Test
  void plainPriceKeepsTheSentinelValue() {
    assertThat(FieldTypes.price("42949672.95")).isEqualByComparingTo("42949672.95");
  }

  @Test
  void volumeKeepsEveryDigit() {
    BigDecimal volume = FieldTypes.volume(new JsonNumber("12345678901234567"));
    assertThat(volume).isNotNull();
    assertThat(volume.toPlainString()).isEqualTo("12345678901234567");
    assertThat(FieldTypes.volume("")).isNull();
    assertThatThrownBy(() -> FieldTypes.volume(true)).isInstanceOf(FieldParseException.class);
  }

  // ---- quantity ----

  @Test
  void quantityAcceptsIntegralValues() {
    assertThat(FieldTypes.quantity("10.00")).isEqualTo(10L);
    assertThat(FieldTypes.quantity("65.0")).isEqualTo(65L);
    assertThat(FieldTypes.quantity(new JsonNumber("25"))).isEqualTo(25L);
    assertThat(FieldTypes.quantity(new JsonNumber("1E+2"))).isEqualTo(100L);
    assertThat(FieldTypes.quantity(7)).isEqualTo(7L);
    assertThat(FieldTypes.quantity(7L)).isEqualTo(7L);
    assertThat(FieldTypes.quantity("-3")).isEqualTo(-3L);
    assertThat(FieldTypes.quantity("")).isNull();
    assertThat(FieldTypes.quantity(null)).isNull();
  }

  @Test
  void badQuantitiesThrow() {
    for (Object bad :
        Arrays.asList(
            "10.5", "65.5", true, false, 1.5d, "abc", "NaN", "9223372036854775808", List.of())) {
      assertThatThrownBy(() -> FieldTypes.quantity(bad))
          .as("%s", bad)
          .isInstanceOf(FieldParseException.class);
    }
  }

  // ---- string ----

  @Test
  void strKeepsTheExactTextOfNumbers() {
    assertThat(FieldTypes.str(new JsonNumber("00022"))).isEqualTo("00022");
    assertThat(FieldTypes.str(new JsonNumber("26111500000123456"))).isEqualTo("26111500000123456");
    assertThat(FieldTypes.str("abc")).isEqualTo("abc");
    assertThat(FieldTypes.str("")).isEqualTo("");
    assertThat(FieldTypes.str(null)).isNull();
    assertThat(FieldTypes.str(26L)).isEqualTo("26");
  }

  @Test
  void strRefusesBooleansAndContainers() {
    for (Object bad : Arrays.asList(true, Map.of(), List.of(), 1.5d)) {
      assertThatThrownBy(() -> FieldTypes.str(bad)).isInstanceOf(FieldParseException.class);
    }
  }

  // ---- epoch time ----

  @Test
  void epochTimeIsUtc() {
    assertThat(FieldTypes.epochTime("1794282300"))
        .usingComparator(SAME_OFFSET)
        .isEqualTo(OffsetDateTime.parse("2026-11-10T03:45:00+00:00"));
    assertThat(FieldTypes.epochTime(new JsonNumber("1794282300.9")))
        .usingComparator(SAME_OFFSET)
        .isEqualTo(OffsetDateTime.parse("2026-11-10T03:45:00+00:00"));
    assertThat(FieldTypes.epochTime(1794282300L))
        .usingComparator(SAME_OFFSET)
        .isEqualTo(OffsetDateTime.parse("2026-11-10T03:45:00+00:00"));
  }

  @Test
  void epochTimeTruncatesTowardZero() {
    assertThat(FieldTypes.epochTime("-1.9"))
        .usingComparator(SAME_OFFSET)
        .isEqualTo(OffsetDateTime.parse("1969-12-31T23:59:59Z"));
    assertThat(FieldTypes.epochTime("0.9")).isNull();
  }

  @Test
  void epochZeroAndBlankAreNull() {
    assertThat(FieldTypes.epochTime("0")).isNull();
    assertThat(FieldTypes.epochTime(new JsonNumber("0"))).isNull();
    assertThat(FieldTypes.epochTime("")).isNull();
    assertThat(FieldTypes.epochTime(null)).isNull();
  }

  @Test
  void badEpochTimesThrow() {
    for (Object bad :
        Arrays.asList("abc", "NaN", "Infinity", true, 1.5d, "253402300800", "-62135596801")) {
      assertThatThrownBy(() -> FieldTypes.epochTime(bad))
          .as("%s", bad)
          .isInstanceOf(FieldParseException.class);
    }
    assertThat(FieldTypes.epochTime("253402300799"))
        .usingComparator(SAME_OFFSET)
        .isEqualTo(OffsetDateTime.parse("9999-12-31T23:59:59Z"));
  }

  // ---- IST date-time ----

  @Test
  void istDateTimeReadsTheFiveFormats() {
    OffsetDateTime quarterPastNine = OffsetDateTime.parse("2026-11-10T09:15+05:30");
    assertThat(FieldTypes.istDateTime("09:15:00 10-11-2026", s -> {}))
        .usingComparator(SAME_OFFSET)
        .isEqualTo(quarterPastNine);
    assertThat(FieldTypes.istDateTime("10-11-2026 09:15:00", s -> {}))
        .usingComparator(SAME_OFFSET)
        .isEqualTo(quarterPastNine);
    assertThat(FieldTypes.istDateTime("10/11/2026 09:15:00", s -> {}))
        .usingComparator(SAME_OFFSET)
        .isEqualTo(quarterPastNine);
    assertThat(FieldTypes.istDateTime("10-11-2026", s -> {}))
        .usingComparator(SAME_OFFSET)
        .isEqualTo(OffsetDateTime.parse("2026-11-10T00:00+05:30"));
    assertThat(FieldTypes.istDateTime("26-nOv-2026", s -> {}))
        .usingComparator(SAME_OFFSET)
        .isEqualTo(OffsetDateTime.parse("2026-11-26T00:00+05:30"));
    assertThat(FieldTypes.istDateTime("9:5:3 1-2-2026", s -> {}))
        .usingComparator(SAME_OFFSET)
        .isEqualTo(OffsetDateTime.parse("2026-02-01T09:05:03+05:30"));
    assertThat(FieldTypes.istDateTime("01-01-0050", s -> {}))
        .usingComparator(SAME_OFFSET)
        .isEqualTo(OffsetDateTime.parse("0050-01-01T00:00+05:30"));
  }

  @Test
  void blanksAndPaddingFollowPythonsWhitespace() {
    String nbsp = String.valueOf((char) 0xA0);
    String figure = String.valueOf((char) 0x2007);
    String narrow = String.valueOf((char) 0x202F);
    String nel = String.valueOf((char) 0x85);
    String ideographic = String.valueOf((char) 0x3000);
    assertThat(FieldTypes.price(nbsp)).isNull();
    assertThat(FieldTypes.price(figure + narrow + nel)).isNull();
    assertThat(FieldTypes.price(nbsp + "12.5" + figure)).isEqualByComparingTo("12.5");
    assertThat(FieldTypes.streamPrice(narrow)).isNull();
    assertThat(FieldTypes.volume(nel + "7" + nel)).isEqualByComparingTo("7");
    assertThat(FieldTypes.quantity(nbsp)).isNull();
    assertThat(FieldTypes.quantity(ideographic + "65.0" + nbsp)).isEqualTo(65L);
    assertThat(FieldTypes.epochTime(nbsp)).isNull();
    assertThat(FieldTypes.epochTime(nel + "1794282300" + ideographic))
        .usingComparator(SAME_OFFSET)
        .isEqualTo(OffsetDateTime.parse("2026-11-10T03:45:00+00:00"));
    List<String> shapes = new ArrayList<>();
    assertThat(FieldTypes.istDateTime(nbsp + narrow, new UnknownShapes(), shapes::add)).isNull();
    assertThat(shapes).isEmpty();
    assertThat(FieldTypes.istDateTime(nbsp + "10-11-2026 09:15:00" + nel, s -> {}))
        .usingComparator(SAME_OFFSET)
        .isEqualTo(OffsetDateTime.parse("2026-11-10T09:15+05:30"));
    // Not whitespace in Python: a zero-width space is a bad price, not a blank one.
    assertThatThrownBy(() -> FieldTypes.price(String.valueOf((char) 0x200B)))
        .isInstanceOf(FieldParseException.class);
  }

  @Test
  void theOffsetsAreIstAndUtcNotJustTheSameInstant() {
    OffsetDateTime ist = FieldTypes.istDateTime("10-11-2026 09:15:00", s -> {});
    OffsetDateTime utc = FieldTypes.epochTime("1794282300");
    assertThat(ist).isNotNull();
    assertThat(utc).isNotNull();
    assertThat(ist.getOffset()).isEqualTo(ZoneOffset.ofHoursMinutes(5, 30));
    assertThat(utc.getOffset()).isEqualTo(ZoneOffset.UTC);
    assertThat(ist.toString()).isEqualTo("2026-11-10T09:15+05:30");
    assertThat(utc.toString()).isEqualTo("2026-11-10T03:45Z");
    // The same instant: AssertJ's own OffsetDateTime comparison (instants, even with
    // usingDefaultComparator) calls them equal, so every date-time assertion here uses SAME_OFFSET.
    assertThat(ist).usingComparator(SAME_OFFSET).isNotEqualTo(utc);
    assertThat(ist).usingComparator(SAME_OFFSET).isEqualTo(OffsetDateTime.parse(ist.toString()));
  }

  @Test
  void istDateTimeReportsAnUnknownShapeWithDigitsAsNine() {
    List<String> shapes = new ArrayList<>();
    UnknownShapes registry = new UnknownShapes();
    assertThat(FieldTypes.istDateTime("Tue 10 Nov 2026 9h15", registry, shapes::add)).isNull();
    assertThat(FieldTypes.istDateTime("Tue 11 Nov 2027 8h00", registry, shapes::add)).isNull();
    assertThat(FieldTypes.istDateTime("2026-11-10T09:15:00", registry, shapes::add)).isNull();
    assertThat(shapes).containsExactly("Tue 99 Nov 9999 9h99", "9999-99-99T99:99:99");
  }

  @Test
  void theShapeIsCutTo40CodePointsAndShowsNoDigitOfAnyScript() {
    List<String> shapes = new ArrayList<>();
    String longText = "x".repeat(39) + "😀" + "yyyy";
    FieldTypes.istDateTime(longText, new UnknownShapes(), shapes::add);
    FieldTypes.istDateTime("١٠-11-2026", new UnknownShapes(), shapes::add);
    assertThat(shapes).containsExactly("x".repeat(39) + "😀", "99-99-9999");
  }

  @Test
  void theDefaultRegistryIsShared() {
    List<String> shapes = new ArrayList<>();
    String text = "FieldTypesTest shape 1";
    FieldTypes.istDateTime(text, shapes::add);
    FieldTypes.istDateTime(text, shapes::add);
    // Reported once; not at all only when other tests have already filled the shared registry.
    assertThat(shapes).hasSizeLessThanOrEqualTo(1);
    if (shapes.isEmpty()) {
      assertThat(UnknownShapes.DEFAULT.size()).isEqualTo(UnknownShapes.MAX_SHAPES);
    } else {
      assertThat(shapes).containsExactly("FieldTypesTest shape 9");
    }
  }

  @Test
  void impossibleOrOutOfRangeValuesAreUnknownShapes() {
    for (String bad :
        List.of(
            "31-02-2026",
            "24:00:00 10-11-2026",
            "09:60:00 10-11-2026",
            "09:15:60 10-11-2026",
            "00-11-2026",
            "10-13-2026",
            "01-01-0000",
            "26-Sept-2026",
            "26-Xyz-2026",
            "10-11-26",
            "10-11-2026  09:15:00",
            "١٠-11-2026")) {
      assertThat(FieldTypes.istDateTime(bad, s -> {})).as(bad).isNull();
    }
  }

  @Test
  void istDateTimeBlanksAndNonStringsAreNullWithoutAReport() {
    List<String> shapes = new ArrayList<>();
    for (Object value : Arrays.asList("", "   ", null, 5L, new JsonNumber("1794282300"), true)) {
      assertThat(FieldTypes.istDateTime(value, shapes::add)).isNull();
    }
    assertThat(shapes).isEmpty();
  }
}
