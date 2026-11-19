package app.freerouting.autoroute.raster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.autoroute.maze.AutorouteControl;
import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.items.ConductionArea;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.Pin;
import app.freerouting.board.model.items.Trace;
import app.freerouting.board.model.structure.BoardOutline;
import app.freerouting.board.model.structure.FixedState;
import app.freerouting.board.model.structure.Unit;
import app.freerouting.drc.DesignRulesChecker;
import app.freerouting.geometry.planar.IntBox;
import app.freerouting.geometry.planar.IntPoint;
import app.freerouting.geometry.planar.Point;
import app.freerouting.geometry.planar.PolygonShape;
import app.freerouting.io.specctra.DsnTestFixtures;
import app.freerouting.rules.Net;
import app.freerouting.settings.RouterSettings;
import app.freerouting.settings.SettingsMerger;
import app.freerouting.settings.sources.CliSettings;
import app.freerouting.settings.sources.DefaultSettings;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * The raster rescue router connects open connections of an unrouted board with copper that keeps
 * every clearance, and gives the same copper in every run.
 */
class RasterRescueRouterTest {

  private static final String FIXTURE = "Issue508-DAC2020_bm01.dsn";
  private static final int CONNECTIONS = 6;

  private static RouterSettings settings(RoutingBoard board) {
    RouterSettings settings =
        new SettingsMerger(new DefaultSettings(), new CliSettings(new String[0])).merge();
    settings.setLayerCount(board.getLayerCount());
    return settings;
  }

  /** The first pins, in id order, of signal nets with something left to connect. */
  private static List<Pin> openPins(RoutingBoard board) {
    List<Pin> result = new ArrayList<>();
    for (Pin pin : new TreeSet<>(board.getPins())) {
      if (pin.netCount() != 1) {
        continue;
      }
      Net net = board.rules.nets.get(pin.getNetNumber(0));
      if (net != null
          && !net.containsPlane()
          && !pin.getUnconnectedSet(pin.getNetNumber(0)).isEmpty()) {
        result.add(pin);
        if (result.size() == CONNECTIONS) {
          break;
        }
      }
    }
    return result;
  }

  /** Rescues the first open connections; returns the corners of the traces it inserted. */
  private static String rescueAll(RoutingBoard board, List<Boolean> routed) {
    RouterSettings settings = settings(board);
    for (Pin pin : openPins(board)) {
      int net = pin.getNetNumber(0);
      Set<Item> before = pin.getConnectedSet(net);
      RasterRescueRouter.Result result =
          RasterRescueRouter.route(
              board, pin, net, new AutorouteControl(board, net, settings), 40.0);
      boolean ok = result.outcome() == RasterRescueRouter.Outcome.ROUTED;
      routed.add(ok);
      if (ok) {
        assertTrue(
            pin.getConnectedSet(net).size() > before.size(),
            "a routed connection joins more copper to the pin");
      }
    }
    StringBuilder traces = new StringBuilder();
    for (Item item : new TreeSet<Item>(board.getTraces())) {
      Trace trace = (Trace) item;
      traces
          .append(trace.getLayer())
          .append(trace.firstCorner())
          .append(trace.lastCorner())
          .append(';');
    }
    return traces.toString();
  }

  @Test
  void rescuedConnectionsKeepEveryClearance() throws IOException {
    RoutingBoard board = DsnTestFixtures.loadBoard(FIXTURE);
    final int violationsBefore =
        new DesignRulesChecker(board, null).getAllClearanceViolations().size();
    List<Boolean> routed = new ArrayList<>();
    rescueAll(board, routed);
    assertFalse(routed.isEmpty(), "the fixture has open connections");
    assertTrue(routed.contains(true), "at least one connection is rescued");
    assertEquals(
        violationsBefore,
        new DesignRulesChecker(board, null).getAllClearanceViolations().size(),
        "no new clearance violations");
  }

  @Test
  void theSameCopperInEveryRun() throws IOException {
    String first = rescueAll(DsnTestFixtures.loadBoard(FIXTURE), new ArrayList<>());
    String second = rescueAll(DsnTestFixtures.loadBoard(FIXTURE), new ArrayList<>());
    assertEquals(first, second);
  }

  /**
   * The first square, scanning rows from the lower left, that no item overlaps on any layer and
   * that lies in the middle half of the board.
   */
  private static IntBox emptySquare(RoutingBoard board, int side) {
    IntBox all = board.getBoundingBox();
    int x0 = all.ll.x + all.width() / 4;
    int y0 = all.ll.y + all.height() / 4;
    for (int y = y0; y + side < all.ur.y - all.height() / 4; y += side / 2) {
      for (int x = x0; x + side < all.ur.x - all.width() / 4; x += side / 2) {
        IntBox box = new IntBox(x, y, x + side, y + side);
        boolean empty = true;
        for (int layer = 0; layer < board.getLayerCount() && empty; layer++) {
          for (var object : board.overlappingObjects(box, layer)) {
            if (object instanceof Item && !(object instanceof BoardOutline)) {
              empty = false;
              break;
            }
          }
        }
        if (empty) {
          return box;
        }
      }
    }
    return null;
  }

  @Test
  void barePourIsJoinedToItsNet() throws IOException {
    RoutingBoard board = DsnTestFixtures.loadBoard(FIXTURE);
    final int violationsBefore =
        new DesignRulesChecker(board, null).getAllClearanceViolations().size();
    Pin pin = openPins(board).get(0);
    int net = pin.getNetNumber(0);
    int side = (int) Math.round(2000 * board.communication.getResolution(Unit.UM));
    IntBox square = emptySquare(board, side);
    assertNotNull(square, "the fixture has an empty square for the pour");
    ConductionArea pour =
        board.insertConductionArea(
            square,
            board.getLayerCount() - 1,
            new int[] {net},
            pin.clearanceClassIndex(),
            false,
            FixedState.UNFIXED);
    assertEquals(Set.of(pour), pour.getConnectedSet(net), "nothing of the net touches the pour");

    RasterRescueRouter.Result result =
        RasterRescueRouter.route(
            board, pour, net, new AutorouteControl(board, net, settings(board)), 40.0);

    assertEquals(RasterRescueRouter.Outcome.ROUTED, result.outcome(), result.detail());
    assertTrue(
        pour.getConnectedSet(net).stream().anyMatch(Pin.class::isInstance),
        "the pour reaches a pin of its net");
    assertEquals(
        violationsBefore,
        new DesignRulesChecker(board, null).getAllClearanceViolations().size(),
        "no new clearance violations");
  }

  @Test
  void pourWhoseOutlineCrossesItselfIsNoStart() throws IOException {
    RoutingBoard board = DsnTestFixtures.loadBoard(FIXTURE);
    Pin pin = openPins(board).get(0);
    int net = pin.getNetNumber(0);
    int side = (int) Math.round(2000 * board.communication.getResolution(Unit.UM));
    IntBox square = emptySquare(board, side);
    assertNotNull(square, "the fixture has an empty square for the pour");
    // A ground pour of a PCBench board (PGA2311), scaled into the square: its outline closes with
    // a kink, two edges crossing in a sliver, and does not split into convex pieces.
    int[] offsets = {0, 0, 11950, 80, 11950, 19780, 30, 19700, 70, 19740};
    Point[] corners = new Point[offsets.length / 2];
    for (int i = 0; i < corners.length; i++) {
      corners[i] = new IntPoint(square.ll.x + offsets[2 * i], square.ll.y + offsets[2 * i + 1]);
    }
    ConductionArea pour =
        board.insertConductionArea(
            new PolygonShape(corners),
            board.getLayerCount() - 1,
            new int[] {net},
            pin.clearanceClassIndex(),
            false,
            FixedState.UNFIXED);
    assertNull(pour.getArea().splitToConvex(), "the outline does not split into convex pieces");
    int tracesBefore = board.getTraces().size();

    RasterRescueRouter.Result result =
        RasterRescueRouter.route(
            board, pour, net, new AutorouteControl(board, net, settings(board)), 40.0);

    assertEquals(RasterRescueRouter.Outcome.NO_START, result.outcome(), result.detail());
    assertEquals(tracesBefore, board.getTraces().size(), "nothing is inserted");
  }
}
