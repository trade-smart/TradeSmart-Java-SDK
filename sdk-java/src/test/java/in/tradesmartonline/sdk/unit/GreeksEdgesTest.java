package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.greeks.Greeks;
import in.tradesmartonline.sdk.greeks.OptionPricing;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * {@link OptionPricing} at the edges (sdk-behaviour.md §10.1, §10.3, §10.5): years of a few seconds
 * or {@code 1e-9}, a strike {@code 1e-6} or {@code 1e6} times the underlying, volatility {@code
 * 4.999}, rate {@code ±1e300}. Every field is a finite number or {@code null}, never {@code NaN} or
 * infinity, and nothing throws except {@link IllegalArgumentException}, which names the parameter
 * and never carries a price.
 */
class GreeksEdgesTest {

  private static final double U = 100.0;
  private static final double SECOND = 1.0 / (365 * 86_400);
  private static final double[] YEARS = {
    SECOND, 5 * SECOND, 1e-9, OptionPricing.MIN_YEARS, OptionPricing.NEAR_EXPIRY_YEARS, 0.25, 1e6, 0
  };
  private static final double[] STRIKES = {U * 1e-6, U, U * 1e6};
  private static final double[] VOLS = {Double.MIN_VALUE, 1e-310, 1e-300, 1e-4, 0.2, 4.999};
  private static final double[] RATES = {0.065, 0.0, -0.5, 1e300, -1e300};
  private static final double[] YIELDS = {0.0, 0.5, 1e300};
  private static final String[] TYPES = {"CE", "PE"};
  private static final @Nullable Double[] PRICES = {
    null, Double.NaN, Double.POSITIVE_INFINITY, -1.0, 1e-300, 1e-6, 0.05, 5.0, 99.0, 1e6, 1e300
  };

  /** What a grid run saw: calls made, refusals, and the problems found. */
  private static final class Tally {
    int calls;
    int refused;
    final List<String> problems = new ArrayList<>();

    /** Runs {@code call}; only an IllegalArgumentException may escape, and only when allowed. */
    @Nullable Greeks greeks(String what, boolean mayRefuse, Supplier<Greeks> call) {
      calls++;
      try {
        Greeks g = call.get();
        check(what, g);
        return g;
      } catch (IllegalArgumentException e) {
        refused++;
        if (!mayRefuse) {
          problems.add(what + ": refused " + e.getMessage());
        }
      } catch (RuntimeException | Error e) {
        problems.add(what + ": threw " + e);
      }
      return null;
    }

    void check(String what, Greeks g) {
      List<@Nullable Double> values =
          Arrays.asList(g.price(), g.iv(), g.delta(), g.gamma(), g.theta(), g.vega(), g.rho());
      for (Double v : values) {
        if (v != null && !Double.isFinite(v)) {
          problems.add(what + ": non-finite value in " + g);
        }
      }
      if (!Double.isFinite(g.yearsToExpiry())) {
        problems.add(what + ": non-finite yearsToExpiry in " + g);
      }
      if (!List.of("ok", "near_expiry", "expired", "no_price", "price_at_or_below_intrinsic")
          .contains(g.status())) {
        problems.add(what + ": unknown status " + g.status());
      }
    }
  }

  @Test
  void theModelsGiveOnlyFiniteOrNullValuesAcrossTheEdgeGrid() {
    Tally tally = new Tally();
    for (double years : YEARS) {
      for (double strike : STRIKES) {
        for (double vol : VOLS) {
          for (double rate : RATES) {
            for (String type : TYPES) {
              // Only a rate whose discount factor overflows (§10.3) may be refused.
              boolean mayRefuse = overflows(rate, years);
              String what = "black76 K=" + strike + " t=" + years + " v=" + vol + " r=" + rate;
              tally.greeks(
                  what, mayRefuse, () -> OptionPricing.black76(U, strike, years, rate, vol, type));
              for (double q : YIELDS) {
                tally.greeks(
                    "bsm q=" + q + " " + what,
                    mayRefuse,
                    () -> OptionPricing.blackScholes(U, strike, years, rate, vol, type, q));
              }
            }
          }
        }
      }
    }
    assertThat(tally.problems).isEmpty();
    assertThat(tally.calls - tally.refused).as("calls that returned").isGreaterThan(1000);
  }

  @Test
  void impliedVolatilityAndGreeksFromPriceAreFiniteOrNullAcrossTheEdgeGrid() {
    Tally tally = new Tally();
    List<String> ivProblems = new ArrayList<>();
    for (double years : YEARS) {
      for (double strike : STRIKES) {
        for (double rate : RATES) {
          for (String model : List.of("black76", "bsm")) {
            for (String type : TYPES) {
              for (Double price : PRICES) {
                boolean mayRefuse = overflows(rate, years);
                String what =
                    model + " " + type + " K=" + strike + " t=" + years + " r=" + rate + " p="
                        + price;
                Greeks g =
                    tally.greeks(
                        what,
                        mayRefuse,
                        () ->
                            OptionPricing.greeksFromPrice(
                                price, U, strike, years, rate, type, model, 0.5, 0.05));
                if (g != null && g.status().equals("no_price")) {
                  assertThat(g.price()).as(what).isNull();
                }
                if (price == null) {
                  continue;
                }
                try {
                  Double iv =
                      OptionPricing.impliedVolatility(
                          price, U, strike, years, rate, type, model, 0.5);
                  if (iv != null && !(iv >= 1e-4 && iv <= 5.0)) {
                    ivProblems.add(what + ": iv out of the bracket " + iv);
                  }
                } catch (IllegalArgumentException e) {
                  if (!mayRefuse) {
                    ivProblems.add(what + ": iv refused " + e.getMessage());
                  }
                }
              }
            }
          }
        }
      }
    }
    assertThat(tally.problems).isEmpty();
    assertThat(ivProblems).isEmpty();
  }

  @Test
  void aMissingOrNonFiniteUnderlyingIsNoPriceWithEveryValueNull() {
    for (Double underlying : new @Nullable Double[] {null, Double.NaN, -1.0, 0.0}) {
      Greeks g = OptionPricing.greeksFromPrice(5.0, underlying, 100.0, 0.25, 0.065, "CE");
      assertThat(g)
          .isEqualTo(new Greeks(null, null, null, null, null, null, null, "no_price", 0.25));
    }
    Greeks infinite =
        OptionPricing.greeksFromPrice(5.0, Double.POSITIVE_INFINITY, 100.0, 0.25, 0.065, "PE");
    assertThat(infinite.status()).isEqualTo("no_price");
  }

  @Test
  void aPriceAboveWhatAnyVolatilityGivesHasNoIvButAtExpiryGreeks() {
    Greeks g = OptionPricing.greeksFromPrice(99.0, 100.0, 100.0, 0.01, 0.065, "CE");
    assertThat(g.status()).isEqualTo("price_at_or_below_intrinsic");
    assertThat(g.iv()).isNull();
    assertThat(g.price()).isEqualTo(99.0);
    assertThat(g.delta()).isEqualTo(0.5);
    assertThat(OptionPricing.impliedVolatility(99.0, 100.0, 100.0, 0.01, 0.065, "CE")).isNull();
  }

  @Test
  void invalidArgumentsNameTheParameterAndNeverCarryAPrice() {
    assertRefused(
        () -> OptionPricing.black76(100.0, -7.77, 0.25, 0.065, 0.2, "CE"), "strike", "7.77");
    assertRefused(
        () -> OptionPricing.black76(-123.45, 100.0, 0.25, 0.065, 0.2, "CE"), "forward", "123.45");
    assertRefused(
        () -> OptionPricing.blackScholes(-123.45, 100.0, 0.25, 0.065, 0.2, "CE"), "spot", "123.45");
    assertRefused(
        () -> OptionPricing.impliedVolatility(5.0, -123.45, 100.0, 0.25, 0.065, "CE"),
        "underlying",
        "123.45");
    assertRefused(
        () -> OptionPricing.black76(100.0, 100.0, 0.25, 0.065, 0.0, "CE"), "volatility", null);
    assertRefused(
        () -> OptionPricing.black76(100.0, 100.0, Double.NaN, 0.065, 0.2, "CE"), "years", null);
    assertRefused(
        () -> OptionPricing.black76(100.0, 100.0, 0.25, Double.POSITIVE_INFINITY, 0.2, "CE"),
        "rate",
        null);
    assertRefused(
        () -> OptionPricing.blackScholes(100.0, 100.0, 0.25, 0.065, 0.2, "CE", Double.NaN),
        "dividendYield",
        null);
    assertRefused(
        () -> OptionPricing.black76(100.0, 100.0, 0.25, 0.065, 0.2, "XX"), "optionType", null);
    assertRefused(
        () -> OptionPricing.greeksFromPrice(5.0, 100.0, 100.0, 0.25, 0.065, "CE", "heston", 0, 0),
        "model",
        null);
    assertRefused(
        () ->
            OptionPricing.greeksFromPrice(
                5.0, 100.0, 100.0, 0.25, 0.065, "CE", "bsm", 0, Double.POSITIVE_INFINITY),
        "tickSize",
        null);
  }

  @Test
  void anOverflowingDiscountFactorIsRefusedWithTheContractMessage() {
    assertThatThrownBy(() -> OptionPricing.black76(100.0, 100.0, 0.25, -1e6, 0.2, "CE"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "rate is out of range: exp(-rate * years) overflows a float"
                + " (rate=-1000000.0, years=0.25)");
    assertThatThrownBy(() -> OptionPricing.blackScholes(100.0, 100.0, 0.25, 0.065, 0.2, "CE", -1e6))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "dividendYield is out of range: exp(-dividendYield * years) overflows a float"
                + " (dividendYield=-1000000.0, years=0.25)");
    // The numbers print in their shortest round-trip form on every JDK (JDK 17's own
    // Double.toString gives -9.999999999999999E22 for -1e23).
    assertThatThrownBy(() -> OptionPricing.black76(100.0, 100.0, 0.25, -1e23, 0.2, "CE"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "rate is out of range: exp(-rate * years) overflows a float"
                + " (rate=-1.0E23, years=0.25)");
    // The floored time is the one printed; an expired option never computes the factor.
    assertThatThrownBy(() -> OptionPricing.black76(100.0, 100.0, 1e-12, -1e300, 0.2, "PE"))
        .hasMessage(
            "rate is out of range: exp(-rate * years) overflows a float"
                + " (rate=-1.0E300, years=1.902587519025875E-6)");
    assertThat(OptionPricing.black76(100.0, 90.0, -0.01, -1e300, 0.2, "CE").status())
        .isEqualTo("expired");
  }

  @Test
  void aNullOptionTypeOrModelIsRefusedLikeAnyOtherInvalidValue() {
    assertRefused(
        () -> OptionPricing.black76(100.0, 100.0, 0.25, 0.065, 0.2, (String) null),
        "optionType",
        null);
    assertRefused(
        () -> OptionPricing.greeksFromPrice(5.0, 100.0, 100.0, 0.25, 0.065, (String) null),
        "optionType",
        null);
    assertRefused(
        () ->
            OptionPricing.impliedVolatility(
                5.0, 100.0, 100.0, 0.25, 0.065, "CE", (String) null, 0.0),
        "model",
        null);
    assertRefused(
        () ->
            OptionPricing.greeksFromPrice(
                5.0, 100.0, 100.0, 0.25, 0.065, "PE", (String) null, 0.0, 0.0),
        "model",
        null);
  }

  @Test
  void optionTypeAndModelIgnoreLetterCaseAndSurroundingWhiteSpace() {
    Greeks call = OptionPricing.black76(100.0, 95.0, 0.25, 0.065, 0.2, "CE");
    assertThat(OptionPricing.black76(100.0, 95.0, 0.25, 0.065, 0.2, " ce ")).isEqualTo(call);
    assertThat(OptionPricing.black76(100.0, 95.0, 0.25, 0.065, 0.2, "Call")).isEqualTo(call);
    Greeks put = OptionPricing.black76(100.0, 95.0, 0.25, 0.065, 0.2, "PE");
    assertThat(OptionPricing.black76(100.0, 95.0, 0.25, 0.065, 0.2, "\tput")).isEqualTo(put);
    Greeks bsm = OptionPricing.greeksFromPrice(7.0, 100.0, 95.0, 0.25, 0.065, "CE", "bsm", 0, 0);
    assertThat(OptionPricing.greeksFromPrice(7.0, 100.0, 95.0, 0.25, 0.065, "CE", " BSM ", 0, 0))
        .isEqualTo(bsm);
    assertThat(OptionPricing.greeksFromPrice(7.0, 100.0, 95.0, 0.25, 0.065, "CE", "Black76", 0, 0))
        .isEqualTo(OptionPricing.greeksFromPrice(7.0, 100.0, 95.0, 0.25, 0.065, "CE"));
    // White space as Python's str.strip() has it, including the characters String.strip() keeps
    // (U+0085, U+00A0, U+2007, U+202F).
    assertThat(OptionPricing.black76(100.0, 95.0, 0.25, 0.065, 0.2, " ce ")).isEqualTo(call);
    assertThat(OptionPricing.black76(100.0, 95.0, 0.25, 0.065, 0.2, "\u0085Put ")).isEqualTo(put);
    assertThat(
            OptionPricing.greeksFromPrice(7.0, 100.0, 95.0, 0.25, 0.065, " CE", " bsm\u0085", 0, 0))
        .isEqualTo(bsm);
  }

  @Test
  void theConstantsAreTheContractValues() {
    assertThat(OptionPricing.DEFAULT_RATE).isEqualTo(0.065);
    assertThat(OptionPricing.DEFAULT_DIVIDEND_YIELD).isEqualTo(0.0);
    assertThat(OptionPricing.MIN_YEARS).isEqualTo(1.0 / 525_600);
    assertThat(OptionPricing.NEAR_EXPIRY_YEARS).isEqualTo(30.0 / 525_600);
    Greeks nearExpiry = OptionPricing.black76(100.0, 100.0, 29.0 / 525_600, 0.065, 0.2, "CE");
    assertThat(nearExpiry.status()).isEqualTo("near_expiry");
    assertThat(nearExpiry.yearsToExpiry()).isEqualTo(29.0 / 525_600);
  }

  /** Whether {@code exp(-rate * t)} overflows at the floored time (never when expired). */
  private static boolean overflows(double rate, double years) {
    return years > 0
        && Double.isInfinite(Math.exp(-rate * Math.max(years, OptionPricing.MIN_YEARS)));
  }

  private static void assertRefused(Runnable call, String parameter, @Nullable String price) {
    assertThatThrownBy(call::run)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith(parameter + " ");
    if (price != null) {
      assertThatThrownBy(call::run).hasMessageNotContaining(price);
    }
  }
}
