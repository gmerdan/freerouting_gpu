package app.freerouting.board.model.items;

import static org.junit.jupiter.api.Assertions.assertEquals;

import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.structure.FixedState;
import app.freerouting.board.model.structure.Layer;
import app.freerouting.board.model.structure.LayerStructure;
import app.freerouting.board.state.Communication;
import app.freerouting.core.library.Package;
import app.freerouting.core.library.Packages;
import app.freerouting.core.library.Padstacks;
import app.freerouting.geometry.planar.ConvexShape;
import app.freerouting.geometry.planar.IntBox;
import app.freerouting.geometry.planar.IntPoint;
import app.freerouting.geometry.planar.PolylineShape;
import app.freerouting.geometry.planar.Vector;
import app.freerouting.rules.BoardRules;
import app.freerouting.rules.ClearanceMatrix;
import org.junit.jupiter.api.Test;

/** The neckdown width at a pin never goes below the narrowest trace the board allows. */
class PinNeckdownTest {

  /** A board with one 40 x 80 unit pad on the top layer. */
  private static Pin narrowPin(int minAllowedTraceHalfWidth) {
    var layers =
        new LayerStructure(new Layer[] {new Layer("Top", true), new Layer("Bottom", true)});
    var rules = new BoardRules(layers, ClearanceMatrix.getDefaultInstance(layers, 10));
    rules.createDefaultNetClass();
    rules.setMinAllowedTraceHalfWidth(minAllowedTraceHalfWidth);
    var bounds = new IntBox(-1000, -1000, 1000, 1000);
    var board =
        new RoutingBoard(
            bounds, layers, new PolylineShape[] {bounds}, 0, rules, new Communication());
    rules.nets.add("SIGNAL", 1, false);
    board.library.padstacks = new Padstacks(layers);
    board.library.packages = new Packages(board.library.padstacks);
    var pad = board.library.padstacks.add(new ConvexShape[] {new IntBox(-20, -40, 20, 40), null});
    var pkg =
        board.library.packages.add(
            new Package.Pin[] {new Package.Pin("1", pad.id, Vector.ZERO, 0)});
    var component = board.components.add(new IntPoint(0, 0), 0, true, pkg);
    board.insertPin(component.id, 0, new int[] {1}, 1, FixedState.UNFIXED);
    return board.getPins().iterator().next();
  }

  @Test
  void neckdownFollowsThePadWithoutABoardMinimum() {
    // Half the narrow side of the pad, less one unit, so the neck stays inside the pad.
    assertEquals(19, narrowPin(0).getTraceNeckdownHalfwidth(0));
  }

  @Test
  void neckdownNeverGoesBelowTheBoardMinimum() {
    assertEquals(25, narrowPin(25).getTraceNeckdownHalfwidth(0));
  }

  @Test
  void aBoardMinimumBelowThePadNeckChangesNothing() {
    assertEquals(19, narrowPin(10).getTraceNeckdownHalfwidth(0));
  }
}
