package in.tradesmartonline.sdk.impl.stream;

import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.models.StreamMessage;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

/**
 * The async stream's {@code messages()} (Python's {@code async for}, sdk-behaviour.md §9.7): a
 * {@link Flow.Publisher} of the delivered messages that allows one subscriber at a time, honours
 * its {@code request(n)} demand and keeps the undelivered messages in its own {@link Backlog}, so
 * the backlog limit and merge rule apply to them. The stream's dispatcher {@link #offer offers}
 * each message after {@code onMessage}; once the stream has ended and every message was delivered,
 * the subscriber gets {@code onComplete}, or {@code onError} with the stream's terminal error.
 *
 * <p>Signals are serialised and run on the given executor (the SDK's own daemon threads), never on
 * the reader. A second subscriber while one is active gets {@code onSubscribe} and then {@code
 * onError(IllegalStateException)}. A subscriber that cancels stops the buffering (what waits is
 * dropped) until the next one subscribes.
 */
public final class MessagePublisher implements Flow.Publisher<StreamMessage> {

  private final Backlog<Void> backlog;
  private final Executor executor;
  private final SdkLog log;
  private final Runnable releaseHook;
  private final AtomicReference<@Nullable Subscription> current = new AtomicReference<>();

  /**
   * Orders attaching, offering and releasing (lock order: this, then the backlog's own lock). Held
   * only for a compare-and-set, an append, or a release's drop of what waits.
   */
  private final Object gate = new Object();

  private volatile boolean ended;
  private volatile @Nullable Throwable terminal;

  /**
   * A publisher with no subscriber yet.
   *
   * @param limit {@code stream_backlog_limit}
   * @param executor where the subscriber's signals run
   * @param log the {@code tradesmart.stream} logger
   */
  public MessagePublisher(int limit, Executor executor, SdkLog log) {
    this(limit, executor, log, () -> {});
  }

  /**
   * A publisher with a test hook that runs inside a subscription's release, before the waiting
   * messages are dropped.
   */
  MessagePublisher(int limit, Executor executor, SdkLog log, Runnable releaseHook) {
    this.backlog = new Backlog<>(limit, log);
    this.executor = executor;
    this.log = log;
    this.releaseHook = releaseHook;
  }

  /** {@return whether a subscriber is attached, so messages are buffered for it} */
  public boolean active() {
    return current.get() != null;
  }

  /**
   * One delivered message (from the dispatcher, in order); kept only while a subscriber is
   * attached.
   *
   * @param message the message
   * @param wire its wire object, or {@code null}
   */
  public void offer(StreamMessage message, @Nullable Map<String, @Nullable Object> wire) {
    Subscription subscription;
    synchronized (gate) {
      subscription = current.get();
      if (subscription == null || ended) {
        return;
      }
      backlog.put(message, wire);
    }
    subscription.signal();
  }

  /**
   * The stream has ended: after the waiting messages the subscriber (now or later) gets {@code
   * onComplete}, or {@code onError(terminal)}. Later calls do nothing.
   *
   * @param error the stream's terminal error, or {@code null}
   */
  public void end(@Nullable Throwable error) {
    if (ended) {
      return;
    }
    terminal = error;
    ended = true;
    backlog.end();
    Subscription subscription = current.get();
    if (subscription != null) {
      subscription.signal();
    }
  }

  @Override
  public void subscribe(Flow.Subscriber<? super StreamMessage> subscriber) {
    Objects.requireNonNull(subscriber, "subscriber");
    Subscription subscription = new Subscription(subscriber);
    boolean accepted;
    synchronized (gate) {
      accepted = current.compareAndSet(null, subscription);
    }
    if (!accepted) {
      Subscription refused = new Subscription(subscriber);
      refused.fail(
          new IllegalStateException(
              "messages() allows one subscriber at a time; cancel the current one first"));
      return;
    }
    subscription.start();
  }

  /** One subscriber's subscription; every signal to the subscriber runs in {@link #drain()}. */
  private final class Subscription implements Flow.Subscription {
    private final Flow.Subscriber<? super StreamMessage> subscriber;
    private final AtomicLong demand = new AtomicLong();
    private final AtomicInteger wip = new AtomicInteger();
    private volatile boolean subscribed;
    private volatile boolean cancelled;
    private volatile boolean done;
    private volatile @Nullable Throwable error;

    Subscription(Flow.Subscriber<? super StreamMessage> subscriber) {
      this.subscriber = subscriber;
    }

    /** The accepted subscriber: {@code onSubscribe}, then whatever is already due. */
    void start() {
      signal();
    }

    /** A refused subscriber: {@code onSubscribe}, then {@code onError}; never registered. */
    void fail(Throwable failure) {
      error = failure;
      signal();
    }

    @Override
    public void request(long n) {
      if (n <= 0) {
        error = new IllegalArgumentException("request(n) needs n > 0 (Reactive Streams §3.9)");
      } else {
        demand.getAndAccumulate(n, (a, b) -> a + b < 0 ? Long.MAX_VALUE : a + b);
      }
      signal();
    }

    @Override
    public void cancel() {
      if (!cancelled) {
        cancelled = true;
        release();
      }
    }

    /**
     * Stop buffering for this subscriber; what waits is dropped. Dropping and detaching are one
     * step under {@code gate}, which {@code subscribe} and {@code offer} also take: a subscriber
     * that arrives during the release attaches only after it, so the drop never takes a message
     * offered to that subscriber.
     */
    private void release() {
      synchronized (gate) {
        if (current.get() == this) {
          releaseHook.run();
          backlog.drain();
          current.set(null);
        }
      }
    }

    void signal() {
      if (wip.getAndIncrement() == 0) {
        try {
          executor.execute(this::drain);
        } catch (RejectedExecutionException e) {
          drain(); // defensive: the executor never shuts down
        }
      }
    }

    /** Delivers what is due, one signal at a time (serialised by {@code wip}). */
    private void drain() {
      int missed = 1;
      do {
        if (!subscribed) {
          subscribed = true;
          if (!call(() -> subscriber.onSubscribe(this))) {
            return;
          }
        }
        deliver();
        missed = wip.addAndGet(-missed);
      } while (missed != 0);
    }

    private void deliver() {
      while (!cancelled && !done) {
        Throwable failure = error;
        if (failure != null) {
          finish();
          call(() -> subscriber.onError(failure));
          return;
        }
        if (demand.get() == 0) {
          if (ended && backlog.size() == 0) {
            complete();
          }
          return;
        }
        Backlog.Item<Void> item = backlog.poll();
        if (item == null) {
          if (ended) {
            complete();
          }
          return;
        }
        if (item instanceof Backlog.Delivery<Void> delivery) {
          if (demand.get() != Long.MAX_VALUE) {
            demand.decrementAndGet();
          }
          if (!call(() -> subscriber.onNext(delivery.message()))) {
            return;
          }
        }
      }
    }

    private void complete() {
      finish();
      Throwable failure = terminal;
      if (failure != null) {
        call(() -> subscriber.onError(failure));
      } else {
        call(subscriber::onComplete);
      }
    }

    private void finish() {
      done = true;
      cancelled = true;
      release();
    }

    /**
     * Runs one signal; a subscriber that throws is cancelled (Reactive Streams §2.13). Any {@code
     * Throwable} counts, an {@code Error} included: escaping, it would end the drain with {@code
     * wip} never back to 0, keep the subscription (buffering without limit, every later subscriber
     * refused) and kill the SDK thread. Only the type is logged.
     */
    private boolean call(Runnable signal) {
      try {
        signal.run();
        return true;
      } catch (Throwable e) {
        log.error("messages() subscriber raised: {}", e.getClass().getSimpleName());
        cancel();
        return false;
      }
    }
  }
}
