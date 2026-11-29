package in.tradesmartonline.sdk.impl.endpoints;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.impl.models.ModelSupport;
import in.tradesmartonline.sdk.impl.models.ParseContext;
import in.tradesmartonline.sdk.impl.models.Specs;
import in.tradesmartonline.sdk.models.OptionContract;
import in.tradesmartonline.sdk.models.Quote;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The async snapshot's fan-out (sdk-behaviour.md §11.4, "async cancels the remaining quotes first")
 * at its seams: once a fatal error has stopped the fan-out, no further quote is started, and every
 * quote started before is cancelled before the result fails. In this package to reach {@link
 * SnapshotFanOut}'s quote-starter seam.
 */
@Timeout(30)
class SnapshotFanOutTest {

  private static List<OptionContract> contracts(int n) {
    List<OptionContract> out = new ArrayList<>();
    for (int i = 1; i <= n; i++) {
      out.add(
          ModelSupport.parse(
              Specs.OPTION_CONTRACT,
              Map.of("exch", "NFO", "token", "t" + i, "optt", "CE", "strprc", "" + (100 + i)),
              ParseContext.defaults()));
    }
    return out;
  }

  private static Quote quote() {
    return ModelSupport.parse(
        Specs.QUOTE, Map.of("stat", "Ok", "lp", "1.00"), ParseContext.defaults());
  }

  private static AuthenticationException fatal() {
    return new AuthenticationException(
        "GetQuotes failed: synthetic session expired", "GetQuotes", 401, null, null, null);
  }

  private static OptionChainSnapshot assemble(List<OptionContract> chain, List<?> quotes) {
    return new OptionChainSnapshot(
        "NFO",
        "S1",
        OffsetDateTime.of(2026, 11, 20, 10, 0, 0, 0, ZoneOffset.UTC),
        List.of(),
        List.of());
  }

  /**
   * A quote reserved by one thread (t11, after t1 finished) while another thread's quote (t2) fails
   * fatally: the start of t11 must not complete after the result has failed (it is either refused,
   * or started and registered before the stop so the stop cancels it first).
   */
  @RepeatedTest(20)
  void noQuoteStartsAfterAFatalErrorOnAnotherThreadHasFailedTheResult() throws Exception {
    Map<String, CompletableFuture<Quote>> started = new ConcurrentHashMap<>();
    List<String> afterFailure = new CopyOnWriteArrayList<>();
    CompletableFuture<SnapshotFanOut> self = new CompletableFuture<>();
    SnapshotFanOut fan =
        new SnapshotFanOut(
            token -> {
              SnapshotFanOut me = self.join();
              if (token.equals("t11")) {
                // Between the reservation of t11 and its start: t2 fails fatally elsewhere.
                Thread other =
                    new Thread(() -> started.get("t2").completeExceptionally(fatal()), "fatal");
                other.start();
                try {
                  other.join(300); // with the start inside the fan-out's lock this times out
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              }
              if (me.result.isDone()) {
                afterFailure.add(token); // this start would complete after the error went out
              }
              CompletableFuture<Quote> call = new CompletableFuture<>();
              started.put(token, call);
              return call;
            },
            SnapshotFanOutTest::assemble);
    self.complete(fan);
    List<Boolean> doneWhenFailed = new CopyOnWriteArrayList<>();
    // Runs on the thread that fails the result, right after it does; waited for below.
    CompletableFuture<Void> observed =
        fan.result.handle(
            (r, e) -> {
              started.values().forEach(c -> doneWhenFailed.add(c.isDone()));
              return null;
            });

    fan.start(contracts(12));
    assertThat(started.keySet()).hasSize(10);
    started.get("t1").complete(quote()); // t1 finishes: t11 is reserved and started

    Throwable error = failure(fan.result);
    observed.get(10, TimeUnit.SECONDS);
    assertThat(error).isInstanceOf(AuthenticationException.class);
    assertThat(afterFailure).as("quotes started after the result failed").isEmpty();
    assertThat(doneWhenFailed)
        .as("every started quote is done when the result fails")
        .isNotEmpty()
        .containsOnly(true);
    assertThat(started.get("t11")).isCancelled();
    assertThat(started).doesNotContainKey("t12");
  }

  /** A quote that fails to start stops the fan-out: no later contract of the same wave starts. */
  @Test
  void aQuoteThatFailsToStartStopsTheRestOfTheWave() throws Exception {
    List<String> starts = new CopyOnWriteArrayList<>();
    Map<String, CompletableFuture<Quote>> started = new ConcurrentHashMap<>();
    IllegalStateException broken = new IllegalStateException("synthetic start failure");
    SnapshotFanOut fan =
        new SnapshotFanOut(
            token -> {
              starts.add(token);
              if (token.equals("t3")) {
                throw broken;
              }
              CompletableFuture<Quote> call = new CompletableFuture<>();
              started.put(token, call);
              return call;
            },
            SnapshotFanOutTest::assemble);
    fan.start(contracts(12));

    assertThat(failure(fan.result)).isSameAs(broken);
    assertThat(starts).containsExactly("t1", "t2", "t3");
    assertThat(started.values()).hasSize(2).allMatch(CompletableFuture::isCancelled);
  }

  private static Throwable failure(CompletableFuture<?> future) throws Exception {
    try {
      future.get(10, TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      return e.getCause();
    }
    throw new AssertionError("the result did not fail");
  }
}
