/**
 * Option-chain analytics computed by the SDK (sdk-behaviour.md §11): the put-call ratio, max pain
 * and the open-interest buildup classification, in {@link
 * in.tradesmartonline.sdk.analytics.Analytics}, and the records they return.
 *
 * <p>All values are {@code BigDecimal} (decimal arithmetic, never {@code double}). The division of
 * the put-call ratio and every sum, product and difference are rounded to 28 significant digits,
 * half-even, as the Python SDK's default decimal context does.
 */
package in.tradesmartonline.sdk.analytics;
