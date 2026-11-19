package app.freerouting.io.kicad;

import app.freerouting.board.facade.BasicBoard;
import app.freerouting.board.model.items.ConductionArea;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.structure.Unit;
import app.freerouting.geometry.planar.FloatPoint;
import app.freerouting.geometry.planar.IntBox;
import app.freerouting.io.CoordinateTransform;
import app.freerouting.rules.Net;
import app.freerouting.rules.PourRules;
import app.freerouting.rules.PourSettings;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Gives the pours of a board loaded from a Specctra design the fill settings of their KiCad zones,
 * and fills the board-wide inputs of the KiCad pour model ({@link PourRules}) from the {@code
 * .kicad_board.json} file.
 *
 * <p>A Specctra design names each pour only by its net, layer and outline. A zone is matched to the
 * pour with the same net and layer whose bounding box equals that of the zone outline within a
 * hundredth of a millimeter.
 */
public final class KiCadPourSettings {

  /** How far a pour's bounding box may differ from its zone's, in micrometers. */
  private static final double MATCH_TOLERANCE_UM = 10.0;

  /**
   * What the application did.
   *
   * @param areas the pours of the board
   * @param matchedAreas the pours that got the settings of a zone
   * @param padOverrides the pads with their own zone connection settings
   * @param obstacles the polygons that keep fills out
   * @param warnings what could not be matched
   */
  public record Result(
      int areas, int matchedAreas, int padOverrides, int obstacles, List<String> warnings) {

    /** A one-line summary for the log. */
    public String summary(String sourceName) {
      return String.format(
          Locale.ROOT,
          "KiCad pour model from '%s': %d of %d pours have their zone settings, %d pad"
              + " override(s), %d fill obstacle(s)%s.",
          sourceName,
          matchedAreas,
          areas,
          padOverrides,
          obstacles,
          warnings.isEmpty() ? "" : ", " + warnings.size() + " warning(s)");
    }
  }

  private KiCadPourSettings() {}

  /** Applies the zone settings to the pours of the board and fills {@code rules}. */
  public static Result apply(BasicBoard board, KiCadBoardInfo info, PourRules rules) {
    List<String> warnings = new ArrayList<>();
    CoordinateTransform transform = board.communication.coordinateTransform;
    if (transform == null) {
      warnings.add("the design has no coordinate transform: zone settings not applied");
      return new Result(0, 0, 0, 0, warnings);
    }
    double tolerance = MATCH_TOLERANCE_UM * board.communication.getResolution(Unit.UM);

    List<ConductionArea> areas = new ArrayList<>();
    for (Item item : board.getItems()) {
      if (item instanceof ConductionArea area && area.netCount() > 0) {
        areas.add(area);
      }
    }
    int matched = 0;
    for (ConductionArea area : areas) {
      Net net = board.rules.nets.get(area.getNetNumber(0));
      String layerName = board.layerStructure.layers[area.getLayer()].name;
      IntBox box = area.boundingBox();
      KiCadBoardInfo.Zone zone = null;
      for (KiCadBoardInfo.Zone candidate : info.zones()) {
        if (net != null
            && net.name.equals(candidate.net())
            && candidate.layers().contains(layerName)
            && sameBox(box, outlineBox(candidate, transform), tolerance)) {
          zone = candidate;
          break;
        }
      }
      if (zone == null) {
        warnings.add(
            "no zone for the pour of net "
                + (net == null ? "?" : net.name)
                + " on "
                + layerName
                + ": it keeps the default fill settings");
        continue;
      }
      PourSettings.Connection connection = PourSettings.Connection.parse(zone.padConnection());
      area.setPourSettings(
          new PourSettings(
              zone.clearanceUm() == null ? 0.0 : zone.clearanceUm(),
              zone.minThicknessUm(),
              connection == null ? PourSettings.Connection.THERMAL : connection,
              zone.thermalGapUm(),
              zone.spokeWidthUm(),
              zone.priority()));
      matched++;
    }

    if (info.minResolvedSpokes() != null) {
      rules.setMinResolvedSpokes(info.minResolvedSpokes());
    }
    for (KiCadBoardInfo.PadZoneOverride pad : info.padZoneOverrides()) {
      rules.putPadOverride(
          pad.footprint(),
          pad.pad(),
          new PourRules.PadOverride(
              PourSettings.Connection.parse(pad.connection()),
              pad.thermalGapUm(),
              pad.spokeWidthUm(),
              pad.spokeAngleDegrees()));
    }

    int obstacles = 0;
    for (KiCadBoardInfo.FillObstacle obstacle : info.fillObstacles()) {
      PourRules.ObstacleKind kind =
          switch (obstacle.kind() == null ? "" : obstacle.kind()) {
            case "keepout" -> PourRules.ObstacleKind.KEEPOUT;
            case "hole" -> PourRules.ObstacleKind.HOLE;
            case "copper" -> PourRules.ObstacleKind.COPPER;
            default -> null;
          };
      if (kind == null) {
        warnings.add("fill obstacle of unknown kind '" + obstacle.kind() + "' ignored");
        continue;
      }
      int[] netNumbers =
          obstacle.nets().stream()
              .map(name -> board.rules.nets.get(name, 1))
              .filter(java.util.Objects::nonNull)
              .mapToInt(net -> net.netNumber)
              .toArray();
      Double clearanceUm = obstacle.clearanceUm();
      int clearance =
          clearanceUm == null || clearanceUm <= 0
              ? 0
              : (int) Math.round(board.communication.physicalToBoard(clearanceUm, Unit.UM));
      for (String layerName : obstacle.layers()) {
        int layer = board.layerStructure.getNo(layerName);
        if (layer < 0) {
          continue;
        }
        for (KiCadBoardInfo.Polygon polygon : obstacle.polygons()) {
          List<int[]> holes = new ArrayList<>();
          for (double[][] hole : polygon.holes()) {
            holes.add(toBoard(hole, transform));
          }
          rules.addObstacle(
              new PourRules.FillObstacle(
                  kind,
                  layer,
                  netNumbers,
                  toBoard(polygon.outline(), transform),
                  List.copyOf(holes),
                  clearance));
          obstacles++;
        }
      }
    }
    return new Result(areas.size(), matched, info.padZoneOverrides().size(), obstacles, warnings);
  }

  private static double[] outlineBox(KiCadBoardInfo.Zone zone, CoordinateTransform transform) {
    double[] box = {Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE};
    for (KiCadBoardInfo.Polygon polygon : zone.polygons()) {
      for (double[] point : polygon.outline()) {
        FloatPoint p = transform.dsnToBoard(point);
        box[0] = Math.min(box[0], p.x);
        box[1] = Math.min(box[1], p.y);
        box[2] = Math.max(box[2], p.x);
        box[3] = Math.max(box[3], p.y);
      }
    }
    return box;
  }

  private static boolean sameBox(IntBox box, double[] other, double tolerance) {
    return box != null
        && Math.abs(box.ll.x - other[0]) <= tolerance
        && Math.abs(box.ll.y - other[1]) <= tolerance
        && Math.abs(box.ur.x - other[2]) <= tolerance
        && Math.abs(box.ur.y - other[3]) <= tolerance;
  }

  private static int[] toBoard(double[][] points, CoordinateTransform transform) {
    int[] result = new int[points.length * 2];
    for (int i = 0; i < points.length; i++) {
      FloatPoint p = transform.dsnToBoard(points[i]);
      result[2 * i] = (int) Math.round(p.x);
      result[2 * i + 1] = (int) Math.round(p.y);
    }
    return result;
  }
}
