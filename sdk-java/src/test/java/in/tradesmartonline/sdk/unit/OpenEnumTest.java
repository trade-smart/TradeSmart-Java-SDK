package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.enums.Buildup;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.GttAlertType;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.stream.StreamState;
import org.junit.jupiter.api.Test;

/**
 * The generated open enums (sdk-behaviour.md §7.3) and value enums, with the lookups of {@code
 * enums.py}.
 */
class OpenEnumTest {

  @Test
  void ofResolvesAWireCodeCaseInsensitivelyToTheConstant() {
    assertThat(Exchange.of("nse")).isSameAs(Exchange.NSE);
    assertThat(Exchange.of("NSE")).isSameAs(Exchange.NSE);
    assertThat(Exchange.of(" mcx\t")).isSameAs(Exchange.MCX);
    assertThat(Exchange.NSE.isKnown()).isTrue();
  }

  @Test
  void anUnknownValueIsKeptAsANewInstanceEqualByWireValue() {
    Exchange unknown = Exchange.of("XYZ");
    assertThat(unknown.wire()).isEqualTo("XYZ");
    assertThat(unknown.name()).isEqualTo("XYZ");
    assertThat(unknown.isKnown()).isFalse();
    Exchange again = Exchange.of("XYZ");
    assertThat(again).isNotSameAs(unknown).isEqualTo(unknown).hasSameHashCodeAs(unknown);
    assertThat(unknown).isNotEqualTo(Exchange.NSE);
    assertThat(unknown.toString()).isEqualTo("XYZ");
    // The original text is kept as received (not trimmed or upper-cased).
    assertThat(Exchange.of(" xyz ").wire()).isEqualTo(" xyz ");
    assertThat(Exchange.values()).doesNotContain(unknown);
  }

  @Test
  void aMemberWordAndItsWireCodeResolveToTheSameConstant() {
    assertThat(Product.of("MIS")).isSameAs(Product.MIS);
    assertThat(Product.of("I")).isSameAs(Product.MIS);
    assertThat(Product.of("mis")).isSameAs(Product.MIS);
    assertThat(Product.of("b")).isSameAs(Product.BO);
    assertThat(Product.MIS.wire()).isEqualTo("I");
    assertThat(Product.MIS.name()).isEqualTo("MIS");
    assertThat(Product.MIS.toString()).isEqualTo("I");
    assertThat(TransactionType.of("buy")).isSameAs(TransactionType.BUY);
    assertThat(TransactionType.of("B")).isSameAs(TransactionType.BUY);
    assertThat(GttAlertType.of("ltp_above")).isSameAs(GttAlertType.LTP_ABOVE);
    assertThat(GttAlertType.of("LTP_A_O")).isSameAs(GttAlertType.LTP_ABOVE);
  }

  @Test
  void onlyTheListedWordsAreAccepted() {
    assertThat(OrderType.of("sl-m")).isSameAs(OrderType.SL_M);
    assertThat(OrderType.of("SLM")).isSameAs(OrderType.SL_M);
    assertThat(OrderType.of("sl-mkt")).isSameAs(OrderType.SL_M);
    assertThat(OrderType.of("Limit")).isSameAs(OrderType.LIMIT);
    // enums.py: the member name SL_M is not one of OrderType's accepted words.
    assertThat(OrderType.of("SL_M").isKnown()).isFalse();
  }

  @Test
  void valuesListsTheConstantsInDefinitionOrder() {
    assertThat(Exchange.values())
        .containsExactly(
            Exchange.NSE,
            Exchange.BSE,
            Exchange.NFO,
            Exchange.BFO,
            Exchange.CDS,
            Exchange.BCD,
            Exchange.MCX);
    assertThat(OrderType.values()).hasSize(4);
  }

  @Test
  void ofRefusesNull() {
    assertThatThrownBy(() -> Exchange.of(nullString())).isInstanceOf(NullPointerException.class);
  }

  @Test
  void valueEnumsAreJavaEnumsThatPrintAsTheirExactValue() {
    assertThat(Buildup.LONG_BUILDUP.value()).isEqualTo("long_buildup");
    assertThat(Buildup.LONG_BUILDUP.toString()).isEqualTo("long_buildup");
    assertThat(Buildup.of("short_covering")).isSameAs(Buildup.SHORT_COVERING);
    assertThatThrownBy(() -> Buildup.of("LONG_BUILDUP"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(StreamState.CONNECTED.value()).isEqualTo("CONNECTED");
    assertThat(StreamState.values()).hasSize(6);
  }

  @SuppressWarnings("NullAway")
  private static String nullString() {
    return null;
  }
}
