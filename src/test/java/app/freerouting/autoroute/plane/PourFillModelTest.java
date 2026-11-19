package app.freerouting.autoroute.plane;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.autoroute.pipeline.DanglingCopper;
import app.freerouting.autoroute.plane.FastPlaneConnectivityGrid.PlaneFractureResult;
import app.freerouting.board.actions.ItemIdGenerator;
import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.items.ConductionArea;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.Pin;
import app.freerouting.board.model.items.ThermalSpokeArea;
import app.freerouting.board.model.items.Trace;
import app.freerouting.board.model.structure.FixedState;
import app.freerouting.board.model.structure.Layer;
import app.freerouting.board.model.structure.LayerStructure;
import app.freerouting.board.model.structure.Unit;
import app.freerouting.board.state.BoardObserverAdaptor;
import app.freerouting.board.state.Communication;
import app.freerouting.core.library.Package;
import app.freerouting.core.library.Packages;
import app.freerouting.core.library.Padstacks;
import app.freerouting.drc.DesignRulesChecker;
import app.freerouting.geometry.planar.ConvexShape;
import app.freerouting.geometry.planar.FloatPoint;
import app.freerouting.geometry.planar.IntBox;
import app.freerouting.geometry.planar.IntPoint;
import app.freerouting.geometry.planar.Polyline;
import app.freerouting.geometry.planar.PolylineShape;
import app.freerouting.geometry.planar.Vector;
import app.freerouting.io.CoordinateTransform;
import app.freerouting.rules.BoardRules;
import app.freerouting.rules.ClearanceMatrix;
import app.freerouting.rules.PourRules;
import app.freerouting.rules.PourSettings;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The KiCad pour model on small boards: 10 board units per micrometer, a 2 mm square pour of net 1
 * on the top layer, and 0.2 mm clearance between every pair of items.
 */
class PourFillModelTest {

  /** Board units per micrometer. */
  private static final int UM = 10;

  private static final int GND = 1;
  private static final int SIGNAL = 2;

  private RoutingBoard board;
  private ConductionArea pour;

  @AfterEach
  void experimentsOff() {
    PourFillModel.setSpokeMinimum(false);
    ThermalSpokeReservations.setEnabled(false);
  }

  private void setUp(PourSettings settings) {
    var layers =
        new LayerStructure(new Layer[] {new Layer("Top", true), new Layer("Bottom", true)});
    var rules = new BoardRules(layers, ClearanceMatrix.getDefaultInstance(layers, 200 * UM));
    rules.createDefaultNetClass();
    var bounds = new IntBox(-1000 * UM, -1000 * UM, 3000 * UM, 3000 * UM);
    var communication =
        new Communication(
            Unit.UM,
            UM,
            new Communication.SpecctraParserInfo("\"", null, null, null, null, false),
            new CoordinateTransform(UM, 0, 0),
            new ItemIdGenerator(),
            new BoardObserverAdaptor());
    board = new RoutingBoard(bounds, layers, new PolylineShape[] {bounds}, 0, rules, communication);
    rules.nets.add("GND", 1, true);
    rules.nets.add("SIGNAL", 1, false);
    rules.setPourRules(new PourRules(true));
    pour =
        board.insertConductionArea(
            new IntBox(0, 0, 2000 * UM, 2000 * UM),
            0,
            new int[] {GND},
            1,
            false,
            FixedState.UNFIXED);
    pour.setPourSettings(settings);
  }

  private static PourSettings solid(double minThicknessUm) {
    return new PourSettings(0.0, minThicknessUm, PourSettings.Connection.SOLID, 500.0, 500.0, 0);
  }

  private Item trace(int net, int x1, int y1, int x2, int y2, int halfWidthUm) {
    return board.insertTraceWithoutCleaning(
        new Polyline(new IntPoint(x1 * UM, y1 * UM), new IntPoint(x2 * UM, y2 * UM)),
        0,
        halfWidthUm * UM,
        new int[] {net},
        1,
        FixedState.UNFIXED);
  }

  private Pin pin(int net, int x, int y) {
    if (board.library.padstacks == null) {
      board.library.padstacks = new Padstacks(board.layerStructure);
      board.library.packages = new Packages(board.library.padstacks);
    }
    var pad =
        board.library.padstacks.add(
            new ConvexShape[] {new IntBox(-200 * UM, -200 * UM, 200 * UM, 200 * UM), null});
    var pkg =
        board.library.packages.add(
            new Package.Pin[] {new Package.Pin("1", pad.id, Vector.ZERO, 0)});
    var component = board.components.add(new IntPoint(x * UM, y * UM), 0, true, pkg);
    board.insertPin(component.id, 0, new int[] {net}, 1, FixedState.UNFIXED);
    return board.getPins().stream()
        .filter(p -> p.getComponentId() == component.id)
        .findFirst()
        .orElseThrow();
  }

  private static int islandOf(PlaneFractureResult result, Item item) {
    int[] islands = result.islandsOf(item);
    assertEquals(1, islands.length, "item in exactly one island");
    return islands[0];
  }

  @Test
  void foreignTraceAcrossThePourSplitsIt() {
    setUp(solid(0.0));
    final Item left = trace(GND, 300, 1000, 500, 1000, 50);
    final Item right = trace(GND, 1500, 1000, 1700, 1000, 50);
    trace(SIGNAL, 1000, -500, 1000, 2500, 100);

    PlaneFractureResult result = pour.getFractureResult();
    assertTrue(result.isStrict());
    assertTrue(result.isFractured);
    assertEquals(2, result.islandCount);
    assertNotEquals(islandOf(result, left), islandOf(result, right));
  }

  @Test
  void neckNarrowerThanTheMinimumWidthBreaksThePour() {
    // Two foreign trace ends 0.8 mm apart, each blocking 0.25 mm around it: a 0.3 mm neck.
    for (double minThicknessUm : new double[] {200.0, 400.0}) {
      setUp(solid(minThicknessUm));
      Item left = trace(GND, 300, 1000, 500, 1000, 50);
      Item right = trace(GND, 1500, 1000, 1700, 1000, 50);
      trace(SIGNAL, 1000, -500, 1000, 600, 50);
      trace(SIGNAL, 1000, 1400, 1000, 2500, 50);

      PlaneFractureResult result = pour.getFractureResult();
      if (minThicknessUm < 300.0) {
        assertEquals(islandOf(result, left), islandOf(result, right), "a 0.3 mm neck holds");
      } else {
        assertNotEquals(islandOf(result, left), islandOf(result, right), "and breaks at 0.4 mm");
      }
    }
  }

  @Test
  void padWithoutZoneConnectionTouchesOnlyTheOutline() {
    setUp(new PourSettings(0.0, 0.0, PourSettings.Connection.NONE, 500.0, 500.0, 0));
    Pin pad = pin(GND, 1000, 1000);
    Item trace = trace(GND, 300, 300, 500, 300, 50);

    PlaneFractureResult result = pour.getFractureResult();
    assertFalse(result.connectedContacts.contains(pad));
    assertTrue(result.connectedContacts.contains(trace));
    assertFalse(pour.connectsElectrically(pad));

    setUp(solid(0.0));
    Pin solidPad = pin(GND, 1000, 1000);
    assertTrue(pour.getFractureResult().connectedContacts.contains(solidPad));
  }

  @Test
  void traceThatAloneConnectsPadIsNoCycle() {
    // The fill does not connect the pad (no zone connection): the trace from the pad into the fill
    // is its only connection. The pour touches both ends of the trace, but joins only the far one.
    setUp(new PourSettings(0.0, 0.0, PourSettings.Connection.NONE, 500.0, 500.0, 0));
    pin(GND, 1000, 1000);
    var trace = (app.freerouting.board.model.items.Trace) trace(GND, 1000, 1000, 1000, 300, 50);
    assertTrue(pour.connectsElectrically(trace));
    assertFalse(trace.isOverlap(), "the pour touches both ends, but its fill joins one");
    assertFalse(trace.isCycle(), "removing the trace would cut the pad off");

    // A pad the fill connects: the pour joins both ends, the trace is a cycle.
    setUp(solid(0.0));
    pin(GND, 1000, 1000);
    var redundant = (app.freerouting.board.model.items.Trace) trace(GND, 1000, 1000, 1000, 300, 50);
    assertTrue(redundant.isCycle());
  }

  @Test
  void traceEndingWhereTheFillDoesNotReachDangles() {
    setUp(solid(0.0));
    // A rule area keeps the fill out of x 1200..1600 um: a trace from the fill into it ends inside
    // the pour's outline, but on no copper. KiCad calls it a dangling track.
    board
        .rules
        .getPourRules()
        .addObstacle(
            new PourRules.FillObstacle(
                PourRules.ObstacleKind.KEEPOUT,
                0,
                new int[0],
                new int[] {
                  1200 * UM, 600 * UM, 1600 * UM, 600 * UM, 1600 * UM, 1400 * UM, 1200 * UM,
                  1400 * UM
                },
                List.of(),
                0));
    var stub = (Trace) trace(GND, 800, 1000, 1400, 1000, 50);
    assertTrue(stub.getEndContacts().contains(pour), "the end lies inside the outline");
    assertTrue(stub.isEndConnected(true));
    assertFalse(stub.isEndConnected(false), "but the fill does not reach it");
    final var joined = (Trace) trace(GND, 300, 300, 500, 300, 50);

    // While routing, the outline connects: the pass loop's cleanup keeps the stub.
    assertFalse(board.pourEndsByFill());
    assertFalse(stub.isTail());
    assertFalse(board.removeTraceTails(-1, Item.StopConnectionOption.NONE));
    assertTrue(stub.isOnTheBoard());

    // The cleanup before the session is written tests the end against the fill.
    board.setPourEndsByFill(true);
    assertTrue(stub.isTail());
    assertFalse(joined.isTail(), "both ends on the fill");
    board.setPourEndsByFill(false);
    assertNotNull(DanglingCopper.remove(board, "the test"));
    assertFalse(stub.isOnTheBoard());
    assertTrue(joined.isOnTheBoard());
    assertFalse(board.pourEndsByFill(), "routing's rule again after the cleanup");
  }

  @Test
  void traceEndingOnTheFillNearItsEdgeIsNoTail() {
    // A 0.4 mm minimum width: the shrunk fill stops 0.2 mm before the rule area at x 1200 um, the
    // fill reaches it. A trace ending 50 um before the rule area ends on the fill.
    setUp(solid(400.0));
    board.setPourEndsByFill(true);
    board
        .rules
        .getPourRules()
        .addObstacle(
            new PourRules.FillObstacle(
                PourRules.ObstacleKind.KEEPOUT,
                0,
                new int[0],
                new int[] {
                  1200 * UM, 600 * UM, 1600 * UM, 600 * UM, 1600 * UM, 1400 * UM, 1200 * UM,
                  1400 * UM
                },
                List.of(),
                0));
    var trace = (Trace) trace(GND, 600, 1000, 1150, 1000, 50);
    assertTrue(pour.walksByIsland());
    assertEquals(-1, pour.islandAt(new FloatPoint(1150 * UM, 1000 * UM)), "on no shrunk cell");
    assertTrue(trace.isEndConnected(false), "but on the fill");
    assertFalse(trace.isTail());
  }

  @Test
  void traceEndingOnSpokeBeyondKeepoutIsNoTail() {
    setUp(thermal());
    board.setPourEndsByFill(true);
    otherContact();
    // A rule area across the right spoke, from 1250 to 1350 um: KiCad cuts the spoke there and
    // keeps its outer part, which reaches the fill at 1450 um. A track from the pad's center that
    // ends at 1360 um, past the rule area, ends on that part of the spoke.
    board
        .rules
        .getPourRules()
        .addObstacle(
            new PourRules.FillObstacle(
                PourRules.ObstacleKind.KEEPOUT,
                0,
                new int[0],
                new int[] {
                  1250 * UM, 600 * UM, 1350 * UM, 600 * UM, 1350 * UM, 1400 * UM, 1250 * UM,
                  1400 * UM
                },
                List.of(),
                0));
    pin(GND, 1000, 1000);
    var onSpoke = (Trace) trace(GND, 1000, 1000, 1360, 1000, 25);
    assertTrue(pour.walksByIsland());
    assertTrue(onSpoke.isEndConnected(false), "the spoke is part of the fill");
    assertFalse(onSpoke.isTail());
    // In the thermal gap beside the spoke there is no copper.
    var beside = (Trace) trace(GND, 1000, 1000, 1360, 1300, 25);
    assertFalse(beside.isEndConnected(false));
    assertTrue(beside.isTail());
  }

  @Test
  void traceEndingOnPadOffItsCenterIsNoTail() {
    // A pad the fill keeps its clearance from: a track from the fill that ends on the pad, though
    // not at its center, connects them for KiCad. Freerouting connects a track only at the center.
    setUp(new PourSettings(0.0, 0.0, PourSettings.Connection.NONE, 500.0, 500.0, 0));
    board.setPourEndsByFill(true);
    final Pin pad = pin(GND, 1000, 1000);
    var onPad = (Trace) trace(GND, 300, 1040, 1040, 1040, 50);
    assertFalse(onPad.getEndContacts().contains(pad));
    assertTrue(onPad.getEndContacts().contains(pour));
    assertTrue(onPad.isEndConnected(false), "the end lies on the pad");
    assertFalse(onPad.isTail());
    // Ending in the cleared ring around the pad, the track dangles.
    var inRing = (Trace) trace(GND, 1250, 300, 1250, 1040, 50);
    assertFalse(inRing.isEndConnected(false));
    assertTrue(inRing.isTail());
  }

  @Test
  void pointOnTheCopperTellsItsIsland() {
    setUp(solid(0.0));
    final Item left = trace(GND, 300, 1000, 500, 1000, 50);
    final Item right = trace(GND, 1500, 1000, 1700, 1000, 50);
    trace(SIGNAL, 1000, -500, 1000, 2500, 100);
    PlaneFractureResult result = pour.getFractureResult();
    assertTrue(pour.walksByIsland());

    int leftIsland = pour.islandAt(new FloatPoint(200 * UM, 1500 * UM));
    int rightIsland = pour.islandAt(new FloatPoint(1800 * UM, 500 * UM));
    assertEquals(islandOf(result, left), leftIsland);
    assertEquals(islandOf(result, right), rightIsland);
    assertEquals(List.of(left), pour.islandItems(leftIsland));
    // the foreign trace and its clearance, and outside the pour: no copper
    assertEquals(-1, pour.islandAt(new FloatPoint(1000 * UM, 1000 * UM)));
    assertEquals(-1, pour.islandAt(new FloatPoint(2500 * UM, 1000 * UM)));
  }

  @Test
  void keptRunsFormIslandsInTheOrderOfTheirFirstCell() {
    // row 0: [0,2] [5,6]; row 1: [2,5] joins both; row 2: [8,9] alone; row 3: [0,1] [2,3] touch
    var copper =
        new PourFillModel.Copper(
            0.0,
            0.0,
            1.0,
            0.0,
            new int[] {0, 2, 3, 4, 6},
            new int[] {0, 5, 2, 8, 0, 2},
            new int[] {2, 6, 5, 9, 1, 3});
    assertArrayEquals(new int[] {0, 0, 0, 1, 2, 2}, copper.runIslands());
    assertEquals(1, copper.runAt(5.5, 0.5));
    assertEquals(-1, copper.runAt(3.5, 0.5));
    assertEquals(3, copper.runAt(9.0, 2.2));
    assertEquals(-1, copper.runAt(-0.5, 0.5));
    assertEquals(-1, copper.runAt(1.0, 4.5));
  }

  /**
   * Thermal reliefs: a 0.25 mm gap and 0.25 mm spokes; spokes along the sides of a square pad. The
   * tests of the spoke minimum turn the experiment on.
   */
  private static PourSettings thermal() {
    PourFillModel.setSpokeMinimum(true);
    return new PourSettings(0.0, 0.0, PourSettings.Connection.THERMAL, 250.0, 250.0, 0);
  }

  // A 0.4 mm pad at (1000, 1000): its spokes end 450 um from its center. A 0.1 mm foreign trace
  // 550 um from the center, across a spoke, keeps 0.2 mm from the pad and cuts that spoke.

  private void cutSpokeRight() {
    trace(SIGNAL, 1550, 900, 1550, 1100, 50);
  }

  private void cutSpokeUp() {
    trace(SIGNAL, 900, 1550, 1100, 1550, 50);
  }

  private void cutSpokeLeft() {
    trace(SIGNAL, 450, 900, 450, 1100, 50);
  }

  private void cutSpokeDown() {
    trace(SIGNAL, 900, 450, 1100, 450, 50);
  }

  /**
   * A pad of the pour's net in a corner, connected solidly: the fill connects it with the thermal
   * pad under test, also before routing (which counts pads, not traces).
   */
  private void otherContact() {
    Pin other = pin(GND, 150, 150);
    String component = board.components.get(other.getComponentId()).name;
    board
        .rules
        .getPourRules()
        .putPadOverride(
            component,
            other.name(),
            new PourRules.PadOverride(PourSettings.Connection.SOLID, null, null, 0.0));
  }

  @Test
  void routingBelowTheSpokeMinimumStarvesThermalPad() {
    setUp(thermal());
    otherContact();
    Pin pad = pin(GND, 1000, 1000);
    assertTrue(pour.connectsElectrically(pad), "four spokes");
    cutSpokeRight();
    cutSpokeUp();
    assertTrue(pour.connectsElectrically(pad), "two spokes: the minimum");
    cutSpokeLeft();
    assertFalse(pour.connectsElectrically(pad), "one spoke: starved, KiCad's DRC reports it");
    PlaneFractureResult result = pour.getFractureResult();
    assertEquals(1, result.islandCount);
    assertFalse(result.islandItems.get(0).contains(pad));
  }

  @Test
  void spokeWhoseEndLiesInKeepoutDoesNotCount() {
    setUp(thermal());
    otherContact();
    // A rule area right of the pad, from its edge to 1560 um: the right spoke ends at 1450 um in
    // the rule area, and the fill begins 110 um further, within half the spoke's width of its end.
    // KiCad tests only the spoke's end point: no spoke.
    board
        .rules
        .getPourRules()
        .addObstacle(
            new PourRules.FillObstacle(
                PourRules.ObstacleKind.KEEPOUT,
                0,
                new int[0],
                new int[] {
                  1210 * UM, 600 * UM, 1560 * UM, 600 * UM, 1560 * UM, 1400 * UM, 1210 * UM,
                  1400 * UM
                },
                List.of(),
                0));
    Pin pad = pin(GND, 1000, 1000);
    assertEquals(
        0b1110,
        pour.getFillWithoutRouting().spokeMasks().get(pad.getId()),
        "up, left and down reach the fill; right does not");
    cutSpokeUp();
    cutSpokeLeft();
    assertFalse(pour.connectsElectrically(pad), "one spoke left: starved");
  }

  @Test
  void spokesIntoAnIslandThatConnectsNothingElseDoNotCount() {
    setUp(thermal());
    otherContact();
    Pin pad = pin(GND, 1000, 1000);
    assertTrue(pour.connectsElectrically(pad));
    // a foreign trace across the pour cuts the pad and its spokes off from the other contact
    trace(SIGNAL, -500, 500, 2500, 500, 100);
    PlaneFractureResult result = pour.getFractureResult();
    assertFalse(pour.connectsElectrically(pad), "four spokes into an island of its own: starved");
    assertEquals(2, result.islandCount, "the pad's island is kept, as KiCad keeps it");
    assertEquals(1, result.islandItems.values().stream().filter(List::isEmpty).count());
    assertFalse(result.isFractured, "an island that connects nothing splits nothing");
  }

  @Test
  void padAloneInItsPourNeedsNoSpokes() {
    setUp(thermal());
    final Pin pad = pin(GND, 1000, 1000);
    cutSpokeRight();
    cutSpokeUp();
    cutSpokeLeft();
    assertEquals(0, pour.getFillWithoutRouting().resolvedSpokes(pad), "nothing else to connect to");
    assertTrue(pour.connectsElectrically(pad));
  }

  @Test
  void trackFromStarvedPadIntoTheFillConnectsIt() {
    setUp(thermal());
    otherContact();
    final Pin pad = pin(GND, 1000, 1000);
    cutSpokeRight();
    cutSpokeUp();
    cutSpokeLeft();
    assertFalse(pour.connectsElectrically(pad));
    Item track = trace(GND, 1000, 1000, 1000, 300, 50);
    PlaneFractureResult result = pour.getFractureResult();
    assertTrue(result.connectedContacts.contains(track), "the track reaches the fill");
    assertTrue(pad.getConnectedSet(GND).contains(track));
    assertTrue(pad.getConnectedSet(GND).contains(pour), "the pad connects through the track");
  }

  @Test
  void padWithFewSpokesBeforeRoutingNeedsNoMore() {
    setUp(thermal());
    otherContact();
    final Pin pad = pin(GND, 1000, 1000);
    // pads of another net 0.2 mm away on three sides leave room for one spoke
    pin(SIGNAL, 1600, 1000);
    pin(SIGNAL, 1000, 1600);
    pin(SIGNAL, 400, 1000);
    assertEquals(1, pour.getFillWithoutRouting().resolvedSpokes(pad));
    assertTrue(pour.connectsElectrically(pad), "as many spokes as its place allows");
    cutSpokeDown();
    assertFalse(pour.connectsElectrically(pad), "no spoke: not connected");
  }

  @Test
  void theMinimumComesFromTheBoard() {
    setUp(thermal());
    board.rules.getPourRules().setMinResolvedSpokes(1);
    otherContact();
    final Pin pad = pin(GND, 1000, 1000);
    cutSpokeRight();
    cutSpokeUp();
    cutSpokeLeft();
    assertTrue(pour.connectsElectrically(pad), "one spoke is enough with a minimum of 1");
  }

  @Test
  void spokesThePadsNeedAreKeptClearOfOtherNets() {
    setUp(thermal());
    PourFillModel.setSpokeMinimum(false);
    otherContact();
    final Pin pad = pin(GND, 1000, 1000);
    final Pin foreignPad = pin(SIGNAL, 1700, 1700);
    final int islands = pour.getFractureResult().islandCount;

    assertEquals(0, ThermalSpokeReservations.apply(board).kept(), "an experiment: off by default");
    ThermalSpokeReservations.setEnabled(true);
    ThermalSpokeReservations.Result result = ThermalSpokeReservations.apply(board);
    assertEquals(2, result.kept(), "the minimum of two of its four spokes");
    assertEquals(0, result.passedOver(), "no other net's copper near them");
    assertEquals(0, ThermalSpokeReservations.apply(board).kept(), "once");
    List<ThermalSpokeArea> areas =
        board.getItems().stream()
            .filter(ThermalSpokeArea.class::isInstance)
            .map(ThermalSpokeArea.class::cast)
            .toList();
    assertEquals(2, areas.size());
    Item foreignTrace = trace(SIGNAL, 100, 1900, 300, 1900, 50);
    Item ownTrace = trace(GND, 100, 1700, 300, 1700, 50);
    for (ThermalSpokeArea area : areas) {
      assertTrue(area.containsNet(GND));
      assertTrue(area.isObstacle(foreignTrace), "other nets' traces keep off the spoke");
      assertFalse(area.isObstacle(ownTrace));
      assertFalse(area.isObstacle(foreignPad), "pads are not affected");
      assertTrue(area.isDrillable(GND));
      assertFalse(area.isDrillable(SIGNAL));
    }
    assertTrue(pour.connectsElectrically(pad), "the fill is unchanged");
    assertEquals(islands, pour.getFractureResult().islandCount);
  }

  @Test
  void spokeNextToAnotherNetsTraceIsPassedOver() {
    setUp(thermal());
    PourFillModel.setSpokeMinimum(false);
    otherContact();
    pin(GND, 1000, 1000);
    // beside the strip of the first spoke (to the right, 875 to 1125 um), 75 um from it: closer
    // than the 200 um clearance, but not across it, and 275 um from the strip up
    trace(SIGNAL, 1450, 1250, 1700, 1250, 50);
    ThermalSpokeReservations.setEnabled(true);
    final int idsBefore = board.communication.idGenerator.maxGeneratedId();

    ThermalSpokeReservations.Result result = ThermalSpokeReservations.apply(board);

    assertEquals(1, result.passedOver(), "the spoke to the right");
    assertEquals(2, result.kept(), "the next spokes instead: up and left");
    assertEquals(
        idsBefore + result.kept(),
        board.communication.idGenerator.maxGeneratedId(),
        "only the inserted areas draw item ids: the ids of later items, and so the routing, do"
            + " not depend on the spokes tested");
    assertSpokesKeepClearOfOtherNets();
  }

  @Test
  void spokeNextToAnotherNetsPinIsPassedOver() {
    setUp(thermal());
    PourFillModel.setSpokeMinimum(false);
    otherContact();
    pin(GND, 1000, 1000);
    // a neighbour at a fine pitch: its pad (800 to 1200, 1300 to 1700 um) covers the spoke up,
    // and comes 175 um beside the strips to the right and to the left
    pin(SIGNAL, 1000, 1500);
    ThermalSpokeReservations.setEnabled(true);

    ThermalSpokeReservations.Result result = ThermalSpokeReservations.apply(board);

    assertEquals(2, result.passedOver(), "the spokes to the right and to the left");
    assertEquals(1, result.kept(), "only the spoke down is clear");
    assertSpokesKeepClearOfOtherNets();
  }

  private void assertSpokesKeepClearOfOtherNets() {
    for (Item item : board.getItems()) {
      if (item instanceof ThermalSpokeArea area) {
        assertTrue(
            area.clearanceViolations().isEmpty(),
            "no other net's copper within the clearance of a reserved spoke");
      }
    }
  }

  @Test
  void theDesignRuleCheckLeavesTheReservationsOut() {
    setUp(thermal());
    PourFillModel.setSpokeMinimum(false);
    otherContact();
    pin(GND, 1000, 1000);
    ThermalSpokeReservations.setEnabled(true);
    assertEquals(2, ThermalSpokeReservations.apply(board).kept());
    cutSpokeRight(); // a foreign trace across a reserved spoke: no copper violation

    assertTrue(
        new DesignRulesChecker(board, null)
            .getAllClearanceViolations().stream()
                .noneMatch(
                    v ->
                        v.firstItem instanceof ThermalSpokeArea
                            || v.secondItem instanceof ThermalSpokeArea));
  }

  @Test
  void withoutTheExperimentOneSpokeConnects() {
    setUp(thermal());
    PourFillModel.setSpokeMinimum(false);
    otherContact();
    final Pin pad = pin(GND, 1000, 1000);
    cutSpokeRight();
    cutSpokeUp();
    cutSpokeLeft();
    assertTrue(pour.connectsElectrically(pad), "the default: one spoke connects the pad");
  }

  @Test
  void theResultDependsOnlyOnTheBoard() {
    setUp(solid(200.0));
    trace(GND, 300, 1000, 500, 1000, 50);
    trace(GND, 1500, 1000, 1700, 1000, 50);
    trace(SIGNAL, 1000, -500, 1000, 2500, 100);
    PlaneFractureResult first = pour.getFractureResult();
    pour.clearDerivedData();
    PlaneFractureResult second = pour.getFractureResult();
    assertEquals(first.islandCount, second.islandCount);
    for (int island = 0; island < first.islandCount; island++) {
      List<Item> a = first.islandItems.get(island);
      List<Item> b = second.islandItems.get(island);
      assertEquals(a, b, "island " + island);
    }
  }
}
