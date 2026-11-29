package in.tradesmartonline.sdk.impl.stream;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.models.StreamMessage;
import in.tradesmartonline.sdk.support.Poll;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * A {@code messages()} subscriber that throws an {@code Error} (not only a {@code
 * RuntimeException}) is cancelled like one that throws an exception (Reactive Streams §2.13): the
 * buffering stops, the subscription is released so a new subscriber is accepted, and one ERROR line
 * names only the type. In this package to build a {@link MessagePublisher} directly.
 */
class MessagePublisherFailureTest {

  private static final Duration WAIT = Duration.ofSeconds(10);

  private final CapturedLog log = CapturedLog.create("tradesmart.stream");
  private final AtomicInteger uncaught = new AtomicInteger();
  private final ExecutorService executor =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "tradesmart-test-publisher");
            t.setDaemon(true);
            t.setUncaughtExceptionHandler((thread, e) -> uncaught.incrementAndGet());
            return t;
          });

  @AfterEach
  void stop() throws InterruptedException {
    executor.shutdownNow();
    assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
  }

  private static StreamMessage message(String lp) {
    return Protocol.parse(
            "{\"t\":\"tf\",\"e\":\"NSE\",\"tk\":\"22\",\"lp\":\"" + lp + "\"}",
            CapturedLog.create("tradesmart.stream").log())
        .message();
  }

  private static void await(BooleanSupplier condition, String what) throws InterruptedException {
    Poll.until(condition, WAIT, () -> "timed out waiting for " + what);
  }

  /** Requests everything; {@code onNext} throws {@code failure}. */
  private static final class Throwing implements Flow.Subscriber<StreamMessage> {
    private final Error failure;
    final AtomicInteger next = new AtomicInteger();

    Throwing(Error failure) {
      this.failure = failure;
    }

    @Override
    public void onSubscribe(Flow.Subscription s) {
      s.request(Long.MAX_VALUE);
    }

    @Override
    public void onNext(StreamMessage item) {
      next.incrementAndGet();
      throw failure;
    }

    @Override
    public void onError(Throwable throwable) {}

    @Override
    public void onComplete() {}
  }

  /** Records what it gets. */
  private static final class Recorder implements Flow.Subscriber<StreamMessage> {
    final List<String> signals = new CopyOnWriteArrayList<>();

    @Override
    public void onSubscribe(Flow.Subscription s) {
      signals.add("subscribe");
      s.request(Long.MAX_VALUE);
    }

    @Override
    public void onNext(StreamMessage item) {
      signals.add("next " + item.raw().get("lp"));
    }

    @Override
    public void onError(Throwable throwable) {
      signals.add("error " + throwable.getClass().getSimpleName());
    }

    @Override
    public void onComplete() {
      signals.add("complete");
    }
  }

  @Test
  void anErrorFromOnNextReleasesTheSubscriptionAndANewSubscriberIsAccepted() throws Exception {
    MessagePublisher publisher = new MessagePublisher(10, executor, log.log());
    Throwing throwing = new Throwing(new AssertionError("user error with SECRETVALUE"));
    publisher.subscribe(throwing);
    publisher.offer(message("1"), null);
    await(() -> !log.messages("ERROR").isEmpty(), "the ERROR line");
    assertThat(log.messages("ERROR"))
        .containsExactly("messages() subscriber raised: AssertionError");
    assertThat(log.anyContains("SECRETVALUE")).isFalse();
    await(() -> !publisher.active(), "the subscription released");

    // Buffering has stopped: nothing more reaches the cancelled subscriber.
    publisher.offer(message("2"), null);
    assertThat(publisher.active()).isFalse();

    Recorder next = new Recorder();
    publisher.subscribe(next);
    publisher.offer(message("3"), null);
    await(() -> next.signals.contains("next 3"), "the new subscriber's message");
    publisher.end(null);
    await(() -> next.signals.contains("complete"), "onComplete after close");
    assertThat(next.signals).containsExactly("subscribe", "next 3", "complete");
    assertThat(throwing.next.get()).isEqualTo(1);
    assertThat(uncaught.get()).as("no worker died with an uncaught Error").isZero();
  }

  /**
   * A subscriber that subscribes while the previous one is being released keeps its messages: the
   * release's drop of the waiting messages never reaches a message offered to the new subscriber.
   * The hook runs inside the release, exactly between "no subscriber" and "drop what waits" (the
   * window the full JDK 17 run once hit under load).
   */
  @Test
  void aSubscriberThatArrivesDuringTheReleaseKeepsItsMessages() throws Exception {
    AtomicReference<@Nullable MessagePublisher> self = new AtomicReference<>();
    Recorder next = new Recorder();
    AtomicBoolean hooked = new AtomicBoolean();
    CountDownLatch offered = new CountDownLatch(1);
    MessagePublisher publisher =
        new MessagePublisher(
            10,
            executor,
            log.log(),
            () -> {
              if (!hooked.compareAndSet(false, true)) {
                return;
              }
              Thread arrival =
                  new Thread(
                      () -> {
                        MessagePublisher p = Objects.requireNonNull(self.get());
                        p.subscribe(next);
                        p.offer(message("3"), null);
                        offered.countDown();
                      },
                      "test-arrival");
              arrival.setDaemon(true);
              arrival.start();
              try {
                // Long enough for an unguarded subscribe and offer to land inside the window.
                offered.await(500, TimeUnit.MILLISECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
    self.set(publisher);
    publisher.subscribe(new Throwing(new AssertionError("boom")));
    publisher.offer(message("1"), null);
    assertThat(offered.await(10, TimeUnit.SECONDS)).as("the new subscriber offered").isTrue();
    await(() -> next.signals.contains("next 3"), "the new subscriber's message");
    publisher.end(null);
    await(() -> next.signals.contains("complete"), "onComplete after close");
    assertThat(next.signals).containsExactly("subscribe", "next 3", "complete");
  }

  @Test
  void anErrorFromOnSubscribeReleasesTheSubscriptionToo() throws Exception {
    MessagePublisher publisher = new MessagePublisher(10, executor, log.log());
    publisher.subscribe(
        new Flow.Subscriber<StreamMessage>() {
          @Override
          public void onSubscribe(Flow.Subscription s) {
            throw new StackOverflowError();
          }

          @Override
          public void onNext(StreamMessage item) {}

          @Override
          public void onError(Throwable throwable) {}

          @Override
          public void onComplete() {}
        });
    await(() -> !publisher.active(), "the subscription released");
    assertThat(log.messages("ERROR"))
        .containsExactly("messages() subscriber raised: StackOverflowError");
    Recorder next = new Recorder();
    publisher.subscribe(next);
    publisher.end(null);
    await(() -> next.signals.contains("complete"), "onComplete");
    assertThat(next.signals).containsExactly("subscribe", "complete");
    assertThat(uncaught.get()).isZero();
  }
}
