package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.stream.Subscriptions;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code chain_holders.json} (sdk-behaviour.md §9.4, §9.9): each case's steps run in order on a
 * fresh {@link Subscriptions} (a CONNECTED stream with no subscriptions, so every request the
 * registry asks for is sent). {@code client_sub} sends {@code t} for every key given; the other
 * operations send what the registry returns. Sent keys are compared as sets; the delivered keys are
 * those of the case for which {@link Subscriptions#delivers} holds, sorted. The file's cases carry
 * their fields at the top level (no {@code input} / {@code expected}), so it is read here with the
 * SDK's JSON reader.
 */
class ChainHoldersVectorsTest {

  private static final Map<?, ?> ROOT = root();

  static Stream<Arguments> cases() {
    return ((List<?>) ROOT.get("cases"))
        .stream().map(c -> Arguments.of(((Map<?, ?>) c).get("name"), c));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void holders(String name, Map<?, ?> c) {
    VectorFiles.assertKeys(name, c, "name", "steps");
    List<?> steps = (List<?>) c.get("steps");
    TreeSet<String> named = new TreeSet<>();
    for (Object step : steps) {
      named.addAll(strings(((Map<?, ?>) step).get("keys")));
    }
    Subscriptions registry = new Subscriptions();
    Map<String, Object> holders = new HashMap<>();
    int index = 0;
    for (Object item : steps) {
      Map<?, ?> step = (Map<?, ?>) item;
      String what = name + " step " + index++;
      VectorFiles.assertKeys(
          what, step, "op", "holder", "keys", "expect_sent", "expect_client_delivered");
      String op = (String) step.get("op");
      @Nullable Object holderName = step.get("holder");
      List<String> keys = strings(step.get("keys"));
      List<String> sentT = List.of();
      List<String> sentU = List.of();
      switch (op) {
        case "client_sub" -> {
          assertThat(holderName).as(what).isNull();
          registry.ensureCapacity(keys, List.of());
          registry.addClientTouchline(keys);
          sentT = keys;
        }
        case "client_unsub" -> {
          assertThat(holderName).as(what).isNull();
          sentU = registry.removeClientTouchline(keys);
        }
        case "chain_acquire" -> {
          Object holder = holders.computeIfAbsent((String) holderName, n -> new Object());
          registry.ensureCapacity(keys, List.of());
          sentT = registry.acquire(holder, keys);
        }
        case "chain_release" -> {
          Object holder = holders.computeIfAbsent((String) holderName, n -> new Object());
          sentU = registry.release(holder, keys);
        }
        default -> throw new AssertionError(what + ": unknown op " + op);
      }
      Map<?, ?> sent = (Map<?, ?>) step.get("expect_sent");
      VectorFiles.assertKeys(what + " expect_sent", sent, "t", "u");
      assertThat(sentT).as(what + " t").containsExactlyInAnyOrderElementsOf(strings(sent.get("t")));
      assertThat(sentU).as(what + " u").containsExactlyInAnyOrderElementsOf(strings(sent.get("u")));
      List<String> delivered = new ArrayList<>();
      for (String key : named) {
        if (registry.delivers(key)) {
          delivered.add(key);
        }
      }
      assertThat(delivered)
          .as(what + " delivered")
          .containsExactlyElementsOf(strings(step.get("expect_client_delivered")));
    }
  }

  private static List<String> strings(@Nullable Object values) {
    return ((List<?>) values).stream().map(v -> (String) v).toList();
  }

  private static Map<?, ?> root() {
    Path file = Path.of("..", "specifications", "conformance", "chain_holders.json");
    try {
      return (Map<?, ?>) JsonReader.parse(Files.readString(file, StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read conformance vector file chain_holders.json", e);
    }
  }
}
