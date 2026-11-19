package app.freerouting.autoroute.global;

import app.freerouting.autoroute.global.GlobalDemand.Connection;
import app.freerouting.autoroute.maze.AutorouteControl;
import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.structure.Unit;
import app.freerouting.settings.RouterSettings;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * The global routing of a board: the capacity grid, the connections still to route and their routes
 * on the grid, from {@link GlobalRouter}.
 */
public final class GlobalPlan {

  /** Default cell size, in routing pitches. */
  public static final int TRACKS_PER_CELL = 8;

  /** Raster cells per G-cell side when counting capacities. */
  public static final int RASTER_PER_CELL = 32;

  /** Rip-up and reroute iterations after the first routing. */
  public static final int MAX_ITERATIONS = 30;

  /** The grid. */
  public final GlobalGrid grid;

  private final GlobalRouter.Result result;
  private final int[] useEast;
  private final int[] useNorth;
  private final double cellMm;
  private final double capacitySeconds;
  private final double routingSeconds;

  private GlobalPlan(
      GlobalGrid grid,
      GlobalRouter router,
      GlobalRouter.Result result,
      double cellMm,
      double capacitySeconds,
      double routingSeconds) {
    this.grid = grid;
    this.result = result;
    this.useEast = router.useEast;
    this.useNorth = router.useNorth;
    this.cellMm = cellMm;
    this.capacitySeconds = capacitySeconds;
    this.routingSeconds = routingSeconds;
  }

  /** Builds the grid of the board and routes its open connections on it. */
  public static GlobalPlan build(
      RoutingBoard board, RouterSettings settings, int tracksPerCell, int maxIterations) {
    long t0 = System.nanoTime();
    GlobalGrid grid = GlobalGrid.build(board, settings, tracksPerCell, RASTER_PER_CELL);
    long t1 = System.nanoTime();
    List<Connection> connections = GlobalDemand.build(board, grid);
    int[] costEast = new int[grid.layers];
    int[] costNorth = new int[grid.layers];
    AutorouteControl.ExpansionCostFactor[] traceCosts = settings.getTraceCosts();
    for (int layer = 0; layer < grid.layers; layer++) {
      double horizontal = layer < traceCosts.length ? traceCosts[layer].horizontal() : 1.0;
      double vertical = layer < traceCosts.length ? traceCosts[layer].vertical() : 1.0;
      costEast[layer] = (int) Math.round(GlobalRouter.STEP * horizontal);
      costNorth[layer] = (int) Math.round(GlobalRouter.STEP * vertical);
    }
    int viaCost = GlobalRouter.STEP;
    if (!connections.isEmpty()) {
      AutorouteControl control =
          new AutorouteControl(board, connections.getFirst().net(), settings);
      viaCost = (int) Math.round(GlobalRouter.STEP * control.minNormalViaCost / grid.size);
    }
    GlobalRouter router = new GlobalRouter(grid, costEast, costNorth, Math.max(1, viaCost));
    GlobalRouter.Result result = router.route(connections, maxIterations);
    long t2 = System.nanoTime();
    double cellMm = grid.size / (board.communication.getResolution(Unit.UM) * 1000.0);
    return new GlobalPlan(grid, router, result, cellMm, (t1 - t0) / 1e9, (t2 - t1) / 1e9);
  }

  /** The total use beyond capacity after the first routing. */
  public int initialOverflow() {
    return result.initialOverflow();
  }

  /** The total use beyond capacity at the end. */
  public int overflow() {
    return result.overflow();
  }

  /** The number of connections routed on the grid. */
  public int connectionCount() {
    return result.connections().size();
  }

  /** One line for the log. */
  public String summary() {
    int active = 0;
    for (int layer = 0; layer < grid.layers; layer++) {
      if (grid.active[layer]) {
        active++;
      }
    }
    return String.format(
        Locale.ROOT,
        "Global routing: %d connections on %d x %d cells of %.2f mm on %d layers, overflow %d"
            + " after the first routing, %d on %d edges after %d iterations; capacity %.2f s,"
            + " routing %.2f s.",
        result.connections().size(),
        grid.cols,
        grid.rows,
        cellMm,
        active,
        result.initialOverflow(),
        result.overflow(),
        result.overflowEdges(),
        result.iterations(),
        capacitySeconds,
        routingSeconds);
  }

  /** Writes the grid, capacities, use and routes as JSON (diagnostics). */
  public void writeJson(Path file) throws IOException {
    try (Writer out = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
      out.write(
          String.format(
              Locale.ROOT,
              "{\"layers\":%d,\"cols\":%d,\"rows\":%d,\"originX\":%.1f,\"originY\":%.1f,"
                  + "\"size\":%.1f,\"cellMm\":%.4f,",
              grid.layers,
              grid.cols,
              grid.rows,
              grid.originX,
              grid.originY,
              grid.size,
              cellMm));
      out.write("\"active\":[");
      for (int layer = 0; layer < grid.layers; layer++) {
        out.write((layer > 0 ? "," : "") + grid.active[layer]);
      }
      out.write("],");
      writeArray(out, "capEast", grid.capEast);
      writeArray(out, "capNorth", grid.capNorth);
      writeArray(out, "useEast", useEast);
      writeArray(out, "useNorth", useNorth);
      out.write("\"routes\":[");
      for (int i = 0; i < result.paths().length; i++) {
        Connection c = result.connections().get(i);
        out.write(i > 0 ? "," : "");
        out.write("{\"net\":" + c.net() + ",\"nodes\":[");
        int[] path = result.paths()[i];
        for (int k = 0; path != null && k < path.length; k++) {
          out.write((k > 0 ? "," : "") + path[k]);
        }
        out.write("]}");
      }
      out.write("]}");
    }
  }

  private static void writeArray(Writer out, String name, int[] values) throws IOException {
    out.write("\"" + name + "\":[");
    for (int i = 0; i < values.length; i++) {
      out.write((i > 0 ? "," : "") + values[i]);
    }
    out.write("],");
  }
}
