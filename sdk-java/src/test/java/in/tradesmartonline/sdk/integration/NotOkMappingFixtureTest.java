package in.tradesmartonline.sdk.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.errors.APIException;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.NotFoundException;
import in.tradesmartonline.sdk.errors.OrderRejectedException;
import in.tradesmartonline.sdk.impl.call.Classifier;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.call.RateLimiter;
import in.tradesmartonline.sdk.impl.call.Sleeper;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.json.JsonWriter;
import in.tradesmartonline.sdk.params.Expect;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.LoopbackServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The shared {@code specifications/test-fixtures/errors.json} bodies, each mapped to its exception
 * class: by the response classifier with the Python SDK's cases (its {@code test_codec.py}), and
 * end to end on both clients against a loopback server (its integration tests: an expired token and
 * session on a read, a rejected cancel, "no data" on a list read and a search with no match).
 */
@Timeout(60)
class NotOkMappingFixtureTest {

  private static final Path FIXTURES = Path.of("..", "specifications", "test-fixtures");

  /** The named bodies of {@code errors.json}. */
  private static final Map<?, ?> ERRORS = errors();

  private static Map<?, ?> errors() {
    try {
      return (Map<?, ?>)
          JsonReader.parse(
              Files.readString(FIXTURES.resolve("errors.json"), StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Map<?, ?> body(String name) {
    Map<?, ?> body = (Map<?, ?>) ERRORS.get(name);
    assertThat(body).as(name).isNotNull();
    return body;
  }

  private static String text(String name) {
    return JsonWriter.write(body(name));
  }

  private static String emsg(String name) {
    return (String) body(name).get("emsg");
  }

  // ------------------------------------------------------------------ the classifier

  static Stream<Arguments> classified() {
    return Stream.of(
        Arguments.of("invalid_token", 200, false, AuthenticationException.class),
        Arguments.of("session_expired", 401, false, AuthenticationException.class),
        Arguments.of("order_reject", 200, true, OrderRejectedException.class),
        Arguments.of("order_reject", 200, false, APIException.class),
        Arguments.of("search_no_data", 404, false, NotFoundException.class));
  }

  @ParameterizedTest(name = "{0} HTTP {1} state-changing={2}")
  @MethodSource("classified")
  void eachErrorBodyMapsToItsExceptionClass(
      String name, int status, boolean stateChanging, Class<? extends APIException> type) {
    Classifier.Classified result =
        Classifier.classify("X", status, text(name), stateChanging, Expect.OBJECT, false, null);
    assertThat(result).isInstanceOf(Classifier.Failed.class);
    APIException error = (APIException) ((Classifier.Failed) result).error();
    assertThat(error).isExactlyInstanceOf(type);
    assertThat(error.emsg()).isEqualTo(emsg(name));
    assertThat(error.httpStatus()).isEqualTo(status);
  }

  @Test
  void theRequestTimeIsKept() {
    Classifier.Classified result =
        Classifier.classify("X", 200, text("invalid_token"), false, Expect.OBJECT, false, null);
    APIException error = (APIException) ((Classifier.Failed) result).error();
    assertThat(error.requestTime()).isEqualTo(body("invalid_token").get("request_time"));
  }

  @Test
  void noDataIsEmptyOnlyWhenAllowed() {
    assertThat(
            Classifier.classify("OrderBook", 200, text("no_data"), false, Expect.LIST, true, null))
        .isInstanceOf(Classifier.Empty.class);
    Classifier.Classified refused =
        Classifier.classify("OrderBook", 200, text("no_data"), false, Expect.LIST, false, null);
    assertThat(((Classifier.Failed) refused).error()).isExactlyInstanceOf(APIException.class);
  }

  // ------------------------------------------------------------------ both clients, end to end

  private final Harness h = new Harness();
  private volatile LoopbackServer.Answer answer = new LoopbackServer.Answer(200, "{}");
  private LoopbackServer server;
  private TradeSmart sync;
  private AsyncTradeSmart async;

  @BeforeEach
  void start() throws IOException {
    server = new LoopbackServer(request -> answer);
    ClientConfig config = ClientConfig.builder().baseUrl(server.baseUrl()).build();
    TradeSmart.Options options =
        TradeSmart.Options.builder().accessToken("synthetic-token").config(config).build();
    // The real JDK transport (null) with the harness's capturing loggers.
    ClientCore.Wiring wiring =
        new ClientCore.Wiring(
            null,
            Clock.systemUTC(),
            RateLimiter.monotonicClock(),
            Sleeper.system(),
            h.orders.log(),
            h.transportLog.log(),
            h.root.log());
    sync = TestClients.sync("TEST123", options, wiring);
    async = TestClients.async("TEST123", options, wiring);
  }

  @AfterEach
  void stop() {
    sync.close();
    async.close();
    server.close();
  }

  /** Answers every request with the named body and status. */
  private void answer(String name, int status) {
    answer = new LoopbackServer.Answer(status, text(name));
  }

  /** The exception each client throws for one call; asserts both are of {@code type}. */
  private <T> void throwsOnBoth(
      Class<? extends APIException> type,
      String name,
      Function<TradeSmart, T> blocking,
      Function<AsyncTradeSmart, CompletableFuture<T>> future) {
    assertThatThrownBy(() -> blocking.apply(sync))
        .isExactlyInstanceOf(type)
        .satisfies(e -> assertThat(((APIException) e).emsg()).isEqualTo(emsg(name)));
    assertThatThrownBy(() -> future.apply(async).get(10, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .cause()
        .isExactlyInstanceOf(type)
        .satisfies(e -> assertThat(((APIException) e).emsg()).isEqualTo(emsg(name)));
  }

  @Test
  void anInvalidTokenOnAReadIsAnAuthenticationErrorOnBothClients() {
    answer("invalid_token", 200);
    throwsOnBoth(
        AuthenticationException.class, "invalid_token", c -> c.margins(), c -> c.margins());
  }

  @Test
  void anExpiredSessionOnAReadIsAnAuthenticationErrorOnBothClients() {
    answer("session_expired", 401);
    throwsOnBoth(
        AuthenticationException.class, "session_expired", c -> c.margins(), c -> c.margins());
  }

  @Test
  void aRejectedCancelIsAnOrderRejectionOnBothClients() {
    answer("order_reject", 200);
    throwsOnBoth(
        OrderRejectedException.class,
        "order_reject",
        c -> c.cancelOrder("123"),
        c -> c.cancelOrder("123"));
    assertThat(server.seen).as("a rejection is not resent").hasSize(2);
  }

  @Test
  void noDataOnAListReadIsAnEmptyListOnBothClients() throws Exception {
    answer("no_data", 200);
    assertThat(sync.positions()).isEmpty();
    assertThat(async.positions().get(10, TimeUnit.SECONDS)).isEmpty();
  }

  @Test
  void aSearchWithNoMatchIsAnEmptyListOnBothClients() throws Exception {
    answer("search_no_data", 404);
    assertThat(sync.searchInstruments("zzzz")).isEmpty();
    assertThat(async.searchInstruments("zzzz").get(10, TimeUnit.SECONDS)).isEmpty();
  }
}
