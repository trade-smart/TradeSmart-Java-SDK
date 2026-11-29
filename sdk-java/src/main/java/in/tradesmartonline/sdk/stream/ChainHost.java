package in.tradesmartonline.sdk.stream;

import in.tradesmartonline.sdk.impl.call.Scheduler;
import in.tradesmartonline.sdk.impl.instruments.RowCache;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.impl.stream.ChainFeed;
import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import org.jspecify.annotations.Nullable;

/**
 * What a {@link ChainCore} needs from its stream (sdk-behaviour.md §9.9): the engine's holder
 * methods, the merged snapshots, the stream's own script master, the clocks and where the chain's
 * updates, refusals and automatic moves go. Implemented by each stream class.
 */
interface ChainHost {

  /** {@return the stream's logger ({@code tradesmart.stream})} */
  SdkLog log();

  /**
   * {@code chain} holds {@code keys}: a {@code t} for the keys no one held.
   *
   * @throws in.tradesmartonline.sdk.errors.SubscriptionLimitException over the 1000 limit; nothing
   *     is sent or registered
   * @throws in.tradesmartonline.sdk.errors.TradeSmartException once the stream is closed
   */
  void acquire(Object chain, Collection<String> keys);

  /** {@code chain} lets go of {@code keys}: a {@code u} for the keys left without a holder. */
  void release(Object chain, Collection<String> keys);

  /** {@return whether some holder (the client or a chain) holds the touchline key} */
  boolean isHeld(String key);

  /** {@return the touchline keys {@code chain} holds (a copy)} */
  Set<String> heldBy(Object chain);

  /** {@return the merged fields of {@code key} ({@code EXCH|TOKEN}), or {@code null}} */
  @Nullable Map<String, String> snapshot(String key);

  /**
   * The script master's index of {@code exchange} (downloaded or reused per §8.2).
   *
   * @throws in.tradesmartonline.sdk.errors.TradeSmartException once the stream is closed, or the
   *     download's error
   */
  RowCache.Index index(String exchange);

  /** {@return the wall clock's instant} */
  Instant now();

  /** {@return the monotonic ticker, nanoseconds} */
  long ticks();

  /** {@return the engine's scheduler, whose time a chain's close wait is measured on} */
  Scheduler scheduler();

  /**
   * Starts feeding {@code chain}'s touchline messages to {@code feed}.
   *
   * @throws in.tradesmartonline.sdk.errors.TradeSmartException when the stream is closing (the
   *     chain is then abandoned)
   */
  void register(ChainCore chain, ChainFeed feed);

  /**
   * {@code chain}'s feed gets nothing more and the stream forgets the chain (its keys stay held).
   */
  void unregister(ChainCore chain);

  /** The stream is closing: {@code chain}'s keys and feed are forgotten, nothing is sent. */
  void drop(ChainCore chain);

  /**
   * {@code chain} has chain-only updates waiting ({@link ChainCore#takePending}); called by its
   * feed, under the engine's lock: it only enqueues.
   */
  void pending(ChainCore chain);

  /** A refusal in the receive path (an automatic move over the limit) for the error callback. */
  void receivePathError(Throwable error);

  /** {@return the stream's single thread for the chains' automatic moves} */
  Executor moves();
}
