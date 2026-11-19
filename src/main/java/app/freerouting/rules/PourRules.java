package app.freerouting.rules;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The board-wide inputs of the KiCad pour model ({@code router.plane_model=kicad}) besides the
 * settings of each pour ({@link PourSettings}): the pads that override their zone connection, and
 * what keeps a fill out apart from copper of other nets (rule areas that forbid fills, unplated
 * holes, netless copper drawn in footprints).
 *
 * <p>Coordinates are board coordinates. The lists are filled once, when the board is loaded.
 */
public final class PourRules implements Serializable {

  /**
   * A pad's own zone connection settings; null members inherit from the pour.
   *
   * @param connection the pad's zone connection, or null
   * @param thermalGapUm its thermal relief gap in micrometers, or null
   * @param spokeWidthUm its spoke width in micrometers, or null
   * @param spokeAngleDegrees the angle of its first spoke, relative to the pad
   */
  public record PadOverride(
      PourSettings.Connection connection,
      Double thermalGapUm,
      Double spokeWidthUm,
      double spokeAngleDegrees)
      implements Serializable {}

  /** What an obstacle to the fill is, which decides the clearance the fill keeps from it. */
  public enum ObstacleKind {
    /** A rule area that forbids fills: the fill stops at its border. */
    KEEPOUT,
    /** An unplated hole: the fill keeps the hole clearance. */
    HOLE,
    /** Netless copper: the fill keeps the zone clearance. */
    COPPER
  }

  /**
   * A polygon on one layer that the fill avoids.
   *
   * @param kind what it is
   * @param layer the board layer
   * @param netNumbers the nets whose pours flow over it (the nets a net tie joins), else empty
   * @param outline the outline as x, y pairs
   * @param holes the holes of the outline, each as x, y pairs
   * @param clearance a clearance of its own, in board units (a pad's local clearance around an
   *     unplated hole), else 0
   */
  public record FillObstacle(
      ObstacleKind kind,
      int layer,
      int[] netNumbers,
      int[] outline,
      List<int[]> holes,
      int clearance)
      implements Serializable {}

  /** KiCad's default minimum number of resolved thermal spokes (Board Setup, Constraints). */
  public static final int DEFAULT_MIN_RESOLVED_SPOKES = 2;

  private final Map<String, PadOverride> padOverrides = new LinkedHashMap<>();
  private final List<FillObstacle> obstacles = new ArrayList<>();
  private final boolean fromKiCad;
  private int minResolvedSpokes = DEFAULT_MIN_RESOLVED_SPOKES;

  /**
   * Creates the rules.
   *
   * @param fromKiCad true if the KiCad board described the pours (zone settings, rule areas,
   *     holes); false for a design without that information, whose keepouts then stand in for the
   *     obstacles
   */
  public PourRules(boolean fromKiCad) {
    this.fromKiCad = fromKiCad;
  }

  private static String key(String component, String pin) {
    return component + "\u0000" + pin;
  }

  /** Sets the override of the pad {@code pin} of {@code component}. */
  public void putPadOverride(String component, String pin, PadOverride override) {
    padOverrides.put(key(component, pin), override);
  }

  /** The override of a pad, or null. */
  public PadOverride padOverride(String component, String pin) {
    return padOverrides.get(key(component, pin));
  }

  /** Adds an obstacle to the fill. */
  public void addObstacle(FillObstacle obstacle) {
    obstacles.add(obstacle);
  }

  /** The obstacles to the fill, in the order they were added. */
  public List<FillObstacle> obstacles() {
    return Collections.unmodifiableList(obstacles);
  }

  /** Whether the KiCad board described the pours (see the constructor). */
  public boolean isFromKiCad() {
    return fromKiCad;
  }

  /**
   * The number of spokes a thermal relief needs. KiCad's DRC reports a thermal relief with fewer as
   * starved, counting the spokes that reach the fill and the tracks that run from inside the pad
   * into the fill. 0 or less: no minimum.
   */
  public int minResolvedSpokes() {
    return minResolvedSpokes;
  }

  /** Sets the number of spokes a thermal relief needs (see {@link #minResolvedSpokes()}). */
  public void setMinResolvedSpokes(int value) {
    this.minResolvedSpokes = value;
  }
}
