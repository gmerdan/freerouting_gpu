package app.freerouting.io.kicad;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a KiCad board knows that its Specctra export leaves out, read from the {@code
 * .kicad_board.json} file written next to the design by {@code
 * scripts/pcbench/enrich_specctra_dsn.py}.
 *
 * <p>It holds the principal courtyard of every footprint (the courtyard on the footprint's own
 * side), which the {@code intersectsCourtyard()} conditions of KiCad custom design rules need, and
 * what KiCad's zone filler needs besides the zone outlines: the fill settings of every zone, the
 * rule areas that keep fills out, the pads that override their zone connection, and the unplated
 * holes and netless copper that a fill avoids. Coordinates are design coordinates of the Specctra
 * file (its unit, y axis up), so they map onto the board exactly as the design does; lengths are in
 * micrometers.
 */
public final class KiCadBoardInfo {

  /** Value of the {@code format} member that identifies the file. */
  public static final String FORMAT = "freerouting-kicad-board";

  /**
   * A polygon with holes, in design coordinates.
   *
   * @param outline the outline as points {x, y}
   * @param holes the holes, each as points {x, y}
   */
  public record Polygon(double[][] outline, List<double[][]> holes) {}

  /**
   * A copper zone and how KiCad fills it.
   *
   * @param net the net name
   * @param layers the copper layers it is on
   * @param priority the zone priority
   * @param clearanceUm the zone clearance, or null
   * @param minThicknessUm the minimum width of the fill
   * @param padConnection the pad connection: solid, thermal, thermal_tht, none
   * @param thermalGapUm the thermal relief gap
   * @param spokeWidthUm the thermal relief spoke width
   * @param polygons the zone outline
   */
  public record Zone(
      String net,
      List<String> layers,
      int priority,
      Double clearanceUm,
      double minThicknessUm,
      String padConnection,
      double thermalGapUm,
      double spokeWidthUm,
      List<Polygon> polygons) {}

  /**
   * A pad's own zone connection settings.
   *
   * @param footprint the footprint reference
   * @param pad the pad number
   * @param connection the connection, or "inherit"
   * @param thermalGapUm the thermal gap override, or null
   * @param spokeWidthUm the spoke width override, or null
   * @param spokeAngleDegrees the spoke angle
   */
  public record PadZoneOverride(
      String footprint,
      String pad,
      String connection,
      Double thermalGapUm,
      Double spokeWidthUm,
      double spokeAngleDegrees) {}

  /**
   * Something that keeps zone fills out besides copper of other nets.
   *
   * @param kind "keepout" (a rule area), "hole" (an unplated hole) or "copper" (netless copper)
   * @param layers the copper layers it is on
   * @param nets the nets whose pours flow over it (the nets a net tie joins), else empty
   * @param polygons its shape
   * @param clearanceUm a clearance of its own (the local clearance of an unplated pad), or null
   */
  public record FillObstacle(
      String kind,
      List<String> layers,
      List<String> nets,
      List<Polygon> polygons,
      Double clearanceUm) {}

  private final String sourceName;
  private final Map<String, List<double[][]>> courtyards;
  private final List<Zone> zones;
  private final List<PadZoneOverride> padZoneOverrides;
  private final List<FillObstacle> fillObstacles;
  private final Integer minResolvedSpokes;

  private KiCadBoardInfo(
      String sourceName,
      Map<String, List<double[][]>> courtyards,
      List<Zone> zones,
      List<PadZoneOverride> padZoneOverrides,
      List<FillObstacle> fillObstacles,
      Integer minResolvedSpokes) {
    this.sourceName = sourceName;
    this.courtyards = courtyards;
    this.zones = zones;
    this.padZoneOverrides = padZoneOverrides;
    this.fillObstacles = fillObstacles;
    this.minResolvedSpokes = minResolvedSpokes;
  }

  /** Reads the file; throws IllegalArgumentException if it is not such a file. */
  public static KiCadBoardInfo read(Path path) throws IOException {
    String text = Files.readString(path, StandardCharsets.UTF_8);
    return parse(text, path.getFileName().toString());
  }

  /** Parses the content of a file; throws IllegalArgumentException if it is not such a file. */
  public static KiCadBoardInfo parse(String text, String sourceName) {
    JsonObject root;
    try {
      JsonElement element = JsonParser.parseString(text);
      if (!element.isJsonObject()) {
        throw new IllegalArgumentException("not a JSON object");
      }
      root = element.getAsJsonObject();
    } catch (JsonParseException e) {
      throw new IllegalArgumentException("invalid JSON (" + e.getMessage() + ")", e);
    }
    JsonElement format = root.get("format");
    if (format == null || !FORMAT.equals(format.getAsString())) {
      throw new IllegalArgumentException("'format' is not '" + FORMAT + "'");
    }
    try {
      Double minResolvedSpokes = number(root, "min_resolved_spokes");
      return new KiCadBoardInfo(
          sourceName,
          readCourtyards(root),
          readZones(root),
          readPadOverrides(root),
          readFillObstacles(root),
          minResolvedSpokes == null ? null : (int) Math.round(minResolvedSpokes));
    } catch (IllegalStateException | NullPointerException | UnsupportedOperationException e) {
      throw new IllegalArgumentException("malformed content (" + e + ")", e);
    }
  }

  private static Map<String, List<double[][]>> readCourtyards(JsonObject root) {
    Map<String, List<double[][]>> courtyards = new LinkedHashMap<>();
    JsonElement element = root.get("courtyards");
    if (element != null && element.isJsonObject()) {
      for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) {
        List<double[][]> polygons = new ArrayList<>();
        for (JsonElement polygon : entry.getValue().getAsJsonArray()) {
          double[][] points = readPoints(polygon.getAsJsonArray());
          if (points.length >= 3) {
            polygons.add(points);
          }
        }
        if (!polygons.isEmpty()) {
          courtyards.put(entry.getKey(), List.copyOf(polygons));
        }
      }
    }
    return Collections.unmodifiableMap(courtyards);
  }

  private static List<Zone> readZones(JsonObject root) {
    List<Zone> result = new ArrayList<>();
    for (JsonElement element : array(root, "zones")) {
      JsonObject zone = element.getAsJsonObject();
      result.add(
          new Zone(
              string(zone, "net"),
              strings(zone, "layers"),
              zone.has("priority") ? zone.get("priority").getAsInt() : 0,
              number(zone, "clearance_um"),
              orZero(number(zone, "min_thickness_um")),
              string(zone, "pad_connection"),
              orZero(number(zone, "thermal_gap_um")),
              orZero(number(zone, "spoke_width_um")),
              polygons(zone, "polygons")));
    }
    return List.copyOf(result);
  }

  private static List<PadZoneOverride> readPadOverrides(JsonObject root) {
    List<PadZoneOverride> result = new ArrayList<>();
    for (JsonElement element : array(root, "pad_zone_overrides")) {
      JsonObject pad = element.getAsJsonObject();
      Double angle = number(pad, "spoke_angle_deg");
      result.add(
          new PadZoneOverride(
              string(pad, "footprint"),
              string(pad, "pad"),
              string(pad, "connection"),
              number(pad, "thermal_gap_um"),
              number(pad, "spoke_width_um"),
              angle == null ? 90.0 : angle));
    }
    return List.copyOf(result);
  }

  private static List<FillObstacle> readFillObstacles(JsonObject root) {
    List<FillObstacle> result = new ArrayList<>();
    for (JsonElement element : array(root, "pour_keepouts")) {
      JsonObject keepout = element.getAsJsonObject();
      result.add(
          new FillObstacle(
              "keepout",
              strings(keepout, "layers"),
              List.of(),
              polygons(keepout, "polygons"),
              null));
    }
    for (JsonElement element : array(root, "fill_obstacles")) {
      JsonObject obstacle = element.getAsJsonObject();
      result.add(
          new FillObstacle(
              string(obstacle, "kind"),
              strings(obstacle, "layers"),
              strings(obstacle, "nets"),
              polygons(obstacle, "polygons"),
              number(obstacle, "clearance_um")));
    }
    return List.copyOf(result);
  }

  private static JsonArray array(JsonObject object, String member) {
    JsonElement element = object.get(member);
    return element != null && element.isJsonArray() ? element.getAsJsonArray() : new JsonArray();
  }

  private static String string(JsonObject object, String member) {
    JsonElement element = object.get(member);
    return element == null || element.isJsonNull() ? null : element.getAsString();
  }

  private static Double number(JsonObject object, String member) {
    JsonElement element = object.get(member);
    return element == null || element.isJsonNull() ? null : element.getAsDouble();
  }

  private static double orZero(Double value) {
    return value == null ? 0.0 : value;
  }

  private static List<String> strings(JsonObject object, String member) {
    List<String> result = new ArrayList<>();
    for (JsonElement element : array(object, member)) {
      result.add(element.getAsString());
    }
    return List.copyOf(result);
  }

  private static List<Polygon> polygons(JsonObject object, String member) {
    List<Polygon> result = new ArrayList<>();
    for (JsonElement element : array(object, member)) {
      JsonObject polygon = element.getAsJsonObject();
      double[][] outline = readPoints(polygon.getAsJsonArray("outline"));
      if (outline.length < 3) {
        continue;
      }
      List<double[][]> holes = new ArrayList<>();
      for (JsonElement hole : array(polygon, "holes")) {
        double[][] points = readPoints(hole.getAsJsonArray());
        if (points.length >= 3) {
          holes.add(points);
        }
      }
      result.add(new Polygon(outline, List.copyOf(holes)));
    }
    return List.copyOf(result);
  }

  private static double[][] readPoints(JsonArray array) {
    double[][] points = new double[array.size()][];
    for (int i = 0; i < array.size(); i++) {
      JsonArray point = array.get(i).getAsJsonArray();
      points[i] = new double[] {point.get(0).getAsDouble(), point.get(1).getAsDouble()};
    }
    return points;
  }

  /** The file name, for messages. */
  public String sourceName() {
    return sourceName;
  }

  /**
   * The principal courtyard of each footprint by reference, as polygons in design coordinates. A
   * footprint without a courtyard is absent.
   */
  public Map<String, List<double[][]>> courtyards() {
    return courtyards;
  }

  /** The copper zones with their fill settings. */
  public List<Zone> zones() {
    return zones;
  }

  /** The pads that override their zone connection settings. */
  public List<PadZoneOverride> padZoneOverrides() {
    return padZoneOverrides;
  }

  /** The rule areas, unplated holes and netless copper that keep fills out. */
  public List<FillObstacle> fillObstacles() {
    return fillObstacles;
  }

  /**
   * The minimum number of thermal relief spokes (Board Setup, Constraints), or null if the file
   * does not give it.
   */
  public Integer minResolvedSpokes() {
    return minResolvedSpokes;
  }
}
