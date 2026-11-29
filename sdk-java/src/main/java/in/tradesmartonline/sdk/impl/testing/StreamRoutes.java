package in.tradesmartonline.sdk.impl.testing;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;

/**
 * The offline broker's stream protocol (sdk-behaviour.md §9.2, §16 "Stream acks"): what the server
 * answers to each client message, and which state events a connection receives. {@code a} → {@code
 * ak}, {@code t} / {@code d} → one {@code tk} / {@code dk} per key with the current quote, {@code
 * u} → {@code uk} (same {@code k}), {@code ud} → {@code udk}, {@code o} → nothing (an order
 * subscription has no acknowledgement), {@code uo} → {@code uok}, {@code p} → {@code pk}, {@code
 * up} → {@code upk}, {@code h} → {@code hk} unless silenced. Anything else is ignored. The stream
 * drills (a refused login, silence) live here. Not API.
 */
final class StreamRoutes {

  /** What one connection subscribed to. Guarded by the connection's lock. */
  static final class Session {
    private final Set<String> touchline = new HashSet<>();
    private final Set<String> depth = new HashSet<>();
    private boolean orders;
    private boolean positions;

    /**
     * Whether a state event ({@code om}, {@code pm}, {@code tf}, {@code df}) is for this
     * connection.
     *
     * @param event the event
     * @return true when the connection subscribed to it
     */
    boolean wants(Map<String, @Nullable Object> event) {
      String kind = Replies.text(event.get("t"));
      String key = Replies.text(event.get("e")) + "|" + Replies.text(event.get("tk"));
      return switch (kind) {
        case "om" -> orders;
        case "pm" -> positions;
        case "tf" -> touchline.contains(key);
        case "df" -> depth.contains(key);
        default -> false;
      };
    }
  }

  private final BrokerState state;
  private final AtomicBoolean refuseLogin = new AtomicBoolean();
  private volatile boolean silenced;

  StreamRoutes(BrokerState state) {
    this.state = state;
  }

  /** Answers the next connect frame with {@code s="Not_Ok"} (once). */
  void refuseNextLogin() {
    refuseLogin.set(true);
  }

  /**
   * Stops ({@code true}) or resumes ({@code false}) answering heartbeats.
   *
   * @param value whether heartbeats go unanswered
   */
  void silence(boolean value) {
    silenced = value;
  }

  /**
   * Applies a client message to {@code session} and returns the replies, in order.
   *
   * @param session the connection's subscriptions
   * @param message the client message
   * @return the replies (none for an order subscription, a silenced heartbeat or an unknown type)
   */
  List<Map<String, @Nullable Object>> answer(Session session, Map<String, ?> message) {
    String kind = Replies.text(message.get("t"));
    String k = Replies.text(message.get("k"));
    return switch (kind) {
      case "a" ->
          List.of(
              Replies.connectAck(Replies.text(message.get("uid")), !refuseLogin.getAndSet(false)));
      case "h" -> silenced ? List.of() : List.of(Replies.heartbeatAck(BrokerState.now()));
      case "t" -> subscribe(session.touchline, "tk", k);
      case "d" -> subscribe(session.depth, "dk", k);
      case "u" -> {
        session.touchline.removeAll(keys(k));
        yield List.of(ack("uk", "k", k));
      }
      case "ud" -> {
        session.depth.removeAll(keys(k));
        yield List.of(ack("udk", null, ""));
      }
      case "o" -> {
        session.orders = true; // documented: no acknowledgement
        yield List.of();
      }
      case "uo" -> {
        session.orders = false;
        yield List.of(ack("uok", null, ""));
      }
      case "p" -> {
        session.positions = true;
        yield List.of(ack("pk", "uid", Replies.text(message.get("uid"))));
      }
      case "up" -> {
        session.positions = false;
        yield List.of(ack("upk", null, ""));
      }
      default -> List.of();
    };
  }

  private List<Map<String, @Nullable Object>> subscribe(
      Set<String> subscribed, String ackKind, String k) {
    List<String> keys = keys(k);
    subscribed.addAll(keys);
    List<Map<String, @Nullable Object>> replies = new ArrayList<>(keys.size());
    for (String key : keys) {
      int bar = key.indexOf('|');
      String exchange = bar < 0 ? key : key.substring(0, bar);
      String token = bar < 0 ? "" : key.substring(bar + 1);
      replies.add(state.subscriptionAck(ackKind, exchange, token));
    }
    return replies;
  }

  private static Map<String, @Nullable Object> ack(
      String kind, @Nullable String key, String value) {
    Map<String, @Nullable Object> message = Replies.wire();
    message.put("t", kind);
    if (key != null) {
      message.put(key, value);
    }
    return message;
  }

  /** The non-empty {@code exch|token} keys of a {@code k} value ({@code #}-separated). */
  private static List<String> keys(String k) {
    List<String> out = new ArrayList<>();
    for (String key : k.split("#", -1)) {
      if (!key.isEmpty()) {
        out.add(key);
      }
    }
    return out;
  }
}
