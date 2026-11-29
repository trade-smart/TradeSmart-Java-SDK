package in.tradesmartonline.sdk.impl.stream;

import java.time.Instant;
import java.util.Map;

/**
 * A live option chain's tick feed (sdk-behaviour.md §9.4, §9.9): the engine calls it for each
 * {@code tk} / {@code tf} whose key the chain registered with {@link StreamEngine#chainRegister}
 * holds, after the merged snapshot of the key has been updated, with that merged snapshot, so the
 * chain keeps each key's values and receive instant together (a row never mixes one tick's values
 * with another tick's instant).
 *
 * <p>Called on the WebSocket's reader thread <b>while the engine's lock is held</b>: it must only
 * record and enqueue, never block, wait for another thread or run user code. A feed that throws is
 * logged at ERROR and the reader goes on.
 */
@FunctionalInterface
public interface ChainFeed {

  /**
   * One touchline message of a held key.
   *
   * @param key the instrument, {@code EXCH|TOKEN} as the server reported it
   * @param values the key's merged snapshot with this message applied (unmodifiable)
   * @param receivedAt when the message was received, from the engine's wall clock
   * @param deliveredToClient whether the same message also goes to the client's handlers (the
   *     client holds the key too)
   */
  void touchline(
      String key, Map<String, String> values, Instant receivedAt, boolean deliveredToClient);

  /**
   * The merged snapshot of a held key changed without a touchline message (a depth message), or the
   * stream already had one when the chain acquired the key (no new acknowledgement may come): its
   * values, not a touchline receive instant. Also called on the acquiring thread, with the engine's
   * lock held. Does nothing by default.
   *
   * @param key the instrument, {@code EXCH|TOKEN} as the server reported it
   * @param values the key's merged snapshot (unmodifiable)
   */
  default void merged(String key, Map<String, String> values) {}
}
