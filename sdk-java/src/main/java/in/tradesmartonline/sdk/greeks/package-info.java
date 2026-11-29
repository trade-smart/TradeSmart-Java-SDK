/**
 * Option Greeks and implied volatility, estimates computed by the SDK (sdk-behaviour.md §10):
 * Black-76 on a future's price (the default) and Black-Scholes-Merton on spot with a continuous
 * dividend yield, in {@link in.tradesmartonline.sdk.greeks.OptionPricing}.
 *
 * <p>The functions take and return {@code double}: this is model maths, not prices on the wire. Any
 * non-finite result is {@code null} on the result records, never {@code NaN} or infinity. These are
 * model estimates; they may differ from other platforms and must not be the sole basis of risk
 * decisions.
 */
package in.tradesmartonline.sdk.greeks;
