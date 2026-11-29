package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.errors.RateLimitException;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.params.RequestParams;
import in.tradesmartonline.sdk.support.FakeSleeper;
import in.tradesmartonline.sdk.support.MutableClock;
import in.tradesmartonline.sdk.testing.OfflineBroker;
import in.tradesmartonline.sdk.testing.OfflineBrokerAccess;
import in.tradesmartonline.sdk.testing.OfflineRequest;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The fixed {@code option_chain} rate group of {@code GetOptionChain} (5 per second, 60 per minute;
 * sdk-behaviour.md §3.4) and the {@code count} cap of 50 on the REST {@code optionChain} and {@code
 * optionChainSnapshot}.
 */
class OptionChainLimitTest {

  private static final String OPTION = "NIFTY27NOV26C24000";
  private static final BigDecimal STRIKE = new BigDecimal("24000");

  private final List<AutoCloseable> open = new ArrayList<>();
  private final MutableClock limiterClock = new MutableClock();

  @AfterEach
  void closeAll() throws Exception {
    for (int i = open.size() - 1; i >= 0; i--) {
      open.get(i).close();
    }
  }

  private OfflineBroker broker() {
    OfflineBroker broker = new OfflineBroker();
    open.add(broker);
    broker.addInstrument(
        OfflineBroker.Instrument.builder("NFO", "2003", OPTION)
            .lotSize(75)
            .instrument("OPTIDX")
            .expiry(LocalDate.of(2026, 11, 27))
            .strike(24000)
            .optionType("CE")
            .underlying("NIFTY")
            .build());
    return broker;
  }

  private TradeSmart client(OfflineBroker broker) {
    TradeSmart client =
        OfflineBrokerAccess.client(
            broker,
            ClientConfig.builder().rateLimitMode("raise").maxRetries(0).build(),
            limiterClock,
            new FakeSleeper(limiterClock));
    open.add(client);
    return client;
  }

  private AsyncTradeSmart asyncClient(OfflineBroker broker) {
    AsyncTradeSmart client =
        broker.asyncClient(ClientConfig.builder().rateLimitMode("raise").maxRetries(0).build());
    open.add(client);
    return client;
  }

  private static long chainRequests(OfflineBroker broker) {
    return broker.requests().stream().filter(r -> r.endpoint().equals("GetOptionChain")).count();
  }

  @Test
  void sixthOptionChainInOneSecondIsRefused() {
    OfflineBroker broker = broker();
    TradeSmart client = client(broker);
    for (int i = 0; i < 5; i++) {
      assertThat(client.optionChain("NFO", OPTION, STRIKE, 1)).isNotEmpty();
    }
    assertThatThrownBy(() -> client.optionChain("NFO", OPTION, STRIKE, 1))
        .isInstanceOf(RateLimitException.class)
        .hasMessageContaining("client-side rate limit for option_chain (5 per second)");
    assertThat(chainRequests(broker)).isEqualTo(5);
    limiterClock.advance(Duration.ofSeconds(1));
    client.optionChain("NFO", OPTION, STRIKE, 1);
    assertThat(chainRequests(broker)).isEqualTo(6);
  }

  @Test
  void sixtyFirstInOneMinuteIsRefused() {
    OfflineBroker broker = broker();
    TradeSmart client = client(broker);
    for (int i = 0; i < 60; i++) {
      client.optionChain("NFO", OPTION, STRIKE, 1);
      if (i % 5 == 4) {
        limiterClock.advance(Duration.ofSeconds(1));
      }
    }
    assertThatThrownBy(() -> client.optionChain("NFO", OPTION, STRIKE, 1))
        .isInstanceOf(RateLimitException.class)
        .hasMessageContaining("client-side rate limit for option_chain (60 per minute)");
    assertThat(chainRequests(broker)).isEqualTo(60);
  }

  @Test
  void requestGetOptionChainAnyCaseIsLimited() {
    OfflineBroker broker = broker();
    TradeSmart client = client(broker);
    Map<String, String> payload =
        Map.of("exch", "NFO", "tsym", OPTION, "strprc", "24000", "cnt", "1");
    RequestParams read = RequestParams.builder().stateChanging(false).build();
    for (int i = 0; i < 3; i++) {
      client.optionChain("NFO", OPTION, STRIKE, 1);
    }
    client.request("getoptionchain", payload, read);
    client.request(" /GETOPTIONCHAIN/ ", payload, read);
    assertThatThrownBy(() -> client.request("GetOptionChain", payload, read))
        .isInstanceOf(RateLimitException.class)
        .hasMessageContaining("option_chain (5 per second)");
    assertThat(chainRequests(broker)).isEqualTo(5); // every spelling sent as GetOptionChain
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 51})
  void countOutside1To50IsRefusedBeforeAnyRequest(int count) {
    OfflineBroker broker = broker();
    TradeSmart client = client(broker);
    AsyncTradeSmart async = asyncClient(broker);
    List<ThrowingCallable> calls =
        List.of(
            () -> client.optionChain("NFO", OPTION, STRIKE, count),
            () -> client.optionChainSnapshot("NFO", OPTION, STRIKE, count),
            () -> join(() -> async.optionChain("NFO", OPTION, STRIKE, count)),
            () -> join(() -> async.optionChainSnapshot("NFO", OPTION, STRIKE, count)));
    for (ThrowingCallable call : calls) {
      assertThatThrownBy(call)
          .isInstanceOfSatisfying(
              RequestValidationException.class,
              e -> assertThat(e.errors().get(0).loc()).containsExactly("cnt"));
    }
    assertThat(broker.requests()).extracting(OfflineRequest::endpoint).isEmpty();
  }

  @Test
  void count50IsSent() {
    OfflineBroker broker = broker();
    TradeSmart client = client(broker);
    client.optionChain("NFO", OPTION, STRIKE, 50);
    assertThat(broker.requests())
        .filteredOn(r -> r.endpoint().equals("GetOptionChain"))
        .singleElement()
        .satisfies(r -> assertThat(r.payload()).containsEntry("cnt", "50"));
  }

  @Test
  void optionChainLimitIsNotAConfigSetting() {
    assertThat(Arrays.stream(ClientConfig.Builder.class.getMethods()).map(Method::getName))
        .noneMatch(name -> name.toLowerCase(java.util.Locale.ROOT).contains("optionchain"));
  }

  /** Waits for the future the call returns (or rethrows what the call throws), unwrapped. */
  private static void join(java.util.function.Supplier<? extends java.util.concurrent.Future<?>> f)
      throws Throwable {
    try {
      f.get().get(10, TimeUnit.SECONDS);
    } catch (java.util.concurrent.ExecutionException | CompletionException e) {
      throw e.getCause() == null ? e : e.getCause();
    }
  }
}
