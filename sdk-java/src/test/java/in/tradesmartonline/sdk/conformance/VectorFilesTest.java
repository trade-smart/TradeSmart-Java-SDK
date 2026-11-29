package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.UncheckedIOException;
import java.math.BigDecimal;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;

class VectorFilesTest {

  @Test
  void loadsDescriptionSourceAndCases() {
    VectorFiles.VectorFile file = VectorFiles.load("checksum.json");

    assertThat(file.description()).startsWith("Authorisation checksum");
    assertThat(file.source()).isEqualTo("tradesmart.auth.compute_checksum");
    assertThat(file.tolerance()).as("an empty tolerance means exact").isNull();
    assertThat(file.cases()).isNotEmpty();

    VectorFiles.VectorCase first = file.cases().get(0);
    assertThat(first.name()).isEqualTo("worked_example_from_official_docs");
    assertThat(first.input())
        .asInstanceOf(InstanceOfAssertFactories.map(String.class, Object.class))
        .containsEntry("app_key", "ABC")
        .containsEntry("code", "x1y2z3");
    assertThat(first.expected())
        .asInstanceOf(InstanceOfAssertFactories.map(String.class, Object.class))
        .containsEntry(
            "checksum", "7b482d7b380a3067eaba4c9c909b19253c4fa0edb5833e246401b8497c99a9c3");
  }

  @Test
  void readsNumericAndDecimalTolerances() {
    VectorFiles.Tolerance greeks = VectorFiles.load("greeks_prices.json").tolerance();
    assertThat(greeks).isNotNull();
    assertThat(greeks.abs()).isEqualByComparingTo(new BigDecimal("1e-9"));
    assertThat(greeks.rel()).isEqualByComparingTo(new BigDecimal("1e-9"));
    assertThat(greeks.decimalAbs()).isNull();

    VectorFiles.Tolerance pcr = VectorFiles.load("pcr.json").tolerance();
    assertThat(pcr).isNotNull();
    assertThat(pcr.abs()).isNull();
    assertThat(pcr.decimalAbs()).isEqualByComparingTo(new BigDecimal("1e-12"));
  }

  @Test
  void missingFileFails() {
    assertThatThrownBy(() -> VectorFiles.load("no_such_file.json"))
        .isInstanceOf(UncheckedIOException.class);
  }
}
