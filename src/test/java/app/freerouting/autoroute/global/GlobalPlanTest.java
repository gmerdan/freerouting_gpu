package app.freerouting.autoroute.global;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.io.specctra.DsnTestFixtures;
import app.freerouting.settings.RouterSettings;
import app.freerouting.settings.SettingsMerger;
import app.freerouting.settings.sources.CliSettings;
import app.freerouting.settings.sources.DefaultSettings;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The global router routes the open connections of a board the same way in every run. */
class GlobalPlanTest {

  private static final String FIXTURE = "Issue508-DAC2020_bm01.dsn";

  @TempDir Path dir;

  private static GlobalPlan plan() throws IOException {
    RoutingBoard board = DsnTestFixtures.loadBoard(FIXTURE);
    RouterSettings settings =
        new SettingsMerger(new DefaultSettings(), new CliSettings(new String[0])).merge();
    settings.setLayerCount(board.getLayerCount());
    return GlobalPlan.build(board, settings, 4, GlobalPlan.MAX_ITERATIONS);
  }

  @Test
  void negotiationDoesNotRaiseTheOverflow() throws IOException {
    GlobalPlan plan = plan();
    assertTrue(plan.connectionCount() > 0, "the fixture has open connections");
    assertTrue(plan.overflow() <= plan.initialOverflow());
  }

  @Test
  void theSamePlanInEveryRun() throws IOException {
    Path first = dir.resolve("first.json");
    Path second = dir.resolve("second.json");
    plan().writeJson(first);
    plan().writeJson(second);
    assertEquals(Files.readString(first), Files.readString(second));
  }
}
