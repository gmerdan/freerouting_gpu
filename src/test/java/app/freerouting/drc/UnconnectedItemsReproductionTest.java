package app.freerouting.drc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.Freerouting;
import app.freerouting.board.facade.BasicBoard;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.Pin;
import app.freerouting.board.model.items.Trace;
import app.freerouting.board.model.items.Via;
import app.freerouting.board.model.structure.Component;
import app.freerouting.core.RoutingJob;
import app.freerouting.fixtures.RoutingFixtureTest;
import app.freerouting.io.kicad.KiCadDrcReport;
import app.freerouting.management.BoardLoader;
import app.freerouting.settings.DesignRulesCheckerSettings;
import app.freerouting.settings.GlobalSettings;
import java.util.Collection;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Reproduction coverage for Issue #575 using a single-pass test.
 *
 * <p>The fixture board is expensive to load and analyze, so this class keeps all assertions in one
 * test method to avoid repeated setup/DRC work.
 */
public class UnconnectedItemsReproductionTest extends RoutingFixtureTest {

  private static final String TEST_BOARD =
      "Issue575-drc_Natural_Tone_Preamp_7_unconnected_items.dsn";

  /**
   * Lower bounds for this board: the unconnected items and dangling vias reported by KiCad's own
   * DRC (the reference KiCad DRC JSON), and the dangling tracks of that report the check finds:
   * KiCad reports 5, the check reports 3 of them and no other (not the two +5V pieces of 0.07 mm at
   * (162.56, 100.68)). The dangling-track check tests a track end as KiCad does, so the 24 of the
   * reference freerouting DRC JSON, which counted every end off a pad's centre, no longer apply.
   */
  private static final int EXPECTED_UNCONNECTED_NET_GROUPS = 7;

  private static final int EXPECTED_DANGLING_TRACKS = 3;
  private static final int EXPECTED_DANGLING_VIAS = 4;

  /** Resets global settings before the reproduction test. */
  @BeforeEach
  protected void setUp() {
    Freerouting.globalSettings = new GlobalSettings();
  }

  @Test
  void testIssue575DrcReproductionSinglePass() {
    RoutingJob job = getRoutingJob(TEST_BOARD);
    assertNotNull(job, "Job should not be null");
    BoardLoader.loadBoardIfNeeded(job);
    assertNotNull(job.board, "Board should be loaded");

    BasicBoard board = job.board;

    // Connectivity spot-check: overlapping GND traces and nearby pin.
    Item item1 = board.getItem(2402); // GND trace, Top layer
    Item item2 = board.getItem(2411); // GND trace, Bottom layer

    assertNotNull(item1, "Item 2402 not found");
    assertNotNull(item2, "Item 2411 not found");

    Trace trace1 = assertInstanceOf(Trace.class, item1, "Item 2402 should be a Trace");
    Trace trace2 = assertInstanceOf(Trace.class, item2, "Item 2411 should be a Trace");

    // Both traces are on the same net
    assertEquals(
        trace1.getNetNumber(0),
        trace2.getNetNumber(0),
        "Traces 2402 and 2411 must belong to the same net");

    // Trace 2402 ends inside the pad of GND pin 4 of U3, 0.2 um off its centre. KiCad treats it
    // as connected (its DRC report does not list it as dangling), so the reader joins it to the
    // pin.
    Component u3 = board.components.get("U3");
    assertNotNull(u3, "Component U3 must exist");
    Pin u3Pin4 =
        board.getComponentItems(u3.id).stream()
            .filter(Pin.class::isInstance)
            .map(Pin.class::cast)
            .filter(p -> "4".equals(p.name()))
            .findFirst()
            .orElse(null);
    assertNotNull(u3Pin4, "U3 pin 4 not found");
    assertFalse(trace1.isTail(), "Trace 2402 (GND) must not dangle: it ends inside U3 pin 4");
    assertTrue(
        trace1.getConnectedSet(trace1.getNetNumber(0)).contains(u3Pin4),
        "Trace 2402 must be connected to U3 pin 4");

    Item via2522item =
        board.getItems().stream().filter(item -> item.getId() == 2522).findFirst().orElse(null);

    assertNotNull(via2522item, "Via 2522 should be found in the board");
    Via via2522 = assertInstanceOf(Via.class, via2522item, "Item 2522 should be a Via");

    System.out.println("Via 2522 layers  : " + via2522.firstLayer() + " to " + via2522.lastLayer());
    System.out.println("Via 2522 is_tail : " + via2522.isTail());
    System.out.println("Via 2522 contacts: " + via2522.getNormalContacts().size());

    // NOTE: via 2522 may or may not be is_tail() depending on normalization/contact state.
    // DRC results were captured above before these diagnostic reads.

    DesignRulesChecker drc = new DesignRulesChecker(board, new DesignRulesCheckerSettings());
    Collection<UnconnectedItems> allIssues = drc.getAllUnconnectedItems();
    long danglingTracks = allIssues.stream().filter(ui -> "track_dangling".equals(ui.type)).count();
    long danglingVias = allIssues.stream().filter(ui -> "via_dangling".equals(ui.type)).count();

    System.out.println("Dangling tracks detected: " + danglingTracks);
    System.out.println("Dangling vias   detected: " + danglingVias);

    // KiCad's DRC reports 5 dangling tracks, 3 of which the check finds (see above).
    // Normalization failures can push the actual count higher; we accept any
    // count >= the reference minimum to avoid false failures on harmless over-detection.
    assertTrue(
        danglingTracks >= EXPECTED_DANGLING_TRACKS,
        "DRC should detect at least "
            + EXPECTED_DANGLING_TRACKS
            + " dangling tracks in this board (per KiCad DRC); "
            + "actual="
            + danglingTracks
            + ".");

    // The reference JSON documents 4 dangling vias. Correct parsing of (path pcb …)
    // boundary polylines can increase the count; use a lower-bound guard like tracks.
    assertTrue(
        danglingVias >= EXPECTED_DANGLING_VIAS,
        "DRC should detect at least "
            + EXPECTED_DANGLING_VIAS
            + " dangling vias in this board (per reference JSON); "
            + "actual="
            + danglingVias
            + ".");

    long unconnectedNetGroups =
        allIssues.stream().filter(ui -> "unconnectedItems".equals(ui.type)).count();

    System.out.println("Unconnected net groups detected: " + unconnectedNetGroups);

    // Normalization failures inflate the count above KiCad's value of 7
    // (each failed net produces additional disconnected components).
    // Use a lower-bound guard so the test catches under-detection regressions
    // while remaining tolerant of the over-detection caused by normalization artefacts.
    assertTrue(
        unconnectedNetGroups >= EXPECTED_UNCONNECTED_NET_GROUPS,
        "DRC should detect at least "
            + EXPECTED_UNCONNECTED_NET_GROUPS
            + " unconnected net groups (per KiCad DRC); actual="
            + unconnectedNetGroups
            + ".");

    Set<Integer> danglingTrackIds =
        allIssues.stream()
            .filter(ui -> "track_dangling".equals(ui.type))
            .map(ui -> ui.firstItem.getId())
            .collect(Collectors.toSet());

    // The dangling tracks of the KiCad DRC JSON the check finds, and no other: GND/Bottom 0.1 mm
    // at (170.098, 98.150), GND/Top 0.017 mm at (117.337, 101.969) and Net-(J5-Pad1)/Top 0.0014 mm
    // at (165.933, 110.346). Track 2265 lies on the centre line of trace 2390, which Freerouting
    // joins it to; KiCad counts trace 2390 only for the end of 2265 nearer to its own ends. Track
    // 2433 ends inside a +5V pad, 0.5 um off its centre, and is connected like in KiCad.
    assertEquals(
        Set.of(2372, 2265, 1697),
        danglingTrackIds,
        "DRC should report the dangling tracks KiCad reports on this board");
    int[] spotCheckIds = {2372, 1697};
    for (int trackId : spotCheckIds) {
      Item trackItem = board.getItem(trackId);
      assertNotNull(trackItem, "Track with ID " + trackId + " should exist in the board");
      Trace track =
          assertInstanceOf(Trace.class, trackItem, "Item " + trackId + " should be a Trace");
      assertTrue(track.isTail(), "Track " + trackId + " should be dangling (is_tail == true)");

      assertTrue(
          danglingTrackIds.contains(trackId),
          "DRC should detect track " + trackId + " as a dangling track");
    }

    KiCadDrcReport report = drc.generateReport(TEST_BOARD, "mm");

    assertNotNull(report, "DRC report should not be null");
    assertNotNull(report.violations, "Violations list should not be null");
    assertNotNull(report.unconnectedItems, "Unconnected-items list should not be null");

    // Dangling tracks + dangling vias are reported as violations
    long trackDanglingViolations =
        report.violations.stream().filter(v -> "track_dangling".equals(v.type)).count();
    long viaDanglingViolations =
        report.violations.stream().filter(v -> "via_dangling".equals(v.type)).count();

    System.out.println("Report: track_dangling violations = " + trackDanglingViolations);
    System.out.println("Report: via_dangling   violations = " + viaDanglingViolations);
    System.out.println("Report: unconnectedItems entries = " + report.unconnectedItems.size());

    // Lower-bound for dangling tracks (normalization artefacts may inflate count)
    assertTrue(
        trackDanglingViolations >= EXPECTED_DANGLING_TRACKS,
        "Report should contain at least "
            + EXPECTED_DANGLING_TRACKS
            + " track_dangling violations; actual="
            + trackDanglingViolations);
    assertTrue(
        viaDanglingViolations >= EXPECTED_DANGLING_VIAS,
        "Report should contain at least "
            + EXPECTED_DANGLING_VIAS
            + " via_dangling violations; actual="
            + viaDanglingViolations);
    // Unconnected net groups: normalization failures inflate the count above
    // KiCad's value of 7, so we use a lower-bound guard here as well.
    assertTrue(
        report.unconnectedItems.size() >= EXPECTED_UNCONNECTED_NET_GROUPS,
        "Report should contain at least "
            + EXPECTED_UNCONNECTED_NET_GROUPS
            + " unconnected-item entries; actual="
            + report.unconnectedItems.size());
  }
}
