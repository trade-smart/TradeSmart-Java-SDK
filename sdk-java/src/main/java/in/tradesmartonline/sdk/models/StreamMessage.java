package in.tradesmartonline.sdk.models;

import java.util.Map;

/**
 * An inbound stream message (§9.2). Each wire type {@code t} has its own record; a message that is
 * not valid JSON, has an unknown {@code t}, or fails its model is an {@link UnknownMessage} with
 * the data kept in {@link #raw()}.
 *
 * @since 2.1.0
 */
public sealed interface StreamMessage
    permits ConnectAck,
        TouchlineAck,
        TouchlineFeed,
        DepthAck,
        DepthFeed,
        OrderUpdate,
        PositionAck,
        PositionUpdate,
        UnsubscribeAck,
        HeartbeatAck,
        UnknownMessage {

  /**
   * The message type (wire key {@code t}).
   *
   * @return the type, or {@code ""} when absent
   */
  String t();

  /**
   * The wire object as received: the value of every secret key (any case, any depth) is {@code
   * ***}, a JSON number is an exact {@code BigDecimal} (its text {@code String} when the exponent
   * is outside {@code BigDecimal}'s range, such as {@code 1e2147483649}), and nested objects and
   * arrays are unmodifiable.
   *
   * @return the redacted, unmodifiable wire object, in wire order
   */
  Map<String, Object> raw();

  /**
   * The wire keys this message's model does not name.
   *
   * @return the unmodifiable keys and values, in wire order
   */
  Map<String, Object> extra();
}
