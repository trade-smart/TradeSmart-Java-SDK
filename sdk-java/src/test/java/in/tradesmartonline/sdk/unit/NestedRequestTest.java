package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.conformance.VectorFiles;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.impl.wire.JData;
import in.tradesmartonline.sdk.params.RequestParams;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * {@code request()} with a nested OCO body built by hand (sdk-behaviour.md §3.2, §2.9): {@code
 * LinkedHashMap} / {@code List} values encode in their own order to the same bytes as the vector's
 * body; the OCO names are state-changing in any case (never retried); a {@code null} at any depth
 * is refused as a top-level {@code null} is, with nothing sent; and no log line or exception
 * message holds a nested secret, symbol, price or trigger.
 */
class NestedRequestTest {

  private static final String CLIENT_ID = "TEST123";
  private static final String UNAVAILABLE = "Service Unavailable";
  private static final String CREATED = "{\"stat\":\"OI created\",\"al_id\":\"26111800000001\"}";

  /** What one {@code request()} did. */
  private record Run(@Nullable Object result, @Nullable Throwable error, Harness harness) {}

  private static Run run(
      String endpoint, Map<String, ?> payload, RequestParams params, InMemoryTransport.Reply... r) {
    Harness h = new Harness();
    h.transport.reply(r);
    TradeSmart.Options options =
        TradeSmart.Options.builder().accessToken("synthetic-token").build();
    try (TradeSmart ts = TestClients.sync(CLIENT_ID, options, h.wiring())) {
      return new Run(ts.request(endpoint, payload, params), null, h);
    } catch (RuntimeException e) {
      return new Run(null, e, h);
    }
  }

  private static RequestParams notFlagged() {
    return RequestParams.builder().stateChanging(false).build();
  }

  /**
   * {@code oco_requests.json} {@code place_buy_limit_limit}'s expected body, as the file has it.
   */
  @SuppressWarnings("unchecked")
  private static Map<String, Object> vectorPayload() {
    for (VectorFiles.VectorCase c : VectorFiles.load("oco_requests.json").cases()) {
      if (c.name().equals("place_buy_limit_limit")) {
        return (Map<String, Object>) ((Map<?, ?>) c.expected()).get("payload");
      }
    }
    throw new AssertionError("no place_buy_limit_limit case");
  }

  /** The same body built by hand, as a caller would. */
  private static Map<String, @Nullable Object> handPayload() {
    Map<String, @Nullable Object> body = new LinkedHashMap<>();
    body.put("uid", "TESTUID");
    body.put("tsym", "RELIANCE-EQ");
    body.put("exch", "NSE");
    body.put("validity", "GTT");
    body.put("ai_t", "LMT_BOS_O");
    List<@Nullable Object> triggers = new ArrayList<>();
    triggers.add(pairs("var_name", "x", "d", "1430"));
    triggers.add(pairs("var_name", "y", "d", "1170"));
    body.put("oivariable", triggers);
    body.put("place_order_params", leg("1440"));
    body.put("place_order_params_leg2", leg("1160"));
    return body;
  }

  private static Map<String, @Nullable Object> leg(String price) {
    return pairs(
        "tsym",
        "RELIANCE-EQ",
        "exch",
        "NSE",
        "trantype",
        "B",
        "prctyp",
        "LMT",
        "prd",
        "C",
        "ret",
        "DAY",
        "actid",
        "TESTUID",
        "uid",
        "TESTUID",
        "qty",
        "1",
        "prc",
        price,
        "ordersource",
        "API");
  }

  private static Map<String, @Nullable Object> pairs(String... kv) {
    Map<String, @Nullable Object> out = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      out.put(kv[i], kv[i + 1]);
    }
    return out;
  }

  @Test
  void aHandBuiltNestedBodyIsSentAsTheVectorsBytesOnce() {
    Run ok = run("PlaceOCOOrder", handPayload(), notFlagged(), InMemoryTransport.ok(CREATED));
    assertThat(ok.error()).isNull();
    assertThat(ok.harness().transport.count()).isOne();
    assertThat(ok.harness().transport.requests().get(0).body())
        .isEqualTo(JData.encode(vectorPayload()));
    assertThat(ok.harness().transport.requests().get(0).uri().getPath()).endsWith("/PlaceOCOOrder");

    Run unavailable =
        run(
            "PlaceOCOOrder",
            handPayload(),
            notFlagged(),
            InMemoryTransport.status(503, UNAVAILABLE),
            InMemoryTransport.status(503, UNAVAILABLE));
    assertThat(unavailable.error()).isInstanceOf(OrderStatusUnknownException.class);
    assertThat(unavailable.harness().transport.count()).as("never retried").isOne();
    assertThat(unavailable.harness().transport.stateChangingFlags()).containsExactly(true);
  }

  @Test
  void aLowerCaseOcoNameIsStillStateChangingAndNeverRetried() {
    Run run =
        run(
            "placeocoorder",
            handPayload(),
            notFlagged(),
            InMemoryTransport.status(503, UNAVAILABLE),
            InMemoryTransport.status(503, UNAVAILABLE),
            InMemoryTransport.status(503, UNAVAILABLE));
    assertThat(run.error()).isInstanceOf(OrderStatusUnknownException.class);
    assertThat(run.harness().transport.count()).isOne();
    assertThat(run.harness().transport.requests().get(0).uri().getPath())
        .endsWith("/PlaceOCOOrder");
  }

  @Test
  @SuppressWarnings("unchecked")
  void aNullAtAnyDepthIsRefusedAsATopLevelNullIsWithNothingSent() {
    Map<String, @Nullable Object> topLevel = handPayload();
    topLevel.put("tsym", null);
    Run top = run("PlaceOCOOrder", topLevel, notFlagged(), InMemoryTransport.ok(CREATED));
    assertThat(top.error()).isNotNull();
    assertThat(top.harness().transport.count()).isZero();

    Map<String, @Nullable Object> inLeg = handPayload();
    ((Map<String, @Nullable Object>) inLeg.get("place_order_params")).put("prc", null);
    Run leg = run("PlaceOCOOrder", inLeg, notFlagged(), InMemoryTransport.ok(CREATED));
    assertThat(leg.error()).isExactlyInstanceOf(top.error().getClass());
    assertThat(leg.harness().transport.count()).isZero();

    Map<String, @Nullable Object> inList = handPayload();
    ((List<@Nullable Object>) inList.get("oivariable")).add(null);
    Run list = run("PlaceOCOOrder", inList, notFlagged(), InMemoryTransport.ok(CREATED));
    assertThat(list.error()).isExactlyInstanceOf(top.error().getClass());
    assertThat(list.harness().transport.count()).isZero();
  }

  @Test
  @SuppressWarnings("unchecked")
  void noLogLineOrExceptionMessageHoldsANestedValue() {
    Map<String, @Nullable Object> body = handPayload();
    ((Map<String, @Nullable Object>) body.get("place_order_params")).put("susertoken", "abc123xyz");
    List<String> needles = List.of("abc123xyz", "RELIANCE-EQ", "1440", "1430");

    Run accepted = run("PlaceOCOOrder", body, notFlagged(), InMemoryTransport.ok(CREATED));
    assertThat(accepted.error()).isNull();
    Run unknown =
        run("PlaceOCOOrder", body, notFlagged(), InMemoryTransport.status(503, UNAVAILABLE));
    assertThat(unknown.error()).isInstanceOf(OrderStatusUnknownException.class);

    for (Run run : List.of(accepted, unknown)) {
      Harness h = run.harness();
      assertThat(h.orders.messages("INFO")).as("the outcome line was logged").isNotEmpty();
      for (CapturedLog log : List.of(h.orders, h.transportLog, h.root)) {
        for (CapturedLog.Line line : log.lines()) {
          assertThat(line.message()).doesNotContain(needles);
        }
      }
    }
    for (Throwable e = unknown.error(); e != null; e = e.getCause()) {
      assertThat(String.valueOf(e.getMessage())).doesNotContain(needles);
      assertThat(e.toString()).doesNotContain(needles);
    }
  }
}
