package app.freerouting.board.model.items;

import app.freerouting.board.facade.BasicBoard;
import app.freerouting.board.model.structure.FixedState;
import app.freerouting.geometry.planar.Area;
import app.freerouting.geometry.planar.Vector;

/**
 * Keeps traces and vias of other nets off a thermal relief spoke of a pad in a copper pour.
 *
 * <p>A pour reaches a thermal pad only through its spokes, and KiCad's design rule check reports
 * the pad as starved when fewer than the minimum reach the fill. A trace of another net routed
 * across a spoke removes it from the fill. This area covers the spoke from the pad's edge across
 * the thermal gap into the fill, belongs to the pad's net, and is an obstacle only to traces and
 * vias of other nets: pads and pours are not affected, and the pour's own fill is unchanged.
 */
public class ThermalSpokeArea extends ObstacleArea {

  /** Creates the area of one spoke of a pad of the net {@code netNumbers[0]}. */
  public ThermalSpokeArea(
      Area area,
      int layer,
      Vector translation,
      double rotationInDegree,
      boolean sideChanged,
      int[] netNumbers,
      int clearanceClassIndex,
      int id,
      int groupId,
      String name,
      FixedState fixedState,
      BasicBoard board) {
    super(
        area,
        layer,
        translation,
        rotationInDegree,
        sideChanged,
        netNumbers,
        clearanceClassIndex,
        id,
        groupId,
        name,
        fixedState,
        board);
  }

  @Override
  public Item copy(int id) {
    int[] copiedNetNos = new int[netNumbers.length];
    System.arraycopy(netNumbers, 0, copiedNetNos, 0, netNumbers.length);
    return new ThermalSpokeArea(
        getRelativeArea(),
        getLayer(),
        getTranslation(),
        getRotationInDegree(),
        getSideChanged(),
        copiedNetNos,
        clearanceClassIndex(),
        id,
        getComponentId(),
        this.name,
        getFixedState(),
        board);
  }

  @Override
  public boolean isObstacle(Item other) {
    if (other == null || other == this || other.sharesNet(this)) {
      return false;
    }
    return other instanceof Trace || other instanceof Via;
  }

  /** A via of the pad's own net may stand on the spoke; one of another net may not. */
  @Override
  public boolean isDrillable(int netNumber) {
    return containsNet(netNumber);
  }
}
