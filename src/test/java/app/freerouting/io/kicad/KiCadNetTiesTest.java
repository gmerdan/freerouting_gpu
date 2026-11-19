package app.freerouting.io.kicad;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.TestFixtures;
import app.freerouting.board.facade.BasicBoard;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.ObstacleArea;
import app.freerouting.board.model.structure.Unit;
import app.freerouting.geometry.planar.FloatPoint;
import app.freerouting.io.BoardReadResult;
import app.freerouting.io.specctra.DsnReader;
import app.freerouting.rules.Net;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/** The copper of a net tie is an obstacle for every net except the two it joins. */
class KiCadNetTiesTest {

  private static final String DSN = "Issue110-RelayModule.dsn";
  private static final String FIRST = "GND";
  private static final String SECOND = "Net-(FU2-Pad1)";

  @Test
  void netTieCopperBelongsToTheNetsItJoins() throws IOException {
    BasicBoard board = loadBoard();
    KiCadBoardInfo info = KiCadBoardInfo.parse(json(board), "test.kicad_board.json");

    assertEquals(1, KiCadNetTies.apply(board, info), "only the net tie copper is inserted");
    assertEquals(0, KiCadNetTies.apply(board, info), "applying twice inserts nothing more");

    List<ObstacleArea> ties = new ArrayList<>();
    for (Item item : board.getItems()) {
      if (item instanceof ObstacleArea area
          && area.name != null
          && area.name.startsWith(KiCadNetTies.NAME_PREFIX)) {
        ties.add(area);
      }
    }
    assertEquals(1, ties.size());
    ObstacleArea tie = ties.getFirst();
    int first = net(board, FIRST).netNumber;
    int second = net(board, SECOND).netNumber;
    assertArrayEquals(
        new int[] {Math.min(first, second), Math.max(first, second)},
        new int[] {tie.getNetNumber(0), tie.getNetNumber(1)});
    assertFalse(tie.isTraceObstacle(first), "a trace of a tied net may touch it");
    assertFalse(tie.isTraceObstacle(second), "a trace of a tied net may touch it");
    int other = otherNet(board, first, second);
    assertTrue(tie.isTraceObstacle(other), "a trace of any other net keeps clear");
  }

  /** A net tie square and a netless copper square, 1 mm wide, at the board's centre. */
  private static String json(BasicBoard board) {
    var box = board.getBoundingBox();
    FloatPoint centre = new FloatPoint((box.ll.x + box.ur.x) / 2.0, (box.ll.y + box.ur.y) / 2.0);
    double half = board.communication.physicalToBoard(500.0, Unit.UM);
    var transform = board.communication.coordinateTransform;
    double[] ll = transform.boardToDsn(new FloatPoint(centre.x - half, centre.y - half));
    double[] ur = transform.boardToDsn(new FloatPoint(centre.x + half, centre.y + half));
    String square =
        String.format(
            Locale.ROOT,
            "[{\"outline\":[[%f,%f],[%f,%f],[%f,%f],[%f,%f]]}]",
            ll[0],
            ll[1],
            ur[0],
            ll[1],
            ur[0],
            ur[1],
            ll[0],
            ur[1]);
    String layer = board.layerStructure.layers[0].name;
    return "{\"format\":\"freerouting-kicad-board\",\"version\":1,\"fill_obstacles\":["
        + "{\"kind\":\"copper\",\"owner\":\"NT1\",\"layers\":[\""
        + layer
        + "\"],\"nets\":[\""
        + FIRST
        + "\",\""
        + SECOND
        + "\"],\"polygons\":"
        + square
        + "},{\"kind\":\"copper\",\"owner\":\"\",\"layers\":[\""
        + layer
        + "\"],\"polygons\":"
        + square
        + "}]}";
  }

  private static Net net(BasicBoard board, String name) {
    Net net = board.rules.nets.get(name, 1);
    assertNotNull(net, name);
    return net;
  }

  private static int otherNet(BasicBoard board, int first, int second) {
    for (int i = 1; i <= board.rules.nets.maxNetNumber(); i++) {
      if (i != first && i != second) {
        return i;
      }
    }
    throw new AssertionError("the fixture has a third net");
  }

  private static BasicBoard loadBoard() throws IOException {
    InputStream input = new FileInputStream(TestFixtures.resolveFile(DSN));
    BoardReadResult result = DsnReader.readBoard(input, null, null, DSN);
    assertTrue(result instanceof BoardReadResult.Success, "fixture must load");
    return ((BoardReadResult.Success) result).board();
  }
}
