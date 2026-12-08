package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.log.Redactor;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The §13 redaction rules and the SDK logger built on them. */
class RedactorTest {

  private static final List<String> KEYS =
      List.of(
          "authorization",
          "access_token",
          "accesstoken",
          "susertoken",
          "refresh_token",
          "checksum",
          "code",
          "secret_key",
          "app_key",
          "password");

  @Test
  void bearerTokensAreMasked() {
    assertThat(Redactor.redact("Authorization: Bearer abc.def"))
        .isEqualTo("Authorization: Bearer ***");
    assertThat(Redactor.redact("got bearer\tabc")).isEqualTo("got Bearer ***");
  }

  @Test
  void jsonPairsAreMaskedKeepingTheLayout() {
    assertThat(Redactor.redact("jData={\"code\":\"c1\",\"checksum\":\"ff00\"}"))
        .isEqualTo("jData={\"code\":\"***\",\"checksum\":\"***\"}");
    assertThat(Redactor.redact("{\"susertoken\": \"abc\", \"stat\": \"Ok\"}"))
        .isEqualTo("{\"susertoken\": \"***\", \"stat\": \"Ok\"}");
    assertThat(Redactor.redact("{'access_token':'abc', 'a': 'b'}"))
        .isEqualTo("{'access_token':'***', 'a': 'b'}");
    assertThat(Redactor.redact("{\"Secret_Key\" : \"abc\"}"))
        .isEqualTo("{\"Secret_Key\" : \"***\"}");
  }

  @Test
  void jsonValuesWithEscapedQuotesOrNoQuotesAreMasked() {
    assertThat(Redactor.redact("{\"password\": \"a\\\"b'c\", \"x\": 1}"))
        .isEqualTo("{\"password\": \"***\", \"x\": 1}");
    assertThat(Redactor.redact("{\"code\": 12345, \"a\": 1}"))
        .isEqualTo("{\"code\": ***, \"a\": 1}");
    assertThat(Redactor.redact("{\"checksum\":true}")).isEqualTo("{\"checksum\":***}");
  }

  @Test
  void anUnterminatedSecretIsMaskedToTheEnd() {
    assertThat(Redactor.redact("{\"susertoken\":\"abcdef")).isEqualTo("{\"susertoken\":\"***");
  }

  @Test
  void keyValuePairsAreMaskedInAnyCase() {
    assertThat(Redactor.redact("https://example.invalid/cb?code=abc&state=x"))
        .isEqualTo("https://example.invalid/cb?code=***&state=x");
    assertThat(Redactor.redact("a=1&Access_Token=zzz&checksum=q"))
        .isEqualTo("a=1&Access_Token=***&checksum=***");
    assertThat(Redactor.redact("secret_key=abc app_key=def"))
        .isEqualTo("secret_key=*** app_key=***");
    for (String key : KEYS) {
      assertThat(Redactor.redact(key + "=v1")).isEqualTo(key + "=***");
      assertThat(Redactor.redact(key.toUpperCase(java.util.Locale.ROOT) + "=v1"))
          .isEqualTo(key.toUpperCase(java.util.Locale.ROOT) + "=***");
      assertThat(Redactor.redact("{\"" + key + "\":\"v1\"}"))
          .isEqualTo("{\"" + key + "\":\"***\"}");
    }
  }

  @Test
  void aLongerWordEndingInAKeyIsKept() {
    assertThat(Redactor.redact("barcode=77")).isEqualTo("barcode=77");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "secretKey",
        "SecretKey",
        "SECRET_KEY",
        "secret-key",
        "appKey",
        "refreshToken",
        "refresh_token",
        "accessToken",
        "access-token",
        "susertoken",
        "Authorization",
        "checksum",
        "code",
        "password"
      })
  void aSecretKeyIsHiddenInAnySpelling(String key) {
    assertThat(Redactor.isSensitiveKey(key)).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"secret", "keys", "codes", "appkeys", "user_id", "uid"})
  void aKeyThatOnlyLooksLikeASecretIsNotOne(String key) {
    assertThat(Redactor.isSensitiveKey(key)).isFalse();
  }

  @Test
  void aMapMasksOnlyTheSecretSpelling() {
    Map<String, Object> out = Redactor.redactMap(Map.of("secretKey", "s", "uid", "u"));
    assertThat(out).containsEntry("secretKey", "***").containsEntry("uid", "u");
  }

  @Test
  void textPairsAndJsonPairsAreMaskedInAnySpelling() {
    assertThat(Redactor.redact("secretKey=abc&x=1")).isEqualTo("secretKey=***&x=1");
    assertThat(Redactor.redact("refresh-token=abc")).isEqualTo("refresh-token=***");
    assertThat(Redactor.redact("{\"appKey\": \"abc\"}")).isEqualTo("{\"appKey\": \"***\"}");
    assertThat(Redactor.redact("{\"Access-Token\":\"abc\"}"))
        .isEqualTo("{\"Access-Token\":\"***\"}");
    assertThat(Redactor.redact("codes=1")).isEqualTo("codes=1");
  }

  @Test
  void aKeyInsideALongerWordIsKeptAsBefore() {
    // Today's output, unchanged by the new spellings: the key must start a word.
    assertThat(Redactor.redact("x_secretKey=abc")).isEqualTo("x_secretKey=abc");
    assertThat(Redactor.redact("secretKeys=abc")).isEqualTo("secretKeys=abc");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "PlaceOrder failed: Insufficient margin",
        "{\"stat\":\"Ok\",\"norenordno\":\"26111500000123\"}",
        "a=1&b=2",
        "Bearer",
        "{\"code\": }"
      })
  void textWithoutSecretsIsUnchanged(String text) {
    assertThat(Redactor.redact(text)).isEqualTo(text);
  }

  @Test
  void redactionComesBeforeTheCut() {
    String text = "a".repeat(1990) + " access_token=abcdefghijklmnop";
    String out = Redactor.redact(text, Redactor.BODY_LIMIT);
    assertThat(out).hasSize(2000).doesNotContain("abcd");
    assertThat(Redactor.redact("a".repeat(3000), 500)).hasSize(500);
    assertThat(Redactor.redact("short", 500)).isEqualTo("short");
  }

  @Test
  void theCutNeverSplitsASurrogatePair() {
    String text = "a".repeat(1999) + "😀" + "b";
    String out = Redactor.redact(text, 2000);
    assertThat(out).isEqualTo("a".repeat(1999) + "😀");
  }

  @Test
  void longTextIsRedactedWithoutOverflowingTheStack() {
    String value = "\\\"x".repeat(200_000);
    String out = Redactor.redact("{\"password\":\"" + value + "\",\"a\":1}");
    assertThat(out).isEqualTo("{\"password\":\"***\",\"a\":1}");
  }

  @Test
  void mapsAreMaskedByKeyAtAnyDepthWithoutMutatingTheInput() {
    Map<String, Object> inner = new LinkedHashMap<>();
    inner.put("Authorization", "Bearer abc");
    inner.put("ok", 1);
    Map<String, Object> src = new LinkedHashMap<>();
    src.put("uid", "TEST123");
    src.put("access_token", "abc");
    src.put("SUSERTOKEN", null);
    src.put("nested", new ArrayList<>(List.of(inner)));
    src.put("msg", "got Bearer abc");

    Map<String, Object> out = Redactor.redactMap(src);

    assertThat(out.keySet()).containsExactly("uid", "access_token", "SUSERTOKEN", "nested", "msg");
    assertThat(out.get("uid")).isEqualTo("TEST123");
    assertThat(out.get("access_token")).isEqualTo("***");
    assertThat(out.get("SUSERTOKEN")).isEqualTo("***");
    assertThat(out.get("nested")).isEqualTo(List.of(Map.of("Authorization", "***", "ok", 1)));
    assertThat(out.get("msg")).isEqualTo("got Bearer ***");
    assertThat(src.get("access_token")).isEqualTo("abc");
    assertThat(inner.get("Authorization")).isEqualTo("Bearer abc");
    assertThatThrownBy(() -> out.put("x", 1)).isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void otherValuesAreKeptAndJsonNullsSurvive() {
    Map<String, Object> src = new HashMap<>();
    src.put("n", null);
    src.put("b", Boolean.TRUE);
    Object marker = new Object();
    src.put("o", marker);
    Map<String, Object> out = Redactor.redactMap(src);
    assertThat(out).containsEntry("n", null).containsEntry("b", true).containsEntry("o", marker);
    assertThat(Redactor.redactValue(null)).isNull();
    assertThat(Redactor.redactValue(7)).isEqualTo(7);
  }

  @Test
  void anExceptionBecomesRedactedText() {
    assertThat(Redactor.redactValue(new IllegalStateException("tok=Bearer xyz")))
        .isEqualTo("IllegalStateException: tok=Bearer ***");
  }

  @Test
  void setsArraysAndOptionalsAreWalkedByKey() {
    Object set = Redactor.redactValue(Set.of(Map.of("Authorization", "Basic xyz")));
    assertThat(set).isEqualTo(List.of(Map.of("Authorization", "***")));
    assertThat(String.valueOf(set)).doesNotContain("xyz");

    Object array =
        Redactor.redactValue(new Object[] {Map.of("password", "p1"), "code=c1", List.of("ok")});
    assertThat(array).isEqualTo(List.of(Map.of("password", "***"), "code=***", List.of("ok")));

    assertThat(Redactor.redactValue(Optional.of(Map.of("checksum", "c2"))))
        .isEqualTo(Optional.of(Map.of("checksum", "***")));
    assertThat(Redactor.redactValue(Optional.empty())).isEqualTo(Optional.empty());

    Object[] selfArray = new Object[1];
    selfArray[0] = selfArray;
    assertThat(Redactor.redactValue(selfArray)).isEqualTo(Redactor.TOO_DEEP);
  }

  @Test
  void jsonNumbersBecomeExactBigDecimals() {
    Map<String, Object> out =
        Redactor.redactMap(Map.of("prc", new JsonNumber("101.10"), "v", new JsonNumber("1E+2")));
    assertThat(out.get("prc")).isEqualTo(new BigDecimal("101.10"));
    assertThat(((BigDecimal) out.get("v")).toPlainString()).isEqualTo("100");
    assertThat(Redactor.redactValue(new JsonNumber("1e99999999999"))).isEqualTo("1e99999999999");
    // The same on every JDK: scale Integer.MIN_VALUE is text (JDK 17 cannot hold it).
    assertThat(Redactor.redactValue(new JsonNumber("1e2147483648"))).isEqualTo("1e2147483648");
    // An exponent beyond ±10000 stays text too, so its plain text is never built.
    assertThat(Redactor.redactValue(new JsonNumber("1e2147483647"))).isEqualTo("1e2147483647");
    assertThat(Redactor.redactValue(new JsonNumber("1e10000")))
        .isEqualTo(new BigDecimal("1e10000"));
  }

  @Test
  void aStructureNestedTooDeeplyIsReplacedNotOverflowed() {
    Map<String, Object> deep = new LinkedHashMap<>();
    deep.put("susertoken", "abc");
    for (int i = 0; i < 5000; i++) {
      Map<String, Object> next = new LinkedHashMap<>();
      next.put("child", deep);
      deep = next;
    }
    Object out = Redactor.redactValue(deep);
    assertThat(out).isEqualTo(Redactor.TOO_DEEP);
    assertThat(Redactor.TOO_DEEP).isEqualTo("<response nested too deeply to show>");

    List<Object> cyclic = new ArrayList<>();
    cyclic.add(cyclic);
    assertThat(Redactor.redactValue(cyclic)).isEqualTo(Redactor.TOO_DEEP);
  }

  @Test
  void aBodyAsDeepAsTheParserAllowsIsStillRedacted() {
    Object value = Map.of("susertoken", "abc");
    for (int i = 0; i < 511; i++) {
      value = List.of(value);
    }
    assertThat(String.valueOf(Redactor.redactValue(value))).doesNotContain("abc").contains("***");
  }

  @Test
  void loggerNamesAreThoseOfTheContract() {
    for (String name :
        List.of(
            "tradesmart",
            "tradesmart.transport",
            "tradesmart.orders",
            "tradesmart.stream",
            "tradesmart.instruments")) {
      assertThat(SdkLog.of(name).name()).isEqualTo(name);
    }
    assertThatThrownBy(() -> SdkLog.of("tradesmart.other"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(SdkLog.slf4jAvailable()).isTrue();
  }

  @Test
  @ResourceLock(Resources.SYSTEM_ERR)
  void theLoggerNeverWritesASecret() {
    String out =
        captureStderr(
            () -> {
              SdkLog log = SdkLog.of("tradesmart.orders");
              log.info("token {}", "Bearer abc");
              log.warn("payload {}", Map.of("susertoken", "def"));
              log.error("failed {} {}", "code=ghi", new IllegalStateException("Bearer jkl"));
              log.info("literal braces {} stay {}", "x");
              log.info(
                  "set {} array {}",
                  Set.of(Map.of("Authorization", "Basic mno")),
                  new Object[] {Map.of("password", "pqr")});
            });
    assertThat(out)
        .contains("tradesmart.orders")
        .contains("token Bearer ***")
        .contains("payload {susertoken=***")
        .contains("failed code=*** IllegalStateException: Bearer ***")
        .contains("literal braces x stay {}")
        .doesNotContain("abc")
        .doesNotContain("def")
        .doesNotContain("ghi")
        .doesNotContain("jkl")
        .doesNotContain("mno")
        .doesNotContain("pqr")
        .doesNotContain("\tat ");
  }

  private static String captureStderr(Runnable action) {
    PrintStream original = System.err;
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (PrintStream capture = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
      System.setErr(capture);
      action.run();
    } finally {
      System.setErr(original);
    }
    return bytes.toString(StandardCharsets.UTF_8);
  }
}
