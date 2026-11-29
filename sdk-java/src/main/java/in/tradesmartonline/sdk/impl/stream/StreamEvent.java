package in.tradesmartonline.sdk.impl.stream;

import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.models.StreamMessage;
import in.tradesmartonline.sdk.stream.StreamState;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * What a {@link StreamEngine} hands to its sink (the delivery layer), one event at a time and in
 * one total order: the messages in arrival order, each state transition once, and finally {@link
 * Ended}, right after {@code CLOSED} is reported.
 */
public sealed interface StreamEvent {

  /**
   * One inbound message, after the snapshots were updated. {@code ak} and {@code hk} are consumed
   * by the engine and never passed on.
   *
   * @param message the message
   * @param wire the frame's JSON object as received (numbers as exact text), or {@code null} when
   *     the frame is not a JSON object; the delivery backlog merges these (§9.7)
   */
  record Message(StreamMessage message, @Nullable Map<String, @Nullable Object> wire)
      implements StreamEvent {}

  /**
   * A state transition (sdk-behaviour.md §9.6), reported once.
   *
   * @param state the new state
   */
  record StateChanged(StreamState state) implements StreamEvent {}

  /**
   * The stream has ended; nothing follows.
   *
   * @param error the terminal error of a running stream (reconnects exhausted, an {@code ak}
   *     rejection or an expired token on reconnect, a heartbeat failure), or {@code null} after
   *     {@code close()} or a failed initial {@code connect()} (whose future fails with its error)
   */
  record Ended(@Nullable TradeSmartException error) implements StreamEvent {}
}
