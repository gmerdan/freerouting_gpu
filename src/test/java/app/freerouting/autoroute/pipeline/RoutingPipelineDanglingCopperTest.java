package app.freerouting.autoroute.pipeline;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.settings.RouterSettings;
import app.freerouting.settings.sources.DefaultSettings;
import org.junit.jupiter.api.Test;

/** The dangling-copper cleanup runs after every job whose autorouter ran. */
class RoutingPipelineDanglingCopperTest {

  @Test
  void cleanupRunsWithTheDefaultPassLimit() {
    RouterSettings settings = new DefaultSettings().getSettings();
    // 0, the default, means no limit: the router ran, so its dangling copper is removed.
    settings.autorouter.maxPasses = 0;
    assertTrue(RoutingPipeline.routerRan(settings));
    settings.autorouter.maxPasses = null;
    assertTrue(RoutingPipeline.routerRan(settings));
    settings.autorouter.maxPasses = 5;
    assertTrue(RoutingPipeline.routerRan(settings));
  }

  @Test
  void cleanupSkippedWhenTheRouterDidNotRun() {
    RouterSettings settings = new DefaultSettings().getSettings();
    settings.autorouter.maxPasses = -1;
    assertFalse(RoutingPipeline.routerRan(settings));
    settings.autorouter.maxPasses = 0;
    settings.setRunRouter(false);
    assertFalse(RoutingPipeline.routerRan(settings));
    assertFalse(RoutingPipeline.routerRan(null));
  }
}
