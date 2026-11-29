package in.tradesmartonline.sdk.impl.call;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.impl.stream.StreamFactories;
import in.tradesmartonline.sdk.stream.AsyncTradeSmartStream;
import in.tradesmartonline.sdk.stream.TradeSmartStream;
import in.tradesmartonline.sdk.testing.OfflineBroker;
import org.junit.jupiter.api.Test;

/**
 * The registration seams that let the offline broker build clients and streams: the first
 * registration stays, and a second, different one is refused instead of being silently ignored.
 */
class ClientFactoriesTest {

  private static void initialise(Class<?> type) throws ClassNotFoundException {
    Class.forName(type.getName(), true, type.getClassLoader());
  }

  @Test
  void aSecondDifferentClientRegistrationIsRefusedAndTheFirstStays() throws Exception {
    initialise(TradeSmart.class);
    initialise(AsyncTradeSmart.class);
    assertThatThrownBy(() -> ClientFactories.registerSync((id, options, wiring) -> null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("TradeSmart");
    assertThatThrownBy(() -> ClientFactories.registerAsync((id, options, wiring) -> null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("AsyncTradeSmart");
    try (OfflineBroker broker = new OfflineBroker();
        TradeSmart client = broker.client();
        AsyncTradeSmart async = broker.asyncClient()) {
      assertThat(client.orders()).isEmpty();
      assertThat(async.orders().join()).isEmpty();
    }
  }

  @Test
  void aSecondDifferentStreamRegistrationIsRefused() throws Exception {
    initialise(TradeSmartStream.class);
    initialise(AsyncTradeSmartStream.class);
    assertThatThrownBy(
            () ->
                StreamFactories.registerSync(
                    (credentials, config, listener, owner, scriptMaster) -> null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("TradeSmartStream");
    assertThatThrownBy(
            () ->
                StreamFactories.registerAsync(
                    (credentials, options, config, owner, scriptMaster) -> null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("AsyncTradeSmartStream");
  }
}
