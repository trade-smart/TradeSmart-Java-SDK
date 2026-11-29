package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.GttAlertType;
import in.tradesmartonline.sdk.enums.GttValidity;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.enums.Validity;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.params.ModifyGttParams;
import in.tradesmartonline.sdk.params.ModifyOrderParams;
import in.tradesmartonline.sdk.params.OrderMarginParams;
import in.tradesmartonline.sdk.params.PlaceGttParams;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import in.tradesmartonline.sdk.params.PlaceSlicedOrderParams;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * A {@code double} or {@code long} price is converted at the builder edge: no params getter ever
 * returns a {@code Double}; a finite double is its shortest decimal exactly, a non-finite one is
 * still refused by the call on its wire key with nothing sent.
 */
class OrderParamsPriceTest {

  private static final BigDecimal SHORTEST = new BigDecimal("101.1");

  private static void assertExact(Object value) {
    assertThat(value).isNotInstanceOf(Double.class).isInstanceOf(BigDecimal.class);
    assertThat(value).isEqualTo(SHORTEST); // equals: same digits and scale
  }

  @Test
  void everyDoubleSetterStoresTheShortestDecimal() {
    double d = 101.1;
    PlaceOrderParams po =
        PlaceOrderParams.builder()
            .price(d)
            .triggerPrice(d)
            .bookLossPrice(d)
            .bookProfitPrice(d)
            .trailPrice(d)
            .marketProtection(d)
            .build();
    List.of(
            po.price(),
            po.triggerPrice(),
            po.bookLossPrice(),
            po.bookProfitPrice(),
            po.trailPrice(),
            po.marketProtection())
        .forEach(OrderParamsPriceTest::assertExact);
    ModifyOrderParams mo =
        ModifyOrderParams.builder()
            .price(d)
            .triggerPrice(d)
            .bookLossPrice(d)
            .bookProfitPrice(d)
            .trailPrice(d)
            .build();
    List.of(
            mo.price(),
            mo.triggerPrice(),
            mo.bookLossPrice(),
            mo.bookProfitPrice(),
            mo.trailPrice())
        .forEach(OrderParamsPriceTest::assertExact);
    OrderMarginParams om =
        OrderMarginParams.builder().price(d).triggerPrice(d).bookLossPrice(d).build();
    List.of(om.price(), om.triggerPrice(), om.bookLossPrice())
        .forEach(OrderParamsPriceTest::assertExact);
    PlaceGttParams pg = PlaceGttParams.builder().triggerValue(d).price(d).triggerPrice(d).build();
    List.of(pg.triggerValue(), pg.price(), pg.triggerPrice())
        .forEach(OrderParamsPriceTest::assertExact);
    ModifyGttParams mg = ModifyGttParams.builder().triggerValue(d).price(d).triggerPrice(d).build();
    List.of(mg.triggerValue(), mg.price(), mg.triggerPrice())
        .forEach(OrderParamsPriceTest::assertExact);
  }

  /**
   * {@code PlaceSlicedOrderParams} converts a {@code double} at the setter too: every slice's order
   * holds the shortest decimal, and no {@code double} is kept anywhere in the class, its builder or
   * a lambda (a synthetic method with a {@code double} parameter would be one captured).
   */
  @Test
  void slicedOrderParamsConvertADoubleAtTheSetterAndHoldNone() {
    double d = 101.1;
    PlaceSlicedOrderParams sp =
        PlaceSlicedOrderParams.builder()
            .quantity(10)
            .price(d)
            .triggerPrice(d)
            .bookLossPrice(d)
            .bookProfitPrice(d)
            .trailPrice(d)
            .marketProtection(d)
            .build();
    for (PlaceOrderParams po : List.of(sp.order(), sp.withQuantity(3))) {
      List.of(
              po.price(),
              po.triggerPrice(),
              po.bookLossPrice(),
              po.bookProfitPrice(),
              po.trailPrice(),
              po.marketProtection())
          .forEach(OrderParamsPriceTest::assertExact);
    }
    assertThat(sp.withQuantity(3).quantity()).isEqualTo(3L);
    assertThat(sp.order().quantity()).isEqualTo(10L);
    for (Class<?> type :
        List.of(PlaceSlicedOrderParams.class, PlaceSlicedOrderParams.Builder.class)) {
      for (Field field : type.getDeclaredFields()) {
        assertThat(field.getType()).as(field.toString()).isNotIn(double.class, Double.class);
        assertThat(field.getGenericType().getTypeName())
            .as(field.toString())
            .doesNotContain("Consumer")
            .doesNotContain("Double");
      }
      for (Method method : type.getDeclaredMethods()) {
        if (Arrays.asList(method.getParameterTypes()).contains(double.class)) {
          assertThat(Modifier.isPublic(method.getModifiers()))
              .as("only the public setters take a double: %s", method)
              .isTrue();
        }
      }
    }
  }

  @Test
  void aLongPriceIsAnExactBigDecimalAndTextIsKeptAsGiven() {
    PlaceOrderParams p = PlaceOrderParams.builder().price(2000).triggerPrice("1999.50").build();
    assertThat(p.price()).isEqualTo(new BigDecimal("2000"));
    assertThat(p.triggerPrice()).isEqualTo("1999.50");
  }

  @Test
  void aNonFiniteDoubleIsNotADoubleAndTheCallRefusesItWithNothingSent() {
    for (double bad :
        new double[] {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
      PlaceOrderParams p = limitBuy(b -> b.price(bad));
      assertThat(p.price()).isNotNull().isNotInstanceOf(Double.class);
      refused(ts -> ts.placeOrder(p), "prc");
      refused(ts -> ts.placeOrder(limitBuy(b -> b.marketProtection(bad))), "mkt_protection");
      refused(
          ts ->
              ts.modifyOrder(
                  "1",
                  ModifyOrderParams.builder()
                      .exchange(Exchange.NSE)
                      .tradingsymbol("INFY-EQ")
                      .quantity(1)
                      .orderType(OrderType.LIMIT)
                      .product(Product.CNC)
                      .price(bad)
                      .build()),
          "prc");
      refused(
          ts ->
              ts.placeGtt(
                  PlaceGttParams.builder()
                      .exchange(Exchange.NSE)
                      .tradingsymbol("INFY-EQ")
                      .alertType(GttAlertType.LTP_BELOW)
                      .triggerValue(bad)
                      .quantity(1)
                      .transactionType(TransactionType.BUY)
                      .product(Product.CNC)
                      .orderType(OrderType.LIMIT)
                      .price("1500")
                      .tag("t")
                      .build()),
          "d");
      refused(
          ts ->
              ts.modifyGtt(
                  "1",
                  ModifyGttParams.builder()
                      .exchange(Exchange.NSE)
                      .tradingsymbol("INFY-EQ")
                      .alertType(GttAlertType.LTP_BELOW)
                      .triggerValue("1500")
                      .quantity(1)
                      .transactionType(TransactionType.BUY)
                      .product(Product.CNC)
                      .orderType(OrderType.LIMIT)
                      .price(bad)
                      .tag("t")
                      .validity(Validity.DAY)
                      .alertValidity(GttValidity.GTT)
                      .build()),
          "prc");
      refused(
          ts ->
              ts.orderMargin(
                  OrderMarginParams.builder()
                      .exchange(Exchange.NSE)
                      .tradingsymbol("INFY-EQ")
                      .quantity(1)
                      .price(bad)
                      .product(Product.CNC)
                      .transactionType(TransactionType.BUY)
                      .orderType(OrderType.LIMIT)
                      .build()),
          "prc");
    }
  }

  private static PlaceOrderParams limitBuy(Consumer<PlaceOrderParams.Builder> change) {
    PlaceOrderParams.Builder b =
        PlaceOrderParams.builder()
            .exchange(Exchange.NSE)
            .tradingsymbol("INFY-EQ")
            .quantity(1)
            .transactionType(TransactionType.BUY)
            .product(Product.CNC)
            .orderType(OrderType.LIMIT)
            .price("1500");
    change.accept(b);
    return b.build();
  }

  private static void refused(Consumer<TradeSmart> call, String key) {
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok("{\"stat\":\"Ok\"}"));
    try (TradeSmart ts =
        TestClients.sync(
            "TEST123",
            TradeSmart.Options.builder().accessToken("synthetic-token").build(),
            h.wiring())) {
      assertThatThrownBy(() -> call.accept(ts))
          .isInstanceOfSatisfying(
              RequestValidationException.class,
              e -> {
                assertThat(e.errors()).hasSize(1);
                assertThat(e.errors().get(0).loc()).containsExactly(key);
                assertThat(e.errors().get(0).type()).isEqualTo("finite_number");
              });
    }
    assertThat(h.transport.calls()).as("nothing sent").isZero();
  }
}
