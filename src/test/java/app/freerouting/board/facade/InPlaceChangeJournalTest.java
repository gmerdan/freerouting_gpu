package app.freerouting.board.facade;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.board.model.items.Pin;
import app.freerouting.board.model.items.Via;
import app.freerouting.board.model.structure.FixedState;
import app.freerouting.board.trace.PolylineTrace;
import app.freerouting.geometry.planar.IntBox;
import app.freerouting.geometry.planar.IntPoint;
import app.freerouting.geometry.planar.Point;
import app.freerouting.geometry.planar.Polyline;
import app.freerouting.io.BoardReadResult;
import app.freerouting.io.specctra.DsnReader;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * An item changed in place (a via shoved, two traces joined) is recorded like a removal and an
 * insertion: the revision rises and the change journal holds the place it left and the place it
 * took, so the caches that trust the journal, such as a pour's connectivity, are worked out again
 * there.
 */
class InPlaceChangeJournalTest {

  // Net N1 joins the SMD pins A-1 (3000, 3000) and B-1 (17000, 3000) on top.
  private static final String DSN =
      """
      (pcb journal (resolution um 1) (unit um)
        (structure (layer top (type signal)) (layer bottom (type signal))
          (boundary (rect pcb 0 0 20000 10000)) (via V) (rule (width 200) (clearance 100)))
        (placement (component C (place A 3000 3000 front 0) (place B 17000 3000 front 0)))
        (library (image C (pin S 1 0 0)) (padstack S (shape (circle top 600)))
          (padstack V (shape (circle top 600)) (shape (circle bottom 600)) (attach off)))
        (network (net N1 (pins A-1 B-1))))
      """;

  private RoutingBoard board;

  @BeforeEach
  void setUp() {
    ByteArrayInputStream stream = new ByteArrayInputStream(DSN.getBytes(StandardCharsets.UTF_8));
    BoardReadResult result = DsnReader.readBoard(stream, null, null);
    assertInstanceOf(BoardReadResult.Success.class, result);
    this.board = (RoutingBoard) ((BoardReadResult.Success) result).board();
  }

  private IntPoint at(double x, double y) {
    return board.communication.coordinateTransform.dsnToBoard(new double[] {x, y}).round();
  }

  private int n1() {
    return board.rules.nets.get("N1", 1).netNumber;
  }

  private Point centreOfA() {
    for (Pin pin : board.getPins()) {
      if (board.components.get(pin.getComponentId()).name.equals("A")) {
        return pin.getCenter();
      }
    }
    throw new IllegalStateException("pin A-1 missing");
  }

  private PolylineTrace trace(Point from, Point to) {
    return (PolylineTrace)
        board.insertTraceWithoutCleaning(
            new Polyline(from, to), 0, 100, new int[] {n1()}, 1, FixedState.UNFIXED);
  }

  /** A box of 200 around the point. */
  private IntBox around(IntPoint point) {
    int half = at(100, 0).x - at(0, 0).x;
    return new IntBox(point.x - half, point.y - half, point.x + half, point.y + half);
  }

  @Test
  void viaShovedInPlaceIsRecordedWhereItWasAndWhereItIs() {
    Via via =
        board.insertVia(
            board.library.getViaPadstack("V"),
            at(8000, 6000),
            new int[] {n1()},
            1,
            FixedState.UNFIXED,
            false);
    int before = board.getRevision();
    IntPoint target = at(11000, 6000);

    via.moveBy(target.differenceBy(at(8000, 6000)));

    assertTrue(board.getRevision() > before);
    BoardChangeJournal journal = board.changeJournal();
    assertTrue(journal.changedSince(before, 0, around(at(8000, 6000))), "where the via was");
    assertTrue(journal.changedSince(before, 1, around(target)), "where the via is");
    assertFalse(journal.changedSince(before, 0, around(at(17000, 9000))), "elsewhere");
  }

  @Test
  void tracesJoinedInPlaceAreRecordedAlongTheTraceThatStays() {
    PolylineTrace first = trace(centreOfA(), at(10000, 3000));
    trace(at(10000, 3000), at(12000, 3000));
    int before = board.getRevision();

    assertTrue(first.combine());

    assertTrue(board.getRevision() > before);
    // Only the trace that stays covers (5000, 3000): the removal of the other one does not.
    assertTrue(board.changeJournal().changedSince(before, 0, around(at(5000, 3000))));
    assertFalse(board.changeJournal().changedSince(before, 0, around(at(17000, 9000))));
  }
}
