package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Assumptions;

/**
 * The one pinned list of conformance cases Java cannot express (conformance README "Inexpressible
 * cases"): {@code "<file>:<case name>"} to the reason. A case is skipped only through {@link
 * #skip}, which fails for a case that is not listed, so nothing is skipped unlisted. {@link
 * CompletenessTest} checks that every listed name still exists and that every other case ran.
 */
public final class Skips {

  /** A typed Java parameter cannot receive a value of another type: the call does not compile. */
  private static final String INTEGER_FOR_STRING =
      "an integer cannot be passed to Java's String parameter (the call does not compile)";

  /** A boolean for a typed parameter: the call does not compile. */
  private static final String BOOLEAN_FOR_STRING =
      "a boolean cannot be passed to Java's String parameter (the call does not compile)";

  /** A non-finite Retry-After has no java.time.Duration form; the SDK reads it as absent. */
  private static final String NON_FINITE_RETRY_AFTER =
      "a non-finite retry_after cannot be held by a Duration: it runs as null, the value"
          + " RetryPolicy.retryAfterHeader gives for NaN and Infinity (its own cases)";

  /** The listed cases and why each cannot be written in Java. */
  public static final Map<String, String> LIST =
      Map.ofEntries(
          Map.entry("read_payloads.json:error_order_history_integer_id", INTEGER_FOR_STRING),
          Map.entry("read_payloads.json:error_quote_integer_token", INTEGER_FOR_STRING),
          Map.entry(
              "read_payloads.json:error_historical_data_float_time",
              "a time input is a TimeInput: a double cannot be passed to"
                  + " TimeInput.ofEpochSecond(long) (the call does not compile)"),
          Map.entry(
              "read_payloads.json:error_historical_data_text_time",
              "a time input is a TimeInput: there is no factory taking text (the call does not"
                  + " compile)"),
          Map.entry("order_validation.json:error_integer_algo_id", INTEGER_FOR_STRING),
          Map.entry("order_validation.json:error_boolean_algo_id", BOOLEAN_FOR_STRING),
          Map.entry(
              "order_validation.json:error_boolean_quantity",
              "a boolean cannot be passed to quantity(long) (the call does not compile)"),
          Map.entry("order_validation.json:gtt_error_place_integer_tag", INTEGER_FOR_STRING),
          Map.entry(
              "order_validation.json:gtt_error_place_boolean_trigger_value",
              "a boolean cannot be passed to any triggerValue overload (BigDecimal, String, long,"
                  + " double; the call does not compile)"),
          Map.entry("order_validation.json:gtt_error_modify_integer_alert_id", INTEGER_FOR_STRING),
          Map.entry("order_validation.json:gtt_error_cancel_integer_alert_id", INTEGER_FOR_STRING),
          Map.entry(
              "slice_plan.json:quantity_fraction_is_an_error",
              "a fraction cannot be passed to quantity(long) (the call does not compile)"),
          Map.entry(
              "slice_plan.json:quantity_boolean_is_an_error",
              "a boolean cannot be passed to quantity(long) (the call does not compile)"),
          Map.entry(
              "slice_plan.json:max_slices_boolean_is_an_error",
              "a boolean cannot be passed to maxSlices(int) (the call does not compile)"),
          Map.entry(
              "oco_requests.json:error_place_boolean_quantity",
              "inexpressible: long parameter (a boolean cannot be passed to"
                  + " PlaceOcoParams.Builder.quantity(long); the call does not compile)"),
          Map.entry(
              "oco_requests.json:error_place_boolean_trigger_value",
              "inexpressible: BigDecimal, String, long or double parameter (a boolean cannot be"
                  + " passed to any OcoLeg.Builder.triggerValue overload; the call does not"
                  + " compile)"),
          Map.entry(
              "oco_requests.json:error_cancel_integer_alert_id",
              "inexpressible: String parameter (an integer cannot be passed to cancelOco(String);"
                  + " the call does not compile)"));

  /**
   * Cases that run with a substituted input, {@code "<file>:<case name>"} to the reason: the input
   * has no Java form, and the substitute is the value the SDK itself produces for it. A test
   * substitutes only through {@link #substitute}, which fails for a case that is not listed.
   */
  public static final Map<String, String> SUBSTITUTED =
      Map.of(
          "retry_schedule.json:delay_retry_after_nan_is_ignored", NON_FINITE_RETRY_AFTER,
          "retry_schedule.json:delay_retry_after_infinity_is_ignored", NON_FINITE_RETRY_AFTER);

  private Skips() {}

  /**
   * Checks that {@code file:caseName} is listed in {@link #SUBSTITUTED} before a test runs it with
   * a substituted input; fails the test when it is not.
   *
   * @param file the vector file name, such as {@code "retry_schedule.json"}
   * @param caseName the case name
   */
  public static void substitute(String file, String caseName) {
    assertThat(SUBSTITUTED.get(file + ":" + caseName))
        .as("%s:%s is not in Skips.SUBSTITUTED", file, caseName)
        .isNotNull();
  }

  /**
   * Skips {@code file:caseName} (a JUnit assumption failure) when it is listed; fails the test when
   * it is not.
   *
   * @param file the vector file name, such as {@code "read_payloads.json"}
   * @param caseName the case name
   */
  public static void skip(String file, String caseName) {
    String reason = LIST.get(file + ":" + caseName);
    assertThat(reason).as("%s:%s is not in Skips.LIST", file, caseName).isNotNull();
    Assumptions.abort("inexpressible in Java: " + reason);
  }
}
