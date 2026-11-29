package in.tradesmartonline.sdk.impl.stream;

import in.tradesmartonline.sdk.impl.call.Scheduler;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.models.StreamMessage;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;

/**
 * The stream's dispatcher (sdk-behaviour.md §9.7, §9.8): one daemon thread, {@code
 * tradesmart-callbacks}, that takes the entries of a {@link Backlog} one at a time, in arrival
 * order, and hands each to a {@link Handler}, which runs the user's callbacks. The reader only
 * appends to the backlog, so a slow or blocked callback never delays reading, heartbeats or
 * reconnects.
 *
 * @param <C> the backlog's control entries' type
 */
public final class Dispatcher<C> {

  /** The thread's name, as docs/streaming.md gives it. */
  public static final String THREAD_NAME = "tradesmart-callbacks";

  /**
   * What runs on the dispatcher thread.
   *
   * @param <C> the backlog's control entries' type
   */
  public interface Handler<C> {

    /**
     * One message, in arrival order.
     *
     * @param message the message
     * @param wire its wire object (merged when the backlog merged into it), or {@code null}
     */
    void message(StreamMessage message, @Nullable Map<String, @Nullable Object> wire);

    /**
     * One control entry, in arrival order.
     *
     * @param control the control value
     */
    void control(C control);

    /** The backlog ended and every entry was handled (not called after {@link #halt()}). */
    void finished();
  }

  private final Backlog<C> backlog;
  private final Handler<C> handler;
  private final SdkLog log;
  private final Thread thread;
  private final AtomicBoolean started = new AtomicBoolean();
  private volatile boolean halted;

  // Touched only on the dispatcher thread.
  private boolean warnedInterrupt;

  /**
   * A dispatcher; its thread starts with {@link #start()}.
   *
   * @param backlog the entries to dispatch
   * @param handler what to do with each
   * @param log where a handler failure is logged ({@code tradesmart.stream})
   */
  public Dispatcher(Backlog<C> backlog, Handler<C> handler, SdkLog log) {
    this.backlog = backlog;
    this.handler = handler;
    this.log = log;
    this.thread = new Thread(this::run, THREAD_NAME);
    thread.setDaemon(true);
  }

  /** Starts the thread; later calls do nothing. */
  public void start() {
    if (started.compareAndSet(false, true)) {
      thread.start();
    }
  }

  /** {@return whether the calling thread is this dispatcher's thread} */
  public boolean isCurrentThread() {
    return Thread.currentThread() == thread;
  }

  /** {@return whether the thread has started and not yet ended} */
  public boolean isAlive() {
    return thread.isAlive();
  }

  /** {@return whether the thread was started} */
  public boolean wasStarted() {
    return started.get();
  }

  /**
   * Waits for the thread to end.
   *
   * @param timeout the longest wait
   * @param time the scheduler whose time the wait is measured on (the engine's)
   * @return whether it has ended (or was never started)
   * @throws InterruptedException when the waiting thread is interrupted
   */
  public boolean join(Duration timeout, Scheduler time) throws InterruptedException {
    if (!wasStarted()) {
      return true;
    }
    return time.join(thread, timeout.toNanos());
  }

  /**
   * Waits for the thread to end, with no limit.
   *
   * @throws InterruptedException when the waiting thread is interrupted
   */
  public void join() throws InterruptedException {
    if (wasStarted()) {
      thread.join();
    }
  }

  /**
   * Stops taking entries: the thread ends after the entry it is handling (if any), without calling
   * {@link Handler#finished()}. Used when the callbacks are given up on.
   */
  public void halt() {
    halted = true;
    backlog.end(); // wakes a waiting take()
  }

  /**
   * {@link #halt()}, then interrupts the thread, so a callback stuck waiting (an {@code
   * onMessageAsync} stage that never completes) is woken and the thread ends: the counterpart of
   * Python cancelling the dispatcher task. Used only when {@code close()} gives up on a callback.
   */
  public void abandon() {
    halt();
    thread.interrupt();
  }

  /** {@return whether {@link #halt()} was called} */
  public boolean isHalted() {
    return halted;
  }

  private void run() {
    try {
      while (!halted) {
        Backlog.Item<C> item;
        try {
          item = backlog.take();
        } catch (InterruptedException e) {
          if (halted) {
            Thread.currentThread().interrupt(); // abandon(): halted is set before it interrupts
            break;
          }
          strayInterrupt(); // defensive: the flag is cleared after every callback
          continue;
        }
        if (halted || item instanceof Backlog.End<C>) {
          break;
        }
        try {
          if (item instanceof Backlog.Delivery<C> delivery) {
            handler.message(delivery.message(), delivery.wire());
          } else if (item instanceof Backlog.Control<C> control) {
            handler.control(control.value());
          }
        } catch (Throwable e) { // defensive, an Error included: the loop must never die of one
          log.error("stream dispatcher failed: {}", e.getClass().getSimpleName());
        }
        // A callback may leave its thread interrupted (a restored flag after a caught wait); that
        // must not end delivery. abandon() sets halted before it interrupts, so a real abandon is
        // never swallowed: when halted, the flag is kept and the loop ends.
        if (!halted && Thread.interrupted()) {
          strayInterrupt();
        }
      }
    } finally {
      if (!halted) {
        handler.finished(); // every exit but a halt or an abandon ends delivery
      }
    }
  }

  /** One WARNING per dispatcher for an interrupt that was not an {@link #abandon()}. */
  private void strayInterrupt() {
    if (!warnedInterrupt) {
      warnedInterrupt = true;
      log.warn("a stream callback left its thread interrupted; the interrupt flag was cleared");
    }
  }
}
