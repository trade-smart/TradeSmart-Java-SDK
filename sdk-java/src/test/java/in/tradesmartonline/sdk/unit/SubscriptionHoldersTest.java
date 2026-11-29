package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.errors.SubscriptionLimitException;
import in.tradesmartonline.sdk.impl.stream.Subscriptions;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * The holder table of {@link Subscriptions} (sdk-behaviour.md §9.4): the client and each live chain
 * hold touchline keys; the limit and the replay use the union of every holder's keys, each once.
 */
class SubscriptionHoldersTest {

  private static List<String> keys(int fromInclusive, int toExclusive) {
    return IntStream.range(fromInclusive, toExclusive).mapToObj(i -> "NFO|" + i).toList();
  }

  @Test
  void capacityCountsSharedKeysOnce() {
    Subscriptions registry = new Subscriptions();
    Object chainA = new Object();
    registry.ensureCapacity(keys(0, 600), List.of());
    registry.addClientTouchline(keys(0, 600));
    registry.ensureCapacity(keys(300, 900), List.of()); // 300 shared: 900 distinct
    assertThat(registry.acquire(chainA, keys(300, 900))).containsExactlyElementsOf(keys(600, 900));
    String before = registry.replay("U1").get(0);

    assertThatThrownBy(() -> registry.ensureCapacity(keys(850, 1001), List.of()))
        .isInstanceOf(SubscriptionLimitException.class)
        .hasMessage("Subscription limit exceeded: 1001 > 1000 per connection");
    assertThat(registry.heldBy(chainA)).containsExactlyInAnyOrderElementsOf(keys(300, 900));
    assertThat(registry.isHeld(keys(900, 901).get(0))).isFalse();
    assertThat(registry.replay("U1")).containsExactly(before);

    registry.ensureCapacity(keys(850, 1000), List.of()); // exactly 1000
    registry.ensureCapacity(List.of(), keys(0, 100)); // depth counts on its own: 1000 is full
    assertThatThrownBy(() -> registry.ensureCapacity(List.of(), keys(0, 101)))
        .isInstanceOf(SubscriptionLimitException.class)
        .hasMessage("Subscription limit exceeded: 1001 > 1000 per connection");
  }

  @Test
  void replayIsTheSortedUnion() {
    Subscriptions registry = new Subscriptions();
    Object chain = new Object();
    registry.addClientTouchline(List.of("NFO|3", "NFO|1"));
    assertThat(registry.acquire(chain, List.of("NFO|2", "NFO|3"))).containsExactly("NFO|2");
    assertThat(registry.replay("U1")).containsExactly("{\"t\":\"t\",\"k\":\"NFO|1#NFO|2#NFO|3\"}");

    assertThat(registry.removeClientTouchline(List.of("NFO|1", "NFO|3"))).containsExactly("NFO|1");
    assertThat(registry.replay("U1")).containsExactly("{\"t\":\"t\",\"k\":\"NFO|2#NFO|3\"}");
    assertThat(registry.isHeld("NFO|3")).isTrue();
    assertThat(registry.clientHolds("NFO|3")).isFalse();
    assertThat(registry.delivers("NFO|3")).isFalse();
    assertThat(registry.delivers("NFO|1")).isTrue(); // no holder: late ticks are delivered

    assertThat(registry.release(chain, List.of("NFO|2", "NFO|3", "NFO|9")))
        .containsExactlyInAnyOrder("NFO|2", "NFO|3");
    assertThat(registry.replay("U1")).isEmpty();
  }

  @Test
  void dropForgetsAHolderWithoutReturningKeys() {
    Subscriptions registry = new Subscriptions();
    Object chainA = new Object();
    Object chainB = new Object();
    registry.acquire(chainA, List.of("NFO|1", "NFO|2"));
    registry.acquire(chainB, List.of("NFO|2"));
    assertThat(registry.heldBy(chainA)).containsExactlyInAnyOrder("NFO|1", "NFO|2");

    registry.drop(chainA);

    assertThat(registry.heldBy(chainA)).isEmpty();
    assertThat(registry.isHeld("NFO|1")).isFalse();
    assertThat(registry.isHeld("NFO|2")).isTrue();
    assertThat(registry.replay("U1")).containsExactly("{\"t\":\"t\",\"k\":\"NFO|2\"}");
    assertThat(registry.release(chainA, List.of("NFO|1", "NFO|2"))).isEmpty();
  }

  @Test
  void heldByIsACopy() {
    Subscriptions registry = new Subscriptions();
    Object chain = new Object();
    registry.acquire(chain, List.of("NFO|1"));
    var held = registry.heldBy(chain);
    registry.release(chain, List.of("NFO|1"));
    assertThat(held).containsExactly("NFO|1");
  }
}
