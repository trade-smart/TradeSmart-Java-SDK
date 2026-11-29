package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.json.JsonWriter;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.impl.log.Redactor;
import in.tradesmartonline.sdk.impl.stream.Protocol;
import in.tradesmartonline.sdk.impl.stream.SnapshotStore;
import in.tradesmartonline.sdk.impl.types.FieldParseException;
import in.tradesmartonline.sdk.impl.types.FieldTypes;
import in.tradesmartonline.sdk.models.TouchlineFeed;
import in.tradesmartonline.sdk.models.UnknownMessage;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

/**
 * A JSON number is converted to a {@code BigDecimal} (and so to plain text) only when its written
 * exponent lies within ±10 000 (docs/security.md); outside that it stays its original text and is
 * never expanded, and a typed field fails with the usual parse error. No string longer than 64 KiB
 * is built from a number: {@code 1e999999999} as plain text would be a gigabyte.
 */
@Isolated
class JsonNumberLimitsTest {

  private static final String HUGE = "1e999999999";
  private static final int MAX_TEXT = 64 * 1024;
  // The size assertions are the guarantee; the time bounds only catch a return of the pathological
  // expansion (it ran out of memory or took minutes), so they are generous hang guards.
  private static final long FAST_NANOS = 1_000_000_000L; // 1 s per number
  private static final long HANG_GUARD_NANOS = 30_000_000_000L; // 30 s for the 1 MiB aggregates

  /** Runs {@code action} and fails when it took 1 s or more. */
  private static <T> T fast(java.util.function.Supplier<T> action) {
    long start = System.nanoTime();
    T result = action.get();
    assertThat(System.nanoTime() - start).as("elapsed nanos").isLessThan(FAST_NANOS);
    return result;
  }

  @Test
  void theExponentBoundIsTenThousandEitherWay() {
    assertThat(new JsonNumber("1e10000").exactValue()).isEqualTo(new BigDecimal("1e10000"));
    assertThat(new JsonNumber("1E+10000").exactValue()).isInstanceOf(BigDecimal.class);
    assertThat(new JsonNumber("-2.5e-10000").exactValue()).isEqualTo(new BigDecimal("-2.5e-10000"));
    for (String outside : List.of("1e10001", "1E+10001", "-2.5e-10001", "1e0000000010001", HUGE)) {
      assertThat(new JsonNumber(outside).exactValue()).as(outside).isEqualTo(outside);
    }
    assertThat(new JsonNumber("1e0000000010000").exactValue()).isInstanceOf(BigDecimal.class);
    assertThat(new JsonNumber("123.456").exactValue()).isEqualTo(new BigDecimal("123.456"));
  }

  @Test
  void hugeExponentIsRejectedNotExpanded() {
    // A stream value, top level and nested in a container (SnapshotStore writes containers as
    // JSON).
    String frame =
        "{\"t\":\"tf\",\"e\":\"NSE\",\"tk\":\"1\",\"zz\":"
            + HUGE
            + ",\"deep\":{\"v\":["
            + HUGE
            + "]}}";
    @SuppressWarnings("unchecked")
    Map<String, Object> wire =
        (Map<String, Object>) Objects.requireNonNull(JsonReader.parse(frame));
    SnapshotStore store = new SnapshotStore();
    store.update(Map.of("e", "BSE", "tk", "9", "deep", Map.of("v", List.of(1)))); // warm-up
    fast(
        () -> {
          store.update(wire);
          return null;
        });
    Map<String, String> entry = Objects.requireNonNull(store.get("NSE|1"));
    assertThat(entry.get("zz")).isEqualTo(HUGE);
    // A container keeps every number as its wire text: never a quoted string, never expanded.
    assertThat(entry.get("deep")).isEqualTo("{\"v\":[" + HUGE + "]}");

    // The typed message keeps the number as its text in raw and extra. The first parse loads the
    // model classes (seconds on a loaded host): warm up on an ordinary frame before timing.
    CapturedLog log = CapturedLog.create("tradesmart.stream");
    Protocol.parse(
        "{\"t\":\"tf\",\"e\":\"NSE\",\"tk\":\"1\",\"lp\":\"1\"}",
        CapturedLog.create("tradesmart.stream").log());
    Protocol.Inbound inbound = fast(() -> Protocol.parse(frame, log.log()));
    assertThat(inbound.message()).isInstanceOf(TouchlineFeed.class);
    assertThat(inbound.message().raw()).containsEntry("zz", HUGE);
    assertThat(String.valueOf(inbound.message().raw())).hasSizeLessThan(MAX_TEXT);

    // A typed field that needs the number fails with the usual parse error.
    String typed = "{\"t\":\"tf\",\"e\":\"NSE\",\"tk\":\"1\",\"lp\":" + HUGE + "}";
    Protocol.Inbound failed = fast(() -> Protocol.parse(typed, log.log()));
    assertThat(failed.message()).isInstanceOf(UnknownMessage.class);
    assertThat(failed.message().raw()).containsEntry("lp", HUGE);
    assertThat(log.messages("WARN")).hasSize(1);
    assertThatThrownBy(() -> FieldTypes.price(new JsonNumber(HUGE)))
        .isInstanceOf(FieldParseException.class);

    // A GenAcsTok body that cannot be parsed: the error's body holds the text, not the expansion.
    @SuppressWarnings("unchecked")
    Map<String, Object> body =
        (Map<String, Object>)
            Objects.requireNonNull(
                JsonReader.parse("{\"stat\":\"Ok\",\"uid\":\"SYNTH01\",\"v\":" + HUGE + "}"));
    OffsetDateTime issued = OffsetDateTime.of(2026, 11, 10, 9, 15, 30, 0, ZoneOffset.ofHours(5));
    // Warm up (class loading) on an ordinary failing body before timing.
    assertThatThrownBy(() -> AccessToken.fromResponse(Map.of("stat", "Ok"), issued))
        .isExactlyInstanceOf(ResponseParseException.class);
    Throwable error = fast(() -> catchThrowable(() -> AccessToken.fromResponse(body, issued)));
    assertThat(error).isExactlyInstanceOf(ResponseParseException.class);
    assertThat(((ResponseParseException) error).body()).hasSizeLessThan(MAX_TEXT).contains(HUGE);

    // Redacted values (logs, raw) never expand it either.
    assertThat(fast(() -> Redactor.redactValue(new JsonNumber(HUGE)))).isEqualTo(HUGE);
  }

  /**
   * About 1 MiB of in-range numbers ({@code 1e10000}, each 10 001 digits in plain text) in one
   * value: written as their wire text, the output stays the input's size order (a plain expansion
   * would be about 1.3 billion characters).
   */
  @Test
  void manyInRangeExponentsTogetherAreNeverExpanded() {
    int count = 131_072; // "1e10000," is 8 bytes: 1 MiB
    StringBuilder list = new StringBuilder("[");
    for (int i = 0; i < count; i++) {
      list.append(i == 0 ? "" : ",").append("1e10000");
    }
    String values = list.append(']').toString();
    long budget = 4L * values.length();

    // A stream value.
    String frame = "{\"t\":\"tf\",\"e\":\"NSE\",\"tk\":\"1\",\"x\":{\"v\":" + values + "}}";
    @SuppressWarnings("unchecked")
    Map<String, Object> wire =
        (Map<String, Object>) Objects.requireNonNull(JsonReader.parse(frame));
    SnapshotStore store = new SnapshotStore();
    long start = System.nanoTime();
    store.update(wire);
    assertThat(System.nanoTime() - start).as("elapsed nanos").isLessThan(HANG_GUARD_NANOS);
    String x = Objects.requireNonNull(store.get("NSE|1")).get("x");
    assertThat((long) x.length()).isLessThan(budget);
    assertThat(x).isEqualTo("{\"v\":" + values + "}");

    // A GenAcsTok body that cannot be parsed.
    @SuppressWarnings("unchecked")
    Map<String, Object> body =
        (Map<String, Object>)
            Objects.requireNonNull(
                JsonReader.parse("{\"stat\":\"Ok\",\"susertoken\":\"s\",\"x\":" + values + "}"));
    OffsetDateTime issued = OffsetDateTime.of(2026, 11, 10, 9, 15, 30, 0, ZoneOffset.ofHours(5));
    start = System.nanoTime();
    Throwable error = catchThrowable(() -> AccessToken.fromResponse(body, issued));
    assertThat(System.nanoTime() - start).as("elapsed nanos").isLessThan(HANG_GUARD_NANOS);
    assertThat(error).isExactlyInstanceOf(ResponseParseException.class);
    String text = ((ResponseParseException) error).body();
    assertThat((long) text.length()).isLessThan(budget);
    assertThat(text).startsWith("{\"stat\":\"Ok\",\"susertoken\":\"***\",\"x\":[1e10000,1e10000,");
  }

  @Test
  void theWriterRefusesABigDecimalWhosePlainTextWouldBeHuge() {
    for (String value : List.of(HUGE, "1e-999999999", "1e70000")) {
      BigDecimal big = new BigDecimal(value);
      long start = System.nanoTime();
      assertThatThrownBy(() -> JsonWriter.write(Map.of("v", big)))
          .as(value)
          .isExactlyInstanceOf(IllegalArgumentException.class)
          .hasMessage("a BigDecimal whose plain text would be over 65536 characters");
      assertThat(System.nanoTime() - start).as("elapsed nanos").isLessThan(FAST_NANOS);
    }
    // Within the bound the writer still writes plain text.
    assertThat(JsonWriter.write(new BigDecimal("1e10000"))).hasSize(10_001).startsWith("10000");
    assertThat(JsonWriter.write(new BigDecimal("1.5e-3"))).isEqualTo("0.0015");
  }
}
