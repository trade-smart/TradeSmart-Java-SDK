package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.impl.types.UnknownShapes;
import org.junit.jupiter.api.Test;

class UnknownShapesTest {

  @Test
  void eachShapeIsReportedOnce() {
    UnknownShapes shapes = new UnknownShapes();
    assertThat(shapes.firstReport("99-99")).isTrue();
    assertThat(shapes.firstReport("99-99")).isFalse();
    assertThat(shapes.firstReport("99/99")).isTrue();
    assertThat(shapes.size()).isEqualTo(2);
  }

  @Test
  void atMost50ShapesAreReported() {
    UnknownShapes shapes = new UnknownShapes();
    int reported = 0;
    for (int i = 0; i < 60; i++) {
      if (shapes.firstReport("shape " + (char) ('A' + i))) {
        reported++;
      }
    }
    assertThat(UnknownShapes.MAX_SHAPES).isEqualTo(50);
    assertThat(reported).isEqualTo(50);
    assertThat(shapes.size()).isEqualTo(50);
    assertThat(shapes.firstReport("shape A")).isFalse();
  }
}
