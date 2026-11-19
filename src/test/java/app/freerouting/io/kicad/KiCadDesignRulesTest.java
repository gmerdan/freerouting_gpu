package app.freerouting.io.kicad;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.TestFixtures;
import app.freerouting.board.facade.BasicBoard;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.Pin;
import app.freerouting.board.model.structure.Unit;
import app.freerouting.io.BoardReadResult;
import app.freerouting.io.specctra.DsnReader;
import app.freerouting.rules.ClearanceMatrix;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Reading a .kicad_dru file and translating its clearance rules onto a loaded board. */
class KiCadDesignRulesTest {

  private static final String DSN = "Issue110-RelayModule.dsn";
  private static final String DRU = "Issue110-RelayModule.kicad_dru";

  @Test
  void readsRulesConstraintsAndUnits() {
    KiCadDesignRules rules =
        KiCadDesignRules.parse(
            """
            (version 1)
            # a comment
            (rule "a" (layer outer) (condition "A.NetClass == 'HV'")
              (constraint clearance (min 0.5mm)) (constraint track_width (min 10mil)))
            (rule b (constraint clearance (min 20mil)) (severity ignore))
            (rule "c" (constraint clearance (min 0.3)) (constraint creepage (min 1in)))
            """,
            "test.kicad_dru");
    List<KiCadDesignRules.Rule> list = rules.rules();
    assertEquals(3, list.size());
    assertEquals("outer", list.get(0).layer());
    assertEquals(500.0, list.get(0).clearanceUm(), 1e-9);
    assertEquals(List.of("track_width 0.2540 mm"), list.get(0).otherConstraints());
    assertEquals(508.0, list.get(1).clearanceUm(), 1e-9);
    assertTrue(list.get(1).ignored());
    assertNull(list.get(1).condition());
    // a value without unit is read as millimetres, which is never less strict than KiCad
    assertEquals(300.0, list.get(2).clearanceUm(), 1e-9);
    assertTrue(list.get(2).warnings().getFirst().contains("no unit"));
    assertEquals(List.of("creepage 25.40 mm"), list.get(2).otherConstraints());
  }

  @Test
  void translatesClearanceRulesOntoTheBoard() throws IOException {
    BasicBoard board = loadBoard();
    KiCadDesignRulesTranslator.Result result =
        KiCadDesignRulesTranslator.apply(
            board, KiCadDesignRules.read(TestFixtures.resolvePath(DRU)));

    assertEquals(4, result.translatedRules());
    assertTrue(result.addedClearanceClasses() > 0);
    // the nets of FU1 need their own class: 1.5 mm between them, 2 mm or more to the others
    assertEquals(
        List.of("HighVoltage", "HighVoltage_2"), result.splitNetClasses().get("HighVoltage"));
    assertTrue(result.warnings().stream().anyMatch(w -> w.contains("creepage")));
    assertTrue(
        result.warnings().stream()
            .anyMatch(w -> w.contains("intersectsArea") && w.contains("may")));

    ClearanceMatrix matrix = board.rules.clearanceMatrix;
    // the last matching rule wins: coil to contacts of the same relay, then mains isolation
    assertEquals(mm(board, 2.5), value(matrix, pin(board, "K1", "1"), pin(board, "K1", "2")));
    assertEquals(mm(board, 3.0), value(matrix, pin(board, "K1", "1"), pin(board, "K2", "2")));
    // a rule may lower the clearance of the net class (2 mm)
    assertEquals(mm(board, 1.5), traceValue(board, "Net-(FU1-Pad1)", "Net-(FU1-Pad2)"));
    // where a rule that cannot be evaluated may match and no later rule surely does, its value
    // is taken: never less strict than KiCad
    assertEquals(mm(board, 4.0), traceValue(board, "Net-(FU1-Pad1)", "Net-(FU2-Pad1)"));
    assertEquals(mm(board, 3.0), traceValue(board, "Net-(FU2-Pad1)", "GND"));
    // pairs without a matching rule keep the clearance of the design
    BasicBoard original = loadBoard();
    assertEquals(traceValue(original, "GND", "+5V"), traceValue(board, "GND", "+5V"));
  }

  /**
   * A rule that relaxes the clearance inside a courtyard holds exactly for the pads in it once the
   * courtyards are known; without them it may match anywhere, so the stricter value stays.
   */
  @Test
  void courtyardRulesAreExactForPadsWhenTheCourtyardsAreKnown() throws IOException {
    KiCadDesignRules rules =
        KiCadDesignRules.parse(
            """
            (version 1)
            (rule "mains_isolation"
              (condition "A.NetClass == 'HighVoltage' && B.NetClass != 'HighVoltage'")
              (constraint clearance (min 3mm)))
            (rule "inside_k1"
              (condition "A.Type != 'Zone' && B.Type != 'Zone' && A.intersectsCourtyard('K1')")
              (constraint clearance (min 0.5mm)))
            """,
            "courtyards.kicad_dru");

    BasicBoard withoutCourtyards = loadBoard();
    KiCadDesignRulesTranslator.Result blind =
        KiCadDesignRulesTranslator.apply(withoutCourtyards, rules, null);
    assertTrue(blind.warnings().stream().anyMatch(w -> w.contains(".kicad_board.json")));

    BasicBoard board = loadBoard();
    KiCadBoardInfo info =
        KiCadBoardInfo.parse(courtyardJson(board, "K1", 1.0), "test.kicad_board.json");
    KiCadDesignRulesTranslator.Result result = KiCadDesignRulesTranslator.apply(board, rules, info);
    assertTrue(result.warnings().stream().noneMatch(w -> w.contains("intersectsCourtyard")));

    ClearanceMatrix matrix = board.rules.clearanceMatrix;
    // inside K1, the later rule surely matches: the coil keeps 0.5 mm from the contacts
    assertEquals(mm(board, 0.5), value(matrix, pin(board, "K1", "1"), pin(board, "K1", "2")));
    // between relays a K1 pad is still inside its courtyard
    assertEquals(mm(board, 0.5), value(matrix, pin(board, "K1", "1"), pin(board, "K2", "2")));
    // without the courtyards the relaxation may not hold, so mains isolation stays
    ClearanceMatrix blindMatrix = withoutCourtyards.rules.clearanceMatrix;
    assertEquals(
        mm(board, 3.0),
        value(blindMatrix, pin(withoutCourtyards, "K1", "1"), pin(withoutCourtyards, "K1", "2")));
    // traces have no fixed place: courtyards change nothing for them
    assertEquals(
        traceValue(withoutCourtyards, "Net-(FU2-Pad1)", "GND"),
        traceValue(board, "Net-(FU2-Pad1)", "GND"));
  }

  /** A rectangular courtyard around the pads of a footprint, in design coordinates. */
  private static String courtyardJson(BasicBoard board, String reference, double marginMm) {
    double minX = Double.MAX_VALUE;
    double minY = Double.MAX_VALUE;
    double maxX = -Double.MAX_VALUE;
    double maxY = -Double.MAX_VALUE;
    for (Item item : board.getItems()) {
      if (item instanceof Pin pin
          && reference.equals(board.components.get(pin.getComponentId()).name)) {
        var box = pin.boundingBox();
        minX = Math.min(minX, box.ll.x);
        minY = Math.min(minY, box.ll.y);
        maxX = Math.max(maxX, box.ur.x);
        maxY = Math.max(maxY, box.ur.y);
      }
    }
    double margin = board.communication.physicalToBoard(marginMm * 1000.0, Unit.UM);
    var transform = board.communication.coordinateTransform;
    double[] ll =
        transform.boardToDsn(
            new app.freerouting.geometry.planar.FloatPoint(minX - margin, minY - margin));
    double[] ur =
        transform.boardToDsn(
            new app.freerouting.geometry.planar.FloatPoint(maxX + margin, maxY + margin));
    return String.format(
        java.util.Locale.ROOT,
        "{\"format\":\"freerouting-kicad-board\",\"version\":1,\"courtyards\":{\"%s\":"
            + "[[[%f,%f],[%f,%f],[%f,%f],[%f,%f]]]}}",
        reference,
        ll[0],
        ll[1],
        ur[0],
        ll[1],
        ur[0],
        ur[1],
        ll[0],
        ur[1]);
  }

  @Test
  void boardInfoMustSayWhatItIs() {
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> KiCadBoardInfo.parse("{\"courtyards\":{}}", "x"));
  }

  private static BasicBoard loadBoard() throws IOException {
    InputStream input = new FileInputStream(TestFixtures.resolveFile(DSN));
    BoardReadResult result = DsnReader.readBoard(input, null, null, DSN);
    assertTrue(result instanceof BoardReadResult.Success, "fixture must load");
    return ((BoardReadResult.Success) result).board();
  }

  private static int mm(BasicBoard board, double value) {
    int units = (int) Math.ceil(board.communication.physicalToBoard(value * 1000.0, Unit.UM));
    return (units + 1) / 2 * 2;
  }

  private static Pin pin(BasicBoard board, String reference, String number) {
    for (Item item : board.getItems()) {
      if (item instanceof Pin pin
          && number.equals(pin.name())
          && reference.equals(board.components.get(pin.getComponentId()).name)) {
        return pin;
      }
    }
    throw new AssertionError("pin " + reference + "-" + number + " not found");
  }

  private static int value(ClearanceMatrix matrix, Item first, Item second) {
    return matrix.getValue(first.clearanceClassIndex(), second.clearanceClassIndex(), 0, false);
  }

  private static int traceValue(BasicBoard board, String firstNet, String secondNet) {
    var first = board.rules.nets.get(firstNet, 1);
    var second = board.rules.nets.get(secondNet, 1);
    assertNotNull(first, firstNet);
    assertNotNull(second, secondNet);
    return board.rules.clearanceMatrix.getValue(
        first.getNetClass().getTraceClearanceClass(),
        second.getNetClass().getTraceClearanceClass(),
        0,
        false);
  }
}
