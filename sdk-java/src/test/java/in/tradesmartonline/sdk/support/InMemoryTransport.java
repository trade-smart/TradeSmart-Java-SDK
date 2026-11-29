package in.tradesmartonline.sdk.support;

import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.ServerException;
import in.tradesmartonline.sdk.impl.transport.FailureKinds.Kind;
import in.tradesmartonline.sdk.impl.transport.FailureKinds.Phase;
import in.tradesmartonline.sdk.impl.transport.JdkTransport;
import in.tradesmartonline.sdk.impl.transport.PreparedRequest;
import in.tradesmartonline.sdk.impl.transport.RawResponse;
import in.tradesmartonline.sdk.impl.transport.Transport;
import in.tradesmartonline.sdk.impl.transport.TransportFailure;
import java.net.ConnectException;
import java.net.ProtocolException;
import java.net.SocketException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;

/**
 * A {@link Transport} that answers from a queue of scripted replies and records every request that
 * reaches it (the vectors' {@code requests}), with no network (conformance README: "an in-memory
 * HTTP transport that records the request and answers as the case says").
 *
 * <p>It keeps {@link JdkTransport}'s rules: a closed transport refuses with {@code
 * ConfigurationException("client is closed; create a new client")}; {@code onSent} runs when the
 * request is "handed over" and never for a pool-wait timeout; a failure is a {@link
 * TransportFailure} classified by the SDK's own {@code FailureKinds} from the JDK exception the
 * real client raises; a blocking call interrupted while it waits for the answer cancels it,
 * restores the interrupt flag and throws {@link CancellationException}. The async path answers on
 * its own thread ({@code in-memory-transport}), as the JDK client completes on threads that are not
 * the caller's.
 */
public final class InMemoryTransport implements Transport {

  /** One scripted answer. */
  public sealed interface Reply permits Answer, Binary, Failure, Hang, Refusal {}

  /**
   * An HTTP response.
   *
   * @param status the status
   * @param body the body text
   * @param headers the response headers
   */
  public record Answer(int status, String body, Map<String, List<String>> headers)
      implements Reply {}

  /**
   * An HTTP response with a binary body (the script-master zip, §8.1).
   *
   * @param status the status
   * @param body the body bytes
   * @param headers the response headers
   */
  @SuppressWarnings("ArrayRecordComponent") // a scripted reply; never compared
  public record Binary(int status, byte[] body, Map<String, List<String>> headers)
      implements Reply {}

  /**
   * A send-time failure, by its {@code transport_failures.json} word.
   *
   * @param word such as {@code read_timeout}
   */
  public record Failure(String word) implements Reply {}

  /** No answer: waits until the call is interrupted or cancelled. */
  public record Hang() implements Reply {}

  /**
   * The transport refuses the hand-over with {@code error} ({@code onSent} never runs), as {@code
   * JdkTransport} refuses a state-changing call while {@code jdk.httpclient.enableAllMethodRetry}
   * is on: such a call could be resent by the JDK, so it is never handed over.
   *
   * @param error the refusal
   */
  public record Refusal(RuntimeException error) implements Reply {}

  /** How long a {@link Hang} waits before failing the test instead of hanging the build. */
  private static final long HANG_LIMIT_SECONDS = 30;

  private static final AtomicInteger THREADS = new AtomicInteger();

  private final Deque<Reply> replies = new ArrayDeque<>();
  private final List<PreparedRequest> requests = new CopyOnWriteArrayList<>();
  private final List<Boolean> stateChanging = new CopyOnWriteArrayList<>();
  private final AtomicInteger calls = new AtomicInteger();
  private final ExecutorService executor =
      Executors.newCachedThreadPool(
          task -> {
            Thread t = new Thread(task, "in-memory-transport-" + THREADS.incrementAndGet());
            t.setDaemon(true);
            return t;
          });
  private volatile Runnable afterSent = () -> {};
  private volatile @Nullable CountDownLatch gate;
  private volatile boolean closed;

  /** A transport with no replies queued. */
  public InMemoryTransport() {}

  // ------------------------------------------------------------------ scripting

  /** HTTP 200 with {@code body}. */
  public static Reply ok(String body) {
    return new Answer(200, body, Map.of());
  }

  /** {@code status} with {@code body}. */
  public static Reply status(int status, String body) {
    return new Answer(status, body, Map.of());
  }

  /** {@code status} with the bytes {@code body} and {@code headers}. */
  public static Reply binary(int status, byte[] body, Map<String, List<String>> headers) {
    return new Binary(status, body, headers);
  }

  /** A failure by its vector word ({@code connect_error}, {@code read_timeout}, ...). */
  public static Reply failure(String word) {
    return new Failure(word);
  }

  /** No answer until the call is interrupted or cancelled. */
  public static Reply hang() {
    return new Hang();
  }

  /** A refusal before the hand-over: {@code error} is thrown, nothing is sent. */
  public static Reply refuse(RuntimeException error) {
    return new Refusal(error);
  }

  /** Queues replies, answered in turn. */
  public InMemoryTransport reply(Reply... next) {
    synchronized (replies) {
      replies.addAll(List.of(next));
    }
    return this;
  }

  /** Runs {@code action} right after each request's {@code onSent} (on the sending thread). */
  public InMemoryTransport afterSent(Runnable action) {
    this.afterSent = action;
    return this;
  }

  /**
   * Holds every later async answer after {@code onSent} until {@link #release()} is called (so a
   * test can attach a dependent stage to a future that is certainly not complete yet).
   */
  public InMemoryTransport holdAsyncAnswers() {
    this.gate = new CountDownLatch(1);
    return this;
  }

  /** Lets held async answers go. */
  public void release() {
    CountDownLatch g = gate;
    if (g != null) {
      g.countDown();
    }
  }

  // ------------------------------------------------------------------ what was seen

  /** Every request that reached the transport, in order. */
  public List<PreparedRequest> requests() {
    return List.copyOf(requests);
  }

  /** How many requests reached the transport. */
  public int count() {
    return requests.size();
  }

  /**
   * How many times {@code send}/{@code sendAsync} was called, a call cancelled before its hand-over
   * included (it then records no request).
   */
  public int calls() {
    return calls.get();
  }

  /** The {@code stateChanging} flag of each request's send options, in order. */
  public List<Boolean> stateChangingFlags() {
    return List.copyOf(stateChanging);
  }

  /** The body of request {@code index} as text. */
  public String body(int index) {
    byte[] body = requests.get(index).body();
    return body == null ? "" : new String(body, StandardCharsets.UTF_8);
  }

  /** Forgets the requests seen so far (the replies queue is kept). */
  public void clearRequests() {
    requests.clear();
    stateChanging.clear();
  }

  /** Whether {@link #close()} was called. */
  @Override
  public boolean isClosed() {
    return closed;
  }

  // ------------------------------------------------------------------ Transport

  @Override
  public RawResponse send(PreparedRequest request, SendOptions options) throws TransportFailure {
    calls.incrementAndGet();
    if (closed) {
      throw new ConfigurationException(JdkTransport.CLOSED_MESSAGE);
    }
    Reply reply = take(request, options);
    if (reply instanceof Failure f && f.word().equals("pool_timeout")) {
      throw transportFailure(f.word());
    }
    if (reply instanceof Refusal r) {
      throw r.error();
    }
    options.onSent().run();
    afterSent.run();
    if (reply instanceof Answer a) {
      return response(a);
    }
    if (reply instanceof Binary b) {
      return RawResponse.of(b.status(), b.headers(), b.body());
    }
    if (reply instanceof Failure f) {
      throw transportFailure(f.word());
    }
    CompletableFuture<RawResponse> never = new CompletableFuture<>();
    try {
      return never.get(HANG_LIMIT_SECONDS, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      never.cancel(true);
      Thread.currentThread().interrupt();
      throw new CancellationException("interrupted while waiting for the response");
    } catch (ExecutionException | TimeoutException e) {
      throw new AssertionError("a hung in-memory request was never interrupted", e);
    }
  }

  @Override
  public CompletableFuture<RawResponse> sendAsync(PreparedRequest request, SendOptions options) {
    calls.incrementAndGet();
    CompletableFuture<RawResponse> result = new CompletableFuture<>();
    executor.execute(
        () -> {
          if (result.isDone()) {
            return; // cancelled before it was handed over: nothing is sent
          }
          if (closed) {
            result.completeExceptionally(new ConfigurationException(JdkTransport.CLOSED_MESSAGE));
            return;
          }
          try {
            Reply reply = take(request, options);
            if (reply instanceof Failure f && f.word().equals("pool_timeout")) {
              result.completeExceptionally(transportFailure(f.word()));
              return;
            }
            if (reply instanceof Refusal r) {
              result.completeExceptionally(r.error());
              return;
            }
            options.onSent().run();
            afterSent.run();
            awaitGate();
            if (reply instanceof Answer a) {
              result.complete(response(a));
            } else if (reply instanceof Binary b) {
              result.complete(RawResponse.of(b.status(), b.headers(), b.body()));
            } else if (reply instanceof Failure f) {
              result.completeExceptionally(transportFailure(f.word()));
            }
            // Hang: stays pending until the caller cancels it.
          } catch (RuntimeException | Error e) {
            result.completeExceptionally(e);
          }
        });
    return result;
  }

  @Override
  public void close() {
    closed = true;
    executor.shutdown();
  }

  @Override
  public String toString() {
    return "InMemoryTransport[" + requests.size() + " requests]";
  }

  // ------------------------------------------------------------------ helpers

  private Reply take(PreparedRequest request, SendOptions options) {
    requests.add(request);
    stateChanging.add(options.stateChanging());
    synchronized (replies) {
      Reply next = replies.poll();
      if (next == null) {
        throw new AssertionError("no reply queued for request " + requests.size());
      }
      return next;
    }
  }

  private void awaitGate() {
    CountDownLatch g = gate;
    if (g == null) {
      return;
    }
    try {
      if (!g.await(HANG_LIMIT_SECONDS, TimeUnit.SECONDS)) {
        throw new AssertionError("held async answer never released");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted while holding an answer", e);
    }
  }

  private static RawResponse response(Answer a) {
    return new RawResponse(a.status(), a.headers(), a.body());
  }

  /**
   * The failure the real transport reports for {@code word}: the JDK exception that kind comes
   * from, classified by {@code FailureKinds} ({@code write_timeout} has no JDK exception of its
   * own).
   */
  public static TransportFailure transportFailure(String word) {
    return switch (word) {
      case "pool_timeout" -> TransportFailure.of(new TimeoutException(), Phase.POOL);
      case "connect_error" ->
          TransportFailure.of(new ConnectException("Connection refused"), Phase.SENT);
      case "connect_timeout" ->
          TransportFailure.of(new HttpConnectTimeoutException("connect timed out"), Phase.SENT);
      case "read_timeout" ->
          TransportFailure.of(new HttpTimeoutException("request timed out"), Phase.SENT);
      case "write_timeout" ->
          new TransportFailure(Kind.WRITE_TIMEOUT, true, "HttpTimeoutException", null);
      case "connection_reset" ->
          TransportFailure.of(new SocketException("Connection reset"), Phase.SENT);
      case "remote_protocol_error" ->
          TransportFailure.of(new ProtocolException("Invalid status line"), Phase.SENT);
      case "decoding_error" -> TransportFailure.of(new MalformedInputException(1), Phase.SENT);
      case "hook_exception" ->
          TransportFailure.of(new IllegalStateException("raised by a hook"), Phase.SENT);
      case "hook_sdk_error" ->
          TransportFailure.of(
              new ServerException("Hook failed: HTTP 500", "Hook", 500, null, null, null),
              Phase.SENT);
      default -> throw new IllegalArgumentException("unknown failure word: " + word);
    };
  }
}
