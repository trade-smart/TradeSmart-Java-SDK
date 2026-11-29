package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.live.LiveRecorder;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The live recorder with synthetic data only: account ids become {@code *_matches} booleans, secret
 * values are redacted, shapes carry types and never values, and the default folder is the
 * git-ignored {@code sdk-java/.live-results/}.
 */
class LiveRecorderTest {

  private static final String OWN = "SYN001";
  private static final List<String> OWN_IDS = List.of(OWN);

  /** A record shaped like a model: an id, a price, a time, a list, a raw map and extras. */
  record Row(
      @Nullable String userId,
      @Nullable String accountId,
      @Nullable BigDecimal price,
      @Nullable OffsetDateTime at,
      @Nullable Exchange exchange,
      List<String> tags,
      Map<String, Object> raw,
      Map<String, Object> extra) {}

  private static Map<String, Object> map(Object... pairs) {
    Map<String, Object> out = new LinkedHashMap<>();
    for (int i = 0; i < pairs.length; i += 2) {
      out.put((String) pairs[i], pairs[i + 1]);
    }
    return out;
  }

  @Test
  void sanitizeReplacesEachIdFieldWithAMatchesBooleanNeverTheValue() {
    Object out =
        LiveRecorder.sanitize(
            map(
                "client_id",
                OWN,
                "user_id",
                "OTHER1",
                "account_id",
                OWN,
                "uid",
                OWN,
                "actid",
                "X",
                "stat",
                "Ok"),
            OWN_IDS);
    assertThat(out)
        .isEqualTo(
            map(
                "client_id_matches", true,
                "user_id_matches", false,
                "account_id_matches", true,
                "uid_matches", true,
                "actid_matches", false,
                "stat", "Ok"));
    assertThat(out.toString()).doesNotContain(OWN).doesNotContain("OTHER1");
  }

  @Test
  void sanitizeHandlesCamelCaseKeysNestingListsAndRecords() {
    Row row =
        new Row(
            OWN,
            "Z",
            new BigDecimal("101.50"),
            OffsetDateTime.of(2026, 1, 2, 3, 4, 5, 0, ZoneOffset.UTC),
            Exchange.NSE,
            List.of("a"),
            map("uid", OWN),
            map("clientId", OWN));
    Object out = LiveRecorder.sanitize(map("rows", List.of(row), "accountId", OWN), OWN_IDS);
    assertThat(out)
        .isEqualTo(
            map(
                "rows",
                List.of(
                    map(
                        "userId_matches",
                        true,
                        "accountId_matches",
                        false,
                        "price",
                        new BigDecimal("101.50"),
                        "at",
                        "2026-01-02T03:04:05Z",
                        "exchange",
                        "NSE",
                        "tags",
                        List.of("a"),
                        "extra",
                        map("clientId_matches", true))),
                "accountId_matches",
                true));
    assertThat(out.toString()).doesNotContain(OWN);
  }

  @Test
  void sanitizeRedactsSecretKeysAndLongOrBearerTokensButKeepsAnInstrumentToken() {
    Object out =
        LiveRecorder.sanitize(
            map(
                "access_token", "a",
                "susertoken", "b",
                "secretKey", "c",
                "checksum", "d",
                "authorization", "Bearer zzz",
                "refreshToken", "e",
                "SESSION_ID", "f",
                "jData", "g",
                "jKey", "h",
                "KEY", "i",
                "code", "j",
                "token", "2885",
                "other", map("token", "x".repeat(40)),
                "bearer", map("token", "Bearer abc")),
            List.of());
    assertThat(out)
        .isEqualTo(
            map(
                "access_token", "<redacted>",
                "susertoken", "<redacted>",
                "secretKey", "<redacted>",
                "checksum", "<redacted>",
                "authorization", "<redacted>",
                "refreshToken", "<redacted>",
                "SESSION_ID", "<redacted>",
                "jData", "<redacted>",
                "jKey", "<redacted>",
                "KEY", "<redacted>",
                "code", "<redacted>",
                "token", "2885",
                "other", map("token", "<redacted>"),
                "bearer", map("token", "<redacted>")));
  }

  @Test
  void aBlankOwnIdNeverMatches() {
    assertThat(LiveRecorder.sanitize(map("uid", ""), List.of("")))
        .isEqualTo(map("uid_matches", false));
  }

  @Test
  void shapeOfDescribesTypesNotValues() {
    assertThat(
            LiveRecorder.shapeOf(
                map(
                    "a",
                    "text",
                    "b",
                    new BigDecimal("1"),
                    "c",
                    List.of(1L, 2L),
                    "d",
                    map(),
                    "e",
                    OffsetDateTime.now(ZoneOffset.UTC),
                    "f",
                    true,
                    "g",
                    Exchange.NFO,
                    "h",
                    List.of()),
                List.of()))
        .isEqualTo(
            map(
                "a", "string",
                "b", "decimal",
                "c", List.of("number", "length 2"),
                "d", map(),
                "e", "date",
                "f", "boolean",
                "g", "string",
                "h", List.of("empty")));
    assertThat(LiveRecorder.shapeOf(null, List.of())).isEqualTo("null");
  }

  @Test
  void shapeOfARecordListsItsComponentsWithoutRawAndIdsAsMatches() {
    Row row =
        new Row(OWN, null, BigDecimal.ONE, null, null, List.of(), map("uid", OWN), map("x", "y"));
    assertThat(LiveRecorder.shapeOf(row, OWN_IDS))
        .isEqualTo(
            map(
                "userId_matches",
                true,
                "accountId_matches",
                false,
                "price",
                "decimal",
                "at",
                "null",
                "exchange",
                "null",
                "tags",
                List.of("empty"),
                "extra",
                map("x", "string")));
  }

  @Test
  void recordAppendsOneSanitisedJsonLinePerCall(@TempDir Path dir) throws IOException {
    Path file =
        LiveRecorder.record(dir, "readonly", "profile", map("client_id", OWN, "ms", 12L), OWN_IDS);
    LiveRecorder.record(dir, "readonly", "margins", map("stat", "Ok"), OWN_IDS);

    assertThat(file).isEqualTo(dir.resolve("readonly.jsonl"));
    List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
    assertThat(lines).hasSize(2);
    assertThat(String.join("\n", lines)).doesNotContain(OWN);
    Map<?, ?> first = (Map<?, ?>) JsonReader.parse(lines.get(0));
    assertThat(first.get("test")).isEqualTo("profile");
    assertThat(first.get("client_id_matches")).isEqualTo(true);
    assertThat(first.get("at")).isInstanceOf(String.class);
    assertThat(((JsonNumber) first.get("ms")).text()).isEqualTo("12");
  }

  @Test
  void recordRefusesASuiteNameThatCouldLeaveTheFolder(@TempDir Path dir) {
    assertThatThrownBy(() -> LiveRecorder.record(dir, "../x", "t", map(), OWN_IDS))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("suite");
  }

  @Test
  void theDefaultFolderIsSdkJavaLiveResults() {
    assertThat(LiveRecorder.RESULTS_DIR.getFileName().toString()).isEqualTo(".live-results");
    assertThat(LiveRecorder.RESULTS_DIR.getParent()).isEqualTo(Path.of("").toAbsolutePath());
    assertThat(Path.of("pom.xml")).exists(); // the tests run from sdk-java/
  }
}
