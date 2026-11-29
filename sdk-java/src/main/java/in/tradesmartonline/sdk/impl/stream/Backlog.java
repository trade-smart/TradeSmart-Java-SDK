package in.tradesmartonline.sdk.impl.stream;

import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.impl.models.Specs;
import in.tradesmartonline.sdk.models.DepthFeed;
import in.tradesmartonline.sdk.models.StreamMessage;
import in.tradesmartonline.sdk.models.TouchlineFeed;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import org.jspecify.annotations.Nullable;

/**
 * The bounded, merging hand-off between the stream's reader and one consumer (sdk-behaviour.md
 * §9.7, vectors {@code stream_backlog.json}): a FIFO of messages and control entries. {@link #put}
 * never blocks or throws; it is called from the engine's sink, so it only appends or merges.
 *
 * <p>Once {@code limit} entries are waiting, a touchline or depth feed ({@code tf}/{@code df}) of
 * an instrument ({@code e}, {@code tk}) may be merged into a waiting entry of the same instrument
 * instead of being appended (latest value per field wins; the entry keeps its position). Only the
 * instrument's two newest waiting entries are considered: (a) the newest is a feed of the same
 * type: merge into it; (b) the newest is a feed of the other type and the second newest a feed of
 * the same type: merge into the second newest and copy the fields the newest's type can carry into
 * the newest too. Otherwise it is appended. Acks, order and position updates, unknown messages and
 * control entries are never merged; nothing merges across an entry of the same instrument, and
 * nothing at all across a control entry put with {@link #putControl} (a barrier); a signal put with
 * {@link #putSignal} is not a barrier. One WARNING when merging starts, one when the backlog falls
 * below {@code max(1, limit / 2)}.
 *
 * <p>Thread-safe: one lock guards the entries; {@link #take()} waits on it.
 *
 * @param <C> the control entries' type
 */
public final class Backlog<C> {

  /**
   * What the backlog hands out, in arrival order.
   *
   * @param <C> the control entries' type
   */
  public sealed interface Item<C> permits Delivery, Control, End {}

  /**
   * A message; a merged entry is rebuilt from its merged wire fields.
   *
   * @param <C> the control entries' type
   * @param message the message (rebuilt when something was merged into it)
   * @param wire its wire object (the merged one when something was merged), or {@code null} when
   *     the frame was not a JSON object
   */
  public record Delivery<C>(StreamMessage message, @Nullable Map<String, @Nullable Object> wire)
      implements Item<C> {}

  /**
   * A control entry: a barrier ({@link #putControl}) or a signal ({@link #putSignal}).
   *
   * @param <C> the control entries' type
   * @param value the control value
   */
  public record Control<C>(C value) implements Item<C> {}

  /**
   * The backlog has ended and every entry was taken.
   *
   * @param <C> the control entries' type
   */
  public record End<C>() implements Item<C> {}

  private static final Set<String> IDENTITY = Set.of("t", "e", "tk");

  /** The wire keys each feed type can carry (its model's keys), identity keys excluded. */
  private static final Map<Class<?>, Set<String>> WIRE_FIELDS =
      Map.of(
          TouchlineFeed.class, fields(Specs.TOUCHLINE_FEED.wires()),
          DepthFeed.class, fields(Specs.DEPTH_FEED.wires()));

  private final int limit;
  private final SdkLog log;
  private final ReentrantLock lock = new ReentrantLock();
  private final Condition available = lock.newCondition();

  // Guarded by lock.
  private final ArrayDeque<Entry> entries = new ArrayDeque<>();

  /** Each instrument's waiting entries, newest last: at most the two newest. */
  private final Map<String, ArrayDeque<Entry>> recent = new HashMap<>();

  private long merged;
  private boolean merging;
  private boolean ended;

  /**
   * An empty backlog.
   *
   * @param limit {@code stream_backlog_limit}: merging starts once this many entries wait
   * @param log where the two WARNINGs go ({@code tradesmart.stream})
   */
  public Backlog(int limit, SdkLog log) {
    this.limit = limit;
    this.log = log;
  }

  private static Set<String> fields(Set<String> wires) {
    Set<String> out = new HashSet<>(wires);
    out.removeAll(IDENTITY);
    return Set.copyOf(out);
  }

  /** One waiting entry. */
  private final class Entry {
    /** The latest message merged into this entry, or {@code null} for a control entry. */
    @Nullable StreamMessage message;

    final @Nullable Map<String, @Nullable Object> wire;
    final @Nullable C control;
    final @Nullable String instrument;

    /** The feed type of a touchline/depth feed of an instrument; else {@code null}. */
    final @Nullable Class<?> feed;

    /** The merged wire fields, once something was merged into the entry (it is then rebuilt). */
    @Nullable Map<String, @Nullable Object> mergedWire;

    Entry(StreamMessage message, @Nullable Map<String, @Nullable Object> wire) {
      this.message = message;
      this.wire = wire;
      this.control = null;
      this.instrument = instrumentOf(wire);
      this.feed =
          instrument != null && (message instanceof TouchlineFeed || message instanceof DepthFeed)
              ? message.getClass()
              : null;
    }

    Entry(C control) {
      this.message = null;
      this.wire = null;
      this.control = control;
      this.instrument = null;
      this.feed = null;
    }

    Map<String, @Nullable Object> wireRecord() {
      Map<String, @Nullable Object> current = mergedWire != null ? mergedWire : wire;
      return current != null ? current : Map.of();
    }

    void merge(Map<String, @Nullable Object> fields) {
      Map<String, @Nullable Object> out = new LinkedHashMap<>(wireRecord());
      out.putAll(fields);
      mergedWire = out;
    }
  }

  /** {@code e|tk} of any wire object carrying both (feeds, acks, unknown types), else null. */
  private static @Nullable String instrumentOf(@Nullable Map<String, @Nullable Object> wire) {
    if (wire == null) {
      return null;
    }
    Object exchange = wire.get("e");
    Object token = wire.get("tk");
    if (exchange == null || token == null) {
      return null;
    }
    return keyText(exchange) + "|" + keyText(token);
  }

  /** An {@code e} / {@code tk} value as text: a string as is, a JSON number by its exact text. */
  private static String keyText(Object value) {
    if (value instanceof JsonNumber number) {
      return number.text();
    }
    return String.valueOf(value);
  }

  /**
   * Appends (or merges) one message. Never blocks or throws.
   *
   * @param message the parsed message
   * @param wire its JSON object as received, or {@code null} when the frame was not an object
   */
  public void put(StreamMessage message, @Nullable Map<String, @Nullable Object> wire) {
    Entry entry = new Entry(message, wire);
    lock.lock();
    try {
      if (entry.feed != null && entries.size() >= limit && merge(entry, message, wire)) {
        return;
      }
      append(entry);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Appends a control entry; nothing that arrives later merges into an entry before it.
   *
   * @param control the control value
   */
  public void putControl(C control) {
    lock.lock();
    try {
      recent.clear();
      append(new Entry(control));
    } finally {
      lock.unlock();
    }
  }

  /**
   * Appends a control entry that is not a barrier: a later feed of an instrument still merges into
   * that instrument's entry before it (a signal carries no market data, so no order a consumer can
   * observe changes).
   *
   * @param control the control value
   */
  public void putSignal(C control) {
    lock.lock();
    try {
      append(new Entry(control));
    } finally {
      lock.unlock();
    }
  }

  /**
   * No more entries will be taken from the producer: {@link #take()} ends once the rest is taken.
   */
  public void end() {
    lock.lock();
    try {
      ended = true;
      available.signalAll();
    } finally {
      lock.unlock();
    }
  }

  /** {@return whether {@link #end()} was called} */
  public boolean isEnded() {
    lock.lock();
    try {
      return ended;
    } finally {
      lock.unlock();
    }
  }

  /** {@return the entries waiting} */
  public int size() {
    lock.lock();
    try {
      return entries.size();
    } finally {
      lock.unlock();
    }
  }

  /** {@return how many messages were merged into an earlier waiting entry so far} */
  public long merged() {
    lock.lock();
    try {
      return merged;
    } finally {
      lock.unlock();
    }
  }

  /** {@return the next entry, or {@code null} when none is waiting} */
  public @Nullable Item<C> poll() {
    lock.lock();
    try {
      return entries.isEmpty() ? null : pop();
    } finally {
      lock.unlock();
    }
  }

  /**
   * The next entry in order, waiting for one; {@link End} once ended and every entry was taken.
   *
   * @return the entry
   * @throws InterruptedException when the waiting thread is interrupted
   */
  public Item<C> take() throws InterruptedException {
    lock.lock();
    try {
      while (entries.isEmpty()) {
        if (ended) {
          return new End<>();
        }
        available.await();
      }
      return pop();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Removes and returns every waiting entry, in order.
   *
   * @return the entries
   */
  public List<Item<C>> drain() {
    lock.lock();
    try {
      List<Item<C>> out = new ArrayList<>(entries.size());
      while (!entries.isEmpty()) {
        out.add(pop());
      }
      return out;
    } finally {
      lock.unlock();
    }
  }

  private void append(Entry entry) {
    entries.addLast(entry);
    String instrument = entry.instrument;
    if (instrument != null) {
      ArrayDeque<Entry> mine = recent.computeIfAbsent(instrument, k -> new ArrayDeque<>(3));
      mine.addLast(entry);
      if (mine.size() > 2) {
        mine.removeFirst();
      }
    }
    available.signalAll();
  }

  /** Applies rule a or b to the feed {@code entry}; {@code false} when it must be appended. */
  private boolean merge(
      Entry entry, StreamMessage message, @Nullable Map<String, @Nullable Object> wire) {
    String instrument = entry.instrument;
    ArrayDeque<Entry> mine = instrument == null ? null : recent.get(instrument);
    if (mine == null || mine.isEmpty() || wire == null) {
      return false;
    }
    Entry newest = mine.peekLast();
    Entry target;
    if (newest.feed == entry.feed) {
      target = newest; // a
    } else if (newest.feed != null && mine.size() == 2 && mine.peekFirst().feed == entry.feed) {
      target = mine.peekFirst(); // b: newest is delivered after target, so it gets the newer values
      Set<String> known = new HashSet<>(WIRE_FIELDS.getOrDefault(newest.feed, Set.of()));
      known.addAll(newest.wireRecord().keySet());
      Map<String, @Nullable Object> shared = new LinkedHashMap<>();
      wire.forEach(
          (key, value) -> {
            if (known.contains(key) && !IDENTITY.contains(key)) {
              shared.put(key, value);
            }
          });
      if (!shared.isEmpty()) {
        newest.merge(shared);
      }
    } else {
      return false;
    }
    target.merge(wire);
    target.message = message;
    merged++;
    if (!merging) {
      merging = true;
      log.warn(
          "Stream consumer is falling behind ({} messages waiting); merging market-data updates"
              + " per instrument",
          entries.size());
    }
    return true;
  }

  private Item<C> pop() {
    Entry entry = entries.removeFirst();
    String instrument = entry.instrument;
    if (instrument != null) {
      ArrayDeque<Entry> mine = recent.get(instrument);
      if (mine != null && mine.peekFirst() == entry) { // the oldest is popped first
        mine.removeFirst();
        if (mine.isEmpty()) {
          recent.remove(instrument);
        }
      }
    }
    Item<C> item = rebuilt(entry);
    if (merging && entries.size() < Math.max(1, limit / 2)) {
      merging = false;
      log.warn(
          "Stream consumer caught up ({} messages waiting); {} updates merged so far",
          entries.size(),
          merged);
    }
    return item;
  }

  /** The entry as an item, rebuilt from its merged wire fields when something was merged in. */
  private Item<C> rebuilt(Entry entry) {
    StreamMessage message = entry.message;
    if (message == null) {
      return new Control<>(Objects.requireNonNull(entry.control, "control"));
    }
    Map<String, @Nullable Object> mergedWire = entry.mergedWire;
    if (mergedWire == null) {
      return new Delivery<>(message, entry.wire);
    }
    return new Delivery<>(Protocol.rebuild(message, mergedWire, log), mergedWire);
  }
}
