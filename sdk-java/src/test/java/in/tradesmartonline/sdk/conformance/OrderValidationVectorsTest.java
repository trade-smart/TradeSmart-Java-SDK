package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.params.ModifyGttParams;
import in.tradesmartonline.sdk.params.ModifyOrderParams;
import in.tradesmartonline.sdk.params.OrderMarginParams;
import in.tradesmartonline.sdk.params.PlaceGttParams;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import java.util.function.LongConsumer;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code order_validation.json} (§2.4, §2.8): each order or GTT call's endpoint and exact body
 * bytes, or the {@link RequestValidationException} with its wire keys and nothing sent, on both
 * clients through the in-memory transport. The vector's Python argument names map to the camelCase
 * builder setters; a price given as text goes through {@code price(String)}, a JSON integer through
 * {@code price(long)} and a JSON decimal through {@code price(double)}. An argument Java cannot
 * express goes through {@link Skips}.
 */
class OrderValidationVectorsTest {

  private static final String FILE = "order_validation.json";

  /** The vectors' uid. */
  private static final String CLIENT_ID = "TEST123";

  /** The reply does not matter for the payload: a rejection (a write is never retried). */
  private static final String REPLY = "{\"stat\":\"Not_Ok\",\"emsg\":\"synthetic rejection\"}";

  /** Which client runs a case. */
  enum Client {
    SYNC,
    ASYNC
  }

  /** An argument Java cannot write (conformance README "Inexpressible cases"). */
  private static final class Inexpressible extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  private static final Map<String, BiFunction<TradeSmart, Map<?, ?>, Object>> SYNC =
      Map.ofEntries(
          Map.entry("place_order", (c, a) -> c.placeOrder(placeOrder(a))),
          Map.entry("modify_order", (c, a) -> c.modifyOrder(text(a, "order_id"), modifyOrder(a))),
          Map.entry("cancel_order", (c, a) -> c.cancelOrder(text(a, "order_id"))),
          Map.entry("exit_order", (c, a) -> c.exitOrder(text(a, "order_id"), text(a, "product"))),
          Map.entry("order_margin", (c, a) -> c.orderMargin(orderMargin(a))),
          Map.entry("place_gtt", (c, a) -> c.placeGtt(placeGtt(a))),
          Map.entry("modify_gtt", (c, a) -> c.modifyGtt(text(a, "alert_id"), modifyGtt(a))),
          Map.entry("cancel_gtt", (c, a) -> c.cancelGtt(text(a, "alert_id"))));

  private static final Map<String, BiFunction<AsyncTradeSmart, Map<?, ?>, CompletableFuture<?>>>
      ASYNC =
          Map.ofEntries(
              Map.entry("place_order", (c, a) -> c.placeOrder(placeOrder(a))),
              Map.entry(
                  "modify_order", (c, a) -> c.modifyOrder(text(a, "order_id"), modifyOrder(a))),
              Map.entry("cancel_order", (c, a) -> c.cancelOrder(text(a, "order_id"))),
              Map.entry(
                  "exit_order", (c, a) -> c.exitOrder(text(a, "order_id"), text(a, "product"))),
              Map.entry("order_margin", (c, a) -> c.orderMargin(orderMargin(a))),
              Map.entry("place_gtt", (c, a) -> c.placeGtt(placeGtt(a))),
              Map.entry("modify_gtt", (c, a) -> c.modifyGtt(text(a, "alert_id"), modifyGtt(a))),
              Map.entry("cancel_gtt", (c, a) -> c.cancelGtt(text(a, "alert_id"))));

  static Stream<Arguments> cases() {
    List<Arguments> out = new ArrayList<>();
    for (VectorFiles.VectorCase c : VectorFiles.load(FILE).cases()) {
      for (Client client : Client.values()) {
        out.add(Arguments.of(c.name(), client, c));
      }
    }
    return out.stream();
  }

  @ParameterizedTest(name = "{0} [{1}]")
  @MethodSource("cases")
  void vector(String name, Client client, VectorFiles.VectorCase c) throws Exception {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    String call = (String) input.get("call");
    Map<?, ?> args = (Map<?, ?>) input.get("arguments");
    assertThat(SYNC).as("a mapping for %s", call).containsKey(call);
    assertThat(ASYNC).as("an async mapping for %s", call).containsKey(call);

    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok(REPLY));
    TradeSmart.Options options =
        TradeSmart.Options.builder().accessToken("synthetic-token").build();
    @Nullable Throwable error;
    try {
      if (client == Client.SYNC) {
        try (TradeSmart ts = TestClients.sync(CLIENT_ID, options, h.wiring())) {
          error = OutcomeWordsVectorsTest.syncError(() -> SYNC.get(call).apply(ts, args));
        }
      } else {
        try (AsyncTradeSmart ts = TestClients.async(CLIENT_ID, options, h.wiring())) {
          error = OutcomeWordsVectorsTest.asyncError(ASYNC.get(call).apply(ts, args));
        }
      }
    } catch (Inexpressible e) {
      error = e; // thrown while the async call's arguments were built
    }
    if (error instanceof Inexpressible) {
      assertThat(h.transport.calls()).isZero();
      Skips.skip(FILE, name);
      return;
    }

    if (expected.containsKey("error")) {
      assertThat(expected.get("error")).isEqualTo("RequestValidationError");
      assertThat(error).isInstanceOf(RequestValidationException.class);
      List<String> fields = new ArrayList<>();
      for (RequestValidationException.FieldError e :
          ((RequestValidationException) error).errors()) {
        e.loc().forEach(part -> fields.add(String.valueOf(part)));
      }
      fields.sort(null);
      assertThat(fields).isEqualTo(expected.get("fields"));
      assertThat(h.transport.calls()).as("nothing sent").isZero();
      assertThat(h.outcomeLines()).as("no outcome line").isEmpty();
      return;
    }
    assertThat(error)
        .as("only the synthetic rejection")
        .isNotInstanceOf(RequestValidationException.class);
    assertThat(h.transport.count()).as("one request").isEqualTo(1);
    String path = h.transport.requests().get(0).uri().getPath();
    assertThat(path.substring(path.lastIndexOf('/') + 1)).isEqualTo(expected.get("endpoint"));
    assertThat(h.transport.body(0)).isEqualTo(expected.get("body"));
  }

  // ------------------------------------------------------------------ parameters

  private static PlaceOrderParams placeOrder(Map<?, ?> a) {
    PlaceOrderParams.Builder b = PlaceOrderParams.builder();
    ifText(a, "exchange", b::exchange);
    ifText(a, "tradingsymbol", b::tradingsymbol);
    ifQuantity(a, "quantity", b::quantity);
    ifText(a, "transaction_type", b::transactionType);
    ifText(a, "product", b::product);
    ifText(a, "order_type", b::orderType);
    ifPrice(a, "price", b::price, b::price, b::price);
    ifPrice(a, "trigger_price", b::triggerPrice, b::triggerPrice, b::triggerPrice);
    ifText(a, "validity", b::validity);
    ifQuantity(a, "disclosed_quantity", b::disclosedQuantity);
    if (a.containsKey("amo")) {
      b.amo((Boolean) a.get("amo"));
    }
    ifText(a, "tag", b::tag);
    ifPrice(a, "book_loss_price", b::bookLossPrice, b::bookLossPrice, b::bookLossPrice);
    ifPrice(a, "book_profit_price", b::bookProfitPrice, b::bookProfitPrice, b::bookProfitPrice);
    ifPrice(a, "trail_price", b::trailPrice, b::trailPrice, b::trailPrice);
    ifPrice(a, "market_protection", b::marketProtection, b::marketProtection, b::marketProtection);
    ifText(a, "algo_id", b::algoId);
    return b.build();
  }

  private static ModifyOrderParams modifyOrder(Map<?, ?> a) {
    ModifyOrderParams.Builder b = ModifyOrderParams.builder();
    ifText(a, "exchange", b::exchange);
    ifText(a, "tradingsymbol", b::tradingsymbol);
    ifQuantity(a, "quantity", b::quantity);
    ifPrice(a, "price", b::price, b::price, b::price);
    ifText(a, "order_type", b::orderType);
    ifText(a, "product", b::product);
    ifPrice(a, "trigger_price", b::triggerPrice, b::triggerPrice, b::triggerPrice);
    ifText(a, "validity", b::validity);
    ifText(a, "tag", b::tag);
    ifPrice(a, "book_loss_price", b::bookLossPrice, b::bookLossPrice, b::bookLossPrice);
    ifPrice(a, "book_profit_price", b::bookProfitPrice, b::bookProfitPrice, b::bookProfitPrice);
    ifPrice(a, "trail_price", b::trailPrice, b::trailPrice, b::trailPrice);
    ifText(a, "algo_id", b::algoId);
    return b.build();
  }

  private static OrderMarginParams orderMargin(Map<?, ?> a) {
    OrderMarginParams.Builder b = OrderMarginParams.builder();
    ifText(a, "exchange", b::exchange);
    ifText(a, "tradingsymbol", b::tradingsymbol);
    ifQuantity(a, "quantity", b::quantity);
    ifPrice(a, "price", b::price, b::price, b::price);
    ifText(a, "product", b::product);
    ifText(a, "transaction_type", b::transactionType);
    ifText(a, "order_type", b::orderType);
    ifPrice(a, "trigger_price", b::triggerPrice, b::triggerPrice, b::triggerPrice);
    ifPrice(a, "book_loss_price", b::bookLossPrice, b::bookLossPrice, b::bookLossPrice);
    ifText(a, "order_id", b::orderId);
    ifText(a, "sno_number", b::snoNumber);
    return b.build();
  }

  private static PlaceGttParams placeGtt(Map<?, ?> a) {
    PlaceGttParams.Builder b = PlaceGttParams.builder();
    ifText(a, "exchange", b::exchange);
    ifText(a, "tradingsymbol", b::tradingsymbol);
    ifText(a, "alert_type", b::alertType);
    ifPrice(a, "trigger_value", b::triggerValue, b::triggerValue, b::triggerValue);
    ifQuantity(a, "quantity", b::quantity);
    ifText(a, "transaction_type", b::transactionType);
    ifText(a, "product", b::product);
    ifText(a, "order_type", b::orderType);
    ifText(a, "tag", b::tag);
    ifPrice(a, "price", b::price, b::price, b::price);
    ifPrice(a, "trigger_price", b::triggerPrice, b::triggerPrice, b::triggerPrice);
    ifText(a, "validity", b::validity);
    ifText(a, "alert_validity", b::alertValidity);
    ifQuantity(a, "disclosed_quantity", b::disclosedQuantity);
    return b.build();
  }

  private static ModifyGttParams modifyGtt(Map<?, ?> a) {
    ModifyGttParams.Builder b = ModifyGttParams.builder();
    ifText(a, "exchange", b::exchange);
    ifText(a, "tradingsymbol", b::tradingsymbol);
    ifText(a, "alert_type", b::alertType);
    ifPrice(a, "trigger_value", b::triggerValue, b::triggerValue, b::triggerValue);
    ifQuantity(a, "quantity", b::quantity);
    ifText(a, "transaction_type", b::transactionType);
    ifText(a, "product", b::product);
    ifText(a, "order_type", b::orderType);
    ifText(a, "tag", b::tag);
    ifPrice(a, "price", b::price, b::price, b::price);
    ifPrice(a, "trigger_price", b::triggerPrice, b::triggerPrice, b::triggerPrice);
    ifText(a, "validity", b::validity);
    ifText(a, "alert_validity", b::alertValidity);
    ifQuantity(a, "disclosed_quantity", b::disclosedQuantity);
    return b.build();
  }

  // ------------------------------------------------------------------ arguments

  /** A string argument; an integer for a string parameter cannot be written in Java. */
  private static String text(Map<?, ?> args, String key) {
    Object value = args.get(key);
    if (value instanceof String s) {
      return s;
    }
    throw new Inexpressible();
  }

  /** Sets a text (or enum word) argument when the case gives one ({@code null}: not given). */
  private static void ifText(Map<?, ?> args, String key, Consumer<String> setter) {
    if (args.get(key) != null) {
      setter.accept(text(args, key));
    }
  }

  /** Sets a whole-number argument; a boolean cannot be passed to {@code quantity(long)}. */
  private static void ifQuantity(Map<?, ?> args, String key, LongConsumer setter) {
    Object value = args.get(key);
    if (value == null) {
      return;
    }
    if (value instanceof JsonNumber n && n.text().matches("-?\\d+")) {
      setter.accept(Long.parseLong(n.text()));
      return;
    }
    throw new Inexpressible();
  }

  /**
   * Sets a price argument through the overload its JSON form maps to: text → {@code price(String)},
   * integer → {@code price(long)}, decimal → {@code price(double)}; a boolean cannot be passed to
   * any of them.
   */
  private static void ifPrice(
      Map<?, ?> args,
      String key,
      Consumer<String> asText,
      LongConsumer asLong,
      DoubleConsumer asDouble) {
    Object value = args.get(key);
    if (value == null) {
      return;
    }
    if (value instanceof String s) {
      asText.accept(s);
    } else if (value instanceof JsonNumber n && n.text().matches("-?\\d+")) {
      asLong.accept(Long.parseLong(n.text()));
    } else if (value instanceof JsonNumber n) {
      asDouble.accept(new BigDecimal(n.text()).doubleValue());
    } else {
      throw new Inexpressible();
    }
  }
}
