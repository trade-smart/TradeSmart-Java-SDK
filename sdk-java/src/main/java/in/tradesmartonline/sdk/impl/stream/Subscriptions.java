package in.tradesmartonline.sdk.impl.stream;

import in.tradesmartonline.sdk.errors.SubscriptionLimitException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * What the stream is subscribed to, so that every (re)connect can restore it (sdk-behaviour.md
 * §9.4): the touchline keys, the depth keys and the order and position flags. Not thread-safe: the
 * engine guards it with its send lock, so a registry change and its request are one step.
 *
 * <p>Touchline keys have holders: the client itself (one holder however often it subscribes) and
 * each live option chain (any object, compared by identity). The replay and the 1000 limit use the
 * union of every holder's keys, each key counted once (§9.4, §9.9).
 */
public final class Subscriptions {

  /** Subscriptions per connection: distinct touchline keys plus distinct depth keys. */
  public static final int MAX_SUBSCRIPTIONS = 1000;

  /** The touchline keys the client holds. */
  private final Set<String> client = new HashSet<>();

  /** The chains holding each touchline key; a key no chain holds has no entry. */
  private final Map<String, Set<Object>> chains = new HashMap<>();

  private final Set<String> depth = new HashSet<>();
  private boolean orders;
  private boolean positions;

  /** An empty registry. */
  public Subscriptions() {}

  /**
   * Refuses adding these keys when the distinct touchline keys (of every holder) plus the distinct
   * depth keys would exceed {@value #MAX_SUBSCRIPTIONS} (a key in both counts twice). Nothing is
   * changed.
   *
   * @throws SubscriptionLimitException when the limit would be exceeded
   */
  public void ensureCapacity(Collection<String> touchlineAdd, Collection<String> depthAdd) {
    int touchline = client.size();
    for (String key : chains.keySet()) {
      if (!client.contains(key)) {
        touchline++;
      }
    }
    int total =
        touchline
            + added(touchlineAdd, this::isHeld)
            + depth.size()
            + added(depthAdd, depth::contains);
    if (total > MAX_SUBSCRIPTIONS) {
      throw new SubscriptionLimitException(
          "Subscription limit exceeded: " + total + " > " + MAX_SUBSCRIPTIONS + " per connection");
    }
  }

  /** The client subscribes these keys (it always sends {@code t} for every one of them). */
  public void addClientTouchline(Collection<String> keys) {
    client.addAll(keys);
  }

  /**
   * The client unsubscribes these keys: it stops holding all of them.
   *
   * @return the keys to send {@code u} for: those no chain holds, in the order given, each once
   */
  public List<String> removeClientTouchline(Collection<String> keys) {
    List<String> out = new ArrayList<>();
    for (String key : new LinkedHashSet<>(keys)) {
      client.remove(key);
      if (!chains.containsKey(key)) {
        out.add(key);
      }
    }
    return out;
  }

  /**
   * {@code holder} (a chain) holds these keys too.
   *
   * @return the keys that had no holder before (send {@code t}), in the order given, each once
   */
  public List<String> acquire(Object holder, Collection<String> keys) {
    List<String> out = new ArrayList<>();
    for (String key : new LinkedHashSet<>(keys)) {
      if (!isHeld(key)) {
        out.add(key);
      }
      chains.computeIfAbsent(key, k -> identitySet()).add(holder);
    }
    return out;
  }

  /**
   * {@code holder} lets go of these keys; keys it does not hold are ignored.
   *
   * @return the keys that now have no holder (send {@code u}), in the order given, each once
   */
  public List<String> release(Object holder, Collection<String> keys) {
    List<String> out = new ArrayList<>();
    for (String key : new LinkedHashSet<>(keys)) {
      Set<Object> holders = chains.get(key);
      if (holders == null || !holders.remove(holder) || !holders.isEmpty()) {
        continue;
      }
      chains.remove(key);
      if (!client.contains(key)) {
        out.add(key);
      }
    }
    return out;
  }

  /** The touchline keys {@code holder} holds (a new, modifiable set). */
  public Set<String> heldBy(Object holder) {
    Set<String> out = new HashSet<>();
    for (Map.Entry<String, Set<Object>> entry : chains.entrySet()) {
      if (entry.getValue().contains(holder)) {
        out.add(entry.getKey());
      }
    }
    return out;
  }

  /** Forgets {@code holder} (the stream is closing): nothing is returned or to be sent. */
  public void drop(Object holder) {
    Iterator<Set<Object>> holders = chains.values().iterator();
    while (holders.hasNext()) {
      Set<Object> set = holders.next();
      if (set.remove(holder) && set.isEmpty()) {
        holders.remove();
      }
    }
  }

  /** Whether {@code holder} (a chain) holds {@code key}. */
  public boolean holds(Object holder, String key) {
    Set<Object> holders = chains.get(key);
    return holders != null && holders.contains(holder);
  }

  /** Whether the client holds {@code key} (subscribed and not unsubscribed since). */
  public boolean clientHolds(String key) {
    return client.contains(key);
  }

  /** Whether at least one chain holds {@code key}. */
  public boolean chainHolds(String key) {
    return chains.containsKey(key);
  }

  /** Whether some holder (the client or a chain) holds {@code key}. */
  public boolean isHeld(String key) {
    return client.contains(key) || chains.containsKey(key);
  }

  /**
   * Whether a tick of {@code key} reaches the client's handlers: withheld only when a chain holds
   * the key and the client does not, so keys no one holds (late ticks after a {@code u}) are
   * delivered and a stream without chains is unchanged.
   */
  public boolean delivers(String key) {
    return client.contains(key) || !chains.containsKey(key);
  }

  /** Adds depth keys. */
  public void addDepth(Collection<String> keys) {
    depth.addAll(keys);
  }

  /** Removes depth keys. */
  public void removeDepth(Collection<String> keys) {
    depth.removeAll(keys);
  }

  /** Sets the order-updates flag. */
  public void orders(boolean subscribed) {
    this.orders = subscribed;
  }

  /** Sets the position-updates flag. */
  public void positions(boolean subscribed) {
    this.positions = subscribed;
  }

  /**
   * The requests that restore every subscription, in the replay order of §9.4: touchline (every
   * holder's keys, each once, sorted by code point, as Python sorts text), depth (sorted), orders,
   * positions.
   *
   * @param uid the client id (the {@code actid} and {@code uid} of the order and position requests)
   * @return the requests as JSON text
   */
  public List<String> replay(String uid) {
    List<String> frames = new ArrayList<>(4);
    Set<String> touchline = new HashSet<>(client);
    touchline.addAll(chains.keySet());
    if (!touchline.isEmpty()) {
      frames.add(Protocol.touchline(sorted(touchline)));
    }
    if (!depth.isEmpty()) {
      frames.add(Protocol.depth(sorted(depth)));
    }
    if (orders) {
      frames.add(Protocol.orders(uid));
    }
    if (positions) {
      frames.add(Protocol.positions(uid));
    }
    return frames;
  }

  /** How many distinct keys of {@code add} are not {@code present} yet. */
  private static int added(Collection<String> add, Predicate<String> present) {
    int count = 0;
    Set<String> seen = new HashSet<>();
    for (String key : add) {
      if (!present.test(key) && seen.add(key)) {
        count++;
      }
    }
    return count;
  }

  private static Set<Object> identitySet() {
    return Collections.newSetFromMap(new IdentityHashMap<>());
  }

  private static List<String> sorted(Set<String> keys) {
    List<String> out = new ArrayList<>(keys);
    out.sort(Subscriptions::compareCodePoints);
    return out;
  }

  /** Python's text order: by code point (Java's {@code compareTo} orders UTF-16 code units). */
  private static int compareCodePoints(String a, String b) {
    int i = 0;
    int j = 0;
    while (i < a.length() && j < b.length()) {
      int ca = a.codePointAt(i);
      int cb = b.codePointAt(j);
      if (ca != cb) {
        return Integer.compare(ca, cb);
      }
      i += Character.charCount(ca);
      j += Character.charCount(cb);
    }
    return Integer.compare(a.length() - i, b.length() - j);
  }
}
