package in.tradesmartonline.sdk.stream;

import in.tradesmartonline.sdk.models.OrderUpdate;
import in.tradesmartonline.sdk.models.StreamMessage;

/**
 * The callbacks of a {@link TradeSmartStream} (sdk-behaviour.md §9.8). Every method does nothing by
 * default: override the ones you need.
 *
 * <p>All of them run on one daemon thread, {@code tradesmart-callbacks}, one at a time and in
 * arrival order: for each message {@link #onMessage} first, then the one for its type ({@link
 * #onTouchline}, {@link #onDepth}, {@link #onOrderUpdate} or {@link #onPosition}). A slow callback
 * only delays later callbacks; reading, heartbeats and reconnects carry on, and while the callbacks
 * lag behind by {@code stream_backlog_limit} messages or more, touchline and depth updates of the
 * same instrument are merged (latest value per field wins; order and position updates are never
 * merged, dropped or reordered).
 *
 * <p>An exception thrown by a callback is logged and passed to {@link #onError}; the stream
 * continues. An {@link Error} thrown by a callback stops the stream (it is logged and passed to
 * {@code onError} first). Inside a callback the subscribe and unsubscribe methods work as anywhere
 * else, and {@code stop()} only requests the shutdown; {@code runForever()} is refused.
 *
 * @since 2.1.0
 */
public interface StreamListener {

  /**
   * Every delivered message, before its typed callback.
   *
   * @param message the message (any {@link StreamMessage} but the connect and heartbeat replies)
   */
  default void onMessage(StreamMessage message) {}

  /**
   * A touchline acknowledgement or update.
   *
   * @param message a {@link in.tradesmartonline.sdk.models.TouchlineAck} ({@code tk}) or {@link
   *     in.tradesmartonline.sdk.models.TouchlineFeed} ({@code tf})
   */
  default void onTouchline(StreamMessage message) {}

  /**
   * A depth acknowledgement or update.
   *
   * @param message a {@link in.tradesmartonline.sdk.models.DepthAck} ({@code dk}) or {@link
   *     in.tradesmartonline.sdk.models.DepthFeed} ({@code df})
   */
  default void onDepth(StreamMessage message) {}

  /**
   * An order update ({@code om}).
   *
   * @param update the update
   */
  default void onOrderUpdate(OrderUpdate update) {}

  /**
   * A position acknowledgement or update.
   *
   * @param message a {@link in.tradesmartonline.sdk.models.PositionAck} ({@code pk}) or {@link
   *     in.tradesmartonline.sdk.models.PositionUpdate} ({@code pm})
   */
  default void onPosition(StreamMessage message) {}

  /**
   * The stream is CONNECTED: on the first connect and after every reconnect. It runs on the
   * callback thread, so possibly just after {@code start()} has returned.
   */
  default void onConnect() {}

  /**
   * The stream left CONNECTED (connection lost, reconnects exhausted, or {@code stop()}): once per
   * disconnection, always after an {@link #onConnect}; never after a failed first connect.
   */
  default void onDisconnect() {}

  /**
   * Right after {@link #onConnect} each time the stream is CONNECTED again after a reconnect (never
   * on the first connect). Updates sent during the outage are not replayed: call {@code orders()}
   * and {@code positions()} here.
   */
  default void onReconnect() {}

  /**
   * The stream's terminal error (after the messages received before it), or an exception thrown by
   * another callback. An exception thrown here is only logged.
   *
   * @param error the error
   */
  default void onError(Throwable error) {}
}
