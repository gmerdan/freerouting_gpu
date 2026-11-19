package app.freerouting.io.specctra;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.items.ConductionArea;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.ObstacleArea;
import app.freerouting.io.BoardReadResult;
import app.freerouting.rules.NetClass;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Layers named like the reserved layer names {@code signal} and {@code pcb} in another case: KiCad
 * keeps the names designers give their layers, such as an inner layer "Signal". The scanner ignores
 * case, and used to read such a layer as the pseudo layer of all signal layers: the plane on it
 * failed the whole board, and a keepout on it lay on every signal layer.
 */
class LayerNameCaseTest {

  private static final String DSN =
      """
      (pcb layer_case_test (resolution um 10)
        (structure
          (layer top (type signal))
          (layer Signal (type signal))
          (layer PCB (type signal))
          (layer bottom (type signal))
          (boundary (rect pcb 0 0 50000 50000))
          (plane GND (polygon Signal 0 5000 5000 45000 5000 45000 45000 5000 45000))
          (plane VCC (polygon PCB 0 5000 5000 45000 5000 45000 45000 5000 45000))
          (keepout named_layer (polygon Signal 0 20000 20000 30000 20000 30000 30000 20000 30000))
          (keepout every_layer (polygon signal 0 20000 20000 30000 20000 30000 30000 20000 30000))
          (via V)
          (rule (width 200) (clearance 200))
        )
        (placement
          (component "CONN_1PIN"
            (place J1 10000 10000 front 0)
            (place J2 40000 10000 front 0)
          )
        )
        (library
          (image "CONN_1PIN"
            (pin p 1 0 0)
          )
          (padstack p
            (shape (circle top 500))
            (shape (circle bottom 500))
          )
          (padstack V
            (shape (circle top 600))
            (shape (circle Signal 600))
            (shape (circle PCB 600))
            (shape (circle bottom 600))
          )
        )
        (network
          (net GND
            (pins J1-1)
          )
          (net VCC
            (pins J2-1)
          )
          (class wide GND
            (rule (width 200))
            (layer_rule Signal (rule (width 400)))
          )
        )
      )
      """;

  private static RoutingBoard load() {
    BoardReadResult result =
        DsnReader.readBoard(
            new ByteArrayInputStream(DSN.getBytes(StandardCharsets.UTF_8)), null, null, "test");
    assertInstanceOf(BoardReadResult.Success.class, result, "the board loads");
    return (RoutingBoard) ((BoardReadResult.Success) result).board();
  }

  private static List<Integer> layersOf(RoutingBoard board, String areaName) {
    return board.getItems().stream()
        .filter(item -> item instanceof ObstacleArea area && areaName.equals(area.name))
        .map(Item::firstLayer)
        .sorted()
        .toList();
  }

  @Test
  void planeOnLayerNamedLikeReservedNameLiesOnThatLayer() {
    RoutingBoard board = load();

    for (String[] plane : new String[][] {{"GND", "1"}, {"VCC", "2"}}) {
      int net = board.rules.nets.get(plane[0], 1).netNumber;
      List<Integer> layers =
          board.getItems().stream()
              .filter(item -> item instanceof ConductionArea pour && pour.getNetNumber(0) == net)
              .map(Item::firstLayer)
              .toList();
      assertEquals(List.of(Integer.parseInt(plane[1])), layers, "the plane of " + plane[0]);
    }
  }

  @Test
  void keepoutOnLayerNamedSignalLiesOnThatLayerOnly() {
    RoutingBoard board = load();

    assertEquals(List.of(1), layersOf(board, "named_layer"));
    assertEquals(
        List.of(0, 1, 2, 3), layersOf(board, "every_layer"), "lower case signal: every layer");
  }

  @Test
  void layerRuleOnLayerNamedSignalApplies() {
    RoutingBoard board = load();

    NetClass wide = board.rules.nets.get("GND", 1).getNetClass();
    assertEquals(2 * wide.getTraceHalfWidth(0), wide.getTraceHalfWidth(1));
  }
}
