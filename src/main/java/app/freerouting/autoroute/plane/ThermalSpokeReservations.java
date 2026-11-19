package app.freerouting.autoroute.plane;

import app.freerouting.board.facade.BasicBoard;
import app.freerouting.board.model.items.ConductionArea;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.ThermalSpokeArea;
import app.freerouting.board.model.structure.FixedState;
import app.freerouting.board.searchtree.ShapeSearchTree;
import app.freerouting.datastructures.ShapeTree.TreeEntry;
import app.freerouting.geometry.planar.FloatPoint;
import app.freerouting.geometry.planar.IntPoint;
import app.freerouting.geometry.planar.Point;
import app.freerouting.geometry.planar.PolygonShape;
import app.freerouting.geometry.planar.TileShape;
import app.freerouting.geometry.planar.Vector;
import app.freerouting.rules.DefaultItemClearanceClasses;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * Keeps traces and vias of other nets off the thermal spokes that pads in copper pours need (KiCad
 * pour model, {@code router.plane_model=kicad}).
 *
 * <p>KiCad's design rule check reports a thermal relief as starved when fewer spokes than the
 * minimum reach the fill, and the router used to pass foreign traces right next to ground pads,
 * cutting their spokes. Before routing, this inserts a {@link ThermalSpokeArea} on each spoke a pad
 * needs ({@link PourFillModel#spokeStrips}): the router then routes around them, and the pads keep
 * their spokes. The pours' fills are unchanged.
 */
public final class ThermalSpokeReservations {

  /** The name of the inserted areas. */
  public static final String NAME = "thermal spoke";

  /**
   * The id of the area built only to test a spoke for conflicts and never inserted. A fixed id
   * keeps the test from drawing ids from the board: items are ordered by id, so every drawn id
   * would shift the ids of all later items and with them the routing.
   */
  private static final int PROBE_ID = Integer.MAX_VALUE;

  private static volatile boolean enabled =
      Boolean.getBoolean("freerouting.experiment.thermal_spoke_keepouts");

  private ThermalSpokeReservations() {}

  /**
   * Whether the spokes are kept clear: an experiment, off unless {@code
   * -Dfreerouting.experiment.thermal_spoke_keepouts=true}. On 20 PCBench Tier T boards with pours
   * it removed 43% of KiCad's starved thermals and isolated copper (75 to 43), but left 2 more
   * connections open (129 to 131); a larger set decides.
   */
  public static boolean isEnabled() {
    return enabled;
  }

  /** Turns the reservations on or off (tests and experiments). */
  public static void setEnabled(boolean value) {
    enabled = value;
  }

  /**
   * The outcome of {@link #apply}.
   *
   * @param kept the spokes kept clear: the areas inserted
   * @param passedOver the spokes not kept clear because other nets' copper on the board already
   *     comes within the clearance of their strips
   */
  public record Result(int kept, int passedOver) {}

  /**
   * Inserts the areas on the spokes of the thermal pads of every pour of the board, once.
   *
   * <p>A spoke whose strip would come within the clearance of a pin, trace or via of another net
   * already on the board is not kept clear, and the pad's next spoke is taken instead: the area
   * would keep the traces of that pin's net from leaving it on that side, and a trace already
   * across the spoke has cut it.
   */
  public static Result apply(BasicBoard board) {
    if (!enabled || board == null || board.rules == null || board.rules.getPourRules() == null) {
      return new Result(0, 0);
    }
    TreeMap<Integer, ConductionArea> pours = new TreeMap<>();
    for (Item item : board.getItems()) {
      if (item instanceof ThermalSpokeArea) {
        return new Result(0, 0); // already applied
      }
      if (item instanceof ConductionArea pour && pour.netCount() > 0) {
        pours.put(pour.getId(), pour);
      }
    }
    // All strips first: an inserted area changes no fill, but keeps the order of the work simple.
    List<ThermalSpokeArea> areas = new ArrayList<>();
    int clearanceClass =
        board
            .rules
            .getDefaultNetClass()
            .defaultItemClearanceClasses
            .get(DefaultItemClearanceClasses.ItemClass.AREA);
    int[] passedOver = new int[1];
    for (ConductionArea pour : pours.values()) {
      Predicate<PourFillModel.SpokeStrip> usable =
          strip -> {
            boolean free = !conflicts(areaOf(strip, pour, clearanceClass, PROBE_ID, board), board);
            if (!free) {
              passedOver[0]++;
            }
            return free;
          };
      for (PourFillModel.SpokeStrip strip : PourFillModel.spokeStrips(pour, board, usable)) {
        areas.add(areaOf(strip, pour, clearanceClass, 0, board));
      }
    }
    for (ThermalSpokeArea area : areas) {
      board.insertItem(area);
    }
    return new Result(areas.size(), passedOver[0]);
  }

  /**
   * @param id the item id; 0 draws the next id from the board, as for an area to insert
   */
  private static ThermalSpokeArea areaOf(
      PourFillModel.SpokeStrip strip,
      ConductionArea pour,
      int clearanceClass,
      int id,
      BasicBoard board) {
    Point[] corners = new Point[strip.corners().length];
    for (int i = 0; i < corners.length; i++) {
      FloatPoint corner = strip.corners()[i];
      corners[i] = new IntPoint((int) Math.round(corner.x), (int) Math.round(corner.y));
    }
    return new ThermalSpokeArea(
        new PolygonShape(corners),
        pour.getLayer(),
        Vector.ZERO,
        0,
        false,
        new int[] {pour.getNetNumber(0)},
        clearanceClass,
        id,
        0,
        NAME,
        FixedState.SYSTEM_FIXED,
        board);
  }

  /**
   * Whether a pin, trace or via of another net on the board comes within the clearance of the area:
   * the pairs the design rule check would report, found as it finds them (the uncompensated tree,
   * the area's clearance class). Pours fill around each other by priority and are left out.
   */
  private static boolean conflicts(ThermalSpokeArea area, BasicBoard board) {
    ShapeSearchTree tree = board.searchTreeManager.getUncompensatedTree();
    for (TileShape tile : area.getArea().splitToConvex()) {
      for (TreeEntry entry :
          tree.overlappingTreeEntriesWithClearance(
              tile, area.getLayer(), new int[0], area.clearanceClassIndex())) {
        if (!(entry.object instanceof Item item)
            || item instanceof ConductionArea
            || item instanceof ThermalSpokeArea
            || item.sharesNet(area)) {
          continue;
        }
        if (item.isObstacle(area) || area.isObstacle(item)) {
          return true;
        }
      }
    }
    return false;
  }
}
