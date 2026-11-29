package in.tradesmartonline.sdk.unit;

import static in.tradesmartonline.sdk.stream.StreamState.AUTHENTICATING;
import static in.tradesmartonline.sdk.stream.StreamState.CLOSED;
import static in.tradesmartonline.sdk.stream.StreamState.CONNECTED;
import static in.tradesmartonline.sdk.stream.StreamState.CONNECTING;
import static in.tradesmartonline.sdk.stream.StreamState.DISCONNECTED;
import static in.tradesmartonline.sdk.stream.StreamState.RECONNECTING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.impl.stream.StateMachine;
import in.tradesmartonline.sdk.stream.StreamState;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** The stream state machine of sdk-behaviour.md §9.6. */
class StateMachineTest {

  /**
   * Every allowed transition: the happy path, a loss and its recovery, and CLOSED from anywhere.
   */
  private static final Map<StreamState, Set<StreamState>> ALLOWED =
      Map.of(
          DISCONNECTED, EnumSet.of(CONNECTING, CLOSED),
          CONNECTING, EnumSet.of(AUTHENTICATING, CLOSED),
          AUTHENTICATING, EnumSet.of(CONNECTED, CLOSED),
          CONNECTED, EnumSet.of(RECONNECTING, CLOSED),
          RECONNECTING, EnumSet.of(CONNECTED, CLOSED),
          CLOSED, EnumSet.noneOf(StreamState.class));

  /** The allowed transitions that lead to each state from DISCONNECTED. */
  private static final Map<StreamState, List<StreamState>> PATH =
      Map.of(
          DISCONNECTED, List.of(),
          CONNECTING, List.of(CONNECTING),
          AUTHENTICATING, List.of(CONNECTING, AUTHENTICATING),
          CONNECTED, List.of(CONNECTING, AUTHENTICATING, CONNECTED),
          RECONNECTING, List.of(CONNECTING, AUTHENTICATING, CONNECTED, RECONNECTING),
          CLOSED, List.of(CLOSED));

  private final List<StreamState> reported = new CopyOnWriteArrayList<>();

  private StateMachine machineIn(StreamState state) {
    StateMachine machine = new StateMachine(reported::add);
    for (StreamState step : PATH.get(state)) {
      assertThat(machine.transition(step)).isTrue();
    }
    reported.clear();
    assertThat(machine.state()).isEqualTo(state);
    return machine;
  }

  static Stream<Arguments> pairs() {
    List<Arguments> pairs = new ArrayList<>();
    for (StreamState from : StreamState.values()) {
      for (StreamState to : StreamState.values()) {
        pairs.add(Arguments.of(from, to));
      }
    }
    return pairs.stream();
  }

  @Test
  void startsDisconnectedAndReportsNothing() {
    StateMachine machine = new StateMachine(reported::add);
    assertThat(machine.state()).isEqualTo(DISCONNECTED);
    assertThat(reported).isEmpty();
  }

  @Test
  void theFullLifecycleIsReportedOnceEach() {
    StateMachine machine = new StateMachine(reported::add);
    for (StreamState step :
        List.of(CONNECTING, AUTHENTICATING, CONNECTED, RECONNECTING, CONNECTED, CLOSED)) {
      assertThat(machine.transition(step)).isTrue();
    }
    assertThat(reported)
        .containsExactly(CONNECTING, AUTHENTICATING, CONNECTED, RECONNECTING, CONNECTED, CLOSED);
  }

  @ParameterizedTest(name = "{0} -> {1}")
  @MethodSource("pairs")
  void everyTransition(StreamState from, StreamState to) {
    StateMachine machine = machineIn(from);
    if (from == to || from == CLOSED) {
      // A repeat of the current state is no transition; CLOSED is terminal (later changes ignored).
      assertThat(machine.transition(to)).isFalse();
      assertThat(machine.state()).isEqualTo(from);
      assertThat(reported).isEmpty();
    } else if (ALLOWED.get(from).contains(to)) {
      assertThat(machine.transition(to)).isTrue();
      assertThat(machine.state()).isEqualTo(to);
      assertThat(reported).containsExactly(to);
    } else {
      assertThatThrownBy(() -> machine.transition(to))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("stream state " + from + " cannot change to " + to);
      assertThat(machine.state()).isEqualTo(from);
      assertThat(reported).isEmpty();
    }
  }

  @Test
  void allowedMatchesTheContract() {
    for (StreamState from : StreamState.values()) {
      for (StreamState to : StreamState.values()) {
        assertThat(StateMachine.allowed(from, to))
            .as(from + " -> " + to)
            .isEqualTo(ALLOWED.get(from).contains(to));
      }
    }
  }

  @Test
  void closedIsReportedOnceWhenManyThreadsCloseAtOnce() throws InterruptedException {
    StateMachine machine = machineIn(CONNECTED);
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(8);
    AtomicInteger won = new AtomicInteger();
    for (int i = 0; i < 8; i++) {
      Thread thread =
          new Thread(
              () -> {
                try {
                  start.await();
                  if (machine.transition(CLOSED)) {
                    won.incrementAndGet();
                  }
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                } finally {
                  done.countDown();
                }
              });
      thread.setDaemon(true);
      thread.start();
    }
    start.countDown();
    assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(won.get()).isEqualTo(1);
    assertThat(reported).containsExactly(CLOSED);
  }
}
