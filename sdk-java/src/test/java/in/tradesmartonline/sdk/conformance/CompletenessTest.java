package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

import in.tradesmartonline.sdk.support.VectorCalls;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.TestSource;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

/**
 * Conformance completeness (conformance README "Inexpressible cases"): every vector file has a
 * {@code <CamelName>VectorsTest} class (a file without one fails); every case ran and passed, or
 * was skipped through {@link Skips#LIST}; every name in that list still exists.
 *
 * <p>"Ran" is observed, not assumed: the vector test classes are run again here through the JUnit
 * Platform launcher, and each case is matched to the invocations its parameterized tests report
 * (display name {@code <case>} or {@code <case> [<variant>]}). Isolated: the second run must not
 * share loggers or threads with the first one.
 */
@Isolated
class CompletenessTest {

  private static final Path FOLDER = Path.of("..", "specifications", "conformance");

  /** The behaviour contract, whose §1 table gives each vector file's level. */
  private static final Path CONTRACT = Path.of("..", "specifications", "sdk-behaviour.md");

  /** The vector files whose {@code input.call} words run through {@link VectorCalls}. */
  private static final List<String> VECTOR_CALL_FILES =
      List.of("outcome_words.json", "transport_failures.json");

  /** What the second run reported, per test class: display name to result status. */
  private static final Map<String, List<Invocation>> RUN = new HashMap<>();

  private record Invocation(String displayName, TestExecutionResult.Status status) {}

  @BeforeAll
  static void runTheVectorTests() throws IOException {
    LauncherDiscoveryRequestBuilder request = LauncherDiscoveryRequestBuilder.request();
    for (String file : files()) {
      testClass(file).ifPresent(type -> request.selectors(selectClass(type)));
    }
    Launcher launcher = LauncherFactory.create();
    launcher.execute(
        request.build(),
        new TestExecutionListener() {
          @Override
          public void executionFinished(TestIdentifier id, TestExecutionResult result) {
            if (!id.isTest()) {
              return;
            }
            Optional<TestSource> source = id.getSource();
            if (source.isPresent() && source.get() instanceof MethodSource method) {
              synchronized (RUN) {
                RUN.computeIfAbsent(method.getClassName(), k -> new ArrayList<>())
                    .add(new Invocation(id.getDisplayName(), result.getStatus()));
              }
            }
          }
        });
  }

  @Test
  void everyVectorFileHasATestClass() throws IOException {
    List<String> missing = new ArrayList<>();
    for (String file : files()) {
      if (testClass(file).isEmpty()) {
        missing.add(file + " (expected " + className(file) + ")");
      }
    }
    assertThat(missing).as("vector files without a test class").isEmpty();
  }

  /**
   * "TradeSmart SDK behaviour 2.0 — full" (the conformance claim of the README, the guide and the
   * changelog) holds: the contract's vector table (sdk-behaviour.md §1) lists every vector file,
   * and every listed file, Required and Recommended alike (the OCO files included), has a test
   * class.
   */
  @Test
  void everyRequiredAndRecommendedFileRuns() throws IOException {
    Map<String, String> levels = new HashMap<>();
    for (String line : Files.readAllLines(CONTRACT)) {
      String[] cells = line.split("\\|");
      if (cells.length > 3 && cells[1].trim().matches("`[a-z_]+\\.json`")) {
        levels.put(cells[1].trim().replace("`", ""), cells[2].trim());
      }
    }
    assertThat(levels).containsEntry("oco_requests.json", "Required");
    assertThat(levels).containsEntry("oco_rows.json", "Required");
    assertThat(levels.keySet()).as("the table lists every vector file").containsAll(files());
    assertThat(levels).containsValue("Recommended");
    for (String file : levels.keySet()) {
      assertThat(testClass(file)).as("test class for %s (%s)", file, levels.get(file)).isPresent();
    }
  }

  /**
   * No stand-in is left: every {@code input.call} word of the files run through {@link VectorCalls}
   * maps to a typed client method or to {@code request()} ({@code request_*}), so no case runs
   * through a substitute call spec.
   */
  @Test
  void everyVectorCallRunsThroughAPublicMethod() throws IOException {
    Set<String> unmapped = new TreeSet<>();
    int calls = 0;
    for (String file : VECTOR_CALL_FILES) {
      for (VectorFiles.VectorCase c : VectorFiles.load(file).cases()) {
        if (c.input() instanceof Map<?, ?> input && input.get("call") instanceof String call) {
          calls++;
          if (!call.startsWith("request_") && !VectorCalls.TYPED_CALLS.contains(call)) {
            unmapped.add(file + ":" + c.name() + " (" + call + ")");
          }
        }
      }
    }
    assertThat(calls).as("cases with a call word").isPositive();
    assertThat(unmapped).as("calls without a typed method").isEmpty();
  }

  @Test
  void everySkipNamesACaseWithAReason() throws IOException {
    List<String> stale = new ArrayList<>();
    for (Map.Entry<String, String> skip : Skips.LIST.entrySet()) {
      assertThat(skip.getValue()).as("reason for %s", skip.getKey()).isNotBlank();
      assertThat(skip.getKey()).as("a skip is a case").contains(":");
      if (!exists(skip.getKey())) {
        stale.add(skip.getKey());
      }
    }
    for (Map.Entry<String, String> sub : Skips.SUBSTITUTED.entrySet()) {
      assertThat(sub.getValue()).as("reason for %s", sub.getKey()).isNotBlank();
      assertThat(Skips.LIST).as("substituted cases run").doesNotContainKey(sub.getKey());
      if (!exists(sub.getKey())) {
        stale.add(sub.getKey());
      }
    }
    assertThat(stale).as("listed names that no longer exist").isEmpty();
  }

  @Test
  void everyCaseRanOrWasSkippedThroughTheList() throws IOException {
    List<String> problems = new ArrayList<>();
    int ran = 0;
    int skipped = 0;
    for (String file : files()) {
      Optional<Class<?>> type = testClass(file);
      if (type.isEmpty()) {
        continue;
      }
      List<Invocation> invocations = RUN.getOrDefault(type.get().getName(), List.of());
      for (VectorFiles.VectorCase c : VectorFiles.load(file).cases()) {
        String key = file + ":" + c.name();
        List<Invocation> mine =
            invocations.stream()
                .filter(
                    i ->
                        i.displayName().equals(c.name())
                            || i.displayName().startsWith(c.name() + " ["))
                .toList();
        boolean listed = Skips.LIST.containsKey(key);
        if (mine.isEmpty()) {
          problems.add(key + ": never ran");
        } else if (listed) {
          if (mine.stream().anyMatch(i -> i.status() != TestExecutionResult.Status.ABORTED)) {
            problems.add(key + ": listed in Skips.LIST but not skipped");
          }
          skipped++;
        } else {
          if (mine.stream().anyMatch(i -> i.status() != TestExecutionResult.Status.SUCCESSFUL)) {
            problems.add(key + ": did not pass " + mine);
          }
          ran++;
        }
      }
    }
    assertThat(problems).isEmpty();
    assertThat(ran).as("cases run").isPositive();
    assertThat(skipped).as("cases skipped").isEqualTo(Skips.LIST.size());
  }

  // ------------------------------------------------------------------ helpers

  private static List<String> files() throws IOException {
    try (Stream<Path> list = Files.list(FOLDER)) {
      return list.map(p -> p.getFileName().toString())
          .filter(n -> n.endsWith(".json"))
          .sorted()
          .toList();
    }
  }

  /** {@code read_payloads.json} to {@code ...conformance.ReadPayloadsVectorsTest}. */
  private static String className(String file) {
    StringBuilder name = new StringBuilder(CompletenessTest.class.getPackageName()).append('.');
    for (String part : file.substring(0, file.length() - ".json".length()).split("_")) {
      name.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
    }
    return name.append("VectorsTest").toString();
  }

  private static Optional<Class<?>> testClass(String file) {
    try {
      return Optional.of(Class.forName(className(file)));
    } catch (ClassNotFoundException e) {
      return Optional.empty();
    }
  }

  /** Whether {@code "<file>"} or {@code "<file>:<case>"} names an existing file or case. */
  private static boolean exists(String key) throws IOException {
    int colon = key.indexOf(':');
    String file = colon < 0 ? key : key.substring(0, colon);
    if (!files().contains(file)) {
      return false;
    }
    if (colon < 0) {
      return true;
    }
    String name = key.substring(colon + 1);
    return VectorFiles.load(file).cases().stream().anyMatch(c -> c.name().equals(name));
  }
}
