package app.freerouting.autoroute.plane;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * The GPU pour engine returns exactly what the CPU reference returns. Runs only where the frgpu
 * library is configured ({@code freerouting.gpu.library} or {@code FREEROUTING_GPU_LIBRARY}).
 */
class GpuPourRasterEngineTest {

  private static PourRasterJob square(int size, double cell) {
    PourRasterJob job = new PourRasterJob();
    job.originX = 0;
    job.originY = 0;
    job.cell = cell;
    job.cols = (int) Math.ceil(size / cell) + 1;
    job.rows = job.cols;
    job.area.addChain(new double[] {0, 0, size, 0, size, size, 0, size});
    return job;
  }

  private static void assertSame(PourRasterJob job) {
    GpuPourRasterEngine gpu = GpuPourRasterEngine.create();
    assumeTrue(gpu != null, "no GPU library configured");
    long[] referenceFill = new JavaPourRasterEngine().rasterize(job);
    long[] gpuFill;
    try {
      gpuFill = gpu.debugFill(job);
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
    int words = (job.cols + 63) >>> 6;
    for (int i = 0; i < referenceFill.length; i++) {
      long diff = referenceFill[i] ^ gpuFill[i];
      if (diff != 0) {
        int col = (i % words) * 64 + Long.numberOfTrailingZeros(diff);
        int row = i / words;
        throw new AssertionError(
            String.format(
                "fill differs at col %d row %d (cell center %.3f, %.3f): reference %s",
                col,
                row,
                job.originX + (col + 0.5) * job.cell,
                job.originY + (row + 0.5) * job.cell,
                (referenceFill[i] & (1L << (col & 63))) != 0));
      }
    }
    PourRasterEngine.Result expected = new JavaPourRasterEngine().run(job);
    PourRasterEngine.Result actual = gpu.run(job);
    for (int i = 0; i < job.contactCount; i++) {
      assertArrayEquals(
          expected.contactComponents()[i], actual.contactComponents()[i], "contact " + i);
    }
    for (int i = 0; i < Math.min(expected.keptFrom().length, actual.keptFrom().length); i++) {
      if (expected.keptFrom()[i] != actual.keptFrom()[i]
          || expected.keptTo()[i] != actual.keptTo()[i]) {
        System.out.printf(
            "first kept run difference at %d: expected [%d, %d], actual [%d, %d]; runs %d vs %d%n",
            i,
            expected.keptFrom()[i],
            expected.keptTo()[i],
            actual.keptFrom()[i],
            actual.keptTo()[i],
            expected.keptFrom().length,
            actual.keptFrom().length);
        break;
      }
    }
    assertArrayEquals(expected.keptRowStart(), actual.keptRowStart(), "kept row starts");
    assertArrayEquals(expected.keptFrom(), actual.keptFrom(), "kept runs (from)");
    assertArrayEquals(expected.keptTo(), actual.keptTo(), "kept runs (to)");
  }

  @Test
  void anUncutSquareIsOneComponent() {
    PourRasterJob job = square(10_000, 50);
    job.contactCount = 2;
    job.addCapsuleProbe(0, 500, 500, 500, 500, 100);
    job.addCapsuleProbe(1, 9_500, 9_500, 9_500, 9_500, 100);
    assertSame(job);
  }

  @Test
  void cutAcrossSplitsAndMarks() {
    PourRasterJob job = square(10_000, 50);
    job.addCapsule(5_000, -1_000, 5_000, 11_000, 300, 200);
    job.contactCount = 2;
    job.addCapsuleProbe(0, 1_000, 5_000, 1_000, 5_000, 100);
    job.addCapsuleProbe(1, 9_000, 5_000, 9_000, 5_000, 100);
    assertSame(job);
  }

  @Test
  void manyStripesReachedByLongProbesMatchTheReference() {
    // 100 cuts leave about 100 kept runs per row and the probes emit far more pairs than the
    // engine first makes room for: both results outgrow their first estimates.
    PourRasterJob job = square(10_000, 10);
    for (int k = 0; k < 100; k++) {
      double x = 50 + 100 * k;
      job.addCapsule(x, -1_000, x, 11_000, 20, 0);
    }
    job.contactCount = 4;
    for (int c = 0; c < job.contactCount; c++) {
      double y = 1_000 + 2_500 * c;
      job.addCapsuleProbe(c, -500, y, 10_500, y, 2_000);
    }
    assertSame(job);
  }

  @Test
  void randomCutsPolygonsAndProbesMatchTheReference() {
    Random random = new Random(42);
    for (int round = 0; round < 20; round++) {
      PourRasterJob job = square(20_000, 37 + round);
      job.board = new PourRasterJob.Polygon();
      job.board.addChain(new double[] {-500, -500, 19_000, -500, 21_000, 21_000, -500, 20_500});
      for (int k = 0; k < 120; k++) {
        double ax = random.nextDouble() * 20_000;
        double ay = random.nextDouble() * 20_000;
        double bx = ax + (random.nextDouble() - 0.5) * 6_000;
        double by = ay + (random.nextDouble() - 0.5) * 6_000;
        double radius = 50 + random.nextDouble() * 400;
        job.addCapsule(ax, ay, bx, by, radius, random.nextBoolean() ? radius * 0.7 : 0);
      }
      for (int k = 0; k < 10; k++) {
        PourRasterJob.Polygon polygon = new PourRasterJob.Polygon();
        double x = random.nextDouble() * 20_000;
        double y = random.nextDouble() * 20_000;
        polygon.addChain(new double[] {x, y, x + 800, y + 100, x + 600, y + 900, x - 100, y + 500});
        job.addCutPolygon(polygon, random.nextBoolean());
      }
      job.contactCount = 30;
      for (int c = 0; c < job.contactCount; c++) {
        double x = random.nextDouble() * 20_000;
        double y = random.nextDouble() * 20_000;
        switch (c % 3) {
          case 0 -> job.addCapsuleProbe(c, x, y, x + 300, y + 200, 150);
          case 1 -> {
            PourRasterJob.Polygon polygon = new PourRasterJob.Polygon();
            polygon.addChain(new double[] {x, y, x + 400, y, x + 400, y + 400, x, y + 400});
            job.addInteriorProbe(c, polygon);
          }
          default ->
              job.addSpokeProbe(
                  c, new double[] {x, y, x + 300, y}, 100, x + 300, y, x + 350, y, 160);
        }
      }
      assertSame(job);
    }
  }
}
