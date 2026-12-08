package in.tradesmartonline.sdk.impl.transport;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.impl.transport.FailureKinds.Kind;
import in.tradesmartonline.sdk.impl.transport.FailureKinds.Phase;
import in.tradesmartonline.sdk.impl.wire.UserAgent;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The HTTP transport over {@code java.net.http.HttpClient} (sdk-behaviour.md §3.1, §3.3, §5.2). Not
 * API.
 *
 * <ul>
 *   <li>One client per SDK client, built with {@code Redirect.NEVER}, {@code HTTP_1_1}, the connect
 *       timeout, {@code ProxySelector.getDefault()} and an executor of daemon threads {@code
 *       tradesmart-http-N}. An injected client is used as it is and never closed; one that follows
 *       redirects is refused, because redirects cannot be turned off per request. Every request
 *       asks for HTTP/1.1, also on an injected client.
 *   <li>Every request is built (URL, headers, body) before anything else; one that cannot be built
 *       is a {@code build_error}: nothing is sent (§5.2).
 *   <li>{@code max_connections} permits cap the requests in flight. A state-changing call waits at
 *       most the connect timeout for one, a read the read timeout (§3.3).
 *   <li>The request timeout ({@code HttpRequest.timeout}) is the read timeout and covers sending
 *       and the response headers; the body must arrive by the same deadline (counted from the
 *       moment the request is handed over). The body is read up to {@code max_response_bytes} (a
 *       Java setting; the contract states no limit): a longer one is abandoned at once and fails as
 *       a {@code transport_error}, so a state-changing call is unknown and a read a {@code
 *       NetworkException}, not retried (the same body would come again). A download ({@code
 *       SendOptions.idleBodyTimeout}) differs: it has no JDK request timeout (from JDK 26 that also
 *       covers the body), the SDK's own deadline times out the header wait, and then the read
 *       timeout is the longest wait for the next part of the body, as in the Python and JavaScript
 *       SDKs. A total timeout ({@code SendOptions.totalTimeout}, the script master's 5 minutes)
 *       caps the whole exchange from the hand-over, headers and body together: past it the exchange
 *       is cancelled and the call fails as a {@code read_timeout}.
 *   <li>Never twice: while the JVM property {@code jdk.httpclient.enableAllMethodRetry} is on, the
 *       JDK client may resend any request, so a state-changing call is refused before anything is
 *       sent. Besides, a state-changing request's body is given to the JDK once only: a resend the
 *       SDK cannot see fails instead of sending the order again, and its outcome is unknown. This
 *       holds for every JDK resend of a state-changing request, not only that property's: an
 *       injected client's {@code Authenticator} answering a 401, or a proxy's 407, also makes the
 *       call fail as unknown instead of sending it again.
 *   <li>Closing: no new calls; in-flight calls run to their own deadlines; then the client is
 *       closed on JDK 21+ ({@code HttpClient} is {@link AutoCloseable} there) or dropped on JDK 17
 *       (its selector thread ends when it is garbage-collected), and the SDK threads are shut down.
 *       Closing from a completion callback (on an SDK thread) does not wait for that call or that
 *       thread.
 * </ul>
 *
 * <p>No lock is held across network I/O or while waiting for a permit or a response.
 */
public final class JdkTransport implements Transport {

  /** The message of the {@code ConfigurationException} for a call after {@link #close()}. */
  public static final String CLOSED_MESSAGE = "client is closed; create a new client";

  /**
   * The JVM property that makes the JDK client resend any request, POST included, when a connection
   * fails before the response (the JDK reads it once per JVM).
   */
  public static final String ALL_METHOD_RETRY = "jdk.httpclient.enableAllMethodRetry";

  /** The message of the {@code ConfigurationException} for a refused state-changing call. */
  private static final String ALL_METHOD_RETRY_REFUSED =
      "state-changing call refused: the JVM property "
          + ALL_METHOD_RETRY
          + " is on, so the JDK HTTP client could send the request twice; remove the property;"
          + " nothing was sent";

  private static final SdkLog LOG = SdkLog.of("tradesmart.transport");

  /** The WARN about {@link #ALL_METHOD_RETRY} is logged once per JVM (each download builds one). */
  private static final AtomicBoolean ALL_METHOD_RETRY_WARNED = new AtomicBoolean();

  /**
   * How long to wait past the deadline for the JDK's own request timer when no response headers
   * have arrived: it tells a connect timeout (nothing sent) from a request timeout. The JDK timer
   * fires at the deadline, so this only matters if it does not.
   */
  private static final long HEADER_GRACE_NANOS = TimeUnit.SECONDS.toNanos(1);

  /** How long {@link #close()} waits for the SDK threads to end. */
  private static final long THREAD_END_WAIT_MILLIS = 5_000;

  /** RFC 9110 token: a header name. */
  private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+\\-.^_`|~0-9A-Za-z]+");

  /** Printable ASCII and tab: a header value that can never split or inject a header (§13). */
  private static final Pattern HEADER_VALUE = Pattern.compile("[\\t\\x20-\\x7e]*");

  private static final AtomicInteger THREAD_NUMBER = new AtomicInteger();

  /** {@code HttpClient.isTerminated()}, JDK 21+; {@code null} before. */
  private static final @Nullable MethodHandle IS_TERMINATED = isTerminatedHandle();

  /** A transport's identity for its threads and completions; compared by reference. */
  private static final class PoolTag {}

  /** On an SDK thread: the tag of the transport whose pool it belongs to. */
  private static final ThreadLocal<@Nullable PoolTag> POOL = new ThreadLocal<>();

  /** While an exchange is being completed: the tag of its transport. */
  private static final ThreadLocal<@Nullable PoolTag> COMPLETING = new ThreadLocal<>();

  private final boolean owned;
  private final boolean singleUse;
  private final long readNanos;
  private final Duration connectTimeout;
  private final Duration readTimeout;
  private final long closeWaitNanos;
  private final long maxResponseBytes;
  private final String userAgent;
  private final ConnectionPermits permits;
  private final ExecutorService executor;
  private final ScheduledThreadPoolExecutor timers;

  /** Identifies this transport's threads and completions ({@link #POOL}, {@link #COMPLETING}). */
  private final PoolTag tag;

  private final ReentrantLock lock = new ReentrantLock();
  private final Condition idle = lock.newCondition();
  private boolean closed;
  private int inFlight;
  private int sends;

  /** The JDK client; {@code null} once closed (dropped, so JDK 17 can collect it). */
  private volatile @Nullable HttpClient client;

  /**
   * Creates the transport. Logs one WARN per JVM (at the first transport built while it is on) when
   * {@link #ALL_METHOD_RETRY} is on, and the WARNs of {@link
   * TransportWarnings#checkJvmDiagnostics()}.
   *
   * @param config the client configuration (timeouts, {@code max_connections}, {@code user_agent})
   * @param injected a caller-built client to use as it is, or {@code null} to build one
   * @throws ConfigurationException when {@code injected} follows redirects
   */
  public JdkTransport(ClientConfig config, @Nullable HttpClient injected) {
    this(config, injected, false);
  }

  private JdkTransport(ClientConfig config, @Nullable HttpClient injected, boolean singleUse) {
    if (injected != null && injected.followRedirects() != HttpClient.Redirect.NEVER) {
      throw new ConfigurationException("http_client must not follow redirects");
    }
    if (allMethodRetryOn() && ALL_METHOD_RETRY_WARNED.compareAndSet(false, true)) {
      LOG.warn(
          ALL_METHOD_RETRY
              + " is on in this JVM: the JDK HTTP client may send a request twice, so"
              + " state-changing calls are refused; remove the property to place orders");
    }
    TransportWarnings.checkJvmDiagnostics();
    this.owned = injected == null;
    this.singleUse = singleUse;
    this.connectTimeout = duration(config.connectTimeout());
    this.readTimeout = duration(config.readTimeout());
    this.readNanos = readTimeout.toNanos();
    this.closeWaitNanos = saturatedAdd(readNanos, 2 * HEADER_GRACE_NANOS);
    this.maxResponseBytes = config.maxResponseBytes();
    this.userAgent = UserAgent.of(config);
    this.permits = new ConnectionPermits(config.maxConnections());
    PoolTag poolTag = new PoolTag();
    this.tag = poolTag;
    ThreadFactory threads = task -> newThread(task, poolTag);
    this.executor = Executors.newCachedThreadPool(threads);
    this.timers = new ScheduledThreadPoolExecutor(1, threads);
    timers.setRemoveOnCancelPolicy(true);
    timers.setKeepAliveTime(30, TimeUnit.SECONDS);
    timers.allowCoreThreadTimeOut(true);
    this.client = injected != null ? injected : build(executor, connectTimeout);
  }

  /**
   * A transport with a fresh client of its own for one script-master download. With no pooled
   * connection, a stale pooled connection cannot be reused. It is <b>not</b> a single attempt below
   * the SDK: the JDK client itself resends a GET whose connection closes before the first response
   * byte, even on a fresh connection (measured: 2 sends on JDK 17 and 25, 5 on JDK 27). A duplicate
   * script-master GET changes no state, and the SDK's request counts (§8.1, the vectors) are taken
   * above the JDK; this is a documented deviation (docs/deviations.md). It sends one request; close
   * it afterwards.
   *
   * @param config the client configuration
   * @return the transport
   */
  public static JdkTransport forSingleDownload(ClientConfig config) {
    return new JdkTransport(config, null, true);
  }

  /**
   * Whether a value of {@link #ALL_METHOD_RETRY} turns the JDK's resend of any request on, parsed
   * exactly as the JDK parses it: absent is off, an empty value is on, else {@code
   * Boolean.parseBoolean}.
   *
   * @param value the property's value, or {@code null} when it is not set
   * @return {@code true} when the JDK would resend a POST
   */
  public static boolean allMethodRetryOn(@Nullable String value) {
    return value != null && (value.isEmpty() || Boolean.parseBoolean(value));
  }

  /**
   * Whether {@link #ALL_METHOD_RETRY} is on now, read as the JDK reads it ({@code
   * sun.net.NetProperties}): the system property, else the value in {@code
   * $JAVA_HOME/conf/net.properties} (that file is read once, best effort).
   */
  static boolean allMethodRetryOn() {
    @Nullable String value;
    try {
      value = System.getProperty(ALL_METHOD_RETRY, NetPropertiesFile.VALUE);
    } catch (RuntimeException e) {
      value = NetPropertiesFile.VALUE;
    }
    return allMethodRetryOn(value);
  }

  @Override
  public RawResponse send(PreparedRequest request, SendOptions options) throws TransportFailure {
    Built built = prepare(request, options);
    ConnectionPermits.Permit permit;
    try {
      permit = permits.acquire(poolWait(options));
    } catch (InterruptedException e) {
      throw cancelled("interrupted while waiting for a free connection; nothing was sent");
    }
    try {
      if (Thread.currentThread().isInterrupted()) {
        throw new CancellationException("interrupted before sending; nothing was sent");
      }
      Exchange exchange = start(built, options, new AtomicBoolean(), (response, error) -> {});
      return await(exchange);
    } finally {
      permit.release();
    }
  }

  @Override
  @SuppressWarnings("FutureReturnValueIgnored") // the whenComplete stages only bridge
  public CompletableFuture<RawResponse> sendAsync(PreparedRequest request, SendOptions options) {
    CompletableFuture<RawResponse> result = new CompletableFuture<>();
    Built built;
    CompletableFuture<ConnectionPermits.Permit> waiter;
    try {
      built = prepare(request, options);
      waiter = permits.acquireAsync(poolWait(options), timers);
    } catch (TransportFailure | RuntimeException e) {
      result.completeExceptionally(e instanceof RejectedExecutionException ? closedError() : e);
      return result;
    }
    result.whenComplete(
        (response, error) -> {
          if (result.isCancelled()) {
            waiter.cancel(false); // stop waiting for a permit
          }
        });
    waiter.whenComplete(
        (permit, error) ->
            dispatch(
                () -> {
                  if (permit != null) {
                    startAsync(built, options, permit, result);
                  } else if (!(error instanceof CancellationException)) {
                    result.completeExceptionally(FailureKinds.unwrap(error));
                  }
                }));
    return result;
  }

  /**
   * Closed by {@link #close()}, or (JDK 21+) the caller's injected client has terminated: the
   * caller closed it (sdk-behaviour.md §2.2). On JDK 17 an {@code HttpClient} cannot be closed.
   */
  @Override
  public boolean isClosed() {
    lock.lock();
    try {
      if (closed) {
        return true;
      }
    } finally {
      lock.unlock();
    }
    HttpClient c = client;
    return c == null || (!owned && isTerminated(c));
  }

  /**
   * {@code HttpClient.isTerminated()} (JDK 21+, through a method handle: the floor is 17), else
   * {@code false}.
   */
  static boolean isTerminated(HttpClient c) {
    MethodHandle handle = IS_TERMINATED;
    if (handle == null) {
      return false;
    }
    try {
      return (boolean) handle.invokeExact(c);
    } catch (RuntimeException e) {
      return false;
    } catch (Error e) {
      throw e;
    } catch (Throwable e) {
      return false; // isTerminated declares no checked exception
    }
  }

  private static @Nullable MethodHandle isTerminatedHandle() {
    try {
      return MethodHandles.publicLookup()
          .findVirtual(HttpClient.class, "isTerminated", MethodType.methodType(boolean.class));
    } catch (NoSuchMethodException | IllegalAccessException e) {
      return null; // JDK 17-20
    }
  }

  @Override
  public void close() {
    // Called from a completion callback, that call is still counted in flight and this may be one
    // of the pool's own threads: do not wait for either.
    boolean completingOwnCall = COMPLETING.get() == tag;
    boolean onOwnThread = completingOwnCall || POOL.get() == tag;
    int own = completingOwnCall ? 1 : 0;
    lock.lock();
    try {
      if (closed) {
        return;
      }
      closed = true;
      long remaining = closeWaitNanos;
      while (inFlight > own && remaining > 0) {
        remaining = idle.awaitNanos(remaining);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt(); // stop waiting; close anyway
    } finally {
      lock.unlock();
    }
    HttpClient c = client;
    client = null;
    if (owned && c instanceof AutoCloseable closeable) { // JDK 21+
      try {
        closeable.close();
      } catch (Exception e) {
        // Closing is best effort; nothing is left to send on it.
      }
    }
    // Pending timers still fire (a deadline of a call that outlived the wait above); finished
    // calls cancelled theirs, so normally both pools end at once.
    timers.shutdown();
    executor.shutdown();
    if (onOwnThread) {
      return; // waiting here would wait for this very thread
    }
    try {
      long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(THREAD_END_WAIT_MILLIS);
      executor.awaitTermination(THREAD_END_WAIT_MILLIS, TimeUnit.MILLISECONDS);
      timers.awaitTermination(Math.max(0, end - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public String toString() {
    return "JdkTransport[" + (owned ? "own client" : "injected client") + "]";
  }

  // ------------------------------------------------------------------ one exchange

  /** A built request and, for a state-changing one, its once-only body. */
  private record Built(HttpRequest request, @Nullable OnceBody body) {}

  /**
   * One request handed to the JDK client and its deadline: the read timeout after the hand-over;
   * for an idle-type body timeout ({@link SendOptions#idleBodyTimeout()}), once the headers have
   * arrived, the read timeout after the last part of the response. A total timeout ({@link
   * SendOptions#totalTimeout()}) caps either: the deadline is never later than the total timeout
   * after the hand-over, however often a part of the body arrives.
   */
  private static final class Exchange {
    final CompletableFuture<HttpResponse<byte[]>> future;
    final @Nullable OnceBody body;
    final long deadline;
    final AtomicBoolean headersArrived;
    final AtomicBoolean timedOut;
    final @Nullable AtomicLong lastActivity;
    final long idleNanos;
    final boolean hasTotal;
    final long totalDeadline;
    volatile @Nullable ScheduledFuture<?> timer;

    Exchange(
        CompletableFuture<HttpResponse<byte[]>> future,
        @Nullable OnceBody body,
        long deadline,
        AtomicBoolean headersArrived,
        AtomicBoolean timedOut,
        @Nullable AtomicLong lastActivity,
        long idleNanos,
        boolean hasTotal,
        long totalDeadline) {
      this.future = future;
      this.body = body;
      this.deadline = deadline;
      this.headersArrived = headersArrived;
      this.timedOut = timedOut;
      this.lastActivity = lastActivity;
      this.idleNanos = idleNanos;
      this.hasTotal = hasTotal;
      this.totalDeadline = totalDeadline;
    }

    /**
     * The deadline now (it moves with each part of an idle-timed body, never past the total
     * deadline).
     */
    long deadline() {
      AtomicLong activity = lastActivity;
      long moving =
          activity != null && headersArrived.get() ? activity.get() + idleNanos : deadline;
      return hasTotal && totalDeadline - moving < 0 ? totalDeadline : moving;
    }

    /**
     * Whether an idle-timed body's deadline is still ahead (it moved since it was read); never once
     * the total deadline has passed.
     */
    boolean idleDeadlineAhead() {
      return lastActivity != null && headersArrived.get() && deadline() - System.nanoTime() > 0;
    }

    /**
     * Whether to wait past the deadline for the JDK's own request timer to report the header phase:
     * only a whole-response call still waiting for its headers, and never past a total deadline.
     */
    boolean headerGrace() {
      return !headersArrived.get()
          && lastActivity == null
          && !(hasTotal && totalDeadline - System.nanoTime() <= 0);
    }
  }

  /**
   * {@code failure}, except that a "nothing was sent" kind becomes {@code transport_error} once the
   * JDK has taken the state-changing body: the final failure of a JDK resend (a connect error on
   * its new connection, say) must not hide that the first attempt sent the request.
   */
  private static TransportFailure notHidingASend(
      TransportFailure failure, @Nullable OnceBody body) {
    if (body != null && body.taken() && failure.kind().provesNotSent()) {
      return new TransportFailure(Kind.TRANSPORT_ERROR, true, failure.typeName(), null);
    }
    return failure;
  }

  /**
   * Hands {@code built} to the JDK client: counts it in flight (or refuses when closed), refuses a
   * state-changing call while {@link #ALL_METHOD_RETRY} is on, runs {@code onSent}, starts the
   * exchange. {@code done} runs when the exchange ends (possibly before this returns), on an SDK
   * thread, before the call leaves the in-flight count; {@code timedOut} is set when the SDK's own
   * deadline cancelled it.
   */
  @SuppressWarnings("FutureReturnValueIgnored") // the whenComplete stage only bridges
  private Exchange start(
      Built built,
      SendOptions options,
      AtomicBoolean timedOut,
      BiConsumer<@Nullable HttpResponse<byte[]>, @Nullable Throwable> done) {
    HttpClient c = enter();
    Exchange exchange;
    try {
      if (options.stateChanging() && allMethodRetryOn()) {
        throw new ConfigurationException(ALL_METHOD_RETRY_REFUSED);
      }
      // The caller may have closed its injected client since the core's check: nothing is sent.
      // A client whose shutdown has begun but not finished is not yet terminated; its refusal of
      // the request then arrives as an IOException after onSent, the safe "unknown" for a write.
      if (!owned && isTerminated(c)) {
        throw closedError();
      }
      options.onSent().run();
      long handedOver = System.nanoTime();
      AtomicBoolean headers = new AtomicBoolean();
      @Nullable AtomicLong activity = options.idleBodyTimeout() ? new AtomicLong(handedOver) : null;
      CompletableFuture<HttpResponse<byte[]>> future;
      try {
        future =
            c.sendAsync(
                built.request(),
                info -> {
                  HttpResponse.BodySubscriber<byte[]> bytes =
                      new CappedBody(HttpResponse.BodySubscribers.ofByteArray(), maxResponseBytes);
                  if (activity == null) {
                    headers.set(true);
                    return bytes;
                  }
                  activity.set(System.nanoTime());
                  headers.set(true);
                  return new ActivityBody(bytes, activity);
                });
      } catch (RuntimeException e) { // the caller's own client threw at once
        future = CompletableFuture.failedFuture(e);
      }
      Duration total = options.totalTimeout();
      exchange =
          new Exchange(
              future,
              built.body(),
              handedOver + readNanos,
              headers,
              timedOut,
              activity,
              readNanos,
              total != null,
              total == null ? 0 : handedOver + total.toNanos()); // nanoTime: compared by difference
    } catch (RuntimeException | Error e) {
      exit();
      throw e;
    }
    // The JDK completes sendAsync's future on its own async pool (the common pool on recent
    // JDKs): finish on an SDK thread instead.
    PoolTag completing = tag;
    exchange.future.whenComplete(
        (response, error) ->
            dispatch(
                () -> {
                  @Nullable PoolTag previous = COMPLETING.get();
                  COMPLETING.set(completing);
                  try {
                    ScheduledFuture<?> timer = exchange.timer;
                    if (timer != null) {
                      timer.cancel(false);
                    }
                    done.accept(response, error);
                  } finally {
                    COMPLETING.set(previous);
                    exit();
                  }
                }));
    return exchange;
  }

  /** Waits for the blocking call's response until the deadline. */
  private RawResponse await(Exchange exchange) throws TransportFailure {
    boolean grace = false;
    while (true) {
      long wait = exchange.deadline() - System.nanoTime() + (grace ? HEADER_GRACE_NANOS : 0);
      try {
        return response(exchange.future.get(Math.max(0, wait), TimeUnit.NANOSECONDS));
      } catch (TimeoutException e) {
        if (exchange.idleDeadlineAhead()) {
          continue; // a part of the body arrived meanwhile
        }
        if (!grace && exchange.headerGrace()) {
          grace = true; // let the JDK's request timer report the header phase
          continue;
        }
        if (!exchange.future.cancel(true)) {
          continue; // it completed at the deadline: use its outcome
        }
        throw TransportFailure.of(e, Phase.SENT);
      } catch (InterruptedException e) {
        exchange.future.cancel(true);
        throw cancelled("interrupted while waiting for the response");
      } catch (ExecutionException e) {
        throw notHidingASend(failure(e), exchange.body);
      } catch (CancellationException e) {
        throw TransportFailure.of(e, Phase.SENT); // not cancelled by this thread
      }
    }
  }

  /** The async call once it has its permit (on an SDK thread). */
  @SuppressWarnings("FutureReturnValueIgnored") // the whenComplete stage only bridges
  private void startAsync(
      Built built,
      SendOptions options,
      ConnectionPermits.Permit permit,
      CompletableFuture<RawResponse> result) {
    if (result.isDone()) { // cancelled while waiting: nothing is sent
      permit.release();
      return;
    }
    AtomicBoolean timedOut = new AtomicBoolean();
    Exchange exchange;
    try {
      exchange =
          start(
              built,
              options,
              timedOut,
              (response, error) -> {
                permit.release();
                if (error == null && response != null) {
                  result.complete(response(response));
                } else if (error != null) {
                  result.completeExceptionally(asyncFailure(error, timedOut, built.body()));
                }
              });
    } catch (RuntimeException | Error e) {
      permit.release();
      result.completeExceptionally(e);
      return;
    }
    result.whenComplete(
        (response, error) -> {
          if (result.isCancelled()) {
            exchange.future.cancel(true); // abort the exchange
          }
        });
    schedule(exchange, false);
  }

  private void schedule(Exchange exchange, boolean graced) {
    long delay = exchange.deadline() - System.nanoTime() + (graced ? HEADER_GRACE_NANOS : 0);
    ScheduledFuture<?> timer;
    try {
      timer =
          timers.schedule(
              () -> dispatch(() -> deadline(exchange, graced)),
              Math.max(0, delay),
              TimeUnit.NANOSECONDS);
    } catch (RejectedExecutionException e) {
      return; // closing: close() shuts the timers down only after this exchange has ended
    }
    exchange.timer = timer;
    if (exchange.future.isDone()) {
      timer.cancel(false); // it ended before the timer was stored: nobody else cancels it
    }
  }

  private void deadline(Exchange exchange, boolean graced) {
    if (exchange.future.isDone()) {
      return;
    }
    if (exchange.idleDeadlineAhead()) {
      schedule(exchange, false); // a part of the body arrived meanwhile
      return;
    }
    if (!graced && exchange.headerGrace()) {
      schedule(exchange, true); // let the JDK's request timer report the header phase
      return;
    }
    exchange.timedOut.set(true);
    exchange.future.cancel(true);
  }

  private static Throwable asyncFailure(
      Throwable error, AtomicBoolean timedOut, @Nullable OnceBody body) {
    Throwable t = FailureKinds.unwrap(error);
    if (t instanceof Error) {
      return t;
    }
    TransportFailure failure =
        timedOut.get() && t instanceof CancellationException
            ? TransportFailure.of(new TimeoutException(), Phase.SENT) // the SDK's own deadline
            : TransportFailure.of(t, Phase.SENT);
    return notHidingASend(failure, body);
  }

  private static TransportFailure failure(ExecutionException e) {
    Throwable t = FailureKinds.unwrap(e);
    if (t instanceof Error error) {
      throw error;
    }
    return TransportFailure.of(t, Phase.SENT);
  }

  private static RawResponse response(HttpResponse<byte[]> response) {
    byte[] body = response.body();
    return RawResponse.of(
        response.statusCode(), response.headers().map(), body == null ? new byte[0] : body);
  }

  // ------------------------------------------------------------------ building

  /** Refuses after close (and a second send of a single-download transport), then builds. */
  private Built prepare(PreparedRequest request, SendOptions options) throws TransportFailure {
    lock.lock();
    try {
      if (closed) {
        throw closedError();
      }
      if (singleUse && sends++ > 0) {
        throw new IllegalStateException("a single-download transport sends one request");
      }
    } finally {
      lock.unlock();
    }
    return build(request, options.stateChanging(), options.idleBodyTimeout());
  }

  private Built build(PreparedRequest request, boolean stateChanging, boolean idleBody)
      throws TransportFailure {
    URI uri = request.uri();
    String scheme = uri.getScheme();
    if (scheme == null
        || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
        || uri.getHost() == null) {
      throw buildError("the URL is not valid");
    }
    try {
      HttpRequest.Builder b =
          HttpRequest.newBuilder(uri)
              .version(HttpClient.Version.HTTP_1_1); // also on an injected HTTP/2 or HTTP/3 client
      if (!idleBody) {
        // An idle-timed body gets no JDK request timeout: from JDK 26 it also covers the body
        // (JDK-8208693). The SDK's own deadline then times out the header wait as read_timeout.
        b.timeout(readTimeout);
      }
      for (Map.Entry<String, String> h : request.headers().entrySet()) {
        if (!HEADER_NAME.matcher(h.getKey()).matches()) {
          throw buildError("a header name is not a valid token");
        }
        if (!HEADER_VALUE.matcher(h.getValue()).matches()) {
          throw buildError("a header value is not printable ASCII");
        }
        if (!h.getKey().toLowerCase(Locale.ROOT).equals("user-agent")) {
          b.header(h.getKey(), h.getValue());
        }
      }
      b.header("User-Agent", userAgent);
      byte[] body = request.body();
      if (body == null) {
        return new Built(b.GET().build(), null);
      }
      if (stateChanging) {
        OnceBody once = new OnceBody(body);
        return new Built(b.POST(once).build(), once);
      }
      return new Built(b.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), null);
    } catch (IllegalArgumentException | IllegalStateException e) {
      throw buildError("the HTTP client refused a header or the URL");
    }
  }

  private static TransportFailure buildError(String reason) {
    return new TransportFailure(Kind.BUILD_ERROR, false, reason, null);
  }

  /**
   * A response body read up to a limit: past it the subscription is cancelled (the JDK closes the
   * connection) and the body fails with {@link ResponseTooLargeException}; the part that crosses
   * the limit is dropped, so the body kept is never longer than the limit. While the wrapped
   * subscriber joins its buffers into one array, about twice the limit is held for a moment. The
   * JDK calls a subscriber from one thread at a time.
   */
  private static final class CappedBody implements HttpResponse.BodySubscriber<byte[]> {

    private final HttpResponse.BodySubscriber<byte[]> bytes;
    private final long limit;
    private long received;
    private boolean over;
    private Flow.@Nullable Subscription subscription;

    CappedBody(HttpResponse.BodySubscriber<byte[]> bytes, long limit) {
      this.bytes = bytes;
      this.limit = limit;
    }

    @Override
    public CompletionStage<byte[]> getBody() {
      return bytes.getBody();
    }

    @Override
    public void onSubscribe(Flow.Subscription subscription) {
      this.subscription = subscription;
      bytes.onSubscribe(subscription);
    }

    @Override
    public void onNext(List<ByteBuffer> item) {
      if (over) {
        return;
      }
      for (ByteBuffer buffer : item) {
        received += buffer.remaining();
      }
      if (received > limit) {
        over = true;
        Flow.Subscription s = subscription;
        if (s != null) {
          s.cancel();
        }
        bytes.onError(new ResponseTooLargeException(limit));
        return;
      }
      bytes.onNext(item);
    }

    @Override
    public void onError(Throwable throwable) {
      if (!over) {
        bytes.onError(throwable);
      }
    }

    @Override
    public void onComplete() {
      if (!over) {
        bytes.onComplete();
      }
    }
  }

  /**
   * A response body that records when each part of it arrives, for an idle-type body timeout: the
   * read timeout then counts from the last part, as Python's and JavaScript's read timeouts do.
   */
  private static final class ActivityBody implements HttpResponse.BodySubscriber<byte[]> {

    private final HttpResponse.BodySubscriber<byte[]> bytes;
    private final AtomicLong activity;

    ActivityBody(HttpResponse.BodySubscriber<byte[]> bytes, AtomicLong activity) {
      this.bytes = bytes;
      this.activity = activity;
    }

    @Override
    public CompletionStage<byte[]> getBody() {
      return bytes.getBody();
    }

    @Override
    public void onSubscribe(Flow.Subscription subscription) {
      bytes.onSubscribe(subscription);
    }

    @Override
    public void onNext(List<ByteBuffer> item) {
      activity.set(System.nanoTime());
      bytes.onNext(item);
    }

    @Override
    public void onError(Throwable throwable) {
      bytes.onError(throwable);
    }

    @Override
    public void onComplete() {
      bytes.onComplete();
    }
  }

  /**
   * A state-changing request's body, given to the JDK client once. A second subscription (the JDK
   * resending the request after a failed attempt) fails with an {@link IOException}, so the order
   * is not sent again; the headers of such a resend may still go out, but without the body no
   * server can process them. Any JDK resend is refused this way, whatever caused it: {@code
   * jdk.httpclient.enableAllMethodRetry}, an injected client's {@code Authenticator} answering a
   * 401, or a proxy's 407 (HTTP, no tunnel). Such a call fails as unknown ({@code transport_error})
   * instead of being sent again; the SDK's own client has no authenticator.
   */
  private static final class OnceBody implements HttpRequest.BodyPublisher {

    private final HttpRequest.BodyPublisher bytes;
    private final AtomicBoolean taken = new AtomicBoolean();

    OnceBody(byte[] body) {
      this.bytes = HttpRequest.BodyPublishers.ofByteArray(body);
    }

    /** Whether the JDK client has taken the body (so the request may have been sent). */
    boolean taken() {
      return taken.get();
    }

    @Override
    public long contentLength() {
      return bytes.contentLength();
    }

    @Override
    public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
      if (taken.compareAndSet(false, true)) {
        bytes.subscribe(subscriber);
        return;
      }
      subscriber.onSubscribe(
          new Flow.Subscription() {
            @Override
            public void request(long n) {}

            @Override
            public void cancel() {}
          });
      subscriber.onError(
          new IOException("the request body was already given to the HTTP client; not again"));
    }
  }

  /** The value of {@link #ALL_METHOD_RETRY} in {@code $JAVA_HOME/conf/net.properties}. */
  private static final class NetPropertiesFile {

    static final @Nullable String VALUE = read();

    private NetPropertiesFile() {}

    private static @Nullable String read() {
      try {
        String home = System.getProperty("java.home");
        if (home == null) {
          return null;
        }
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(home, "conf", "net.properties"))) {
          properties.load(in);
        }
        return properties.getProperty(ALL_METHOD_RETRY);
      } catch (IOException | RuntimeException e) {
        return null; // best effort: the once-only body still guards a resend
      }
    }
  }

  // ------------------------------------------------------------------ in-flight, closing, threads

  /** Counts a call in flight and returns the client; refuses once closed (nothing is sent). */
  private HttpClient enter() {
    lock.lock();
    try {
      HttpClient c = client;
      if (closed || c == null) {
        throw closedError();
      }
      inFlight++;
      return c;
    } finally {
      lock.unlock();
    }
  }

  private void exit() {
    lock.lock();
    try {
      inFlight--;
      // Every time, not only at zero: close() from a completion callback waits for one call fewer.
      idle.signalAll();
    } finally {
      lock.unlock();
    }
  }

  /** Runs {@code task} on an SDK thread, or here once the threads are shut down. */
  private void dispatch(Runnable task) {
    try {
      executor.execute(task);
    } catch (RejectedExecutionException e) {
      task.run();
    }
  }

  private Duration poolWait(SendOptions options) {
    return options.stateChanging() ? connectTimeout : readTimeout;
  }

  private static ConfigurationException closedError() {
    return new ConfigurationException(CLOSED_MESSAGE);
  }

  /** Restores the interrupt flag; the caller throws the result. */
  private static CancellationException cancelled(String message) {
    Thread.currentThread().interrupt();
    return new CancellationException(message);
  }

  private static HttpClient build(ExecutorService executor, Duration connectTimeout) {
    HttpClient.Builder builder =
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(connectTimeout)
            .executor(executor);
    @Nullable ProxySelector proxy = ProxySelector.getDefault();
    if (proxy != null) {
      builder.proxy(proxy);
    }
    return builder.build();
  }

  private static Thread newThread(Runnable task, PoolTag pool) {
    Thread t =
        new Thread(
            () -> {
              POOL.set(pool);
              task.run();
            },
            "tradesmart-http-" + THREAD_NUMBER.incrementAndGet());
    t.setDaemon(true);
    return t;
  }

  /** Seconds to a positive {@link Duration}, saturated at {@code Long.MAX_VALUE} nanoseconds. */
  private static Duration duration(double seconds) {
    double nanos = seconds * 1e9;
    long n = nanos >= Long.MAX_VALUE ? Long.MAX_VALUE : Math.max(1, Math.round(nanos));
    return Duration.ofNanos(n);
  }

  private static long saturatedAdd(long a, long b) {
    long sum = a + b;
    return sum < a ? Long.MAX_VALUE : sum;
  }
}
