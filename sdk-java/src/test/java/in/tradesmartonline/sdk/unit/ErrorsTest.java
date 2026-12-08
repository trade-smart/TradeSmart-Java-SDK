package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.errors.APIException;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.NetworkException;
import in.tradesmartonline.sdk.errors.NotFoundException;
import in.tradesmartonline.sdk.errors.OrderRejectedException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.PriceBandException;
import in.tradesmartonline.sdk.errors.RateLimitException;
import in.tradesmartonline.sdk.errors.RequestTimeoutException;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.errors.RequestValidationException.FieldError;
import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.errors.ServerException;
import in.tradesmartonline.sdk.errors.SubscriptionLimitException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.errors.TransportException;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The §4.1 error taxonomy: names, parents, fields, redaction and no chained causes. */
class ErrorsTest {

  @Test
  void jsonNumbersInRawAreExactBigDecimalsAndNoInternalTypeLeaks() {
    Object body =
        JsonReader.parse(
            "{\"stat\":\"Not_Ok\",\"x\":1.10,\"id\":26111500000123,"
                + "\"list\":[2,{\"p\":1E+2}],\"susertoken\":\"abc\",\"n\":null}");
    APIException e = new APIException("X failed: HTTP 400", "X", 400, null, null, body);
    Map<?, ?> raw = (Map<?, ?>) e.raw();
    assertThat(raw).isNotNull();
    assertThat(raw.get("x")).isEqualTo(new BigDecimal("1.10"));
    assertThat(((BigDecimal) raw.get("x")).scale()).isEqualTo(2);
    assertThat(raw.get("id")).isEqualTo(new BigDecimal("26111500000123"));
    assertThat(raw.get("susertoken")).isEqualTo("***");
    assertThat(raw.containsKey("n")).isTrue();
    assertThat(raw.get("n")).isNull();
    List<String> internalTypes = new ArrayList<>();
    collectInternalTypes(raw, internalTypes);
    assertThat(internalTypes).isEmpty();
  }

  @Test
  void exceptionsSerializeWithTheirFields() throws Exception {
    RequestValidationException validation =
        new RequestValidationException(
            List.of(
                new FieldError(List.of("legs", 0, "qty"), "must be at least 1", "greater_than")));
    RequestValidationException copy = roundTrip(validation);
    assertThat(copy.errors()).isEqualTo(validation.errors());
    assertThat(copy.getMessage()).isEqualTo("Invalid request parameters: legs.0.qty");

    APIException api =
        new APIException(
            "X failed: HTTP 400",
            "X",
            400,
            null,
            null,
            JsonReader.parse("{\"stat\":\"Not_Ok\",\"x\":1.10,\"l\":[true,\"s\"]}"));
    APIException apiCopy = roundTrip(api);
    assertThat(apiCopy.raw()).isEqualTo(api.raw());
    assertThat(apiCopy.httpStatus()).isEqualTo(400);
  }

  @Test
  void aLocationHoldsOnlyNamesAndIndexes() {
    assertThatThrownBy(() -> new FieldError(List.of(new Object()), "m", "t"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static void collectInternalTypes(Object value, List<String> out) {
    if (value == null) {
      return;
    }
    if (value.getClass().getName().contains(".impl.")) {
      out.add(value.getClass().getName());
    }
    if (value instanceof Map<?, ?> map) {
      for (Object item : map.values()) {
        collectInternalTypes(item, out);
      }
    } else if (value instanceof List<?> list) {
      for (Object item : list) {
        collectInternalTypes(item, out);
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static <T> T roundTrip(T value) throws IOException, ClassNotFoundException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
      out.writeObject(value);
    }
    try (ObjectInputStream in =
        new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
      return (T) in.readObject();
    }
  }

  private static final List<Class<? extends TradeSmartException>> ALL =
      List.of(
          ConfigurationException.class,
          RequestValidationException.class,
          SubscriptionLimitException.class,
          TransportException.class,
          NetworkException.class,
          RequestTimeoutException.class,
          OrderStatusUnknownException.class,
          APIException.class,
          AuthenticationException.class,
          RateLimitException.class,
          NotFoundException.class,
          ServerException.class,
          OrderRejectedException.class,
          PriceBandException.class,
          ResponseParseException.class);

  @Test
  void everyClassHasTheParentOfTheContract() {
    assertThat(TradeSmartException.class.getSuperclass()).isEqualTo(RuntimeException.class);
    Map<Class<?>, Class<?>> parent = new LinkedHashMap<>();
    parent.put(ConfigurationException.class, TradeSmartException.class);
    parent.put(RequestValidationException.class, TradeSmartException.class);
    parent.put(SubscriptionLimitException.class, TradeSmartException.class);
    parent.put(TransportException.class, TradeSmartException.class);
    parent.put(NetworkException.class, TransportException.class);
    parent.put(RequestTimeoutException.class, TransportException.class);
    parent.put(OrderStatusUnknownException.class, TradeSmartException.class);
    parent.put(APIException.class, TradeSmartException.class);
    parent.put(AuthenticationException.class, APIException.class);
    parent.put(RateLimitException.class, APIException.class);
    parent.put(NotFoundException.class, APIException.class);
    parent.put(ServerException.class, APIException.class);
    parent.put(OrderRejectedException.class, APIException.class);
    parent.put(PriceBandException.class, OrderRejectedException.class);
    parent.put(ResponseParseException.class, TradeSmartException.class);
    assertThat(parent.keySet()).containsExactlyInAnyOrderElementsOf(ALL);
    parent.forEach((cls, sup) -> assertThat(cls.getSuperclass()).as(cls.getName()).isEqualTo(sup));
  }

  @Test
  void noPublicSignatureMentionsAnInternalType() {
    List<String> offenders = new ArrayList<>();
    List<Class<?>> classes = new ArrayList<>(ALL);
    classes.add(TradeSmartException.class);
    classes.add(FieldError.class);
    for (Class<?> cls : classes) {
      List<Executable> members = new ArrayList<>();
      for (Constructor<?> c : cls.getDeclaredConstructors()) {
        members.add(c);
      }
      for (Method m : cls.getDeclaredMethods()) {
        members.add(m);
      }
      for (Executable member : members) {
        if (!Modifier.isPublic(member.getModifiers())
            && !Modifier.isProtected(member.getModifiers())) {
          continue;
        }
        List<Type> types = new ArrayList<>(List.of(member.getGenericParameterTypes()));
        if (member instanceof Method method) {
          types.add(method.getGenericReturnType());
        }
        for (Type type : types) {
          if (type.getTypeName().contains(".impl.")) {
            offenders.add(member.toString());
          }
        }
      }
    }
    assertThat(offenders).isEmpty();
  }

  @Test
  void orderStatusUnknownHasNoCauseAndKeepsItsFields() {
    OrderStatusUnknownException e =
        new OrderStatusUnknownException("PlaceOrder", "outcome unknown - check orders()");
    assertThat(e.getCause()).isNull();
    assertThat(e.endpoint()).isEqualTo("PlaceOrder");
    assertThat(e.httpStatus()).isNull();
    assertThat(e.body()).isNull();
    assertThat(e.getMessage())
        .isEqualTo("PlaceOrder: order status unknown: outcome unknown - check orders()");

    OrderStatusUnknownException withBody =
        new OrderStatusUnknownException(
            "PlaceOrder", "not JSON", 502, "<html>" + "x".repeat(3000) + " Bearer abc");
    assertThat(withBody.getCause()).isNull();
    assertThat(withBody.httpStatus()).isEqualTo(502);
    assertThat(withBody.body()).hasSize(2000).startsWith("<html>xxx");
  }

  @Test
  void noErrorChainsACause() {
    List<TradeSmartException> samples = samples();
    assertThat(samples).hasSize(ALL.size() + 1);
    for (TradeSmartException e : samples) {
      assertThat(e.getCause()).as(e.getClass().getName()).isNull();
    }
  }

  @Test
  void apiExceptionKeepsItsFieldsAndRedactsRaw() {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("stat", "Not_Ok");
    body.put("emsg", "Session Expired");
    body.put("susertoken", "abc");
    body.put("request_time", "10:00:00 18-11-2026");
    APIException e =
        new APIException(
            "UserDetails failed: Session Expired",
            "UserDetails",
            200,
            "Session Expired",
            "10:00:00 18-11-2026",
            body);
    assertThat(e.getMessage()).isEqualTo("UserDetails failed: Session Expired");
    assertThat(e.endpoint()).isEqualTo("UserDetails");
    assertThat(e.httpStatus()).isEqualTo(200);
    assertThat(e.emsg()).isEqualTo("Session Expired");
    assertThat(e.requestTime()).isEqualTo("10:00:00 18-11-2026");
    assertThat(e.raw()).isInstanceOf(Map.class);
    assertThat(((Map<?, ?>) e.raw()).get("susertoken")).isEqualTo("***");
    assertThat(((Map<?, ?>) e.raw()).get("stat")).isEqualTo("Not_Ok");
    assertThat(body.get("susertoken")).as("input not mutated").isEqualTo("abc");
    assertThat(e.toString()).doesNotContain("abc");
    assertThat(String.valueOf(e.raw())).doesNotContain("abc");
    assertThatThrownBy(() -> ((Map<?, ?>) e.raw()).clear())
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void apiExceptionRawMayBeTextOrAList() {
    APIException text =
        new APIException(
            "QuickAuth failed: HTTP 500",
            "QuickAuth",
            500,
            null,
            null,
            "<html>{\"susertoken\":\"abc\"}</html>");
    assertThat(text.raw()).isEqualTo("<html>{\"susertoken\":\"***\"}</html>");
    APIException list =
        new APIException(
            "OrderBook failed: HTTP 404",
            "OrderBook",
            404,
            null,
            null,
            List.of(Map.of("access_token", "abc")));
    assertThat(String.valueOf(list.raw())).doesNotContain("abc").contains("***");
    APIException none = new APIException("X failed: HTTP 500", "X", null, null, null, null);
    assertThat(none.raw()).isNull();
    assertThat(none.httpStatus()).isNull();
  }

  @Test
  void messagesAreRedacted() {
    TradeSmartException e = new ConfigurationException("bad header Authorization: Bearer abc");
    assertThat(e.getMessage()).isEqualTo("bad header Authorization: Bearer ***");
    assertThat(e.toString()).doesNotContain("abc");
    APIException api = new APIException("X failed: code=abc", "X", 400, "code=abc", null, Map.of());
    assertThat(api.getMessage()).isEqualTo("X failed: code=***");
  }

  @Test
  void rateLimitCarriesRetryAfter() {
    RateLimitException e =
        new RateLimitException(
            "PlaceOrder: client rate limit (orders) exceeded",
            "PlaceOrder",
            null,
            null,
            null,
            null,
            Duration.ofMillis(1500));
    assertThat(e.retryAfter()).isEqualTo(Duration.ofMillis(1500));
    assertThat(e.endpoint()).isEqualTo("PlaceOrder");
    RateLimitException unknown =
        new RateLimitException("X failed: HTTP 429", "X", 429, null, null, null, null);
    assertThat(unknown.retryAfter()).isNull();
  }

  @Test
  void requestValidationNamesTheWireKeysNeverTheValues() {
    RequestValidationException e =
        RequestValidationException.of("qty", "greater_than_equal", "must be at least 1");
    assertThat(e.getMessage()).isEqualTo("Invalid request parameters: qty");
    assertThat(e.errors())
        .containsExactly(
            new FieldError(List.of("qty"), "must be at least 1", "greater_than_equal"));
    assertThat(e.getCause()).isNull();

    RequestValidationException several =
        new RequestValidationException(
            List.of(
                new FieldError(List.of("prc"), "must be positive", "greater_than"),
                new FieldError(List.of(), "MTF is not offered for MCX", "value_error")));
    assertThat(several.getMessage())
        .isEqualTo("Invalid request parameters: prc, MTF is not offered for MCX");
    assertThatThrownBy(() -> several.errors().clear())
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> several.errors().get(0).loc().clear())
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void requestValidationCanAddAFixedDetailAfterTheFields() {
    RequestValidationException e =
        new RequestValidationException(
            List.of(new FieldError(List.of("instruments", 2), "unknown exchange", "value_error")),
            "unknown exchange");
    assertThat(e.getMessage())
        .isEqualTo("Invalid request parameters: instruments.2 (unknown exchange)");
    assertThat(e.errors())
        .containsExactly(
            new FieldError(List.of("instruments", 2), "unknown exchange", "value_error"));
    assertThat(e.getCause()).isNull();
  }

  @Test
  void responseParseBodyIsRedactedAndCut() {
    ResponseParseException e =
        new ResponseParseException(
            "OrderBook: response is not JSON",
            "OrderBook",
            200,
            "{\"susertoken\":\"abc\"," + "y".repeat(3000));
    assertThat(e.body()).hasSize(2000).doesNotContain("abc").startsWith("{\"susertoken\":\"***\"");
    assertThat(e.endpoint()).isEqualTo("OrderBook");
    assertThat(e.httpStatus()).isEqualTo(200);
    assertThat(e.getCause()).isNull();
  }

  private static List<TradeSmartException> samples() {
    return List.of(
        new TradeSmartException("base"),
        new ConfigurationException("client is closed; create a new client"),
        RequestValidationException.of("qty", "value_error", "must be a whole number"),
        new SubscriptionLimitException("more than 1000 subscriptions"),
        new TransportException("transport"),
        new NetworkException("OrderBook: connection failed"),
        new RequestTimeoutException("OrderBook: timed out"),
        new OrderStatusUnknownException("PlaceOrder", "timed out after sending"),
        new APIException("X failed", "X", 400, null, null, null),
        new AuthenticationException("X failed: Session Expired", "X", 401, null, null, null),
        new RateLimitException("X failed: HTTP 429", "X", 429, null, null, null, null),
        new NotFoundException("X failed: HTTP 404", "X", 404, null, null, null),
        new ServerException("X failed: HTTP 500", "X", 500, null, null, null),
        new OrderRejectedException("PlaceOrder failed: bad", "PlaceOrder", 200, "bad", null, null),
        new PriceBandException("PlaceOrder failed: LPP", "PlaceOrder", 200, "LPP", null, null),
        new ResponseParseException("X: not JSON", "X", 200, "oops"));
  }
}
