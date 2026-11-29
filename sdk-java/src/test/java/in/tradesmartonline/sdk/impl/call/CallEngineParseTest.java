package in.tradesmartonline.sdk.impl.call;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.params.RequestParams;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Each response body is parsed once: with DEBUG on, the response line's {@code stat} comes from the
 * same parse the classification uses, on both clients.
 */
class CallEngineParseTest {

  private static final RequestParams READ = RequestParams.builder().stateChanging(false).build();
  private static final TradeSmart.Options OPTIONS =
      TradeSmart.Options.builder().accessToken("synthetic-token").build();

  /** Counts the parses of {@code engine}. */
  private static AtomicInteger counted(CallEngine engine) {
    AtomicInteger parses = new AtomicInteger();
    engine.parser(
        text -> {
          parses.incrementAndGet();
          return Classifier.parse(text);
        });
    return parses;
  }

  @Test
  void debugLoggingParsesBodyOnce() throws Exception {
    Harness h = new Harness();
    h.transport.reply(
        InMemoryTransport.ok("{\"stat\":\"Ok\",\"prfname\":\"x\"}"),
        InMemoryTransport.ok("{\"stat\":\"Ok\",\"prfname\":\"x\"}"));
    try (TradeSmart sync = TestClients.sync("TEST123", OPTIONS, h.wiring());
        AsyncTradeSmart async = TestClients.async("TEST123", OPTIONS, h.wiring())) {
      AtomicInteger syncParses = counted(TestClients.core(sync).engine());
      AtomicInteger asyncParses = counted(TestClients.core(async).engine());

      assertThat(sync.request("UserDetails", Map.of(), READ)).isNotNull();
      assertThat(async.request("UserDetails", Map.of(), READ).get(10, TimeUnit.SECONDS))
          .isNotNull();

      assertThat(syncParses).hasValue(1);
      assertThat(asyncParses).hasValue(1);
    }
    List<String> lines = h.transportLog.messages("DEBUG");
    assertThat(lines)
        .filteredOn(line -> line.startsWith("POST /UserDetails -> HTTP 200 stat=Ok in "))
        .hasSize(2);
  }

  @Test
  void aBodyThatIsNotJsonLogsStatNone() throws Exception {
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.status(502, "<html>bad gateway</html>"));
    try (TradeSmart sync =
        TestClients.sync(
            "TEST123",
            TradeSmart.Options.builder()
                .accessToken("synthetic-token")
                .config(ClientConfig.builder().maxRetries(0).build())
                .build(),
            h.wiring())) {
      AtomicInteger parses = counted(TestClients.core(sync).engine());
      try {
        sync.request("UserDetails", Map.of(), READ);
      } catch (RuntimeException expected) {
        // a 502 with a body that is not JSON: the call fails
      }
      assertThat(parses).hasValue(1);
    }
    assertThat(h.transportLog.messages("DEBUG"))
        .anyMatch(line -> line.startsWith("POST /UserDetails -> HTTP 502 stat=None in "));
  }
}
