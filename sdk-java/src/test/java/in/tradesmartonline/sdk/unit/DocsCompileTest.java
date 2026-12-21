package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

import in.tradesmartonline.sdk.TradeSmart;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

/**
 * The documentation is part of the product: every {@code ```java} block of {@code README.md} and
 * {@code docs/*.md}, and every file in {@code examples/}, compiles against the SDK's own classes
 * with {@code --release 17}; the example test {@code examples/OfflineBrokerTest.java} is also run.
 *
 * <p>A block that declares a top-level type is compiled as it is (its type names must be unique
 * across the docs). Any other block is a list of statements: it is wrapped in a class and a method
 * {@code static void snippet(TradeSmart client, AsyncTradeSmart asyncClient) throws Exception} (a
 * parameter is left out when the block declares that name itself), after its own {@code import}
 * lines and the guide's standard imports ({@link #PRELUDE}, stated in docs/README.md).
 */
class DocsCompileTest {

  /** The guide's pages, "Deviations" and "Threads and cancellation" included. */
  private static final List<String> PAGES =
      List.of(
          "README.md",
          "getting-started.md",
          "configuration.md",
          "orders.md",
          "streaming.md",
          "instruments.md",
          "greeks.md",
          "analytics.md",
          "login.md",
          "errors.md",
          "logging.md",
          "security.md",
          "testing.md",
          "reference.md",
          "architecture.md",
          "deviations.md",
          "threads-and-cancellation.md",
          "timeouts.md",
          "sandbox.md");

  /** The runnable examples; {@code OfflineBrokerTest.java} is a JUnit 5 test. */
  private static final List<String> EXAMPLES =
      List.of(
          "Login.java",
          "ReadAccount.java",
          "QuoteAndHistory.java",
          "PlaceAndCancelTestAccount.java",
          "StreamTouchline.java",
          "SlicedOrderTestAccount.java",
          "GttTestAccount.java",
          "OcoExit.java",
          "GreeksExample.java",
          "AnalyticsExample.java",
          "LiveOptionChainExample.java",
          "SandboxCheck.java",
          "OfflineBrokerTest.java");

  /** The public pages that state the conformance claim. */
  private static final List<String> CLAIM_FILES =
      List.of("README.md", "docs/README.md", "CHANGELOG.md", "repo-root/README.md");

  /** What the SDK has now and no page may call still to come. */
  private static final String FEATURES =
      "oco|greeks|analytics|optionGreeks|optionChainSnapshot|buildup|login command"
          + "|saved keys|offline broker|live option chain|optionChain";

  private static final String TO_COME =
      "coming|come next|comes next|come in|not (in the java sdk )?yet|next step|next version"
          + "|later version";

  /** A sentence that says a feature the SDK has is still to come. */
  private static final Pattern FEATURE_TO_COME =
      Pattern.compile(
          "(?i)\\b("
              + FEATURES
              + ")\\b[^.]*\\b("
              + TO_COME
              + ")\\b|\\b("
              + TO_COME
              + ")\\b[^.]*\\b("
              + FEATURES
              + ")\\b|phase (?:1b|2)|not yet in the java sdk");

  /** The imports every wrapped snippet gets (docs/README.md says so). */
  static final String PRELUDE =
      String.join(
          "\n",
          "import in.tradesmartonline.sdk.*;",
          "import in.tradesmartonline.sdk.enums.*;",
          "import in.tradesmartonline.sdk.errors.*;",
          "import in.tradesmartonline.sdk.models.*;",
          "import in.tradesmartonline.sdk.params.*;",
          "import in.tradesmartonline.sdk.stream.*;",
          "import java.math.BigDecimal;",
          "import java.nio.file.Path;",
          "import java.time.*;",
          "import java.util.*;",
          "import java.util.concurrent.*;",
          "");

  private static final Pattern OPEN = Pattern.compile("^```java\\s*$");
  private static final Pattern CLOSE = Pattern.compile("^```\\s*$");
  private static final Pattern TYPE_DECL =
      Pattern.compile(
          "(?m)^(?:public\\s+)?(?:final\\s+)?(?:class|record|interface|enum)\\s+([A-Za-z_]\\w*)");
  private static final Pattern IMPORT = Pattern.compile("^import\\s+[\\w.*]+\\s*;\\s*$");

  record Block(String file, int line, String code) {}

  /**
   * Each order example says how to run it in the sandbox and names the environment before it sends.
   */
  @Test
  void theOrderExamplesNameTheSandboxAndPrintTheEnvironment() throws IOException {
    for (String example :
        List.of(
            "PlaceAndCancelTestAccount.java",
            "GttTestAccount.java",
            "OcoExit.java",
            "SlicedOrderTestAccount.java")) {
      String text = Files.readString(Path.of("examples", example));
      assertThat(text).as(example).contains("TRADESMART_ENVIRONMENT=sandbox", "docs/sandbox.md");
      assertThat(text).as(example).contains("\"Environment: \" + client.apiEnvironment()");
      assertThat(text.indexOf("\"Environment: \""))
          .as(example + ": the environment is printed before the dry run or the order")
          .isLessThan(text.indexOf("--place to send it"));
    }
  }

  @Test
  void everyPageAndExampleExists() {
    List<String> missing = new ArrayList<>();
    for (String page : PAGES) {
      Path path = Path.of("docs", page);
      if (!Files.isRegularFile(path)) {
        missing.add(path.toString());
      }
    }
    for (String example : EXAMPLES) {
      if (!Files.isRegularFile(Path.of("examples", example))) {
        missing.add("examples/" + example);
      }
    }
    for (String file :
        List.of(
            "README.md",
            "CHANGELOG.md",
            "CONTRIBUTING.md",
            "repo-root/README.md",
            "repo-root/CONTRIBUTING.md")) {
      if (!Files.isRegularFile(Path.of(file))) {
        missing.add(file);
      }
    }
    assertThat(missing).isEmpty();
  }

  @Test
  void theConformanceClaimIsFullAndNoPageSaysAFeatureIsToCome() throws IOException {
    for (String file : CLAIM_FILES) {
      assertThat(prose(Path.of(file)))
          .as(file)
          .contains("TradeSmart SDK behaviour 2.0 — full")
          .doesNotContain("behaviour 2.0 — required")
          .doesNotContain("full, except");
    }
    List<Path> pages = new ArrayList<>(List.of(Path.of("README.md"), Path.of("CHANGELOG.md")));
    pages.add(Path.of("repo-root", "README.md"));
    try (Stream<Path> walk = Files.list(Path.of("docs"))) {
      walk.filter(p -> p.toString().endsWith(".md")).sorted().forEach(pages::add);
    }
    for (Path page : pages) {
      Matcher m = FEATURE_TO_COME.matcher(prose(page));
      assertThat(m.find() ? m.group() : null)
          .as("%s says a feature is still to come", page)
          .isNull();
    }
  }

  @Test
  void theToComePatternCatchesTheOldWording() {
    for (String old :
        List.of(
            "option Greeks, analytics, a Java login command and an offline broker for tests come"
                + " next.",
            "An offline broker is coming in the next version of the Java SDK.",
            "## Not yet in the Java SDK",
            "Option Greeks and analytics come in the next step.")) {
      assertThat(FEATURE_TO_COME.matcher(old).find()).as(old).isTrue();
    }
    assertThat(FEATURE_TO_COME.matcher("The offline broker answers at once.").find()).isFalse();
  }

  /** The pages of the recommended features state what a user must know. */
  @Test
  void theNewPagesExplainTheRecommendedFeatures() throws IOException {
    assertThat(prose(Path.of("docs", "greeks.md")))
        .contains("optionGreeks(", "OptionGreeksParams", "OptionPricing.black76(")
        .contains("impliedVolatility(", "greeksFromPrice(", "blackScholes(")
        .contains("near_expiry", "expired", "price_at_or_below_intrinsic", "no_price")
        .contains("estimates");
    assertThat(prose(Path.of("docs", "analytics.md")))
        .contains("optionChainSnapshot(", "buildup(", "Analytics.pcr(", "Analytics.maxPain(")
        .contains("classifyBuildup(", "buildupFromSnapshot(", "missing()", "BigDecimal");
    assertThat(prose(Path.of("docs", "login.md")))
        .contains("login", "token-path", "logout", "--forget-keys", "--no-save-keys")
        .contains("credentials.json", "not encrypted", "Ctrl-C")
        .contains("waits for the save to finish")
        .contains("--listen-host", "accepts IPv4 addresses only", "409");
    assertThat(prose(Path.of("docs", "testing.md")))
        .contains("OfflineBroker", "Drills.", "failNext(", "tick(", "dropStream()")
        .contains("## Assumed shapes")
        .contains("--add-modules jdk.httpserver")
        .contains("try-with-resources", "tradesmart-offline-")
        .contains("from inside a callback of a TradeSmartStream");
    String deviations = prose(Path.of("docs", "deviations.md"));
    assertThat(deviations)
        .contains("LMT_BOS_O", "LMT_SOB_O", "Invalid Input")
        .contains("closes the async streams")
        .contains("tradesmart-offline-")
        .contains("spotPrice and underlyingPrice together")
        .contains("never include a price")
        .contains("tradesmart-chain-callbacks", "never cancels them", "not AutoCloseable")
        .contains("live option chain is closed", "engine lock briefly");
    assertThat(prose(Path.of("docs", "streaming.md")))
        .contains("## Live option chains", "broker.stream(listener)", "contracts, at most 200")
        .contains("its updatedAt stays null until its next tick");
    assertThat(prose(Path.of("docs", "reference.md")))
        .contains("optionGreeks(", "optionChainSnapshot(", "buildup(")
        .contains("OptionPricing", "Analytics", "OfflineBroker", "Drills");
    assertThat(prose(Path.of("CHANGELOG.md")))
        .contains("optionGreeks", "optionChainSnapshot", "buildup")
        .contains("OptionPricing", "Analytics", "OfflineBroker", "credentials.json")
        .contains("java -jar tradesmart-");
  }

  /** The OCO guide states the contract's rules a user must know. */
  @Test
  void theOrdersPageExplainsOco() throws IOException {
    String orders = prose(Path.of("docs", "orders.md"));
    assertThat(orders)
        .contains("## OCO orders")
        .contains("placeOco(params)", "modifyOco(alertId, params)", "cancelOco(alertId)")
        .contains(
            "A BUY OCO closes a short position: the stop-loss trigger must be above the target"
                + " trigger",
            "A SELL OCO closes a long position: the stop-loss trigger must be below the target"
                + " trigger")
        .contains("MARKET leg may be refused")
        .contains("trigger that is already crossed when the OCO is placed may fire at once")
        .contains("modifyOco has no defaults")
        .contains("isOco()", "stopLoss()", "target()")
        .contains("triggeredGtts() with stat CANCELLED")
        .contains("check pendingGtts() before acting")
        .contains("PlaceOCOOrder: outcome unknown - check pending_gtts()")
        .contains("never retried")
        .contains("cancelGtt succeeds on the reply OI deleted")
        .contains("Invalid Oi reply to modifyGtt or cancelGtt")
        // Not_Ok (with an emsg) is a rejection, never "any other reply is unknown" (§4.2.1).
        .doesNotContain("Any other reply")
        .contains("Not_Ok is OrderRejectedException")
        .contains("Invalid Oi or another refusal");
    assertThat(prose(Path.of("docs", "threads-and-cancellation.md")))
        .contains("a GTT or OCO write: in pendingGtts()");
    // The worst case of a read across its retries, and the async waits on timers.
    assertThat(prose(Path.of("docs", "timeouts.md")))
        .contains("≈ 65 seconds")
        .contains("orTimeout")
        .contains("holds no thread");
    assertThat(prose(Path.of("docs", "deviations.md")))
        .containsIgnoringCase("a list field the contract calls nullable is an empty list in Java");
    assertThat(prose(Path.of("docs", "reference.md")))
        .contains("placeOco(PlaceOcoParams)", "OcoLeg", "OcoSide", "OcoRow");
    assertThat(prose(Path.of("README.md"))).contains("OCO");
    assertThat(prose(Path.of("CHANGELOG.md"))).contains("placeOco", "modifyOco", "cancelOco");
  }

  /** A Markdown page as one line of prose: no emphasis marks or backticks, spaces collapsed. */
  private static String prose(Path page) throws IOException {
    return Files.readString(page, StandardCharsets.UTF_8)
        .replace("*", "")
        .replace("`", "")
        .replaceAll("\\s+", " ");
  }

  @Test
  void theMainPagesCarryJavaCode() throws IOException {
    for (String file :
        List.of(
            "README.md",
            "docs/getting-started.md",
            "docs/orders.md",
            "docs/streaming.md",
            "docs/greeks.md",
            "docs/analytics.md",
            "docs/testing.md",
            "docs/threads-and-cancellation.md")) {
      assertThat(blocks(Path.of(file))).as(file).isNotEmpty();
    }
  }

  @Test
  void everyJavaBlockAndEveryExampleCompiles(@TempDir Path tmp) throws Exception {
    Path src = Files.createDirectories(tmp.resolve("src"));
    Path out = Files.createDirectories(tmp.resolve("out"));
    List<Path> sources = new ArrayList<>();

    List<Path> docs = new ArrayList<>();
    docs.add(Path.of("README.md"));
    try (Stream<Path> walk = Files.list(Path.of("docs"))) {
      walk.filter(p -> p.toString().endsWith(".md")).sorted().forEach(docs::add);
    }
    int count = 0;
    for (Path doc : docs) {
      for (Block block : blocks(doc)) {
        count++;
        Matcher type = TYPE_DECL.matcher(block.code());
        if (type.find()) {
          Path file = src.resolve(type.group(1) + ".java");
          assertThat(file).as("type %s declared twice in the docs", type.group(1)).doesNotExist();
          Files.writeString(file, block.code(), StandardCharsets.UTF_8);
          sources.add(file);
        } else {
          String name = snippetName(block);
          Path file = src.resolve(name + ".java");
          Files.writeString(file, wrap(name, block.code()), StandardCharsets.UTF_8);
          sources.add(file);
        }
      }
    }
    assertThat(count).as("java blocks found").isGreaterThan(0);
    try (Stream<Path> walk = Files.list(Path.of("examples"))) {
      walk.filter(p -> p.toString().endsWith(".java")).sorted().forEach(sources::add);
    }

    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    assertThat(compiler).as("a JDK compiler").isNotNull();
    DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
    try (StandardJavaFileManager files =
        compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
      List<String> options =
          List.of(
              "--release",
              "17",
              "-proc:none",
              "-Xlint:all,-try,-serial",
              "-encoding",
              "UTF-8",
              "-classpath",
              classPath(),
              "-d",
              out.toString());
      boolean ok =
          compiler
              .getTask(
                  null,
                  files,
                  diagnostics,
                  options,
                  null,
                  files.getJavaFileObjectsFromPaths(sources))
              .call();
      List<String> problems = new ArrayList<>();
      for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
        if (d.getKind() == Diagnostic.Kind.NOTE) {
          continue;
        }
        String where = d.getSource() == null ? "?" : d.getSource().getName();
        problems.add(
            d.getKind() + " " + where + ":" + d.getLineNumber() + " " + d.getMessage(Locale.ROOT));
      }
      assertThat(problems).isEmpty();
      assertThat(ok).isTrue();
    }
    runTheExampleTest(out);
    runTheLiveChainExample(out);
  }

  /**
   * Runs {@code examples/LiveOptionChainExample.java}, compiled above, against the offline broker
   * (no network) and checks its key output, as the other SDKs run their live-chain examples.
   */
  private static void runTheLiveChainExample(Path out) throws Exception {
    try (URLClassLoader loader =
        new URLClassLoader(
            new URL[] {out.toUri().toURL()}, DocsCompileTest.class.getClassLoader())) {
      Class<?> example = Class.forName("LiveOptionChainExample", true, loader);
      Method run = example.getDeclaredMethod("run", PrintStream.class);
      run.setAccessible(true);
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      Object code;
      try (PrintStream printed = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
        code = run.invoke(null, printed);
      }
      String text = bytes.toString(StandardCharsets.UTF_8);
      assertThat(code).as("exit code; output:\n" + text).isEqualTo(0);
      assertThat(text)
          .contains("window 24900..25200") // strike 25000, count 2: 2 at or below, 2 above
          .contains("25000 CE last=120") // a row filled by a tick
          .contains("pcr=1.4 rows=8 missing=0") // the snapshot and its analytics
          .contains("recentred on 25300") // explicit recenter
          .contains("followed the underlying to 24800") // autoRecenter
          .contains("REST requests: 0");
    }
  }

  /**
   * Runs {@code examples/OfflineBrokerTest.java}, compiled above, through the JUnit Platform
   * launcher: every test it declares must pass (it uses only the offline broker: no network).
   */
  private static void runTheExampleTest(Path out) throws IOException {
    try (URLClassLoader loader =
        new URLClassLoader(
            new URL[] {out.toUri().toURL()}, DocsCompileTest.class.getClassLoader())) {
      Class<?> example;
      try {
        example = Class.forName("OfflineBrokerTest", true, loader);
      } catch (ClassNotFoundException e) {
        throw new AssertionError("examples/OfflineBrokerTest.java was not compiled", e);
      }
      SummaryGeneratingListener summary = new SummaryGeneratingListener();
      LauncherFactory.create()
          .execute(
              LauncherDiscoveryRequestBuilder.request().selectors(selectClass(example)).build(),
              summary);
      TestExecutionSummary result = summary.getSummary();
      List<String> failures = new ArrayList<>();
      for (TestExecutionSummary.Failure f : result.getFailures()) {
        failures.add(f.getTestIdentifier().getDisplayName() + ": " + f.getException());
      }
      assertThat(failures).as("examples/OfflineBrokerTest failures").isEmpty();
      assertThat(result.getTestsSucceededCount()).as("example tests passed").isPositive();
      assertThat(result.getTestsSucceededCount()).isEqualTo(result.getTestsFoundCount());
    }
  }

  /** The fenced blocks tagged exactly {@code java}. */
  static List<Block> blocks(Path file) throws IOException {
    List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
    List<Block> blocks = new ArrayList<>();
    StringBuilder body = null;
    int start = 0;
    for (int i = 0; i < lines.size(); i++) {
      String line = lines.get(i);
      if (body == null) {
        if (OPEN.matcher(line).matches()) {
          body = new StringBuilder();
          start = i + 1;
        }
      } else if (CLOSE.matcher(line).matches()) {
        blocks.add(new Block(file.toString().replace('\\', '/'), start, body.toString()));
        body = null;
      } else {
        body.append(line).append('\n');
      }
    }
    assertThat(body).as("%s: unclosed java block at line %d", file, start).isNull();
    return blocks;
  }

  private static String snippetName(Block block) {
    String base = block.file().replaceAll("[^A-Za-z0-9]", "_");
    return "Snippet_" + base + "_L" + block.line();
  }

  private static String wrap(String name, String code) {
    StringBuilder imports = new StringBuilder();
    StringBuilder body = new StringBuilder();
    for (String line : code.split("\n", -1)) {
      if (IMPORT.matcher(line).matches()) {
        imports.append(line).append('\n');
      } else {
        body.append("    ").append(line).append('\n');
      }
    }
    List<String> params = new ArrayList<>();
    if (!declares(code, "client")) {
      params.add("TradeSmart client");
    }
    if (!declares(code, "asyncClient")) {
      params.add("AsyncTradeSmart asyncClient");
    }
    return PRELUDE
        + imports
        + "\nfinal class "
        + name
        + " {\n  static void snippet("
        + String.join(", ", params)
        + ") throws Exception {\n"
        + body
        + "  }\n}\n";
  }

  private static boolean declares(String code, String variable) {
    return Pattern.compile("\\b(?:var|TradeSmart|AsyncTradeSmart)\\s+" + variable + "\\b")
        .matcher(code)
        .find();
  }

  /**
   * The SDK's classes and its two runtime dependencies, wherever this build put them, plus the
   * JUnit 5 API for the example test ({@code examples/OfflineBrokerTest.java}).
   */
  private static String classPath() throws URISyntaxException {
    List<String> entries = new ArrayList<>();
    for (Class<?> c :
        List.of(
            TradeSmart.class,
            org.jspecify.annotations.Nullable.class,
            org.slf4j.Logger.class,
            org.junit.jupiter.api.Test.class,
            org.apiguardian.api.API.class,
            org.opentest4j.AssertionFailedError.class)) {
      entries.add(
          Path.of(c.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
    }
    return String.join(File.pathSeparator, entries);
  }
}
