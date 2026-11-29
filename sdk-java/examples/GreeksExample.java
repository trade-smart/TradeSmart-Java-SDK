import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.greeks.Greeks;
import in.tradesmartonline.sdk.greeks.OptionGreeks;
import in.tradesmartonline.sdk.greeks.OptionPricing;
import in.tradesmartonline.sdk.params.OptionGreeksParams;

/**
 * Option Greeks (read-only): the pure functions (no account, no network), then the Greeks of a real
 * option when you give its exchange and trading symbol (copy a real one from {@code
 * client.searchInstruments()}). The Greeks are model estimates, not exchange values.
 *
 * <pre>java ... GreeksExample.java [EXCHANGE TRADINGSYMBOL]   (for example NFO and an option)</pre>
 */
public class GreeksExample {
  public static void main(String[] args) {
    // 1. A call on a future at 24000, strike 24000, 30 days, 6.5 % rate, 18 % volatility.
    double years = 30 / 365.0;
    Greeks model = OptionPricing.black76(24000, 24000, years, 0.065, 0.18, "CE");
    System.out.println(
        "price " + model.price() + ", delta " + model.delta() + ", " + model.status());

    // The volatility that reproduces that price comes back (null when no volatility does).
    Double price = model.price();
    if (price != null) {
      System.out.println(
          "implied volatility: "
              + OptionPricing.impliedVolatility(price, 24000, 24000, years, 0.065, "CE"));
    }

    // From a traded price, with the expiry-day rules: check status() before using the numbers.
    Greeks fromPrice =
        OptionPricing.greeksFromPrice(
            310.5, 24000.0, 24000, years, 0.065, "CE", "black76", 0.0, 0.05);
    System.out.println("from a traded price: " + fromPrice.status() + ", iv " + fromPrice.iv());

    // 2. A real option, when you give its exchange and symbol.
    if (args.length < 2) {
      System.out.println("Pass an exchange and an option trading symbol to read its Greeks.");
      return;
    }
    try (TradeSmart client = TradeSmart.fromEnv()) {
      // Black-76 on the underlying future; set spotPrice(...) for Black-Scholes-Merton instead.
      OptionGreeksParams params =
          OptionGreeksParams.builder().rate(OptionPricing.DEFAULT_RATE).build();
      OptionGreeks g = client.optionGreeks(args[0], args[1], params);
      System.out.println(args[1] + ": " + g.status() + ", model " + g.model());
      System.out.println("  iv " + g.iv() + ", delta " + g.delta() + ", gamma " + g.gamma());
      System.out.println("  theta " + g.theta() + ", vega " + g.vega() + ", rho " + g.rho());
      System.out.println(
          "  on "
              + g.underlyingTradingsymbol()
              + " at "
              + g.forward()
              + ", years to expiry "
              + g.yearsToExpiry());
    }
  }
}
