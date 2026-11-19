package app.freerouting.geometry.planar;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * Cutting a simplex out of another, when the outer simplex is a sliver about one unit wide and a
 * corner of the inner one, rounded to the integer grid, lies just outside it.
 */
class SimplexCutoutTest {

  @Test
  void cornerRoundedOutsideASliverEnds() {
    // From the fanout of a production board: a drill page split a thin piece of a pour.
    Simplex outer =
        new Simplex(
            new Line[] {
              new Line(269322, -132241, 269322, -132240),
              new Line(295060, -120740, 295059, -120740),
              new Line(269320, -115240, 269322, -132241)
            });
    Simplex inner =
        new Simplex(
            new Line[] {
              new Line(269322, -132241, 269322, -132240),
              new Line(0, -123741, -1, -123741),
              new Line(269320, -115240, 269322, -132241)
            });

    Simplex[] pieces =
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> inner.cutoutFrom(outer));

    assertNotNull(pieces);
    assertTrue(pieces.length > 0);
  }
}
