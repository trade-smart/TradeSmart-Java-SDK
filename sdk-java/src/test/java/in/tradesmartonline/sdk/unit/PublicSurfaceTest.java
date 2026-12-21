package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.analytics.Analytics;
import in.tradesmartonline.sdk.analytics.ChainAnalytics;
import in.tradesmartonline.sdk.analytics.MaxPain;
import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;
import in.tradesmartonline.sdk.greeks.Greeks;
import in.tradesmartonline.sdk.greeks.OptionGreeks;
import in.tradesmartonline.sdk.greeks.OptionPricing;
import in.tradesmartonline.sdk.models.Gtt;
import in.tradesmartonline.sdk.models.OcoRow;
import in.tradesmartonline.sdk.models.OcoSide;
import in.tradesmartonline.sdk.models.TriggeredGtt;
import in.tradesmartonline.sdk.params.ModifyOcoParams;
import in.tradesmartonline.sdk.params.OcoLeg;
import in.tradesmartonline.sdk.params.OptionGreeksParams;
import in.tradesmartonline.sdk.params.PlaceOcoParams;
import in.tradesmartonline.sdk.stream.AsyncTradeSmartStream;
import in.tradesmartonline.sdk.stream.TradeSmartStream;
import in.tradesmartonline.sdk.support.CompiledClasses;
import java.io.IOException;
import java.io.InputStream;
import java.lang.module.ModuleDescriptor;
import java.lang.reflect.AnnotatedType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * The public surface: the packages the compiled module exports, and the public (or protected
 * nested) types of each, are exactly the pinned lists, so an accidental export or a new public type
 * fails here until it is pinned on purpose. The OCO types and calls are pinned member by member
 * too: name, parameter and return types, and nullness.
 */
class PublicSurfaceTest {

  private static final String ROOT = "in.tradesmartonline.sdk";

  /** Exported package (relative to the root, {@code ""} for the root) to its API types. */
  private static final Map<String, Set<String>> SURFACE =
      Map.of(
          "",
          Set.of(
              "AccessToken",
              "ApiEnvironment",
              "AsyncTradeSmart",
              "ClientConfig",
              "ClientConfig.Builder",
              "Prices",
              "Rejections",
              "Secret",
              "TimeInput",
              "TradeSmart",
              "TradeSmart.Options",
              "TradeSmart.Options.Builder",
              "Version"),
          "analytics",
          Set.of(
              "Analytics",
              "BuildupReading",
              "ChainAnalytics",
              "ChainRow",
              "MaxPain",
              "OptionChainSnapshot"),
          "enums",
          Set.of(
              "Buildup",
              "Exchange",
              "GttAlertType",
              "GttValidity",
              "OrderStatus",
              "OrderType",
              "Product",
              "TransactionType",
              "Validity"),
          "errors",
          Set.of(
              "APIException",
              "AuthenticationException",
              "ConfigurationException",
              "KeyFileException",
              "NetworkException",
              "NotFoundException",
              "OrderRejectedException",
              "OrderStatusUnknownException",
              "PriceBandException",
              "RateLimitException",
              "RequestTimeoutException",
              "RequestValidationException",
              "RequestValidationException.FieldError",
              "ResponseParseException",
              "ServerException",
              "SubscriptionLimitException",
              "TradeSmartException",
              "TransportException"),
          "greeks",
          Set.of("Greeks", "OptionGreeks", "OptionPricing"),
          "models",
          Set.of(
              "Candle",
              "ConnectAck",
              "DailyCandle",
              "DepthAck",
              "DepthFeed",
              "Gtt",
              "HeartbeatAck",
              "Holding",
              "HoldingInstrument",
              "Limits",
              "OcoLegRow",
              "OcoRow",
              "OcoSide",
              "OcoTrigger",
              "OptionContract",
              "Order",
              "OrderAck",
              "OrderHistoryEntry",
              "OrderMargin",
              "OrderUpdate",
              "Position",
              "PositionAck",
              "PositionUpdate",
              "ProductInfo",
              "Quote",
              "ScripMatch",
              "SecurityInfo",
              "SlicedOrderResult",
              "StreamMessage",
              "TouchlineAck",
              "TouchlineFeed",
              "Trade",
              "TriggeredGtt",
              "UnknownMessage",
              "UnsubscribeAck",
              "UserDetails"),
          "params",
          Set.of(
              "DownloadInstrumentsParams",
              "DownloadInstrumentsParams.Builder",
              "Expect",
              "HistoricalDataParams",
              "HistoricalDataParams.Builder",
              "HoldingsParams",
              "HoldingsParams.Builder",
              "ModifyGttParams",
              "ModifyGttParams.Builder",
              "ModifyOcoParams",
              "ModifyOcoParams.Builder",
              "ModifyOrderParams",
              "ModifyOrderParams.Builder",
              "OcoLeg",
              "OcoLeg.Builder",
              "OptionGreeksParams",
              "OptionGreeksParams.Builder",
              "OrderMarginParams",
              "OrderMarginParams.Builder",
              "PlaceGttParams",
              "PlaceGttParams.Builder",
              "PlaceOcoParams",
              "PlaceOcoParams.Builder",
              "PlaceOrderParams",
              "PlaceOrderParams.Builder",
              "PlaceSlicedOrderParams",
              "PlaceSlicedOrderParams.Builder",
              "RequestParams",
              "RequestParams.Builder"),
          "stream",
          Set.of(
              "AsyncLiveOptionChain",
              "AsyncLiveOptionChain.Options",
              "AsyncLiveOptionChain.Options.Builder",
              "AsyncTradeSmartStream",
              "AsyncTradeSmartStream.Options",
              "AsyncTradeSmartStream.Options.Builder",
              "LiveOptionChain",
              "LiveOptionChain.Options",
              "LiveOptionChain.Options.Builder",
              "ScripKey",
              "StreamListener",
              "StreamState",
              "TradeSmartStream"),
          "testing",
          Set.of(
              "Drill",
              "Drill.Kind",
              "Drills",
              "OfflineBroker",
              "OfflineBroker.Instrument",
              "OfflineBroker.Instrument.Builder",
              "OfflineOrder",
              "OfflineRequest"));

  /** Packages the main client classes must never load (opt-in features). */
  private static final List<String> OPT_IN_PACKAGES =
      List.of(ROOT + ".testing.", ROOT + ".impl.testing.", ROOT + ".cli.");

  @Test
  void loadingAndUsingTheClientsLoadsNoTestingOrCliClass() throws Exception {
    RecordingLoader loader = new RecordingLoader(PublicSurfaceTest.class.getClassLoader());
    for (String name : List.of(ROOT + ".TradeSmart", ROOT + ".AsyncTradeSmart")) {
      Class<?> client = Class.forName(name, true, loader);
      assertThat(client.getClassLoader()).isSameAs(loader);
      try (AutoCloseable built =
          (AutoCloseable) client.getConstructor(String.class).newInstance("TEST123")) {
        assertThat(built).isNotNull();
      }
    }
    assertThat(loader.loaded).contains(ROOT + ".TradeSmart", ROOT + ".impl.call.ClientFactories");
    assertThat(loader.loaded)
        .noneMatch(name -> OPT_IN_PACKAGES.stream().anyMatch(name::startsWith));
  }

  /** Defines the SDK's classes itself (child first) and records each one it defines. */
  private static final class RecordingLoader extends ClassLoader {

    final Set<String> loaded = ConcurrentHashMap.newKeySet();

    RecordingLoader(ClassLoader parent) {
      super(parent);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      if (!name.startsWith(ROOT + ".")) {
        return super.loadClass(name, resolve);
      }
      synchronized (getClassLoadingLock(name)) {
        Class<?> found = findLoadedClass(name);
        if (found == null) {
          String resource = name.replace('.', '/') + ".class";
          try (InputStream in = getParent().getResourceAsStream(resource)) {
            if (in == null) {
              throw new ClassNotFoundException(name);
            }
            byte[] bytes = in.readAllBytes();
            found = defineClass(name, bytes, 0, bytes.length);
            loaded.add(name);
          } catch (IOException e) {
            throw new ClassNotFoundException(name, e);
          }
        }
        if (resolve) {
          resolveClass(found);
        }
        return found;
      }
    }
  }

  @Test
  void exportedPackagesAreExactlyThePinnedOnes() {
    ModuleDescriptor module = CompiledClasses.module();
    assertThat(module.name()).isEqualTo(ROOT);
    assertThat(module.isOpen()).as("not an open module").isFalse();
    assertThat(module.opens()).as("no opens").isEmpty();
    assertThat(module.exports()).as("no qualified export").allMatch(e -> !e.isQualified());
    Set<String> exported = new TreeSet<>();
    module.exports().forEach(e -> exported.add(relative(e.source())));
    assertThat(exported).isEqualTo(new TreeSet<>(SURFACE.keySet()));
  }

  /** The main sources, relative to {@code sdk-java/} (the tests' working folder). */
  private static final Path MAIN_SOURCES = Path.of("src", "main", "java");

  /** A Javadoc {@code @since} tag with a release number. */
  private static final Pattern SINCE =
      Pattern.compile("(?m)^\\s*\\*\\s*@since\\s+\\d+\\.\\d+\\.\\d+\\s*$");

  /**
   * Every public top-level type of every exported package (the pinned {@link #SURFACE}, which the
   * two tests around this one tie to the compiled module) carries {@code @since} in the Javadoc
   * comment right before its declaration. Javadoc tags are not in the class files, so this reads
   * the sources; generated types get the tag from {@code scripts/GenModels.java}.
   */
  @Test
  void everyPublicTopLevelTypeCarriesSince() throws IOException {
    List<String> missing = new ArrayList<>();
    for (Map.Entry<String, Set<String>> entry : new TreeMap<>(SURFACE).entrySet()) {
      String pkg = entry.getKey().isEmpty() ? ROOT : ROOT + "." + entry.getKey();
      Path folder = MAIN_SOURCES.resolve(pkg.replace('.', '/'));
      for (String type : new TreeSet<>(entry.getValue())) {
        if (type.contains(".")) {
          continue; // a nested type: only top-level types are checked
        }
        String source = Files.readString(folder.resolve(type + ".java"), StandardCharsets.UTF_8);
        if (!SINCE.matcher(typeJavadoc(source, type)).find()) {
          missing.add(pkg + "." + type);
        }
      }
    }
    assertThat(missing)
        .as(
            "public top-level types without @since: add `@since 2.1.0` to the type's Javadoc; for"
                + " generated models, GenModels' SINCE adds it")
        .isEmpty();
  }

  @Test
  void theSinceCheckReadsTheCommentRightBeforeTheDeclaration() {
    String tagged =
        "/**\n * A type.\n *\n * @since 2.1.0\n */\n@Deprecated\npublic final class A {}\n";
    assertThat(SINCE.matcher(typeJavadoc(tagged, "A")).find()).isTrue();
    String untagged =
        "/**\n * @since 2.1.0\n */\nimport x.Y;\n\n/** A type. */\npublic record A() {}\n";
    assertThat(SINCE.matcher(typeJavadoc(untagged, "A")).find()).isFalse();
    assertThat(typeJavadoc("public interface B {}\n", "B")).isEmpty();
  }

  /** The Javadoc comment right before the top-level declaration of {@code type}, else empty. */
  private static String typeJavadoc(String source, String type) {
    Matcher declaration =
        Pattern.compile(
                "(?m)^public\\s+(?:(?:final|abstract|sealed|non-sealed|static)\\s+)*"
                    + "(?:class|interface|record|enum|@interface)\\s+"
                    + Pattern.quote(type)
                    + "\\b")
            .matcher(source);
    if (!declaration.find()) {
      return "";
    }
    String before = source.substring(0, declaration.start());
    int start = before.lastIndexOf("/**");
    int end = before.lastIndexOf("*/");
    if (start < 0 || end < start) {
      return "";
    }
    // Only annotations may stand between the comment and the declaration.
    String between = before.substring(end + 2).strip();
    if (!between.isEmpty() && !between.startsWith("@")) {
      return "";
    }
    return before.substring(start, end);
  }

  @Test
  void publicTypesOfEachExportedPackageAreExactlyThePinnedOnes() {
    Map<String, Set<String>> actual = new TreeMap<>();
    for (ModuleDescriptor.Exports e : CompiledClasses.module().exports()) {
      Set<String> types = new TreeSet<>();
      for (Class<?> type : CompiledClasses.inPackage(e.source())) {
        if (isApi(type)) {
          types.add(type.getName().substring(e.source().length() + 1).replace('$', '.'));
        }
      }
      actual.put(relative(e.source()), types);
    }
    assertThat(actual).isEqualTo(new TreeMap<>(SURFACE));
  }

  @Test
  void theOcoSideRecordHasExactlyThePinnedMembers() {
    assertThat(OcoSide.class.isRecord()).isTrue();
    assertThat(members(OcoSide.class))
        .containsExactlyInAnyOrder(
            "new(OcoLegRow, BigDecimal)",
            "OcoLegRow leg()",
            "BigDecimal triggerValue()",
            "boolean equals(Object)",
            "int hashCode()",
            "String toString()");
  }

  @Test
  void theOptionPricingFunctionsAreExactlyThePinnedOnes() {
    assertThat(OptionPricing.class.getConstructors()).isEmpty();
    assertThat(members(OptionPricing.class))
        .containsExactlyInAnyOrder(
            "static Greeks black76(double, double, double, double, double, String)",
            "static Greeks blackScholes(double, double, double, double, double, String)",
            "static Greeks blackScholes(double, double, double, double, double, String, double)",
            "static @Nullable Double impliedVolatility(double, double, double, double, double,"
                + " String)",
            "static @Nullable Double impliedVolatility(double, double, double, double, double,"
                + " String, String, double)",
            "static Greeks greeksFromPrice(@Nullable Double, @Nullable Double, double, double,"
                + " double, String)",
            "static Greeks greeksFromPrice(@Nullable Double, @Nullable Double, double, double,"
                + " double, String, String, double, double)");
    assertThat(members(Greeks.class))
        .containsExactlyInAnyOrder(
            "new(@Nullable Double, @Nullable Double, @Nullable Double, @Nullable Double, @Nullable"
                + " Double, @Nullable Double, @Nullable Double, String, double)",
            "@Nullable Double price()",
            "@Nullable Double iv()",
            "@Nullable Double delta()",
            "@Nullable Double gamma()",
            "@Nullable Double theta()",
            "@Nullable Double vega()",
            "@Nullable Double rho()",
            "String status()",
            "double yearsToExpiry()",
            "boolean equals(Object)",
            "int hashCode()",
            "String toString()");
  }

  @Test
  void theOptionGreeksRecordHasExactlyThePinnedComponentsInOrder() {
    assertThat(
            Arrays.stream(OptionGreeks.class.getRecordComponents())
                .map(c -> c.getType().getSimpleName() + " " + c.getName())
                .toList())
        .containsExactly(
            "Double price",
            "Double iv",
            "Double delta",
            "Double gamma",
            "Double theta",
            "Double vega",
            "Double rho",
            "String status",
            "double yearsToExpiry",
            "String optionTradingsymbol",
            "Double optionPrice",
            "String underlyingTradingsymbol",
            "Double underlyingPrice",
            "Double forward",
            "Boolean sameExpiryFuture",
            "String model",
            "double rate",
            "double dividendYield",
            "OffsetDateTime expiry",
            "OffsetDateTime calculatedAt");
    assertThat(members(OptionGreeks.class))
        .containsExactlyInAnyOrder(
            "new(@Nullable Double, @Nullable Double, @Nullable Double, @Nullable Double, @Nullable"
                + " Double, @Nullable Double, @Nullable Double, String, double, String, @Nullable"
                + " Double, @Nullable String, @Nullable Double, @Nullable Double, @Nullable"
                + " Boolean, String, double, double, OffsetDateTime, OffsetDateTime)",
            "@Nullable Double price()",
            "@Nullable Double iv()",
            "@Nullable Double delta()",
            "@Nullable Double gamma()",
            "@Nullable Double theta()",
            "@Nullable Double vega()",
            "@Nullable Double rho()",
            "String status()",
            "double yearsToExpiry()",
            "String optionTradingsymbol()",
            "@Nullable Double optionPrice()",
            "@Nullable String underlyingTradingsymbol()",
            "@Nullable Double underlyingPrice()",
            "@Nullable Double forward()",
            "@Nullable Boolean sameExpiryFuture()",
            "String model()",
            "double rate()",
            "double dividendYield()",
            "OffsetDateTime expiry()",
            "OffsetDateTime calculatedAt()",
            "boolean equals(Object)",
            "int hashCode()",
            "String toString()");
  }

  @Test
  void theAnalyticsFunctionsAndTheChainAnalyticsInterfaceAreExactlyThePinnedOnes() {
    assertThat(Analytics.class.getConstructors()).isEmpty();
    assertThat(members(Analytics.class))
        .containsExactlyInAnyOrder(
            "static @Nullable BigDecimal pcr(List<ChainRow>)",
            "static @Nullable BigDecimal pcr(List<ChainRow>, @Nullable String)",
            "static @Nullable MaxPain maxPain(List<ChainRow>)",
            "static Buildup classifyBuildup(@Nullable Number, @Nullable Number)",
            "static BuildupReading buildupFromSnapshot(Map<String, ?>)");
    assertThat(ChainAnalytics.class.isSealed()).isTrue();
    assertThat(ChainAnalytics.class.getPermittedSubclasses())
        .containsExactly(OptionChainSnapshot.class);
    assertThat(members(ChainAnalytics.class))
        .containsExactlyInAnyOrder(
            "List<ChainRow> rows()",
            "default @Nullable BigDecimal pcr()",
            "default @Nullable BigDecimal pcr(@Nullable String)",
            "default @Nullable MaxPain maxPain()");
    assertThat(members(MaxPain.class))
        .contains(
            "new(BigDecimal, Map<BigDecimal, BigDecimal>)",
            "Map<BigDecimal, BigDecimal> payouts()");
  }

  @Test
  void theOcoRowInterfaceHasExactlyThePinnedMembersAndBothGttRowsImplementIt() {
    assertThat(OcoRow.class.isInterface()).isTrue();
    assertThat(members(OcoRow.class))
        .containsExactlyInAnyOrder(
            "@Nullable GttAlertType alertType()",
            "@Nullable OcoLegRow ocoFirst()",
            "@Nullable OcoLegRow ocoSecond()",
            "List<OcoTrigger> ocoTriggers()",
            "default boolean isOco()",
            "default @Nullable OcoSide stopLoss()",
            "default @Nullable OcoSide target()");
    assertThat(OcoRow.class).isAssignableFrom(Gtt.class).isAssignableFrom(TriggeredGtt.class);
  }

  /** The sandbox switch's public names (§6.8), pinned member by member. */
  @Test
  void theEnvironmentSwitchHasExactlyThePinnedPublicMembers() {
    assertThat(ApiEnvironment.class.isEnum()).isTrue();
    assertThat(
            members(
                ApiEnvironment.class, name -> !name.equals("values") && !name.equals("valueOf")))
        .containsExactlyInAnyOrder(
            "static @Nullable ApiEnvironment ofWire(@Nullable String)", "String wire()");
    assertThat(members(ClientConfig.class, name -> name.equals("apiEnvironment")))
        .containsExactly("@Nullable ApiEnvironment apiEnvironment()");
    assertThat(members(ClientConfig.Builder.class, name -> name.equals("apiEnvironment")))
        .containsExactly("ClientConfig.Builder apiEnvironment(@Nullable ApiEnvironment)");
    for (Class<?> type :
        List.of(
            TradeSmart.class,
            AsyncTradeSmart.class,
            TradeSmartStream.class,
            AsyncTradeSmartStream.class)) {
      assertThat(members(type, name -> name.equals("apiEnvironment")))
          .as(type.getSimpleName())
          .containsExactly("ApiEnvironment apiEnvironment()");
    }
    assertThat(
            Arrays.stream(ClientConfig.class.getFields())
                .filter(f -> f.getName().startsWith("SANDBOX_"))
                .map(java.lang.reflect.Field::getName)
                .toList())
        .containsExactlyInAnyOrder(
            "SANDBOX_BASE_URL",
            "SANDBOX_WS_URL",
            "SANDBOX_AUTHORIZE_URL",
            "SANDBOX_SCRIPT_MASTER_BASE_URL");
  }

  /** Only the two GTT list rows are OCO rows: no user code can implement {@code OcoRow}. */
  @Test
  void theOcoRowInterfaceIsSealedToTheTwoGttRows() {
    assertThat(OcoRow.class.isSealed()).isTrue();
    assertThat(OcoRow.class.getPermittedSubclasses())
        .containsExactlyInAnyOrder(Gtt.class, TriggeredGtt.class);
  }

  @Test
  void theOcoLegAndItsBuilderHaveExactlyThePinnedMembers() {
    assertThat(members(OcoLeg.class))
        .containsExactlyInAnyOrder(
            "static OcoLeg.Builder builder()",
            "@Nullable Object triggerValue()",
            "@Nullable Object price()",
            "@Nullable OrderType orderType()",
            "@Nullable Object triggerPrice()",
            "String toString()");
    assertThat(members(OcoLeg.Builder.class))
        .containsExactlyInAnyOrder(
            "OcoLeg.Builder triggerValue(@Nullable BigDecimal)",
            "OcoLeg.Builder triggerValue(@Nullable String)",
            "OcoLeg.Builder triggerValue(long)",
            "OcoLeg.Builder triggerValue(double)",
            "OcoLeg.Builder price(@Nullable BigDecimal)",
            "OcoLeg.Builder price(@Nullable String)",
            "OcoLeg.Builder price(long)",
            "OcoLeg.Builder price(double)",
            "OcoLeg.Builder orderType(@Nullable OrderType)",
            "OcoLeg.Builder orderType(@Nullable String)",
            "OcoLeg.Builder triggerPrice(@Nullable BigDecimal)",
            "OcoLeg.Builder triggerPrice(@Nullable String)",
            "OcoLeg.Builder triggerPrice(long)",
            "OcoLeg.Builder triggerPrice(double)",
            "OcoLeg build()");
  }

  @Test
  void thePlaceOcoParamsAndItsBuilderHaveExactlyThePinnedMembers() {
    assertThat(members(PlaceOcoParams.class))
        .containsExactlyInAnyOrderElementsOf(ocoParamsMembers("PlaceOcoParams"));
    assertThat(members(PlaceOcoParams.Builder.class))
        .containsExactlyInAnyOrderElementsOf(ocoBuilderMembers("PlaceOcoParams"));
  }

  @Test
  void theModifyOcoParamsAndItsBuilderHaveExactlyThePinnedMembers() {
    assertThat(members(ModifyOcoParams.class))
        .containsExactlyInAnyOrderElementsOf(ocoParamsMembers("ModifyOcoParams"));
    assertThat(members(ModifyOcoParams.Builder.class))
        .containsExactlyInAnyOrderElementsOf(ocoBuilderMembers("ModifyOcoParams"));
  }

  @Test
  void theOcoCallsOnBothClientsAreExactlyThePinnedOnes() {
    Predicate<String> oco = name -> name.contains("Oco");
    assertThat(members(TradeSmart.class, oco))
        .containsExactlyInAnyOrder(
            "String placeOco(PlaceOcoParams)",
            "String modifyOco(String, ModifyOcoParams)",
            "String cancelOco(String)");
    assertThat(members(AsyncTradeSmart.class, oco))
        .containsExactlyInAnyOrder(
            "CompletableFuture<String> placeOco(PlaceOcoParams)",
            "CompletableFuture<String> modifyOco(String, ModifyOcoParams)",
            "CompletableFuture<String> cancelOco(String)");
  }

  @Test
  void theDerivedCallsOnBothClientsAreExactlyThePinnedOnes() {
    Predicate<String> derived = Set.of("optionGreeks", "optionChainSnapshot", "buildup")::contains;
    assertThat(members(TradeSmart.class, derived))
        .containsExactlyInAnyOrderElementsOf(derivedCalls(""));
    assertThat(members(AsyncTradeSmart.class, derived))
        .containsExactlyInAnyOrderElementsOf(derivedCalls("CompletableFuture"));
  }

  /**
   * The derived calls: {@code Exchange} and {@code String} exchanges, {@code BigDecimal}, {@code
   * String}, {@code long} and {@code double} strikes, as {@code optionChain}; results wrapped in
   * {@code wrapper<...>} unless {@code wrapper} is empty.
   */
  private static Set<String> derivedCalls(String wrapper) {
    Set<String> out = new TreeSet<>();
    for (String exchange : List.of("Exchange", "String")) {
      String greeks = wrapped(wrapper, "OptionGreeks") + " optionGreeks(" + exchange + ", String";
      out.add(greeks + ")");
      out.add(greeks + ", OptionGreeksParams)");
      for (String strike : List.of("BigDecimal", "String", "long", "double")) {
        String chain =
            wrapped(wrapper, "OptionChainSnapshot")
                + " optionChainSnapshot("
                + exchange
                + ", String, "
                + strike;
        out.add(chain + ")");
        out.add(chain + ", int)");
      }
      out.add(wrapped(wrapper, "BuildupReading") + " buildup(" + exchange + ", String)");
    }
    return out;
  }

  private static String wrapped(String wrapper, String type) {
    return wrapper.isEmpty() ? type : wrapper + "<" + type + ">";
  }

  @Test
  void theOptionGreeksParamsAndItsBuilderHaveExactlyThePinnedMembers() {
    assertThat(members(OptionGreeksParams.class))
        .containsExactlyInAnyOrder(
            "static OptionGreeksParams.Builder builder()",
            "double rate()",
            "double dividendYield()",
            "@Nullable Object optionPrice()",
            "@Nullable Object underlyingPrice()",
            "@Nullable Object spotPrice()",
            "@Nullable String expiryTime()",
            "String toString()");
    String b = "OptionGreeksParams.Builder ";
    Set<String> setters = new TreeSet<>();
    setters.add(b + "rate(double)");
    setters.add(b + "dividendYield(double)");
    for (String price : List.of("optionPrice", "underlyingPrice", "spotPrice")) {
      for (String type :
          List.of("@Nullable BigDecimal", "@Nullable String", "double", "long", "int")) {
        setters.add(b + price + "(" + type + ")");
      }
    }
    setters.add(b + "expiryTime(@Nullable String)");
    setters.add("OptionGreeksParams build()");
    assertThat(members(OptionGreeksParams.Builder.class)).isEqualTo(setters);
  }

  /** The accessors of {@code PlaceOcoParams} and {@code ModifyOcoParams} (the same fields). */
  private static Set<String> ocoParamsMembers(String type) {
    return Set.of(
        "static " + type + ".Builder builder()",
        "@Nullable Exchange exchange()",
        "@Nullable String tradingsymbol()",
        "@Nullable TransactionType transactionType()",
        "@Nullable Long quantity()",
        "@Nullable Product product()",
        "@Nullable OcoLeg stopLoss()",
        "@Nullable OcoLeg target()",
        "@Nullable String tag()",
        "@Nullable Validity validity()",
        "@Nullable GttValidity alertValidity()",
        "String toString()");
  }

  /** The setters of the two OCO params builders (the same fields). */
  private static Set<String> ocoBuilderMembers(String type) {
    String b = type + ".Builder ";
    return Set.of(
        b + "exchange(@Nullable Exchange)",
        b + "exchange(@Nullable String)",
        b + "tradingsymbol(@Nullable String)",
        b + "transactionType(@Nullable TransactionType)",
        b + "transactionType(@Nullable String)",
        b + "quantity(long)",
        b + "product(@Nullable Product)",
        b + "product(@Nullable String)",
        b + "stopLoss(@Nullable OcoLeg)",
        b + "target(@Nullable OcoLeg)",
        b + "tag(@Nullable String)",
        b + "validity(@Nullable Validity)",
        b + "validity(@Nullable String)",
        b + "alertValidity(@Nullable GttValidity)",
        b + "alertValidity(@Nullable String)",
        type + " build()");
  }

  private static Set<String> members(Class<?> type) {
    return members(type, name -> true);
  }

  /**
   * The public constructors ({@code new(...)}, name {@code new}) and public declared methods of
   * {@code type} whose name passes {@code names}, as {@code [static |default ]<return>
   * <name>(<parameters>)} with simple type names and a {@code @Nullable} mark where the type
   * carries it.
   */
  private static Set<String> members(Class<?> type, Predicate<String> names) {
    Set<String> out = new TreeSet<>();
    for (Constructor<?> c : type.getConstructors()) {
      if (!names.test("new")) {
        continue;
      }
      out.add("new(" + parameters(c.getAnnotatedParameterTypes()) + ")");
    }
    for (Method m : type.getDeclaredMethods()) {
      if (!Modifier.isPublic(m.getModifiers())
          || m.isSynthetic()
          || m.isBridge()
          || !names.test(m.getName())) {
        continue;
      }
      String prefix = Modifier.isStatic(m.getModifiers()) ? "static " : "";
      if (m.isDefault()) {
        prefix = "default ";
      }
      out.add(
          prefix
              + text(m.getAnnotatedReturnType())
              + " "
              + m.getName()
              + "("
              + parameters(m.getAnnotatedParameterTypes())
              + ")");
    }
    return out;
  }

  private static String parameters(AnnotatedType[] types) {
    return Arrays.stream(types).map(PublicSurfaceTest::text).collect(Collectors.joining(", "));
  }

  private static String text(AnnotatedType type) {
    String name =
        type.getType().getTypeName().replaceAll("\\b[a-z][a-z0-9_]*\\.", "").replace('$', '.');
    return (type.isAnnotationPresent(Nullable.class) ? "@Nullable " : "") + name;
  }

  /** A type a user can name: public, or protected nested, and every enclosing type is API too. */
  private static boolean isApi(Class<?> type) {
    if (type.isAnonymousClass() || type.isLocalClass() || type.isSynthetic()) {
      return false;
    }
    int modifiers = type.getModifiers();
    Class<?> outer = type.getDeclaringClass();
    if (outer == null) {
      return Modifier.isPublic(modifiers);
    }
    return (Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers)) && isApi(outer);
  }

  private static String relative(String packageName) {
    return packageName.equals(ROOT) ? "" : packageName.substring(ROOT.length() + 1);
  }
}
