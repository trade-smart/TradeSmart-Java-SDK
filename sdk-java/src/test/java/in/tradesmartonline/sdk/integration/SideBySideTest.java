package in.tradesmartonline.sdk.integration;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.impl.transport.PreparedRequest;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** A production client and a sandbox client in one process do not mix. */
class SideBySideTest {

  private static final Path FIXTURE =
      Path.of("..", "specifications", "test-fixtures", "user_details_success.json");

  @Test
  void productionAndSandboxClientsSideBySide() throws Exception {
    String reply = Files.readString(FIXTURE, StandardCharsets.UTF_8);
    Harness productionHarness = new Harness();
    Harness sandboxHarness = new Harness();
    productionHarness.transport.reply(InMemoryTransport.ok(reply));
    sandboxHarness.transport.reply(InMemoryTransport.ok(reply));
    try (TradeSmart production =
            TestClients.sync(
                "PRODID1",
                TradeSmart.Options.builder().accessToken("production-token-1").build(),
                productionHarness.wiring());
        TradeSmart sandbox =
            TestClients.sync(
                "SANDID1",
                TradeSmart.Options.builder()
                    .accessToken("sandbox-token-1")
                    .config(ClientConfig.builder().apiEnvironment(ApiEnvironment.SANDBOX).build())
                    .build(),
                sandboxHarness.wiring())) {
      production.profile();
      sandbox.profile();

      assertThat(production.apiEnvironment()).isEqualTo(ApiEnvironment.PRODUCTION);
      assertThat(sandbox.apiEnvironment()).isEqualTo(ApiEnvironment.SANDBOX);
      PreparedRequest seenByProduction = productionHarness.transport.requests().get(0);
      PreparedRequest seenBySandbox = sandboxHarness.transport.requests().get(0);
      assertThat(productionHarness.transport.count()).isEqualTo(1);
      assertThat(sandboxHarness.transport.count()).isEqualTo(1);
      assertThat(seenByProduction.uri().toString())
          .startsWith(ClientConfig.defaults().baseUrl())
          .doesNotStartWith(ClientConfig.SANDBOX_BASE_URL);
      assertThat(seenBySandbox.uri().toString()).startsWith(ClientConfig.SANDBOX_BASE_URL);
      assertThat(seenByProduction.headers())
          .containsEntry("Authorization", "Bearer production-token-1");
      assertThat(seenBySandbox.headers()).containsEntry("Authorization", "Bearer sandbox-token-1");
    }
  }
}
