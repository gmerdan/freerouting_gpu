package app.freerouting.io.kicad;

import app.freerouting.board.facade.BasicBoard;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.ObstacleArea;
import app.freerouting.board.model.structure.FixedState;
import app.freerouting.geometry.planar.Area;
import app.freerouting.geometry.planar.FloatPoint;
import app.freerouting.geometry.planar.IntPoint;
import app.freerouting.geometry.planar.Point;
import app.freerouting.geometry.planar.PolygonShape;
import app.freerouting.geometry.planar.PolylineArea;
import app.freerouting.geometry.planar.PolylineShape;
import app.freerouting.io.CoordinateTransform;
import app.freerouting.rules.DefaultItemClearanceClasses;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Inserts the copper of KiCad net ties as obstacle areas that belong to the nets they join.
 *
 * <p>A net tie footprint shorts two nets with netless copper between its pads. A Specctra keepout
 * cannot stand for it: it keeps every net away, so a trace of either tied net can never end at the
 * centre of a pad that touches the copper, and the tie stays unconnected. An obstacle area with the
 * tied nets is passed by their copper (see {@link ObstacleArea#isObstacle}) and kept clear by all
 * other copper, which is what KiCad's design rule check expects. The shapes come from the {@code
 * fill_obstacles} of the {@code .kicad_board.json} file (copper with nets).
 */
public final class KiCadNetTies {

  /** The name prefix of the inserted areas. */
  public static final String NAME_PREFIX = "net_tie";

  private KiCadNetTies() {}

  /** Inserts the net tie copper of {@code info}; returns the number of areas inserted. */
  public static int apply(BasicBoard board, KiCadBoardInfo info) {
    if (board == null || info == null || board.rules == null) {
      return 0;
    }
    for (Item item : board.getItems()) {
      if (item instanceof ObstacleArea area
          && area.name != null
          && area.name.startsWith(NAME_PREFIX)) {
        return 0; // already applied
      }
    }
    CoordinateTransform transform = board.communication.coordinateTransform;
    int clearanceClass =
        board
            .rules
            .getDefaultNetClass()
            .defaultItemClearanceClasses
            .get(DefaultItemClearanceClasses.ItemClass.AREA);
    int inserted = 0;
    for (KiCadBoardInfo.FillObstacle obstacle : info.fillObstacles()) {
      if (!"copper".equals(obstacle.kind()) || obstacle.nets().size() < 2) {
        continue;
      }
      int[] nets =
          obstacle.nets().stream()
              .map(name -> board.rules.nets.get(name, 1))
              .filter(Objects::nonNull)
              .mapToInt(net -> net.netNumber)
              .sorted()
              .toArray();
      if (nets.length < 2) {
        continue;
      }
      String name = NAME_PREFIX + " " + String.join(" ", obstacle.nets());
      for (String layerName : obstacle.layers()) {
        int layer = board.layerStructure.getNo(layerName);
        if (layer < 0) {
          continue;
        }
        for (KiCadBoardInfo.Polygon polygon : obstacle.polygons()) {
          Area area = area(polygon, transform);
          if (area == null) {
            continue;
          }
          board.insertObstacle(area, layer, nets, clearanceClass, 0, name, FixedState.SYSTEM_FIXED);
          inserted++;
        }
      }
    }
    return inserted;
  }

  private static Area area(KiCadBoardInfo.Polygon polygon, CoordinateTransform transform) {
    PolylineShape border = shape(polygon.outline(), transform);
    if (border == null) {
      return null;
    }
    List<PolylineShape> holes = new ArrayList<>();
    for (double[][] hole : polygon.holes()) {
      PolylineShape shape = shape(hole, transform);
      if (shape != null) {
        holes.add(shape);
      }
    }
    return holes.isEmpty() ? border : new PolylineArea(border, holes.toArray(new PolylineShape[0]));
  }

  private static PolylineShape shape(double[][] points, CoordinateTransform transform) {
    if (points.length < 3) {
      return null;
    }
    Point[] corners = new Point[points.length];
    for (int i = 0; i < points.length; i++) {
      FloatPoint p = transform.dsnToBoard(points[i]);
      corners[i] = new IntPoint((int) Math.round(p.x), (int) Math.round(p.y));
    }
    return new PolygonShape(corners);
  }
}
