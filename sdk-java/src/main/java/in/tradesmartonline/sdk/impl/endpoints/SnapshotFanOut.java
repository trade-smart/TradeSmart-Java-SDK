package in.tradesmartonline.sdk.impl.endpoints;

import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;
import in.tradesmartonline.sdk.models.OptionContract;
import in.tradesmartonline.sdk.models.Quote;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * The quotes of one async chain snapshot (sdk-behaviour.md §11.4): at most {@value
 * DerivedEndpoints#MAX_QUOTES_IN_FLIGHT} in flight. The first error that is not specific to one
 * contract stops the fan-out, cancels every quote in flight and only then fails {@link #result}.
 * The quote starter and the assembly are seams (the production ones call the engine and build the
 * snapshot). Not API.
 */
@SuppressWarnings("UndefinedEquals") // CompletableFuture keeps Object's identity equals
final class SnapshotFanOut {

  /** The snapshot, or the first error that is not contract-specific. */
  final CompletableFuture<OptionChainSnapshot> result = new CompletableFuture<>();

  private final Function<String, CompletableFuture<Quote>> startQuote;
  private final BiFunction<List<OptionContract>, List<@Nullable Quote>, OptionChainSnapshot>
      assemble;
  private final Object lock = new Object();
  private List<OptionContract> contracts = List.of(); // guarded by lock
  private @Nullable Quote[] quotes = new Quote[0]; // guarded by lock
  private final Set<CompletableFuture<Quote>> inFlight = new HashSet<>(); // guarded by lock
  private int next; // guarded by lock
  private int active; // quotes started and not finished; guarded by lock
  private int done; // guarded by lock
  private boolean stopped; // guarded by lock

  /**
   * A fan-out.
   *
   * @param startQuote starts the quote of a token (only dispatches; never waits)
   * @param assemble builds the snapshot from the contracts and their quotes ({@code null}: none)
   */
  SnapshotFanOut(
      Function<String, CompletableFuture<Quote>> startQuote,
      BiFunction<List<OptionContract>, List<@Nullable Quote>, OptionChainSnapshot> assemble) {
    this.startQuote = startQuote;
    this.assemble = assemble;
  }

  void start(List<OptionContract> chain) {
    synchronized (lock) {
      contracts = chain;
      quotes = new Quote[chain.size()];
    }
    launch();
  }

  /** A quote started by {@link #launch} and registered in flight. */
  private record Started(int at, CompletableFuture<Quote> call) {}

  /**
   * Starts quotes up to the limit; completes the result once every contract is done.
   *
   * <p>Each quote is started and registered in flight inside the lock, and only while the fan-out
   * is not stopped: once a fatal error (or an outside completion) has stopped it, no quote starts,
   * and every quote started before is in flight, so the stop cancels it before the result fails.
   * Starting only dispatches (the engine's async call), so the lock is never held across I/O. A
   * quote that fails to start stops the fan-out at once (the rest of the wave is not started).
   */
  @SuppressWarnings("FutureReturnValueIgnored") // the whenComplete stages only report back
  private void launch() {
    List<Started> started = new ArrayList<>();
    @Nullable Throwable startFailure = null;
    List<CompletableFuture<Quote>> cancel = List.of();
    boolean finished;
    synchronized (lock) {
      while (!stopped
          && active < DerivedEndpoints.MAX_QUOTES_IN_FLIGHT
          && next < contracts.size()) {
        int at = next++;
        String token = contracts.get(at).token();
        if (token == null || token.isEmpty()) {
          done++; // no quote without a token: it goes to missing
          continue;
        }
        CompletableFuture<Quote> call;
        try {
          call = startQuote.apply(token);
        } catch (RuntimeException | Error e) {
          startFailure = e;
          cancel = stopLocked();
          break;
        }
        active++;
        inFlight.add(call);
        started.add(new Started(at, call));
      }
      finished = !stopped && started.isEmpty() && done == contracts.size();
      if (finished) {
        stopped = true;
      }
    }
    if (startFailure != null) {
      cancelAll(cancel);
      result.completeExceptionally(startFailure);
      return;
    }
    for (Started s : started) {
      // Registered outside the lock: a call already complete (or cancelled by a stop meanwhile)
      // reports at once; finish() ignores a call that is no longer in flight.
      s.call().whenComplete((quote, error) -> finish(s.at(), s.call(), quote, error));
    }
    if (finished) {
      List<OptionContract> chain;
      List<@Nullable Quote> fetched;
      synchronized (lock) {
        chain = contracts;
        fetched = Arrays.asList(quotes.clone());
      }
      try {
        result.complete(assemble.apply(chain, fetched));
      } catch (RuntimeException | Error e) {
        result.completeExceptionally(e);
      }
    }
  }

  private void finish(
      int at, CompletableFuture<Quote> call, @Nullable Quote quote, @Nullable Throwable error) {
    Throwable cause = error == null ? null : DerivedEndpoints.unwrap(error);
    @Nullable List<CompletableFuture<Quote>> cancel;
    synchronized (lock) {
      if (!inFlight.remove(call)) {
        return; // stopped: cancelled by stop(), or the result is already decided
      }
      active--;
      if (cause == null || DerivedEndpoints.isContractQuoteFailure(cause)) {
        quotes[at] = quote; // null after a contract-specific failure: missing
        done++;
        cancel = null;
      } else {
        cancel = stopLocked(); // in the same lock: no other quote starts after the error
      }
    }
    if (cancel == null) {
      launch();
      return;
    }
    cancelAll(cancel);
    result.completeExceptionally(Objects.requireNonNull(cause));
  }

  /**
   * Stops: cancels every quote in flight, starts no more, then fails the result with {@code error}
   * ({@code null}: the result was completed from outside).
   */
  void stop(@Nullable Throwable error) {
    List<CompletableFuture<Quote>> cancel;
    synchronized (lock) {
      if (stopped) {
        return;
      }
      cancel = stopLocked();
    }
    cancelAll(cancel);
    if (error != null) {
      result.completeExceptionally(error);
    }
  }

  /** Marks the fan-out stopped and takes the quotes in flight (to cancel); hold the lock. */
  private List<CompletableFuture<Quote>> stopLocked() {
    stopped = true;
    List<CompletableFuture<Quote>> cancel = new ArrayList<>(inFlight);
    inFlight.clear();
    return cancel;
  }

  private static void cancelAll(List<CompletableFuture<Quote>> calls) {
    for (CompletableFuture<Quote> call : calls) {
      call.cancel(true);
    }
  }
}
