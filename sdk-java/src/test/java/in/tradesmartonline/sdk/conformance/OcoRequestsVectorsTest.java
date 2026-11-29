package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.wire.JData;
import in.tradesmartonline.sdk.params.ModifyOcoParams;
import in.tradesmartonline.sdk.params.OcoLeg;
import in.tradesmartonline.sdk.params.PlaceOcoParams;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code oco_requests.json} (§2.9): each OCO call's endpoint and exact body bytes (key order
 * significant), or the {@link RequestValidationException} with the vector's {@code loc} as its one
 * error's path and nothing sent, on both clients through the in-memory transport.
 *
 * <p>The vector's Python argument names map to the camelCase builder setters; a value is passed
 * through the overload its JSON form maps to (text → {@code String}, a JSON integer → {@code long},
 * another JSON number → {@code BigDecimal} from its text); {@code stop_loss} / {@code target} are
 * {@link OcoLeg}s. An argument Java's types cannot express goes through {@link Skips}.
 */
class OcoRequestsVectorsTest {

  private static final String FILE = "oco_requests.json";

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
    String method = (String) input.get("method");
    Map<?, ?> params = (Map<?, ?>) input.get("params");
    String uid = (String) input.get("uid");

    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok(REPLY));
    TradeSmart.Options options =
        TradeSmart.Options.builder().accessToken("synthetic-token").build();
    @Nullable Throwable error;
    try {
      if (client == Client.SYNC) {
        try (TradeSmart ts = TestClients.sync(uid, options, h.wiring())) {
          error = OutcomeWordsVectorsTest.syncError(() -> sync(ts, method, input, params));
        }
      } else {
        try (AsyncTradeSmart ts = TestClients.async(uid, options, h.wiring())) {
          error = OutcomeWordsVectorsTest.asyncError(async(ts, method, input, params));
        }
      }
    } catch (Inexpressible e) {
      error = e; // thrown while the arguments were built
    }
    if (error instanceof Inexpressible) {
      assertThat(h.transport.calls()).isZero();
      Skips.skip(FILE, name);
      return;
    }

    if (expected.containsKey("error")) {
      assertThat(expected.get("error")).isEqualTo("RequestValidationError");
      assertThat(error).isInstanceOf(RequestValidationException.class);
      List<RequestValidationException.FieldError> errors =
          ((RequestValidationException) error).errors();
      assertThat(errors).as("one error").hasSize(1);
      assertThat(path(errors.get(0).loc())).isEqualTo(path((List<?>) expected.get("loc")));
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
    @SuppressWarnings("unchecked")
    Map<String, Object> payload = (Map<String, Object>) expected.get("payload");
    assertThat(h.transport.body(0))
        .isEqualTo(new String(JData.encode(payload), StandardCharsets.UTF_8));
  }

  private static Object sync(TradeSmart ts, String method, Map<?, ?> input, Map<?, ?> params) {
    return switch (method) {
      case "place_oco" -> ts.placeOco(place(params));
      case "modify_oco" -> ts.modifyOco(text(input, "alert_id"), modify(params));
      case "cancel_oco" -> ts.cancelOco(text(input, "alert_id"));
      default -> throw new AssertionError("unknown method " + method);
    };
  }

  private static CompletableFuture<String> async(
      AsyncTradeSmart ts, String method, Map<?, ?> input, Map<?, ?> params) {
    return switch (method) {
      case "place_oco" -> ts.placeOco(place(params));
      case "modify_oco" -> ts.modifyOco(text(input, "alert_id"), modify(params));
      case "cancel_oco" -> ts.cancelOco(text(input, "alert_id"));
      default -> throw new AssertionError("unknown method " + method);
    };
  }

  /** A {@code loc} as text parts (an array index is a JSON number in the vector). */
  private static List<String> path(List<?> loc) {
    List<String> out = new ArrayList<>();
    for (Object part : loc) {
      out.add(part instanceof JsonNumber n ? n.text() : String.valueOf(part));
    }
    return out;
  }

  // ------------------------------------------------------------------ parameters

  private static PlaceOcoParams place(Map<?, ?> a) {
    PlaceOcoParams.Builder b = PlaceOcoParams.builder();
    ifText(a, "exchange", b::exchange);
    ifText(a, "tradingsymbol", b::tradingsymbol);
    ifText(a, "transaction_type", b::transactionType);
    ifQuantity(a, "quantity", b::quantity);
    ifText(a, "product", b::product);
    ifLeg(a, "stop_loss", b::stopLoss);
    ifLeg(a, "target", b::target);
    ifText(a, "tag", b::tag);
    ifText(a, "validity", b::validity);
    ifText(a, "alert_validity", b::alertValidity);
    return b.build();
  }

  private static ModifyOcoParams modify(Map<?, ?> a) {
    ModifyOcoParams.Builder b = ModifyOcoParams.builder();
    ifText(a, "exchange", b::exchange);
    ifText(a, "tradingsymbol", b::tradingsymbol);
    ifText(a, "transaction_type", b::transactionType);
    ifQuantity(a, "quantity", b::quantity);
    ifText(a, "product", b::product);
    ifLeg(a, "stop_loss", b::stopLoss);
    ifLeg(a, "target", b::target);
    ifText(a, "tag", b::tag);
    ifText(a, "validity", b::validity);
    ifText(a, "alert_validity", b::alertValidity);
    return b.build();
  }

  private static void ifLeg(Map<?, ?> args, String key, Consumer<OcoLeg> setter) {
    Object value = args.get(key);
    if (value == null) {
      return;
    }
    if (!(value instanceof Map<?, ?> leg)) {
      throw new Inexpressible();
    }
    OcoLeg.Builder b = OcoLeg.builder();
    Object trigger = leg.get("trigger_value");
    if (trigger != null) {
      price(trigger, b::triggerValue, b::triggerValue, b::triggerValue);
    }
    Object price = leg.get("price");
    if (price != null) {
      price(price, b::price, b::price, b::price);
    }
    ifText(leg, "order_type", b::orderType);
    Object triggerPrice = leg.get("trigger_price");
    if (triggerPrice != null) {
      price(triggerPrice, b::triggerPrice, b::triggerPrice, b::triggerPrice);
    }
    setter.accept(b.build());
  }

  // ------------------------------------------------------------------ arguments

  /** A string argument; any other JSON type cannot be passed to a {@code String} parameter. */
  private static String text(Map<?, ?> args, String key) {
    Object value = args.get(key);
    if (value instanceof String s) {
      return s;
    }
    throw new Inexpressible();
  }

  /** Sets a text (or enum word) argument when the case gives one. */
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
   * A price-like argument through the overload its JSON form maps to: text → {@code String}, an
   * integer → {@code long}, another number → {@code BigDecimal} from its text; a boolean cannot be
   * passed to any of them.
   */
  private static void price(
      Object value, Consumer<String> asText, LongConsumer asLong, Consumer<BigDecimal> asDecimal) {
    if (value instanceof String s) {
      asText.accept(s);
    } else if (value instanceof JsonNumber n && n.text().matches("-?\\d+")) {
      asLong.accept(Long.parseLong(n.text()));
    } else if (value instanceof JsonNumber n) {
      asDecimal.accept(new BigDecimal(n.text()));
    } else {
      throw new Inexpressible();
    }
  }
}
