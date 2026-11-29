package in.tradesmartonline.sdk.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.NetworkException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.call.RateLimiter;
import in.tradesmartonline.sdk.impl.call.Sleeper;
import in.tradesmartonline.sdk.models.Quote;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.LoopbackServer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The REST response-size cap ({@code ClientConfig.maxResponseBytes}): a body longer than the cap is
 * abandoned while it is read. On a state-changing call the request may have been executed, so the
 * outcome is unknown and never resent; on a read it is a {@link NetworkException}, as any other
 * failure while reading the body.
 */
@Timeout(60)
class ResponseSizeLimitTest {

  private static final Path FIXTURES = Path.of("..", "specifications", "test-fixtures");

  @TempDir Path dir;

  private final Harness h = new Harness();
  private @Nullable LoopbackServer server;
  private @Nullable TradeSmart sync;
  private @Nullable AsyncTradeSmart async;

  @AfterEach
  void stop() {
    if (sync != null) {
      sync.close();
    }
    if (async != null) {
      async.close();
    }
    if (server != null) {
      server.close();
    }
  }

  /** Starts a server answering {@code body} and both clients with {@code maxResponseBytes}. */
  private void start(String body, int maxResponseBytes) throws IOException {
    start(body, maxResponseBytes, 0);
  }

  /** As {@link #start(String, int)}, with {@code maxRetries} read retries. */
  private void start(String body, int maxResponseBytes, int maxRetries) throws IOException {
    LoopbackServer s = LoopbackServer.answering(200, body);
    server = s;
    ClientConfig config =
        ClientConfig.builder()
            .baseUrl(s.baseUrl())
            .maxRetries(maxRetries)
            .backoffBase(0.01)
            .backoffCap(0.01)
            .maxResponseBytes(maxResponseBytes)
            .build();
    TradeSmart.Options options =
        TradeSmart.Options.builder().accessToken("synthetic-token").config(config).build();
    ClientCore.Wiring wiring =
        new ClientCore.Wiring(
            null, // the real JDK transport
            Clock.systemUTC(),
            RateLimiter.monotonicClock(),
            Sleeper.system(),
            h.orders.log(),
            h.transportLog.log(),
            h.root.log());
    sync = TestClients.sync("TEST123", options, wiring);
    async = TestClients.async("TEST123", options, wiring);
  }

  private static String fixture(String name) throws IOException {
    return Files.readString(FIXTURES.resolve(name), StandardCharsets.UTF_8);
  }

  /** A JSON object of {@code size} bytes. */
  private static String padded(int size) {
    String head = "{\"stat\":\"Ok\",\"norenordno\":\"26111000000001\",\"pad\":\"";
    return head + "x".repeat(size - head.length() - 2) + "\"}";
  }

  private static PlaceOrderParams order() {
    return PlaceOrderParams.builder()
        .exchange(Exchange.NSE)
        .tradingsymbol("INFY-EQ")
        .quantity(1)
        .transactionType(TransactionType.BUY)
        .product(Product.CNC)
        .orderType(OrderType.LIMIT)
        .price("1500")
        .build();
  }

  @Test
  void oversizedRestBodyIsUnknownForWritesAndErrorForReads() throws Exception {
    start(padded(4096), 1024);
    TradeSmart s = sync;
    AsyncTradeSmart a = async;
    LoopbackServer srv = server;
    assertThat(s).isNotNull();
    assertThat(a).isNotNull();
    assertThat(srv).isNotNull();

    // The messages name the setting and its value, never the body.
    String limit = "the response body exceeded max_response_bytes (1024 bytes)";
    assertThatThrownBy(() -> s.placeOrder(order()))
        .isInstanceOf(OrderStatusUnknownException.class)
        .hasMessageContaining("PlaceOrder")
        .hasMessageContaining(limit)
        .hasMessageNotContaining("xxxx")
        .hasMessageNotContaining("26111000000001");
    assertThat(srv.seen).hasSize(1); // never resent
    assertThatThrownBy(() -> a.placeOrder(order()).get(10, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .cause()
        .isInstanceOf(OrderStatusUnknownException.class)
        .hasMessageContaining(limit);
    assertThat(srv.seen).hasSize(2);

    assertThatThrownBy(() -> s.quote(Exchange.NSE, "11536"))
        .isInstanceOf(TradeSmartException.class)
        .isInstanceOf(NetworkException.class)
        .hasMessage("GetQuotes: " + limit + "; not retried")
        .hasMessageNotContaining("xxxx");
    assertThatThrownBy(() -> a.quote(Exchange.NSE, "11536").get(10, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .cause()
        .isInstanceOf(NetworkException.class)
        .hasMessage("GetQuotes: " + limit + "; not retried");
  }

  @Test
  void anOversizedReadIsAttemptedOnceEvenWithRetries() throws Exception {
    // The same body would come again: not transient, so never retried.
    start(padded(4096), 1024, 2);
    TradeSmart s = sync;
    AsyncTradeSmart a = async;
    LoopbackServer srv = server;
    assertThat(s).isNotNull();
    assertThat(a).isNotNull();
    assertThat(srv).isNotNull();
    assertThatThrownBy(() -> s.quote(Exchange.NSE, "11536")).isInstanceOf(NetworkException.class);
    assertThat(srv.seen).hasSize(1);
    assertThatThrownBy(() -> a.quote(Exchange.NSE, "11536").get(10, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .cause()
        .isInstanceOf(NetworkException.class);
    assertThat(srv.seen).hasSize(2);
  }

  @Test
  void aBodyOfExactlyTheCapIsRead() throws Exception {
    String quote = fixture("get_quotes_success.json");
    start(quote, quote.getBytes(StandardCharsets.UTF_8).length);
    TradeSmart s = sync;
    assertThat(s).isNotNull();
    Quote q = s.quote(Exchange.NSE, "11536");
    assertThat(q).isNotNull();
  }

  @Test
  void anOversizedDownloadIsANetworkError() throws Exception {
    LoopbackServer s = LoopbackServer.answering(200, "x".repeat(4096));
    server = s;
    ClientConfig config =
        ClientConfig.builder()
            .scriptMasterBaseUrl(s.baseUrl())
            .instrumentsDir(dir.toString())
            .maxResponseBytes(1024)
            .build();
    try (TradeSmart client =
        TestClients.sync(
            "TEST123",
            TradeSmart.Options.builder().accessToken("synthetic-token").config(config).build(),
            new ClientCore.Wiring(
                null,
                Clock.systemUTC(),
                RateLimiter.monotonicClock(),
                Sleeper.system(),
                h.orders.log(),
                h.transportLog.log(),
                h.root.log()))) {
      assertThatThrownBy(() -> client.downloadInstruments(Exchange.NSE))
          .isInstanceOf(NetworkException.class);
    }
  }

  @Test
  void theCapDefaultsTo64MiBAndMustBePositive() {
    assertThat(ClientConfig.defaults().maxResponseBytes()).isEqualTo(64 * 1024 * 1024);
    assertThat(ClientConfig.fromMap(Map.of("max_response_bytes", 2048)).maxResponseBytes())
        .isEqualTo(2048);
    for (int bad : new int[] {0, -1}) {
      assertThatThrownBy(() -> ClientConfig.builder().maxResponseBytes(bad).build())
          .isInstanceOf(ConfigurationException.class)
          .hasMessage("max_response_bytes must be an integer >= 1");
    }
    assertThat(ClientConfig.defaults().toString()).contains("max_response_bytes=67108864");
  }
}
