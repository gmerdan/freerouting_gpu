package app.freerouting.fixtures;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.board.model.items.Trace;
import app.freerouting.board.model.structure.Unit;
import app.freerouting.core.RoutingJob;
import app.freerouting.settings.sources.TestingSettings;
import org.junit.jupiter.api.Test;

/**
 * router.min_trace_width_um reaches the board rules, and no trace the router inserts (including
 * neckdowns at pins and micro-neckdowns through gaps) is narrower than it.
 */
class MinTraceWidthSettingTest extends RoutingFixtureTest {

  private static final String BOARD = "Issue508-DAC2020_bm01.dsn";

  @Test
  void noRoutedTraceIsNarrowerThanTheBoardMinimum() {
    var testingSettings = new TestingSettings();
    testingSettings.setMaxPasses(2);
    RoutingJob job = getRoutingJob(BOARD, testingSettings);
    job.routerSettings.optimizer.enabled = false;
    double minWidthUm = 120.0;
    job.routerSettings.minTraceWidthUm = minWidthUm;
    job = runRoutingJob(job);

    int expectedHalfWidth =
        (int) Math.ceil(job.board.communication.physicalToBoard(minWidthUm / 2.0, Unit.UM));
    assertEquals(expectedHalfWidth, job.board.rules.getMinAllowedTraceHalfWidth());
    int traces = 0;
    for (Trace trace : job.board.getTraces()) {
      traces++;
      assertTrue(
          trace.getHalfWidth() >= expectedHalfWidth,
          "trace " + trace.getId() + " half width " + trace.getHalfWidth());
    }
    assertTrue(traces > 0, "the board must have been routed");
  }
}
