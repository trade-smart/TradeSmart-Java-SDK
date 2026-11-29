package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.impl.types.Decimals;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class DecimalsTest {

  @ParameterizedTest
  @CsvSource({
    "101.10, 101.10",
    "'  101.10  ', 101.10",
    "+5, 5",
    "-5.0, -5.0",
    "1., 1",
    ".5, 0.5",
    "1E+2, 100",
    "1e2, 100",
    "2.50e-3, 0.00250",
    "007, 7",
    "0.000, 0.000",
    "-0, 0",
    "12345678901234567890.123456789, 12345678901234567890.123456789"
  })
  void parsesTheGrammarAndWritesPlainText(String text, String plain) {
    assertThat(Decimals.plain(Decimals.parse(text))).isEqualTo(plain);
  }

  @Test
  void surroundingPythonWhitespaceIsIgnored() {
    String padded = (char) 0xA0 + "12.50" + (char) 0x202F + (char) 0x85;
    assertThat(Decimals.plain(Decimals.parse(padded))).isEqualTo("12.50");
    assertThatThrownBy(() -> Decimals.parse((char) 0x200B + "1"))
        .isInstanceOf(NumberFormatException.class);
  }

  @Test
  void theExponentBoundIsInclusive() {
    assertThat(Decimals.plain(Decimals.parse("1e1000"))).hasSize(1001).startsWith("10");
    assertThat(Decimals.plain(Decimals.parse("1e-1000"))).hasSize(1002).endsWith("01");
    assertThat(Decimals.parse("1.5e1000").scale()).isEqualTo(-999);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        " ",
        "NaN",
        "nan",
        "Infinity",
        "-Infinity",
        "inf",
        "1_000",
        "١٢",
        "１２",
        "0x10",
        "1e",
        "1e+",
        "e5",
        ".",
        "-",
        "1.2.3",
        "1 2",
        "1e1001",
        "1e-1001",
        "0.5e-1000",
        "1e1234567890"
      })
  void refusesEverythingElse(String text) {
    assertThatThrownBy(() -> Decimals.parse(text)).isInstanceOf(NumberFormatException.class);
  }

  @Test
  void theMessageNeverContainsTheText() {
    assertThatThrownBy(() -> Decimals.parse("98765abc"))
        .isInstanceOf(NumberFormatException.class)
        .satisfies(e -> assertThat(e.getMessage()).doesNotContain("98765"));
  }

  @Test
  void plainNeverUsesScientificNotationAndHasNoNegativeZero() {
    assertThat(Decimals.plain(new BigDecimal("1E+3"))).isEqualTo("1000");
    assertThat(Decimals.plain(new BigDecimal("1E-7"))).isEqualTo("0.0000001");
    assertThat(Decimals.plain(new BigDecimal("-0"))).isEqualTo("0");
    assertThat(Decimals.plain(new BigDecimal("2001.00"))).isEqualTo("2001.00");
  }
}
