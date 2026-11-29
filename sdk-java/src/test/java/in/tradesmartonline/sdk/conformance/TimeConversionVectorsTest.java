package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.types.FieldInputException;
import in.tradesmartonline.sdk.impl.types.FieldParseException;
import in.tradesmartonline.sdk.impl.types.FieldTypes;
import in.tradesmartonline.sdk.impl.types.TimeConversion;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.Map;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** {@code time_conversion.json}: to_epoch, parse_ist and parse_epoch. */
class TimeConversionVectorsTest {

  /**
   * Equal local date-time and offset, as {@code OffsetDateTime.equals}. AssertJ compares {@code
   * OffsetDateTime} by instant only, so the expected {@code +05:30} / {@code +00:00} would not be
   * checked without this.
   */
  private static final Comparator<OffsetDateTime> SAME_OFFSET =
      Comparator.comparing(OffsetDateTime::toLocalDateTime)
          .thenComparing(OffsetDateTime::getOffset);

  static Stream<Arguments> cases() {
    return VectorFiles.load("time_conversion.json").cases().stream()
        .map(c -> Arguments.of(c.name(), c));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    Object value = input.get("value");
    switch ((String) input.get("function")) {
      case "to_epoch" -> toEpoch((Map<?, ?>) value, expected);
      case "parse_ist" ->
          assertDateTime(FieldTypes.istDateTime(value, shape -> {}), expected.get("datetime"));
      case "parse_epoch" -> parseEpoch(value, expected);
      default -> throw new AssertionError("unknown function in " + name);
    }
  }

  private static void toEpoch(@Nullable Map<?, ?> value, Map<?, ?> expected) {
    assertThat(value).isNotNull();
    Object input;
    if (value.containsKey("datetime")) {
      String text = (String) value.get("datetime");
      try {
        input = OffsetDateTime.parse(text);
      } catch (DateTimeParseException e) {
        input = LocalDateTime.parse(text); // the vector's naive datetime
      }
    } else if (value.containsKey("date")) {
      input = LocalDate.parse((String) value.get("date"));
    } else {
      input = Long.parseLong(((JsonNumber) value.get("epoch")).text());
    }
    Object toConvert = input;
    if ("RequestValidationError".equals(expected.get("error"))) {
      assertThatThrownBy(() -> TimeConversion.toEpochSeconds(toConvert))
          .isInstanceOfSatisfying(
              FieldInputException.class, e -> assertThat(e.field()).isEqualTo("time"));
    } else {
      assertThat(String.valueOf(TimeConversion.toEpochSeconds(toConvert)))
          .isEqualTo(expected.get("epoch"));
    }
  }

  private static void parseEpoch(@Nullable Object value, Map<?, ?> expected) {
    if ("ValueError".equals(expected.get("error"))) {
      assertThatThrownBy(() -> FieldTypes.epochTime(value)).isInstanceOf(FieldParseException.class);
    } else {
      assertDateTime(FieldTypes.epochTime(value), expected.get("datetime"));
    }
  }

  /** {@code actual} equals the expected ISO text, offset included ({@code null}: null). */
  private static void assertDateTime(@Nullable OffsetDateTime actual, @Nullable Object expected) {
    if (expected == null) {
      assertThat(actual).isNull();
    } else {
      assertThat(actual)
          .usingComparator(SAME_OFFSET)
          .isEqualTo(OffsetDateTime.parse((String) expected));
    }
  }
}
