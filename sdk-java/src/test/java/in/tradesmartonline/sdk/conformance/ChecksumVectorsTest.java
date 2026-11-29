package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.auth.Checksum;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** {@code checksum.json}: SHA-256 of app_key + secret_key + code (sdk-behaviour.md §6.2). */
class ChecksumVectorsTest {

  static Stream<Arguments> cases() {
    return VectorFiles.load("checksum.json").cases().stream().map(c -> Arguments.of(c.name(), c));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    String appKey = (String) input.get("app_key");
    String secretKey = (String) input.get("secret_key");
    String code = (String) input.get("code");
    if (expected.containsKey("error")) {
      assertThat(expected.get("error")).isEqualTo("ConfigurationError");
      assertThatThrownBy(() -> Checksum.compute(appKey, secretKey, code))
          .isExactlyInstanceOf(ConfigurationException.class)
          .hasMessage("app_key, secret_key and code must all be non-empty");
    } else {
      assertThat(Checksum.compute(appKey, secretKey, code)).isEqualTo(expected.get("checksum"));
    }
  }
}
