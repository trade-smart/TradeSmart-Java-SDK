package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import in.tradesmartonline.sdk.enums.GttAlertType;
import in.tradesmartonline.sdk.enums.OrderStatus;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.models.ModelParseException;
import in.tradesmartonline.sdk.impl.models.ModelSupport;
import in.tradesmartonline.sdk.impl.models.ParseContext;
import in.tradesmartonline.sdk.impl.models.Specs;
import in.tradesmartonline.sdk.impl.models.StreamMessages;
import in.tradesmartonline.sdk.impl.types.UnknownShapes;
import in.tradesmartonline.sdk.models.Gtt;
import in.tradesmartonline.sdk.models.Holding;
import in.tradesmartonline.sdk.models.OcoLegRow;
import in.tradesmartonline.sdk.models.OcoRow;
import in.tradesmartonline.sdk.models.OcoTrigger;
import in.tradesmartonline.sdk.models.Order;
import in.tradesmartonline.sdk.models.ProductInfo;
import in.tradesmartonline.sdk.models.Quote;
import in.tradesmartonline.sdk.models.SecurityInfo;
import in.tradesmartonline.sdk.models.StreamMessage;
import in.tradesmartonline.sdk.models.TouchlineAck;
import in.tradesmartonline.sdk.models.TriggeredGtt;
import in.tradesmartonline.sdk.models.UnknownMessage;
import in.tradesmartonline.sdk.models.UserDetails;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Generated models parsed by the model engine (sdk-behaviour.md §7.1–7.3). */
class ModelParsingTest {

  private static final Path FIXTURES = Path.of("..", "specifications", "test-fixtures");

  private static Object fixture(String name) throws IOException {
    Object parsed =
        JsonReader.parse(Files.readString(FIXTURES.resolve(name), StandardCharsets.UTF_8));
    assertThat(parsed).isNotNull();
    return parsed;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> firstOrderRow() throws IOException {
    List<Object> rows = (List<Object>) fixture("order_book_success.json");
    return new LinkedHashMap<>((Map<String, Object>) rows.get(0));
  }

  @Test
  void anOrderRowParsesWithExactNumbersExtraAndRaw() throws IOException {
    Map<String, Object> row = firstOrderRow();
    row.put("norenordno", new JsonNumber("26111500000123456789"));
    row.put("zz_future_key", "kept");
    row.put("exchordid", null);

    Order order = Order.parse(row);

    assertThat(order.orderId()).isEqualTo("26111500000123456789");
    assertThat(order.price()).isInstanceOf(BigDecimal.class);
    assertThat(order.price()).isEqualByComparingTo("1584.00");
    assertThat(order.price().toPlainString()).isEqualTo("1584.00");
    assertThat(order.quantity()).isEqualTo(1L);
    assertThat(order.product()).isSameAs(Product.BO);
    assertThat(order.status()).isSameAs(OrderStatus.REJECTED);
    assertThat(order.exchangeOrderId()).isNull();
    assertThat(order.norentm()).hasToString("2026-06-20T16:12:50+05:30");

    assertThat(order.extra()).containsEntry("zz_future_key", "kept");
    assertThat(order.extra()).doesNotContainKey("norenordno");

    Map<String, Object> raw = order.raw();
    assertThat(new ArrayList<>(raw.keySet())).containsExactlyElementsOf(row.keySet());
    assertThat(raw).containsEntry("exchordid", null);
    assertThat(raw.get("norenordno")).isEqualTo(new BigDecimal("26111500000123456789"));
    assertThatThrownBy(() -> raw.put("x", "y")).isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> order.extra().clear())
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  @SuppressWarnings("unchecked")
  void rawAndExtraHoldBigDecimalNumbersAndNoInternalTypes() {
    String text =
        "{\"stat\":\"Ok\",\"lp\":1E+2,\"ls\":25,\"v\":12345678901234567,\"zz_num\":0.10,"
            + "\"zz_obj\":{\"a\":[1,{\"b\":26111500000123456789}],\"c\":-0.0},"
            + "\"zz_list\":[[3.50]]}";
    Map<String, Object> wire = (Map<String, Object>) JsonReader.parse(text);
    assertThat(wire).isNotNull();

    Quote quote = Quote.parse(wire);

    assertThat(quote.lastPrice()).isNotNull();
    assertThat(quote.lastPrice().toPlainString()).isEqualTo("100");
    assertThat(quote.volume()).isNotNull();
    assertThat(quote.volume().toPlainString()).isEqualTo("12345678901234567");
    assertThat(quote.raw().get("lp")).isEqualTo(new BigDecimal("1E+2"));
    assertThat(quote.raw().get("ls")).isEqualTo(new BigDecimal("25"));
    assertThat(quote.extra().get("zz_num")).isEqualTo(new BigDecimal("0.10"));
    Map<String, Object> obj = (Map<String, Object>) quote.extra().get("zz_obj");
    List<Object> a = (List<Object>) obj.get("a");
    assertThat(a.get(0)).isEqualTo(new BigDecimal("1"));
    assertThat(((Map<String, Object>) a.get(1)).get("b"))
        .isEqualTo(new BigDecimal("26111500000123456789"));
    assertThat(obj.get("c")).isEqualTo(new BigDecimal("-0.0"));
    assertThatThrownBy(() -> a.add("x")).isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> obj.put("x", "y")).isInstanceOf(UnsupportedOperationException.class);

    List<String> internalTypes = new ArrayList<>();
    collectInternalTypes(quote.raw(), "raw", internalTypes);
    collectInternalTypes(quote.extra(), "extra", internalTypes);
    assertThat(internalTypes).isEmpty();
  }

  /** Every value reachable from {@code value} whose class is not a public JDK type is listed. */
  private static void collectInternalTypes(Object value, String path, List<String> out) {
    if (value == null) {
      return;
    }
    if (value instanceof Map<?, ?> map) {
      map.forEach((k, v) -> collectInternalTypes(v, path + "." + k, out));
    } else if (value instanceof List<?> list) {
      for (int i = 0; i < list.size(); i++) {
        collectInternalTypes(list.get(i), path + "." + i, out);
      }
    } else if (!(value instanceof String
        || value instanceof BigDecimal
        || value instanceof Boolean
        || value instanceof Long
        || value instanceof Integer)) {
      out.add(path + ": " + value.getClass().getName());
    }
    if (value.getClass().getName().startsWith("in.tradesmartonline.sdk.impl")) {
      out.add(path + ": " + value.getClass().getName());
    }
  }

  @Test
  void aLenientFieldWithABadValueBecomesNullAndIsReportedOnce() throws IOException {
    Map<String, Object> row = firstOrderRow();
    row.put("prc", "not a price");
    row.put("qty", "1.5");
    List<String> reports = new ArrayList<>();
    ParseContext ctx =
        ParseContext.defaults().withLenientFields((model, keys) -> reports.add(model + " " + keys));

    Order order = ModelSupport.parse(Specs.ORDER, row, ctx);

    assertThat(order.price()).isNull();
    assertThat(order.quantity()).isNull();
    assertThat(order.raw()).containsEntry("prc", "not a price");
    assertThat(reports).containsExactly("Order [prc, qty]");
  }

  @Test
  void aProtectedFieldWithABadValueFailsTheWholeModel() throws IOException {
    Map<String, Object> row = firstOrderRow();
    row.put("norenordno", Boolean.TRUE);
    row.put("prc", "not a price");

    assertThatThrownBy(() -> Order.parse(row))
        .isInstanceOfSatisfying(
            ModelParseException.class,
            e -> {
              assertThat(e.fields()).containsExactly("norenordno");
              assertThat(e.protectedKey()).isTrue();
              assertThat(e.model()).isEqualTo("Order");
              assertThat(e.getMessage())
                  .isEqualTo("Could not parse Order response (fields: norenordno)")
                  .doesNotContain("true")
                  .doesNotContain("not a price");
              assertThat(e.getCause()).isNull();
            });

    Map<String, Object> badStatus = firstOrderRow();
    badStatus.put("status", Map.of("a", "b"));
    assertThatThrownBy(() -> Order.parse(badStatus))
        .isInstanceOfSatisfying(
            ModelParseException.class, e -> assertThat(e.fields()).containsExactly("status"));
  }

  @Test
  void thePublicParseThrowsTheContractsResponseParseExceptionCaughtByName() throws IOException {
    Map<String, Object> row = firstOrderRow();
    row.put("norenordno", Boolean.TRUE);
    row.put("susertoken", "synthetic-secret");
    ResponseParseException caught = null;
    try {
      Order.parse(row);
    } catch (ResponseParseException e) {
      caught = e;
    }
    assertThat(caught).isNotNull().isInstanceOf(TradeSmartException.class);
    assertThat(caught.endpoint()).isEqualTo("Order");
    assertThat(caught.httpStatus()).isNull();
    assertThat(caught.getMessage())
        .isEqualTo("Could not parse Order response (fields: norenordno)");
    assertThat(caught.body())
        .contains("\"norenordno\":true")
        .contains("\"susertoken\":\"***\"")
        .doesNotContain("synthetic-secret");
    assertThat(caught.getCause()).isNull();

    assertThatThrownBy(
            () ->
                ModelSupport.parse(
                    Specs.QUOTE, List.of(1), ParseContext.defaults().withEndpoint("GetQuotes")))
        .isInstanceOfSatisfying(
            ResponseParseException.class,
            e -> {
              assertThat(e.endpoint()).isEqualTo("GetQuotes");
              assertThat(e.body()).isEqualTo("[1]");
            });
  }

  @Test
  @SuppressWarnings("unchecked")
  void aQuoteParsesTheLppBandUlppAndLlppAsBigDecimalAndAbsentIsNull() throws IOException {
    Quote quote = Quote.parse((Map<String, Object>) fixture("get_quotes_success.json"));
    assertThat(quote.ulpp()).isEqualByComparingTo("20.65");
    assertThat(quote.llpp()).isEqualByComparingTo("0.05");
    assertThat(quote.extra()).doesNotContainKeys("ulpp", "llpp");

    Quote none = Quote.parse(Map.of("stat", "Ok"));
    assertThat(none.ulpp()).isNull();
    assertThat(none.llpp()).isNull();
  }

  @Test
  void securityInfoReadsSymnamWhenSymnameIsAbsentAndPrefersSymname() {
    SecurityInfo alias = SecurityInfo.parse(Map.of("stat", "Ok", "symnam", "INFY"));
    assertThat(alias.symname()).isEqualTo("INFY");
    assertThat(alias.extra()).doesNotContainKey("symnam");
    assertThat(alias.raw()).containsEntry("symnam", "INFY");

    Map<String, Object> both = new LinkedHashMap<>();
    both.put("symnam", "OLD");
    both.put("symname", "NEW");
    SecurityInfo preferred = SecurityInfo.parse(both);
    assertThat(preferred.symname()).isEqualTo("NEW");
    assertThat(preferred.extra()).isEmpty();

    assertThat(SecurityInfo.parse(Map.of("symname", "INFY")).symname()).isEqualTo("INFY");
    assertThatThrownBy(() -> SecurityInfo.parse(Map.of("symnam", List.of())))
        .isInstanceOfSatisfying(
            ModelParseException.class, e -> assertThat(e.fields()).containsExactly("symnam"));
  }

  /** Numbers whose plain text would be enormous (or impossible): never expanded anywhere. */
  private static final List<String> HUGE_EXPONENTS =
      List.of("1e2147483648", "1e2147483647", "1e-2147483647", "1e200000000", "1e2147483649");

  /**
   * Loads and initialises the model classes (the generated specs, records, enums, the redactor)
   * outside the timed region: under the parallel run their first use alone can take seconds.
   */
  private static void warmUp() {
    ParseContext quiet = ParseContext.defaults();
    StreamMessages.parse(json("{\"t\":\"om\",\"norenordno\":true,\"zz\":1}"), quiet);
    Quote.parse(json("{\"stat\":\"Ok\",\"zz\":1}"));
    assertThatThrownBy(() -> Order.parse(json("{\"norenordno\":true,\"zz\":1}")))
        .isInstanceOf(ResponseParseException.class);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> json(String text) {
    Map<String, Object> wire = (Map<String, Object>) JsonReader.parse(text);
    assertThat(wire).isNotNull();
    return wire;
  }

  @Test
  void aFailingRecordWithAHugeExponentThrowsResponseParseExceptionQuickly() {
    warmUp();
    for (String n : HUGE_EXPONENTS) {
      Map<String, Object> wire =
          json("{\"norenordno\":true,\"zz\":" + n + ",\"nested\":[" + n + "]}");
      assertTimeoutPreemptively(
          Duration.ofSeconds(2),
          () ->
              assertThatThrownBy(() -> Order.parse(wire))
                  .as(n)
                  .isInstanceOfSatisfying(
                      ResponseParseException.class,
                      e -> {
                        assertThat(e.getMessage()).doesNotContain("zz");
                        assertThat(e.body()).contains("\"zz\":").hasSizeLessThanOrEqualTo(2000);
                      }));
    }
  }

  @Test
  void aFailingStreamMessageWithAHugeExponentIsAnUnknownMessage() {
    warmUp();
    List<ModelParseException> failures = new ArrayList<>();
    ParseContext ctx = ParseContext.defaults().withStreamFailures(failures::add);
    for (String n : HUGE_EXPONENTS) {
      Map<String, Object> wire = json("{\"t\":\"om\",\"norenordno\":true,\"zz\":" + n + "}");
      StreamMessage message =
          assertTimeoutPreemptively(Duration.ofSeconds(2), () -> StreamMessages.parse(wire, ctx));
      assertThat(message).as(n).isInstanceOf(UnknownMessage.class);
    }
    assertThat(failures).hasSize(HUGE_EXPONENTS.size());
  }

  @Test
  void aSuccessfulParseKeepsAHugeExponentInRawAndExtraWithoutExpandingIt() {
    warmUp();
    for (String n : HUGE_EXPONENTS) {
      Map<String, Object> wire =
          json("{\"stat\":\"Ok\",\"zz\":" + n + ",\"zz_list\":[{\"a\":" + n + "}]}");
      Quote quote = assertTimeoutPreemptively(Duration.ofSeconds(2), () -> Quote.parse(wire));
      Object zz = quote.extra().get("zz");
      assertThat(zz).as(n).isInstanceOfAny(BigDecimal.class, String.class);
      assertThat(quote.raw().get("zz")).isEqualTo(zz);
      if (zz instanceof BigDecimal d) {
        assertThat(d).isEqualTo(new BigDecimal(n));
      } else {
        assertThat(zz).isEqualTo(n);
      }
      assertThat(assertTimeoutPreemptively(Duration.ofSeconds(2), () -> quote.toString().length()))
          .isLessThan(10_000);
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void aJsonNumberWhoseExponentIsOutOfRangeIsKeptAsItsText() {
    Map<String, Object> wire =
        (Map<String, Object>)
            JsonReader.parse(
                "{\"stat\":\"Ok\",\"zz\":1e2147483649,\"zz_edge\":1e2147483648,"
                    + "\"zz_obj\":{\"a\":[1E-2147483649]}}");
    assertThat(wire).isNotNull();
    Quote quote = Quote.parse(wire);
    assertThat(quote.extra().get("zz")).isEqualTo("1e2147483649");
    assertThat(quote.raw().get("zz")).isEqualTo("1e2147483649");
    // Scale Integer.MIN_VALUE: JDK 21+ could hold it, JDK 17 cannot; text on every JDK.
    assertThat(quote.extra().get("zz_edge")).isEqualTo("1e2147483648");
    assertThat(quote.raw().get("zz_edge")).isEqualTo("1e2147483648");
    Map<String, Object> obj = (Map<String, Object>) quote.extra().get("zz_obj");
    assertThat((List<Object>) obj.get("a")).containsExactly("1E-2147483649");
  }

  @Test
  void aRecordBuiltByUserCodeKeepsTheListAndMapGuarantees() {
    List<String> exch = new ArrayList<>(List.of("NSE"));
    Map<String, Object> raw = new LinkedHashMap<>();
    raw.put("b", "x");
    raw.put("a", null);
    ProductInfo info = new ProductInfo(Product.CNC, "CNC", exch, raw, nullMap());
    exch.add("BSE");
    raw.put("c", "y");

    assertThat(info.exch()).containsExactly("NSE");
    assertThatThrownBy(() -> info.exch().add("X"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(new ArrayList<>(info.raw().keySet())).containsExactly("b", "a");
    assertThat(info.raw()).containsEntry("a", null);
    assertThatThrownBy(() -> info.raw().put("z", "z"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(info.extra()).isEmpty();

    ProductInfo noList = new ProductInfo(null, null, nullList(), Map.of(), Map.of());
    assertThat(noList.exch()).isEmpty();
  }

  @SuppressWarnings("NullAway")
  private static List<String> nullList() {
    return null;
  }

  @SuppressWarnings("NullAway")
  private static Map<String, Object> nullMap() {
    return null;
  }

  @Test
  void anUnknownEnumValueIsKeptAndABlankOneIsNull() throws IOException {
    Map<String, Object> row = firstOrderRow();
    row.put("status", "PARTIALLY_DONE");
    row.put("prd", " ");
    Order order = Order.parse(row);
    assertThat(order.status().wire()).isEqualTo("PARTIALLY_DONE");
    assertThat(order.status().isKnown()).isFalse();
    assertThat(order.product()).isNull();
  }

  @Test
  void aStrictModelFailsOnAnyBadFieldAndOnANonObject() {
    Map<String, Object> wire = new LinkedHashMap<>();
    wire.put("stat", "Ok");
    wire.put("lp", "abc");
    wire.put("ls", "1.5");
    assertThatThrownBy(() -> ModelSupport.parse(Specs.QUOTE, wire, ParseContext.defaults()))
        .isInstanceOfSatisfying(
            ModelParseException.class,
            e -> {
              assertThat(e.fields()).containsExactly("lp", "ls");
              assertThat(e.protectedKey()).isFalse();
            });

    assertThatThrownBy(
            () ->
                ModelSupport.parse(
                    Specs.QUOTE, "text", ParseContext.defaults().withEndpoint("GetQuotes")))
        .isInstanceOf(ModelParseException.class)
        .hasMessage("Could not parse GetQuotes response (expected a JSON object)");

    Quote quote = Quote.parse(Map.of("stat", "Ok", "lp", "101.10"));
    assertThat(quote.lastPrice()).isEqualByComparingTo("101.10");
  }

  @Test
  @SuppressWarnings("unchecked")
  void nestedModelsAndListsKeepTheirOwnMaskedRaw() throws IOException {
    Map<String, Object> wire =
        new LinkedHashMap<>((Map<String, Object>) fixture("user_details_success.json"));
    List<Object> products = new ArrayList<>((List<Object>) wire.get("prarr"));
    Map<String, Object> first = new LinkedHashMap<>((Map<String, Object>) products.get(0));
    first.put("susertoken", "synthetic-secret");
    products.set(0, first);
    wire.put("prarr", products);
    wire.put("Access_Token", "synthetic-secret");

    UserDetails details = UserDetails.parse(wire);

    assertThat(details.exarr()).contains("NSE", "MCX");
    assertThatThrownBy(() -> details.exarr().add("X"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(details.prarr()).hasSize(5);
    assertThat(details.prarr().get(0).product()).isSameAs(Product.CNC);
    assertThat(details.prarr().get(0).raw()).containsEntry("susertoken", "***");
    assertThat(details.raw()).containsEntry("Access_Token", "***");
    assertThat(details.raw().toString()).doesNotContain("synthetic-secret");
    Object nested = ((List<Object>) details.raw().get("prarr")).get(0);
    assertThat((Map<String, Object>) nested).containsEntry("susertoken", "***");
    assertThat(details.requestTime()).hasToString("2026-06-20T15:09:30+05:30");
  }

  @Test
  void anAbsentListIsEmptyAndABadListItemFailsWithItsPath() {
    UserDetails empty = UserDetails.parse(Map.of("stat", "Ok"));
    assertThat(empty.exarr()).isEmpty();
    assertThat(empty.prarr()).isEmpty();

    assertThatThrownBy(() -> UserDetails.parse(Map.of("exarr", List.of("NSE", Boolean.TRUE))))
        .isInstanceOfSatisfying(
            ModelParseException.class, e -> assertThat(e.fields()).containsExactly("exarr.1"));
    assertThatThrownBy(
            () -> UserDetails.parse(Map.of("prarr", List.of(Map.of("exch", List.of(Map.of()))))))
        .isInstanceOfSatisfying(
            ModelParseException.class,
            e -> assertThat(e.fields()).containsExactly("prarr.0.exch.0"));
  }

  @Test
  void aNestedListFailureInALenientRecordNullsTheTopLevelField() {
    Map<String, Object> wire = new LinkedHashMap<>();
    wire.put("exch_tsym", List.of("not an object"));
    wire.put("holdqty", "3");
    List<String> reports = new ArrayList<>();
    ParseContext ctx =
        ParseContext.defaults().withLenientFields((model, keys) -> reports.add(model + " " + keys));
    Holding holding = ModelSupport.parse(Specs.HOLDING, wire, ctx);
    assertThat(holding.instruments()).isEmpty();
    assertThat(holding.holdqty()).isEqualTo(3L);
    assertThat(reports).containsExactly("Holding [exch_tsym]");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> firstOcoRow(String fixture) throws IOException {
    for (Object item : (List<Object>) fixture(fixture)) {
      Map<String, Object> row = (Map<String, Object>) item;
      if (row.containsKey("place_order_params")) {
        return new LinkedHashMap<>(row);
      }
    }
    throw new AssertionError("no OCO row in " + fixture);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> withLegValue(
      Map<String, Object> row, String legKey, String key, Object value) {
    Map<String, Object> leg = new LinkedHashMap<>((Map<String, Object>) row.get(legKey));
    leg.put(key, value);
    row.put(legKey, leg);
    return row;
  }

  @Test
  void anOcoRowParsesItsLegsAndTriggers() throws IOException {
    Gtt gtt = Gtt.parse(firstOcoRow("pending_gtts_success.json"));
    TriggeredGtt triggered = TriggeredGtt.parse(firstOcoRow("triggered_gtts_success.json"));

    for (OcoLegRow leg :
        List.of(gtt.ocoFirst(), gtt.ocoSecond(), triggered.ocoFirst(), triggered.ocoSecond())) {
      assertThat(leg).isNotNull();
      assertThat(leg.quantity()).isNotNull();
      assertThat(leg.price()).isNotNull();
    }
    assertThat(gtt.alertType()).isIn(GttAlertType.OCO_BUY, GttAlertType.OCO_SELL);
    assertThat(gtt.ocoTriggers()).extracting(OcoTrigger::varName).containsExactly("x", "y");
    assertThat(gtt.ocoTriggers()).allSatisfy(t -> assertThat(t.triggerValue()).isNotNull());
    assertThat(gtt.ocoFirst().extra()).containsKey("ipaddr");
  }

  @Test
  @SuppressWarnings("unchecked")
  void everyRowOfTheGttListFixturesParsesAndTheOcoRowsHaveLegsTriggersAndSides()
      throws IOException {
    int ocoRows = 0;
    for (String fixture : List.of("pending_gtts_success.json", "triggered_gtts_success.json")) {
      for (Object item : (List<Object>) fixture(fixture)) {
        Map<String, Object> row = (Map<String, Object>) item;
        OcoRow parsed = fixture.startsWith("pending") ? Gtt.parse(row) : TriggeredGtt.parse(row);
        if (!parsed.isOco()) {
          assertThat(parsed.ocoTriggers()).as(fixture).isEmpty();
          assertThat(parsed.stopLoss()).as(fixture).isNull();
          continue;
        }
        ocoRows++;
        assertThat(parsed.ocoFirst()).as(fixture).isNotNull();
        assertThat(parsed.ocoSecond()).as(fixture).isNotNull();
        assertThat(parsed.ocoTriggers()).as(fixture).hasSize(2);
        assertThat(parsed.stopLoss()).as(fixture).isNotNull();
        assertThat(parsed.target()).as(fixture).isNotNull();
      }
    }
    assertThat(ocoRows).as("OCO rows in the fixtures").isGreaterThanOrEqualTo(2);
  }

  /**
   * §2.9 / {@code models.json} leniency: only a top-level field of a lenient record is nulled; a
   * nested record (a leg, the trigger list) that fails is {@code null} (the list empty) as a whole,
   * reported as its top-level key, and the row still parses.
   */
  @Test
  void aFailingNestedLenientRecordIsNullAsAWholeNotFieldByField() throws IOException {
    Map<String, Object> row = firstOcoRow("pending_gtts_success.json");
    withLegValue(row, "place_order_params", "qty", "abc");
    withLegValue(row, "place_order_params_leg2", "prc", "x");
    List<String> reports = new ArrayList<>();
    ParseContext ctx =
        ParseContext.defaults().withLenientFields((model, keys) -> reports.add(model + " " + keys));

    Gtt gtt = ModelSupport.parse(Specs.GTT, row, ctx);

    assertThat(gtt.ocoFirst()).isNull();
    assertThat(gtt.ocoSecond()).isNull();
    assertThat(gtt.ocoTriggers()).hasSize(2);
    assertThat(gtt.raw()).containsKey("place_order_params");
    assertThat(reports).containsExactly("Gtt [place_order_params, place_order_params_leg2]");

    Map<String, Object> badTrigger = firstOcoRow("triggered_gtts_success.json");
    badTrigger.put("oivariable", List.of(Map.of("var_name", "x", "d", "zz")));
    badTrigger.put("place_order_params", "abc");
    TriggeredGtt triggered = TriggeredGtt.parse(badTrigger);
    assertThat(triggered.ocoTriggers()).isEmpty();
    assertThat(triggered.ocoFirst()).isNull();
    assertThat(triggered.ocoSecond()).isNotNull();
    assertThat(triggered.alertId()).isNotBlank();

    // Parsed on its own, the leg is the lenient top-level record and nulls the field only.
    OcoLegRow leg = OcoLegRow.parse(Map.of("qty", "abc", "prc", "1440.00"));
    assertThat(leg.quantity()).isNull();
    assertThat(leg.price()).isEqualByComparingTo("1440");
  }

  @Test
  void anUnknownTimeShapeIsReportedThroughTheContextRegistry() {
    List<String> shapes = new ArrayList<>();
    ParseContext ctx = ParseContext.defaults().withShapes(new UnknownShapes(), shapes::add);
    UserDetails details =
        ModelSupport.parse(Specs.USER_DETAILS, Map.of("request_time", "2026/06/20 10:00"), ctx);
    assertThat(details.requestTime()).isNull();
    assertThat(shapes).containsExactly("9999/99/99 99:99");
  }

  @Test
  void streamMessagesDispatchOnTAndNeverThrow() {
    List<ModelParseException> failures = new ArrayList<>();
    ParseContext ctx = ParseContext.defaults().withStreamFailures(failures::add);

    StreamMessage ack =
        StreamMessages.parse(Map.of("t", "tk", "e", "NSE", "tk", "22", "lp", "1156.00"), ctx);
    assertThat(ack).isInstanceOf(TouchlineAck.class);
    assertThat(((TouchlineAck) ack).lastPrice()).isEqualByComparingTo("1156.00");
    assertThat(ack.t()).isEqualTo("tk");

    StreamMessage unknown = StreamMessages.parse(Map.of("t", "zz", "a", "b"), ctx);
    assertThat(unknown).isInstanceOf(UnknownMessage.class);
    assertThat(unknown.t()).isEqualTo("zz");
    assertThat(unknown.extra()).containsEntry("a", "b").doesNotContainKey("t");

    StreamMessage failed = StreamMessages.parse(Map.of("t", "om", "norenordno", true), ctx);
    assertThat(failed).isInstanceOf(UnknownMessage.class);
    assertThat(failed.raw()).containsEntry("norenordno", true);
    assertThat(failures).hasSize(1);
    assertThat(failures.get(0).fields()).containsExactly("norenordno");

    StreamMessage noType = StreamMessages.parse(Map.of("t", 5), ctx);
    assertThat(noType).isInstanceOf(UnknownMessage.class);
    assertThat(noType.t()).isEmpty();
  }
}
