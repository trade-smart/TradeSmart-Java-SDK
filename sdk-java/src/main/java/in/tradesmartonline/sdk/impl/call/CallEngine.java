package in.tradesmartonline.sdk.impl.call;

import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.RateLimitException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.auth.Environments;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.impl.transport.FailureKinds;
import in.tradesmartonline.sdk.impl.transport.JdkTransport;
import in.tradesmartonline.sdk.impl.transport.PreparedRequest;
import in.tradesmartonline.sdk.impl.transport.RawResponse;
import in.tradesmartonline.sdk.impl.transport.Transport;
import in.tradesmartonline.sdk.impl.transport.TransportFailure;
import in.tradesmartonline.sdk.impl.wire.JData;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;

/**
 * The one call path every client method uses (sdk-behaviour.md §2.5, §3.4, §4.2, §5.1-5.6, §6.3).
 * Not API. One per client.
 *
 * <p>Per attempt: the closed check, the token check, the rate limit, an interruption check, the
 * build (body bytes and headers, before anything counts as sent), the send, the classification and
 * the decoding. A read is retried by §5.1 (never after an error from the caller's own HTTP client);
 * a state-changing call is sent at most once. An order endpoint gets one outcome line (§5.6): the
 * closed and token checks are inside the logged block ({@code not_sent}); a validation error from
 * building the {@link CallSpec} is before it (no line).
 *
 * <p>{@link #call} and {@link #callAsync} share every step except waiting:
 *
 * <ul>
 *   <li><b>Blocking</b>: an interrupt before the request is handed to the HTTP client (the
 *       rate-limit wait, the pool wait, or a flag already set) sends nothing, logs no line, keeps
 *       the interrupt flag and throws {@link CancellationException}. After the hand-over the
 *       transport keeps the flag and throws it; an order logs {@code unknown} with the outcome
 *       WARNING (any other non-SDK throwable after the hand-over too); it is never resent.
 *   <li><b>Async</b>: the waits (the rate limit, the retry back-off) are timers, on which no thread
 *       waits (the rate limit is tried again on the timer's thread; every other step runs on the
 *       client's {@code tradesmart-async-N} threads), the exchange runs in the transport, and the
 *       returned future is completed on a {@code tradesmart-async-N} thread. Cancelling the future
 *       (or completing it from outside, such as {@code orTimeout}) before the hand-over sends
 *       nothing and logs nothing; after it, the exchange is cancelled, an order logs {@code
 *       unknown} with the outcome WARNING (timed from the send), and nothing is resent. With {@code
 *       cancel()} the lines are written before the cancellation becomes visible; any other outside
 *       completion is seen only once it is visible, so its lines come just after. One more
 *       exception: a cancel that races the hand-over (cancelled while {@code PENDING}, handed over
 *       anyway) is logged when {@code onSent} runs, after the cancellation is visible.
 * </ul>
 */
public final class CallEngine {

  /** The transport hands a request over through {@code onSent}; the async phases of a call. */
  private static final int PENDING = 0;

  private static final int SENT = 1;
  private static final int DONE = 2;
  private static final int ABANDONED_UNSENT = 3;

  private final ClientCore core;
  private final Transport transport;
  private final RateLimiter limiter;
  private final RetryPolicy policy;
  private final Sleeper sleeper;
  private final @Nullable Scheduler timer;
  private final OutcomeLog outcomes;
  private final SdkLog transportLog;
  private final boolean logPayloads;
  private final String baseUrl;

  /** The client's environment note, added to an authentication refusal the server sent (§4.2). */
  private final String authNote;

  /** How a response body is parsed (once per response); tests count the parses. */
  private volatile Function<String, Classifier.Body> parser = Classifier::parse;

  /** The async calls not finished yet: {@code close()} wakes the ones that wait. */
  private final Set<AsyncCall<?>> active = ConcurrentHashMap.newKeySet();

  /**
   * @param timer the async client's timer (its waits); {@code null} for a blocking client
   */
  CallEngine(
      ClientCore core,
      Transport transport,
      RateLimiter limiter,
      RetryPolicy policy,
      Sleeper sleeper,
      @Nullable Scheduler timer,
      OutcomeLog outcomes,
      SdkLog transportLog) {
    this.core = core;
    this.transport = transport;
    this.limiter = limiter;
    this.policy = policy;
    this.sleeper = sleeper;
    this.timer = timer;
    this.outcomes = outcomes;
    this.transportLog = transportLog;
    this.logPayloads = core.config().logPayloads();
    this.baseUrl = core.config().baseUrl();
    this.authNote = Environments.authNote(core.config(), false);
  }

  // ================================================================== blocking

  /**
   * Executes {@code spec} on the calling thread.
   *
   * @param spec the call
   * @param <T> the result type
   * @return the decoded result
   * @throws TradeSmartException the call's SDK error
   * @throws CancellationException when the thread is interrupted (the flag stays set)
   */
  public <T> T call(CallSpec<T> spec) {
    Progress progress = new Progress();
    if (!OutcomeLog.isLogged(spec.endpoint())) {
      return run(spec, progress);
    }
    long started = System.nanoTime();
    String endpoint = spec.endpoint();
    T result;
    try {
      result = run(spec, progress);
    } catch (TradeSmartException e) {
      outcomes.failure(endpoint, e, progress.sent, payloadId(spec), System.nanoTime() - started);
      throw e;
    } catch (RuntimeException | Error e) {
      // An interruption (CancellationException) or any other throwable: after the hand-over the
      // order may be live. Before it nothing was sent and nothing is logged.
      if (progress.sent) {
        outcomes.interrupted(endpoint, payloadId(spec), System.nanoTime() - started);
      }
      throw e;
    }
    outcomes.log(
        endpoint,
        OutcomeLog.Outcome.ACCEPTED,
        acceptedId(spec, result),
        System.nanoTime() - started);
    return result;
  }

  /** Whether the request may have reached the server, and when it was handed over. */
  private static final class Progress {
    boolean sent;
    long sentAt;

    void markSent() {
      sentAt = System.nanoTime();
      sent = true;
    }
  }

  private <T> T run(CallSpec<T> spec, Progress progress) {
    for (int attempt = 0; ; attempt++) {
      Map<String, String> headers = openAndAuthorize(spec);
      // A client-side RateLimitException is raised here, outside the retried block.
      limiter.acquire(spec.rateGroup(), spec.endpoint());
      // An interrupt can land just after the wait (or before a call without a rate group).
      if (Thread.currentThread().isInterrupted()) {
        throw new CancellationException("interrupted before sending; nothing was sent");
      }
      // close() may have begun during the wait: refuse here rather than leave it to the
      // transport's own closed check (nothing was sent), as the async path does.
      core.ensureOpen();
      PreparedRequest request = build(spec, headers);
      TradeSmartException error;
      boolean retryable = true;
      try {
        RawResponse response =
            transport.send(
                request, new Transport.SendOptions(spec.stateChanging(), progress::markSent));
        return finish(spec, response, progress.sentAt);
      } catch (TransportFailure f) {
        // A connect-phase failure after the hand-over still proves nothing was sent.
        progress.sent = f.sent();
        // Deterministic (the caller's own HTTP client raised it, or an oversized body): never
        // retried (§5.1).
        retryable = f.retryable();
        error = f.toException(spec.stateChanging(), spec.endpoint());
      } catch (TradeSmartException e) {
        error = e;
      }
      Duration delay = retryDelay(spec, attempt, error, retryable);
      if (delay == null) {
        throw error;
      }
      try {
        sleeper.sleep(delay);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new CancellationException("interrupted while waiting to retry");
      }
    }
  }

  // ================================================================== sliced orders (§5.7)

  /**
   * How long until {@code n} more {@code PlaceOrder} calls fit the per-minute window of the orders
   * rate group; read only (nothing is recorded). {@code placeSlicedOrder} checks it before its
   * first slice.
   *
   * @param n the number of slices
   * @return zero when they fit now, the wait otherwise, or {@code null} when {@code n} is more than
   *     {@code order_rate_limit_per_minute}
   */
  public @Nullable Duration orderRoomWait(int n) {
    return limiter.waitFor("orders", n, Duration.ofSeconds(60));
  }

  /**
   * The {@code tradesmart.orders} logger of the outcome lines, for the sliced-order summary line.
   *
   * @return the logger
   */
  public SdkLog ordersLog() {
    return outcomes.log();
  }

  // ================================================================== async

  /**
   * Executes {@code spec} without blocking the caller.
   *
   * @param spec the call
   * @param <T> the result type
   * @return a future completed on a {@code tradesmart-async-N} thread with the result, or
   *     exceptionally with the SDK exception itself
   */
  public <T> CompletableFuture<T> callAsync(CallSpec<T> spec) {
    return callAsync(spec, UnaryOperator.identity());
  }

  /**
   * Executes {@code spec} without blocking; a failure is passed through {@code mapError} (after the
   * outcome line) before it completes the future.
   *
   * @param spec the call
   * @param mapError maps the call's exception to the one the future fails with
   * @param <T> the result type
   * @return the future
   */
  public <T> CompletableFuture<T> callAsync(CallSpec<T> spec, UnaryOperator<Throwable> mapError) {
    AsyncCall<T> call = new AsyncCall<>(spec, mapError);
    call.begin();
    return call.future;
  }

  /**
   * Ends every async call that waits on a timer (rate limit, back-off): the client is closing, so
   * each fails as closed, on an SDK thread, with nothing sent.
   */
  void wakeWaiters() {
    for (AsyncCall<?> call : active) {
      call.wakeForClose();
    }
  }

  /**
   * Replaces how bodies are parsed; tests count the parses.
   *
   * @param value the parser
   */
  void parser(Function<String, Classifier.Body> value) {
    parser = value;
  }

  /**
   * The returned future: cancelling it abandons the call first, so the outcome line is written
   * before the cancellation becomes visible.
   */
  private static final class CallFuture<T> extends CompletableFuture<T> {
    private final AsyncCall<T> call;

    CallFuture(AsyncCall<T> call) {
      this.call = call;
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
      if (!isDone()) {
        call.abandon();
      }
      return super.cancel(mayInterruptIfRunning);
    }

    void succeed(T value) {
      super.complete(value);
    }

    void fail(Throwable error) {
      super.completeExceptionally(error);
    }
  }

  /**
   * One async call: its phase, its waits and its exchange. A wait (for the rate limiter, or the
   * retry back-off) is a timer, not a waiting thread: the call arms it and returns its thread; the
   * timer re-enters the call (the limiter is tried again on the timer's thread, which hands the
   * call back to an SDK thread to build and send). Cancelling the call cancels its timer.
   */
  private final class AsyncCall<T> {
    private final CallSpec<T> spec;
    private final UnaryOperator<Throwable> mapError;
    private final boolean logged;
    private final long started = System.nanoTime();
    private final CallFuture<T> future;
    private final AtomicInteger phase = new AtomicInteger(PENDING);
    private final AtomicBoolean abandoned = new AtomicBoolean();
    private final ReentrantLock timerLock = new ReentrantLock();
    private @Nullable Future<?> pendingTimer; // guarded by timerLock
    private volatile boolean sent;
    private volatile long sentAt;
    private volatile @Nullable CompletableFuture<RawResponse> inFlight;

    AsyncCall(CallSpec<T> spec, UnaryOperator<Throwable> mapError) {
      this.spec = spec;
      this.mapError = mapError;
      this.logged = OutcomeLog.isLogged(spec.endpoint());
      this.future = new CallFuture<>(this);
    }

    @SuppressWarnings("FutureReturnValueIgnored") // the stage only observes the completion
    void begin() {
      active.add(this);
      // Completed from outside (cancel, orTimeout, complete...): the call is abandoned.
      future.whenComplete((value, error) -> abandon());
      core.dispatch(() -> attempt(0));
    }

    // ---------------------------------------------------------------- steps (SDK async threads)

    private void attempt(int attempt) {
      if (abandoned.get()) {
        return;
      }
      Map<String, String> headers;
      RateLimiter.Turn turn;
      try {
        headers = openAndAuthorize(spec);
        turn = limiter.turn(spec.rateGroup(), spec.endpoint());
      } catch (TradeSmartException e) {
        fail(e);
        return;
      } catch (RuntimeException | Error e) {
        failOther(e);
        return;
      }
      takeSlot(headers, turn, attempt, false);
    }

    /**
     * Takes a rate-limit slot and goes on to the send, or arms the timer to try again. The first
     * try runs on an SDK thread; a later one on the timer's thread, which only checks the limiter
     * and then arms the next timer or hands the call to an SDK thread.
     */
    private void takeSlot(
        Map<String, String> headers, RateLimiter.Turn turn, int attempt, boolean onTimer) {
      if (abandoned.get()) {
        return; // cancelled while waiting: nothing is sent
      }
      long wait;
      try {
        // A client-side RateLimitException is raised here, outside the retried block.
        wait = turn.tryTake();
      } catch (TradeSmartException e) {
        onSdkThread(onTimer, () -> fail(e));
        return;
      } catch (RuntimeException | Error e) {
        onSdkThread(onTimer, () -> failOther(e));
        return;
      }
      if (wait > 0) {
        armOrFail(() -> takeSlot(headers, turn, attempt, true), wait, onTimer);
        return;
      }
      onSdkThread(onTimer, () -> buildAndSend(headers, attempt));
    }

    /** Runs {@code step} here when already on an SDK thread, else hands it to one. */
    private void onSdkThread(boolean onTimer, Runnable step) {
      if (onTimer) {
        core.dispatch(step);
      } else {
        step.run();
      }
    }

    private void buildAndSend(Map<String, String> headers, int attempt) {
      if (abandoned.get()) {
        return; // cancelled while waiting: nothing is sent
      }
      PreparedRequest request;
      try {
        request = build(spec, headers);
      } catch (TradeSmartException e) {
        fail(e);
        return;
      } catch (RuntimeException | Error e) {
        failOther(e);
        return;
      }
      if (abandoned.get()) {
        return;
      }
      // close() began while the call waited or was built: refuse here rather than leave it to the
      // transport's own closed check (nothing was sent).
      if (core.isClosed()) {
        failClosed();
        return;
      }
      send(request, attempt);
    }

    @SuppressWarnings("FutureReturnValueIgnored") // the stage only bridges to an SDK thread
    private void send(PreparedRequest request, int attempt) {
      CompletableFuture<RawResponse> exchange;
      try {
        exchange =
            transport.sendAsync(
                request, new Transport.SendOptions(spec.stateChanging(), this::onSent));
      } catch (RuntimeException | Error e) {
        // A RuntimeException thrown after onSent ran: a state-changing request may be live, so its
        // outcome is unknown (as a failure inside the caller's HTTP client), never the raw
        // exception. An Error passes through unchanged (the Transport contract, §5.2), logged
        // unknown by failOther() when it was sent. Otherwise a send-time failure like any other:
        // failOther() decides.
        exchange =
            CompletableFuture.failedFuture(
                sent && spec.stateChanging() && e instanceof RuntimeException
                    ? FailureKinds.toException(
                        FailureKinds.Kind.HOOK_EXCEPTION,
                        true,
                        spec.endpoint(),
                        FailureKinds.typeName(e))
                    : e);
      }
      inFlight = exchange;
      if (abandoned.get()) {
        exchange.cancel(true); // abandoned while handing over: stop the exchange
      }
      exchange.whenComplete(
          (response, error) -> core.dispatch(() -> afterResponse(attempt, response, error)));
    }

    private void afterResponse(
        int attempt, @Nullable RawResponse response, @Nullable Throwable error) {
      inFlight = null;
      if (abandoned.get()) {
        return; // the future is cancelled; the abandonment wrote the line
      }
      TradeSmartException failure;
      boolean retryable = true;
      if (error == null && response != null) {
        try {
          succeed(finish(spec, response, sentAt));
          return;
        } catch (TradeSmartException e) {
          failure = e;
        } catch (RuntimeException | Error e) {
          failOther(e);
          return;
        }
      } else {
        Throwable t =
            error instanceof CompletionException && error.getCause() != null
                ? error.getCause()
                : error;
        if (t instanceof TransportFailure f) {
          sent = f.sent();
          retryable = f.retryable();
          failure = f.toException(spec.stateChanging(), spec.endpoint());
        } else if (t instanceof TradeSmartException e) {
          failure = e;
        } else {
          failOther(t != null ? t : new IllegalStateException("no response and no error"));
          return;
        }
      }
      Duration delay = retryDelay(spec, attempt, failure, retryable);
      if (delay == null) {
        fail(failure);
        return;
      }
      armOrFail(() -> core.dispatch(() -> attempt(attempt + 1)), saturatedNanos(delay), false);
    }

    // ---------------------------------------------------------------- waiting (timers)

    /**
     * {@link #arm}, and any unexpected failure of it fails the call (nothing was sent) instead of
     * escaping the thread and leaving the future incomplete.
     */
    private void armOrFail(Runnable onDue, long delayNanos, boolean onTimer) {
      try {
        arm(onDue, delayNanos);
      } catch (RuntimeException | Error e) {
        onSdkThread(onTimer, () -> failOther(e));
      }
    }

    /**
     * Runs {@code onDue} on the timer's thread {@code delayNanos} from now, unless the call is
     * abandoned first. Once the client is closed the call fails as closed instead (nothing was
     * sent).
     */
    private void arm(Runnable onDue, long delayNanos) {
      Scheduler t = Objects.requireNonNull(timer, "the async client's timer");
      boolean closed;
      @Nullable RejectedExecutionException rejected = null;
      timerLock.lock();
      try {
        if (abandoned.get()) {
          return; // cancelled: no timer, nothing is sent
        }
        // close() sets the flag before it wakes the waiters: a wait armed later sees it.
        closed = core.isClosed();
        if (!closed) {
          try {
            pendingTimer = t.schedule(() -> fire(onDue), delayNanos);
          } catch (RejectedExecutionException e) {
            rejected = e; // the timer is shut down: the client is closing
          }
        }
      } finally {
        timerLock.unlock();
      }
      if (closed || (rejected != null && core.isClosed())) {
        core.dispatch(this::failClosed);
      } else if (rejected != null) {
        RejectedExecutionException error = rejected;
        core.dispatch(() -> failOther(error));
      }
    }

    /** The timer is due (on the timer's thread). */
    private void fire(Runnable onDue) {
      timerLock.lock();
      try {
        pendingTimer = null;
      } finally {
        timerLock.unlock();
      }
      if (abandoned.get()) {
        return;
      }
      if (core.isClosed()) {
        core.dispatch(this::failClosed);
        return;
      }
      try {
        onDue.run();
      } catch (RuntimeException | Error e) {
        core.dispatch(() -> failOther(e)); // nothing was sent: the timer's thread carries on
      }
    }

    /** Cancels the pending timer, if any. */
    private void disarm() {
      Future<?> pending;
      timerLock.lock();
      try {
        pending = pendingTimer;
        pendingTimer = null;
      } finally {
        timerLock.unlock();
      }
      if (pending != null) {
        pending.cancel(false);
      }
    }

    /** {@code close()}: a call waiting on a timer fails as closed now, on an SDK thread. */
    void wakeForClose() {
      Future<?> pending;
      timerLock.lock();
      try {
        pending = pendingTimer;
        pendingTimer = null;
      } finally {
        timerLock.unlock();
      }
      // cancel(false) also succeeds on a timer that is already running (a FutureTask stays NEW
      // until
      // it ends): that timer still sees the closed flag in fire() and dispatches failClosed again,
      // which claim() makes a no-op. A timer that has ended was cleared from pendingTimer first.
      if (pending != null && pending.cancel(false)) {
        core.dispatch(this::failClosed);
      }
    }

    private void failClosed() {
      fail(new ConfigurationException(JdkTransport.CLOSED_MESSAGE));
    }

    // ---------------------------------------------------------------- phases

    /** Runs on whichever thread hands the request over. */
    private void onSent() {
      sentAt = System.nanoTime();
      sent = true;
      if (phase.compareAndSet(PENDING, SENT)) {
        return;
      }
      if (phase.compareAndSet(ABANDONED_UNSENT, DONE) && logged) {
        // Cancelled just before the hand-over, which happened anyway: the order may be live.
        outcomes.interrupted(spec.endpoint(), payloadId(spec), 0);
      }
    }

    /** Cancelled or completed from outside; idempotent. */
    void abandon() {
      if (!abandoned.compareAndSet(false, true)) {
        return;
      }
      while (true) {
        int p = phase.get();
        if (p == PENDING && phase.compareAndSet(PENDING, ABANDONED_UNSENT)) {
          break; // nothing was handed over: no line
        }
        if (p == SENT && phase.compareAndSet(SENT, DONE)) {
          if (logged && sent) {
            outcomes.interrupted(spec.endpoint(), payloadId(spec), System.nanoTime() - sentAt);
          }
          break;
        }
        if (p == DONE || p == ABANDONED_UNSENT) {
          break; // the call had already finished
        }
      }
      disarm();
      CompletableFuture<RawResponse> exchange = inFlight;
      if (exchange != null) {
        exchange.cancel(true);
      }
      active.remove(this);
    }

    /** Takes the right to write the outcome and complete the future. */
    private boolean claim() {
      while (true) {
        int p = phase.get();
        if (p != PENDING && p != SENT) {
          return false;
        }
        if (phase.compareAndSet(p, DONE)) {
          active.remove(this);
          return true;
        }
      }
    }

    private void succeed(T value) {
      if (!claim()) {
        return;
      }
      try {
        if (logged) {
          outcomes.log(
              spec.endpoint(),
              OutcomeLog.Outcome.ACCEPTED,
              acceptedId(spec, value),
              System.nanoTime() - started);
        }
      } finally {
        // The phase is DONE: nothing else can complete the future, so it completes whatever the
        // log write throws.
        future.succeed(value);
      }
    }

    private void fail(TradeSmartException error) {
      if (!claim()) {
        return;
      }
      try {
        if (logged) {
          outcomes.failure(
              spec.endpoint(), error, sent, payloadId(spec), System.nanoTime() - started);
        }
      } finally {
        future.fail(mapError.apply(error));
      }
    }

    private void failOther(Throwable error) {
      if (!claim()) {
        return;
      }
      try {
        if (logged && sent) {
          outcomes.interrupted(spec.endpoint(), payloadId(spec), System.nanoTime() - started);
        }
      } finally {
        future.fail(mapError.apply(error));
      }
    }
  }

  // ================================================================== shared steps

  /** The closed check and the headers: the bearer token unless the call is unauthenticated. */
  private Map<String, String> openAndAuthorize(CallSpec<?> spec) {
    core.ensureOpen();
    return spec.authenticated() ? Map.of("Authorization", "Bearer " + core.bearer()) : Map.of();
  }

  /**
   * The request, fully built before anything counts as sent (§5.2): the body bytes ({@code
   * RequestValidationException} for text that is not valid UTF-8) and the URL.
   */
  private PreparedRequest build(CallSpec<?> spec, Map<String, String> headers) {
    byte[] body = JData.encode(spec.payload()); // nested values too (§3.2)
    URI uri;
    try {
      uri = URI.create(baseUrl + "/" + spec.endpoint());
    } catch (IllegalArgumentException e) {
      throw new TransportFailure(FailureKinds.Kind.BUILD_ERROR, false, "the URL is not valid", null)
          .toException(spec.stateChanging(), spec.endpoint());
    }
    if (logPayloads && transportLog.isDebugEnabled()) {
      transportLog.debug("POST /{} payload={}", spec.endpoint(), spec.payload());
    }
    return new PreparedRequest(uri, headers, body);
  }

  /** Classifies the response (§4.2) and decodes a success; the body is parsed once. */
  private <T> T finish(CallSpec<T> spec, RawResponse response, long sentAt) {
    Classifier.Body body = parser.apply(response.bodyText());
    logResponse(spec, response, body, sentAt);
    Duration retryAfter =
        RetryPolicy.retryAfterHeader(response.status(), header(response, "Retry-After"));
    Classifier.Classified classified =
        Classifier.classify(
            spec.endpoint(),
            response.status(),
            body,
            spec.stateChanging(),
            spec.expect(),
            spec.allowEmpty(),
            retryAfter);
    if (classified instanceof Classifier.Failed failed) {
      TradeSmartException error = failed.error();
      if (error instanceof AuthenticationException refused) {
        // The server's text as built (cleaned, capped), then which client was refused (§4.2).
        throw new AuthenticationException(
            refused.getMessage() + authNote,
            refused.endpoint(),
            refused.httpStatus(),
            refused.emsg(),
            refused.requestTime(),
            refused.raw());
      }
      throw error;
    }
    return spec.decoder().decode(classified);
  }

  /** The delay before the next attempt, or {@code null} when the failure is final (§5.1). */
  private @Nullable Duration retryDelay(
      CallSpec<?> spec, int attempt, TradeSmartException error, boolean retryable) {
    if (!retryable) {
      return null;
    }
    Duration retryAfter = error instanceof RateLimitException r ? r.retryAfter() : null;
    return policy
        .next(attempt, retryAfter, RetryPolicy.Failure.of(error), spec.stateChanging())
        .orElse(null);
  }

  /** DEBUG {@code POST /<Endpoint> -> HTTP <status> stat=<stat> in <ms> ms}; never the body. */
  private void logResponse(
      CallSpec<?> spec, RawResponse response, Classifier.Body body, long sentAt) {
    if (!transportLog.isDebugEnabled()) {
      return;
    }
    String word = body.stat();
    String stat = word != null ? word : "None";
    transportLog.debug(
        "POST /{} -> HTTP {} stat={} in {} ms",
        spec.endpoint(),
        response.status(),
        stat,
        Math.max(0, (System.nanoTime() - sentAt) / 1_000_000));
  }

  /** A duration in nanoseconds, saturated (about 292 years); zero or less for none. */
  private static long saturatedNanos(Duration duration) {
    try {
      return duration.toNanos();
    } catch (ArithmeticException e) {
      return duration.isNegative() ? 0 : Long.MAX_VALUE;
    }
  }

  private static @Nullable String header(RawResponse response, String name) {
    List<String> values = response.headers().get(name);
    return values == null || values.isEmpty() ? null : values.get(0);
  }

  /** The outcome id from the payload ({@code norenordno}, or {@code al_id} for the GTT writes). */
  private static String payloadId(CallSpec<?> spec) {
    return OutcomeLog.id(spec.endpoint(), spec.payload(), null);
  }

  /**
   * The id of an {@code accepted} line. The order was accepted, so a failure here never fails the
   * call or loses its line: the id is then the payload's.
   */
  private static <T> String acceptedId(CallSpec<T> spec, T result) {
    try {
      return OutcomeLog.id(spec.endpoint(), spec.payload(), spec.ackId().of(result));
    } catch (RuntimeException e) {
      return payloadId(spec);
    }
  }
}
