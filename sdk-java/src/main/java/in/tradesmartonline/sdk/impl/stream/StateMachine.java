package in.tradesmartonline.sdk.impl.stream;

import in.tradesmartonline.sdk.stream.StreamState;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * The stream's connection state (sdk-behaviour.md §9.6): {@code DISCONNECTED → CONNECTING →
 * AUTHENTICATING → CONNECTED}; on a loss {@code CONNECTED → RECONNECTING → CONNECTED}; {@code
 * close()}, a terminal error or a failed initial connect go to {@code CLOSED} from any state, and
 * {@code CLOSED} is terminal.
 *
 * <p>Each transition is reported once, in order, to the listener, which runs while the machine's
 * lock is held (it must return at once). A repeat of the current state and anything after {@code
 * CLOSED} are ignored; any other transition is a bug and is refused with {@link
 * IllegalStateException}. Thread-safe; {@link #state()} never blocks.
 */
public final class StateMachine {

  private final ReentrantLock lock = new ReentrantLock();
  private final Consumer<StreamState> listener;
  private volatile StreamState state = StreamState.DISCONNECTED;

  /**
   * A machine in {@code DISCONNECTED}.
   *
   * @param listener told of each transition, once
   */
  public StateMachine(Consumer<StreamState> listener) {
    this.listener = listener;
  }

  /** The current state. */
  public StreamState state() {
    return state;
  }

  /**
   * Moves to {@code next} and reports it.
   *
   * @return {@code true} when that was a transition; {@code false} when {@code next} is the current
   *     state or the machine is {@code CLOSED} (nothing is reported)
   * @throws IllegalStateException when §9.6 does not allow the transition (the state is unchanged)
   */
  public boolean transition(StreamState next) {
    lock.lock();
    try {
      StreamState current = state;
      if (current == next || current == StreamState.CLOSED) {
        return false;
      }
      if (!allowed(current, next)) {
        throw new IllegalStateException("stream state " + current + " cannot change to " + next);
      }
      state = next;
      listener.accept(next);
      return true;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Whether §9.6 allows {@code from → to} ({@code false} for a repeat and anything from CLOSED).
   */
  public static boolean allowed(StreamState from, StreamState to) {
    if (from == StreamState.CLOSED || from == to) {
      return false;
    }
    return switch (to) {
      case CLOSED -> true;
      case CONNECTING -> from == StreamState.DISCONNECTED;
      case AUTHENTICATING -> from == StreamState.CONNECTING;
      case CONNECTED -> from == StreamState.AUTHENTICATING || from == StreamState.RECONNECTING;
      case RECONNECTING -> from == StreamState.CONNECTED;
      case DISCONNECTED -> false;
    };
  }
}
