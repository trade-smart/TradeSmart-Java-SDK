package in.tradesmartonline.sdk.stream;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.impl.stream.StreamEngine;
import in.tradesmartonline.sdk.impl.transport.Transport;
import java.net.http.HttpClient;
import java.time.Clock;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/** Builds the stream classes with a test logger (their package-private seam). */
@SuppressWarnings("exports") // the seams take internal types; tests only
public final class TestStreams {

  private TestStreams() {}

  /** A {@link TradeSmartStream} with a plain token, logging to {@code log}. */
  public static TradeSmartStream sync(
      String clientId, String token, ClientConfig config, StreamListener listener, SdkLog log) {
    return new TradeSmartStream(
        StreamEngine.Credentials.of(clientId, token), config, listener, seams(log));
  }

  /**
   * A {@link TradeSmartStream} whose socket's {@code HttpClient.Builder} comes from {@code http}.
   */
  public static TradeSmartStream sync(
      String clientId,
      String token,
      ClientConfig config,
      StreamListener listener,
      SdkLog log,
      Supplier<HttpClient.Builder> http) {
    return new TradeSmartStream(
        StreamEngine.Credentials.of(clientId, token),
        config,
        listener,
        new StreamEngine.Seams(log, () -> 1.0, Clock.systemUTC(), http));
  }

  /** An {@link AsyncTradeSmartStream} with a plain token, logging to {@code log}. */
  public static AsyncTradeSmartStream async(
      String clientId, String token, AsyncTradeSmartStream.Options options, SdkLog log) {
    return new AsyncTradeSmartStream(
        StreamEngine.Credentials.of(clientId, token), options, seams(log));
  }

  /**
   * A {@link TradeSmartStream} with the given seams (a ticker, a script-master transport, clocks).
   */
  public static TradeSmartStream sync(
      String clientId,
      String token,
      ClientConfig config,
      StreamListener listener,
      StreamEngine.Seams seams) {
    return new TradeSmartStream(
        StreamEngine.Credentials.of(clientId, token), config, listener, seams);
  }

  /** {@link TradeSmartStream#fromEnv(ClientConfig, StreamListener)} with the given seams. */
  public static TradeSmartStream syncFromEnv(
      ClientConfig config, StreamListener listener, StreamEngine.Seams seams) {
    return TradeSmartStream.fromEnv(config, listener, seams);
  }

  /** An {@link AsyncTradeSmartStream} with the given seams. */
  public static AsyncTradeSmartStream async(
      String clientId,
      String token,
      AsyncTradeSmartStream.Options options,
      StreamEngine.Seams seams) {
    return new AsyncTradeSmartStream(StreamEngine.Credentials.of(clientId, token), options, seams);
  }

  /**
   * Seams logging to {@code log}, jitter 1.0, the wall clock {@code clock}, the monotonic {@code
   * ticker} (nanoseconds) and the stream's script-master transport ({@code null}: a real download).
   */
  public static StreamEngine.Seams seams(
      SdkLog log, Clock clock, LongSupplier ticker, @Nullable Transport scriptMaster) {
    return new StreamEngine.Seams(log, () -> 1.0, clock)
        .withTicker(ticker)
        .withScriptMaster(scriptMaster);
  }

  /**
   * Waits until every automatic chain move queued on {@code stream} so far has ended (the moves
   * thread runs them in order).
   */
  public static void flushChainMoves(TradeSmartStream stream) throws Exception {
    CompletableFuture<Void> done = new CompletableFuture<>();
    stream.chainHost().moves().execute(() -> done.complete(null));
    done.get(20, TimeUnit.SECONDS);
  }

  /**
   * Occupies the moves thread of {@code stream} until {@code release} opens (or the thread is
   * interrupted), so later moves wait in its queue.
   */
  public static void blockChainMoves(TradeSmartStream stream, CountDownLatch release)
      throws Exception {
    CountDownLatch running = new CountDownLatch(1);
    stream
        .chainHost()
        .moves()
        .execute(
            () -> {
              running.countDown();
              try {
                release.await(20, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
    if (!running.await(20, TimeUnit.SECONDS)) {
      throw new AssertionError("the moves thread never started the blocker");
    }
  }

  /** {@return how many moves wait in the queue of {@code stream}'s moves thread} */
  public static int queuedChainMoves(TradeSmartStream stream) {
    return ((ThreadPoolExecutor) stream.chainHost().moves()).getQueue().size();
  }

  /** As {@link #flushChainMoves(TradeSmartStream)} for an async stream. */
  public static void flushChainMoves(AsyncTradeSmartStream stream) throws Exception {
    CompletableFuture<Void> done = new CompletableFuture<>();
    stream.chainHost().moves().execute(() -> done.complete(null));
    done.get(20, TimeUnit.SECONDS);
  }

  /**
   * Waits until every chain update queued on {@code stream}'s {@code tradesmart-chain-callbacks}
   * thread so far has run.
   */
  public static void flushChainCallbacks(AsyncTradeSmartStream stream) throws Exception {
    CompletableFuture<Void> done = new CompletableFuture<>();
    stream.chainCallbacks().execute(() -> done.complete(null));
    done.get(20, TimeUnit.SECONDS);
  }

  /** As {@link #blockChainMoves(TradeSmartStream, CountDownLatch)} for an async stream. */
  public static void blockChainMoves(AsyncTradeSmartStream stream, CountDownLatch release)
      throws Exception {
    CountDownLatch running = new CountDownLatch(1);
    stream
        .chainHost()
        .moves()
        .execute(
            () -> {
              running.countDown();
              try {
                release.await(20, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
    if (!running.await(20, TimeUnit.SECONDS)) {
      throw new AssertionError("the moves thread never started the blocker");
    }
  }

  /** {@return how many moves wait in the queue of {@code stream}'s moves thread} */
  public static int queuedChainMoves(AsyncTradeSmartStream stream) {
    return ((ThreadPoolExecutor) stream.chainHost().moves()).getQueue().size();
  }

  /** {@return the resolved configuration of {@code stream}} */
  public static ClientConfig config(TradeSmartStream stream) {
    return stream.config();
  }

  /** {@return the resolved configuration of {@code stream}} */
  public static ClientConfig config(AsyncTradeSmartStream stream) {
    return stream.config();
  }

  /** {@return the client id and token {@code stream} connects with} */
  public static StreamEngine.Credentials credentials(TradeSmartStream stream) {
    return new StreamEngine.Credentials(stream.engine().clientId(), stream.engine().token(), null);
  }

  /** {@return the client id and token {@code stream} connects with} */
  public static StreamEngine.Credentials credentials(AsyncTradeSmartStream stream) {
    return new StreamEngine.Credentials(stream.engine().clientId(), stream.engine().token(), null);
  }

  private static StreamEngine.Seams seams(SdkLog log) {
    return new StreamEngine.Seams(log, () -> 1.0, Clock.systemUTC());
  }
}
