/**
 * The offline broker (sdk-behaviour.md §16): an in-process TradeSmart server for testing strategy
 * code with the real clients, with no account, keys, network or market hours. Opt-in: nothing in
 * the clients loads this package.
 *
 * <pre>{@code
 * try (OfflineBroker broker = new OfflineBroker();
 *     TradeSmart client = broker.client()) {
 *   broker.addInstrument("NSE", "3045", "SBIN-EQ");
 *   String id = client.placeOrder(params);
 *   broker.fill(id, "800");
 * }
 * }</pre>
 *
 * <p>{@link in.tradesmartonline.sdk.testing.OfflineBroker} builds the clients and streams (REST in
 * memory, the stream on a {@code 127.0.0.1} WebSocket server) and holds the state, {@link
 * in.tradesmartonline.sdk.testing.Drills} builds the failure drills, and {@link
 * in.tradesmartonline.sdk.testing.OfflineOrder} and {@link
 * in.tradesmartonline.sdk.testing.OfflineRequest} are what the test reads back.
 */
package in.tradesmartonline.sdk.testing;
