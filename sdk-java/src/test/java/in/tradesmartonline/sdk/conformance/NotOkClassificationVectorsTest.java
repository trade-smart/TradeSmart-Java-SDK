package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.errors.APIException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.RateLimitException;
import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.call.Classifier;
import in.tradesmartonline.sdk.impl.call.Classifier.Classified;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.params.Expect;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** {@code not_ok_classification.json}: response classification (sdk-behaviour.md §4.2, §4.3). */
class NotOkClassificationVectorsTest {

  static Stream<Arguments> cases() {
    return VectorFiles.load("not_ok_classification.json").cases().stream()
        .map(c -> Arguments.of(c.name(), c));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    String endpoint = (String) input.get("endpoint");
    int status = Integer.parseInt(((JsonNumber) input.get("http_status")).text());
    Classified result =
        Classifier.classify(
            endpoint,
            status,
            (String) input.get("body"),
            (Boolean) input.get("state_changing"),
            expect(input.get("expect")),
            (Boolean) input.get("allow_empty"),
            null);
    assertOutcome(result, expected, endpoint, status);
  }

  /** The shape a vector's {@code expect} names. */
  static Expect expect(Object word) {
    return switch ((String) word) {
      case "object" -> Expect.OBJECT;
      case "list" -> Expect.LIST;
      default -> throw new AssertionError("unknown expect " + word);
    };
  }

  /**
   * Checks a classification against a vector's {@code expected}: {@code returns} (the empty signal
   * counts as {@code []}) or {@code error} (the exact class, the contract's {@code Error} suffix
   * read as {@code Exception}), plus {@code emsg} and {@code message} when given.
   */
  static void assertOutcome(Classified result, Map<?, ?> expected, String endpoint, int status) {
    if (expected.containsKey("returns")) {
      Object returns = expected.get("returns");
      if (result instanceof Classifier.Empty) {
        assertThat(returns).isEqualTo(List.of());
      } else {
        assertThat(result).isInstanceOf(Classifier.Ok.class);
        assertThat(((Classifier.Ok) result).body()).isEqualTo(returns);
      }
      return;
    }
    assertThat(result).isInstanceOf(Classifier.Failed.class);
    TradeSmartException error = ((Classifier.Failed) result).error();
    String type = ((String) expected.get("error")).replaceFirst("Error$", "Exception");
    assertThat(error.getClass().getSimpleName()).isEqualTo(type);
    assertThat(error.getCause()).isNull();
    if (error instanceof APIException api) {
      assertThat(api.endpoint()).isEqualTo(endpoint);
      assertThat(api.httpStatus()).isEqualTo(status);
      assertThat(api.raw()).isNotNull();
      if (expected.containsKey("emsg")) {
        assertThat(api.emsg()).isEqualTo(expected.get("emsg"));
      }
      if (expected.containsKey("message")) {
        assertThat(api.getMessage()).isEqualTo(expected.get("message"));
      }
    } else if (error instanceof OrderStatusUnknownException unknown) {
      assertThat(unknown.endpoint()).isEqualTo(endpoint);
      assertThat(unknown.httpStatus()).isEqualTo(status);
      assertThat(unknown.body()).isNotNull();
    } else {
      assertThat(error).isInstanceOf(ResponseParseException.class);
      assertThat(((ResponseParseException) error).endpoint()).isEqualTo(endpoint);
      assertThat(((ResponseParseException) error).httpStatus()).isEqualTo(status);
    }
  }

  private static TradeSmartException failure(Classified result) {
    assertThat(result).isInstanceOf(Classifier.Failed.class);
    return ((Classifier.Failed) result).error();
  }

  @Test
  void retryAfterIsKeptOnARateLimitFromNotOk() {
    Classified result =
        Classifier.classify(
            "Limits",
            429,
            "{\"stat\":\"Not_Ok\",\"emsg\":\"Too many requests\"}",
            false,
            Expect.OBJECT,
            false,
            Duration.ofSeconds(3));
    assertThat(failure(result))
        .isInstanceOfSatisfying(
            RateLimitException.class,
            e -> assertThat(e.retryAfter()).isEqualTo(Duration.ofSeconds(3)));
  }

  @Test
  void retryAfterIsKeptOnARateLimitFromTheStatusClass() {
    Classified result =
        Classifier.classify(
            "Limits", 429, "slow down", false, Expect.OBJECT, false, Duration.ofMillis(1500));
    assertThat(failure(result))
        .isInstanceOfSatisfying(
            RateLimitException.class,
            e -> assertThat(e.retryAfter()).isEqualTo(Duration.ofMillis(1500)));
  }

  @Test
  void withoutRetryAfterTheRateLimitHasNone() {
    Classified result = Classifier.classify("Limits", 429, "slow down", false, Expect.OBJECT);
    assertThat(failure(result))
        .isInstanceOfSatisfying(RateLimitException.class, e -> assertThat(e.retryAfter()).isNull());
  }

  @Test
  void theShortFormNeverAllowsEmpty() {
    Classified result =
        Classifier.classify(
            "Positions", 200, "{\"stat\":\"Not_Ok\",\"emsg\":\"no data\"}", false, Expect.LIST);
    assertThat(failure(result).getClass()).isEqualTo(APIException.class);
  }

  @Test
  void noDataIsTheEmptySignal() {
    Classified result =
        Classifier.classify(
            "Positions",
            200,
            "{\"stat\":\"Not_Ok\",\"emsg\":\"no data\"}",
            false,
            Expect.LIST,
            true,
            null);
    assertThat(result).isInstanceOf(Classifier.Empty.class);
  }

  /** A body too deep for the parser counts as not valid JSON (§4.2, rows 1 to 3). */
  @Test
  void aBodyTooDeepToParseIsNotJson() {
    String deep = "[".repeat(2_000) + "]".repeat(2_000);
    assertThat(failure(Classifier.classify("PlaceOrder", 200, deep, true, Expect.OBJECT)))
        .isInstanceOf(OrderStatusUnknownException.class);
    assertThat(failure(Classifier.classify("Limits", 200, deep, false, Expect.OBJECT)))
        .isInstanceOf(ResponseParseException.class);
    assertThat(failure(Classifier.classify("Limits", 503, deep, false, Expect.OBJECT)).getClass())
        .isEqualTo(in.tradesmartonline.sdk.errors.ServerException.class);
  }

  /** Python's {@code re.IGNORECASE}: the dotless i matches the i of "invalid session". */
  @Test
  void theAuthenticationWordsIgnoreCaseAsPythonDoes() {
    Classified result =
        Classifier.classify(
            "Limits",
            200,
            "{\"stat\":\"Not_Ok\",\"emsg\":\"ınvalİd SESSION\"}",
            false,
            Expect.OBJECT);
    assertThat(failure(result))
        .isInstanceOf(in.tradesmartonline.sdk.errors.AuthenticationException.class);
  }

  @Test
  void anUnknownOutcomeNamesTheReadToCheck() {
    assertThat(failure(Classifier.classify("PlaceOrder", 200, "oops", true, Expect.OBJECT)))
        .hasMessageContaining("orders()");
    assertThat(failure(Classifier.classify("PlaceGTTOrder", 200, "oops", true, Expect.OBJECT)))
        .hasMessageContaining("pending_gtts()");
  }

  @Test
  void aServerSecretInTheBodyIsNotKeptOnTheError() {
    Classified result =
        Classifier.classify(
            "PlaceOrder", 200, "{\"susertoken\":\"SYNTHSECRET\"}", true, Expect.OBJECT);
    OrderStatusUnknownException error = (OrderStatusUnknownException) failure(result);
    assertThat(error.body()).doesNotContain("SYNTHSECRET");
  }
}
