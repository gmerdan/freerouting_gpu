package app.freerouting.autoroute.raster;

import app.freerouting.autoroute.maze.AutorouteControl;
import app.freerouting.autoroute.plane.FreeSpaceRaster;
import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.items.ConductionArea;
import app.freerouting.board.model.items.DrillItem;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.Trace;
import app.freerouting.board.model.items.Via;
import app.freerouting.board.model.structure.FixedState;
import app.freerouting.board.model.structure.Unit;
import app.freerouting.core.library.Padstack;
import app.freerouting.drc.ClearanceViolation;
import app.freerouting.geometry.planar.FloatPoint;
import app.freerouting.geometry.planar.IntBox;
import app.freerouting.geometry.planar.IntPoint;
import app.freerouting.geometry.planar.Point;
import app.freerouting.geometry.planar.Polyline;
import app.freerouting.geometry.planar.Shape;
import app.freerouting.logger.FRLogger;
import app.freerouting.rules.ViaInfo;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Routes one connection on a raster of the real clearances, for the connections the shape-based
 * router fails. A cell is free for the net's trace when its centre is farther than the clearance
 * plus half the trace width, plus one cell, from all copper of other nets; a via cell is free for
 * the via pad on every layer the via spans. A shortest path from the cells of the item's connected
 * copper to those of the rest of the net (pour islands it does not reach included) becomes traces
 * and vias, inserted as they are. The new copper is checked for clearance violations and removed
 * again if it has any, or if it does not connect.
 *
 * <p>The result is the same in every run: integer costs, and ties broken by cell number.
 */
public final class RasterRescueRouter {

  /** The outcome of an attempt. */
  public enum Outcome {
    ROUTED,
    NO_START,
    NO_TARGET,
    NO_PATH,
    REJECTED
  }

  /** The outcome and, for a rejected path, why. */
  public record Result(Outcome outcome, String detail) {

    Result(Outcome outcome) {
      this(outcome, "");
    }
  }

  /** Time the attempts that share this object spent in each phase (for the log only). */
  public static final class Timing {
    private long raster;
    private long marks;
    private long search;
    private long insert;
    private long cells;
    private long explored;
    private int onGpu;

    @Override
    public String toString() {
      return String.format(
          Locale.ROOT,
          "rasters %.1f s, start and target cells %.1f s, search %.1f s over %.0f M cells"
              + " (%d searches on the GPU, %.0f M cells explored on the CPU), insertion %.1f s",
          raster / 1e9,
          marks / 1e9,
          search / 1e9,
          cells / 1e6,
          onGpu,
          explored / 1e6,
          insert / 1e9);
    }
  }

  private static final int ORTHOGONAL = 10;
  private static final int DIAGONAL = 14;
  private static final int NODE_BITS = 28;
  private static final long NODE_MASK = (1L << NODE_BITS) - 1;

  /** The most cells per layer; a larger window gets coarser cells. */
  private static final double MAX_LAYER_CELLS = 4.0e6;

  /** With FRGPU_VERIFY=1 every GPU search is repeated on the CPU and must give the same path. */
  private static final boolean VERIFY_GPU = "1".equals(System.getenv("FRGPU_VERIFY"));

  /** The GPU search in use, or null for the CPU (see {@link #useGpu}). */
  private static volatile GpuRescueSearch gpuSearch;

  /**
   * Searches on the GPU when {@code gpu} is true and the loaded GPU library has the search,
   * otherwise on the CPU. Both give the same path.
   *
   * @return whether the GPU search is in use
   */
  public static boolean useGpu(boolean gpu) {
    gpuSearch = gpu ? GpuRescueSearch.create() : null;
    return gpuSearch != null;
  }

  private static final int[] DX = {1, -1, 0, 0, 1, 1, -1, -1};
  private static final int[] DY = {0, 0, 1, -1, 1, -1, 1, -1};

  private final RoutingBoard board;
  private final AutorouteControl ctrl;
  private final int netNo;
  private final Item item;
  private final Set<Item> start;
  private final Set<Item> destination;
  private Timing timing = new Timing();

  private IntBox box;
  private double cell;
  private int cols;
  private int rows;
  private int layers;
  private FreeSpaceRaster[] free;
  private boolean[] viaFree;
  private ViaInfo via;
  private int viaFirst;
  private int viaLast;
  private boolean[] seed;
  private boolean[] target;

  private RasterRescueRouter(RoutingBoard board, Item item, int netNo, AutorouteControl ctrl) {
    this.board = board;
    this.ctrl = ctrl;
    this.netNo = netNo;
    this.item = item;
    this.start = item.getConnectedSet(netNo);
    this.destination = item.getUnconnectedSet(netNo);
  }

  /**
   * Routes a connection from the connected set of {@code item} to the rest of its net, searching
   * the bounding box of the connected set grown by {@code windowMm} on each side.
   */
  public static Result route(
      RoutingBoard board, Item item, int netNo, AutorouteControl ctrl, double windowMm) {
    return route(board, item, netNo, ctrl, windowMm, new Timing());
  }

  /** As {@link #route(RoutingBoard, Item, int, AutorouteControl, double)}, adding to timing. */
  public static Result route(
      RoutingBoard board,
      Item item,
      int netNo,
      AutorouteControl ctrl,
      double windowMm,
      Timing timing) {
    RasterRescueRouter router = new RasterRescueRouter(board, item, netNo, ctrl);
    if (router.destination.isEmpty()) {
      return new Result(Outcome.NO_TARGET);
    }
    router.timing = timing;
    return router.run(windowMm);
  }

  private Result run(double windowMm) {
    long started = System.nanoTime();
    Result failed = buildRasters(windowMm);
    long rastered = System.nanoTime();
    timing.raster += rastered - started;
    if (failed != null) {
      return failed;
    }
    seed = mark(start, false);
    target = seed == null ? null : mark(destination, true);
    long marked = System.nanoTime();
    timing.marks += marked - rastered;
    if (seed == null) {
      return new Result(Outcome.NO_START);
    }
    if (target == null) {
      return new Result(Outcome.NO_TARGET);
    }
    int[] path = search();
    long searched = System.nanoTime();
    timing.search += searched - marked;
    if (path == null) {
      return new Result(Outcome.NO_PATH);
    }
    try {
      return insert(path);
    } finally {
      timing.insert += System.nanoTime() - searched;
    }
  }

  /** The free-space and via rasters of the window; null when they are built. */
  private Result buildRasters(double windowMm) {
    layers = board.getLayerCount();
    double umToBoard = board.communication.getResolution(Unit.UM);
    double feature = Double.MAX_VALUE;
    for (int layer = 0; layer < layers; layer++) {
      if (ctrl.layerActive[layer]) {
        int clearance =
            board.clearanceValue(
                ctrl.traceClearanceClassIndex, ctrl.traceClearanceClassIndex, layer);
        feature = Math.min(feature, Math.min(2.0 * ctrl.traceHalfWidth[layer], clearance));
      }
    }
    if (feature == Double.MAX_VALUE) {
      return new Result(Outcome.NO_PATH);
    }
    IntBox startBox = board.getBoundingBox(start).offset(windowMm * 1000 * umToBoard);
    box = startBox.intersection(board.getBoundingBox());
    if (box.isEmpty()) {
      return new Result(Outcome.NO_START);
    }
    cell = Math.max(10 * umToBoard, Math.max(1.0, feature) / 4);
    double layerCells = (box.width() / cell) * (box.height() / cell);
    if (layerCells > MAX_LAYER_CELLS) {
      cell *= Math.sqrt(layerCells / MAX_LAYER_CELLS);
    }
    cell = Math.max(1.0, Math.floor(cell));
    free = new FreeSpaceRaster[layers];
    for (int layer = 0; layer < layers; layer++) {
      if (ctrl.layerActive[layer]) {
        free[layer] =
            FreeSpaceRaster.build(
                board,
                layer,
                box,
                cell,
                ctrl.traceHalfWidth[layer] + cell,
                ctrl.traceClearanceClassIndex,
                netNo);
        cols = free[layer].cols;
        rows = free[layer].rows;
      }
    }
    if ((long) layers * rows * cols > NODE_MASK) {
      return new Result(Outcome.NO_PATH);
    }
    buildViaCells();
    return null;
  }

  /** The cells where a via of the net may be placed: free for its pad on all its layers. */
  private void buildViaCells() {
    via = null;
    if (ctrl.viaRule == null) {
      return;
    }
    for (int i = 0; i < ctrl.viaRule.viaCount(); i++) {
      ViaInfo candidate = ctrl.viaRule.getVia(i);
      Padstack padstack = candidate.getPadstack();
      int routable = 0;
      for (int layer = padstack.fromLayer(); layer <= padstack.toLayer(); layer++) {
        if (ctrl.layerActive[layer]) {
          routable++;
        }
      }
      if (routable >= 2) {
        via = candidate;
        break;
      }
    }
    if (via == null) {
      return;
    }
    Padstack padstack = via.getPadstack();
    viaFirst = padstack.fromLayer();
    viaLast = padstack.toLayer();
    viaFree = new boolean[rows * cols];
    Arrays.fill(viaFree, true);
    for (int layer = viaFirst; layer <= viaLast; layer++) {
      double radius = Math.max(ctrl.viaRadii[layer], 1) + cell;
      // FreeSpaceRaster grows the radius by the octagon factor of a trace end, which also covers
      // the octagon of a round via pad.
      // All existing copper, the net's own included, keeps a new via away: no via lands in a
      // pad or on a trace.
      FreeSpaceRaster raster =
          FreeSpaceRaster.build(board, layer, box, cell, radius, via.getClearanceClassIndex(), -1);
      for (int row = 0; row < rows; row++) {
        for (int col = 0; col < cols; col++) {
          if (!raster.isFree(col, row)) {
            viaFree[row * cols + col] = false;
          }
        }
      }
    }
  }

  /**
   * The free cells covered by the copper of the items, per layer; for targets also the kept copper
   * of pour islands that hold no start item. Null if there is none.
   */
  private boolean[] mark(Set<Item> items, boolean targets) {
    boolean[] result = new boolean[layers * rows * cols];
    boolean any = false;
    Map<ConductionArea, Map<Integer, Boolean>> islandOk = new HashMap<>();
    // A start of pours only (a pour nothing of its net touches) starts from their kept copper.
    boolean barePours = !targets && items.stream().allMatch(ConductionArea.class::isInstance);
    for (Item current : items) {
      if (current instanceof ConductionArea area) {
        any |= markPour(area, result, islandOk, targets, barePours);
        continue;
      }
      if (current instanceof DrillItem drill) {
        // A trace touches a pad where its end lies in the pad's real shape (not in the octagon of
        // its tile shape): a cell counts when it lies a cell deep inside, and the path can be
        // extended from it to the pad's centre over free cells (see insert).
        FloatPoint centre = drill.getCenter().toFloat();
        for (int layer = drill.firstLayer(); layer <= drill.lastLayer(); layer++) {
          Shape shape = layer < layers && free[layer] != null ? drill.getShapeOnLayer(layer) : null;
          if (shape != null) {
            final int onLayer = layer;
            any |=
                markShape(
                    layer,
                    shape.boundingBox(),
                    p -> deepInside(shape, p) && segmentFree(onLayer, p, centre),
                    result);
          }
        }
      } else if (current instanceof Trace trace) {
        // A trace joins another at an end corner: the cells next to its ends count, and the path
        // is extended to the corner itself (see insert).
        int layer = trace.getLayer();
        if (layer < layers && free[layer] != null) {
          for (Point corner : new Point[] {trace.firstCorner(), trace.lastCorner()}) {
            FloatPoint end = corner.toFloat();
            IntBox near =
                new IntBox(
                    (int) Math.floor(end.x - cell), (int) Math.floor(end.y - cell),
                    (int) Math.ceil(end.x + cell), (int) Math.ceil(end.y + cell));
            any |=
                markShape(
                    layer,
                    near,
                    p -> p.distance(end) <= cell && segmentFree(layer, p, end),
                    result);
          }
        }
      }
    }
    return any ? result : null;
  }

  /**
   * Marks the pour's cells: as a target the kept copper of the islands that hold no start item; as
   * a start the kept copper of the islands that hold start items only, or the outline of a pour
   * nothing of its net touches. On a layer the net routes no traces on (a power layer, no raster)
   * the cells are those where a via fits: a start leaves the layer through a via, and a via lands
   * on a target there.
   */
  private boolean markPour(
      ConductionArea area,
      boolean[] result,
      Map<ConductionArea, Map<Integer, Boolean>> cache,
      boolean targets,
      boolean bare) {
    int layer = area.getLayer();
    if (layer < 0 || layer >= layers) {
      return false;
    }
    if (!targets && bare) {
      // With the KiCad pour model a pour that nothing of its net touches keeps no copper (its
      // islands connect nothing), so the path starts anywhere in its outline, on cells where the
      // via's pad (or the trace's end) lies wholly in it. Insertion keeps the path only if the
      // pour then connects to the rest of the net.
      if (!splits(area)) {
        return false;
      }
      double reach = via != null ? ctrl.viaRadii[layer] : ctrl.traceHalfWidth[layer];
      Inside inOutline =
          p ->
              area.getArea().contains(p)
                  && area.getArea().contains(new FloatPoint(p.x + reach, p.y))
                  && area.getArea().contains(new FloatPoint(p.x - reach, p.y))
                  && area.getArea().contains(new FloatPoint(p.x, p.y + reach))
                  && area.getArea().contains(new FloatPoint(p.x, p.y - reach));
      return markCells(layer, area.getArea().boundingBox(), inOutline, result);
    }
    if (area.walksByIsland()) {
      Map<Integer, Boolean> islands = cache.computeIfAbsent(area, a -> new HashMap<>());
      return markCells(
          layer,
          area.getArea().boundingBox(),
          p -> {
            int island = area.islandAt(p);
            if (island < 0) {
              return false;
            }
            return islands.computeIfAbsent(
                island,
                k -> {
                  List<Item> held = area.islandItems(k);
                  return targets
                      ? !held.isEmpty() && held.stream().noneMatch(start::contains)
                      : !held.isEmpty() && held.stream().allMatch(start::contains);
                });
          },
          result);
    }
    if (!targets || area.isFractured() || free[layer] == null || !splits(area)) {
      return false;
    }
    return markShape(layer, area.getArea().boundingBox(), area.getArea()::contains, result);
  }

  /**
   * Whether the pour's outline splits into convex pieces, which its point tests need. One that does
   * not (it crosses itself) has no copper in the board's model either: no search tree shapes and no
   * fill (see {@code ShapeSearchTree.calculateTreeShapes}), so the path can neither start nor end
   * on it.
   */
  private static boolean splits(ConductionArea area) {
    return area.getArea().splitToConvex() != null;
  }

  /** Marks cells in the shape: free cells of a layer with a raster, via cells of one without. */
  private boolean markCells(int layer, IntBox shapeBox, Inside inside, boolean[] result) {
    return free[layer] != null
        ? markShape(layer, shapeBox, inside, result)
        : markViaCells(layer, shapeBox, inside, result);
  }

  private interface Inside {
    boolean test(FloatPoint point);
  }

  /** Whether the point and the points a cell away in the four directions lie in the shape. */
  private boolean deepInside(Shape shape, FloatPoint p) {
    return shape.contains(p)
        && shape.contains(new FloatPoint(p.x + cell, p.y))
        && shape.contains(new FloatPoint(p.x - cell, p.y))
        && shape.contains(new FloatPoint(p.x, p.y + cell))
        && shape.contains(new FloatPoint(p.x, p.y - cell));
  }

  private boolean markShape(int layer, IntBox shapeBox, Inside inside, boolean[] result) {
    int col0 = Math.max(0, (int) Math.floor((shapeBox.ll.x - box.ll.x) / cell));
    int col1 = Math.min(cols - 1, (int) Math.ceil((shapeBox.ur.x - box.ll.x) / cell));
    int row0 = Math.max(0, (int) Math.floor((shapeBox.ll.y - box.ll.y) / cell));
    int row1 = Math.min(rows - 1, (int) Math.ceil((shapeBox.ur.y - box.ll.y) / cell));
    boolean any = false;
    for (int row = row0; row <= row1; row++) {
      for (int col = col0; col <= col1; col++) {
        if (free[layer].isFree(col, row) && inside.test(center(col, row))) {
          result[(layer * rows + row) * cols + col] = true;
          any = true;
        }
      }
    }
    return any;
  }

  /** Marks the via cells of a layer without a raster, inside the shape. */
  private boolean markViaCells(int layer, IntBox shapeBox, Inside inside, boolean[] result) {
    if (via == null || layer < viaFirst || layer > viaLast) {
      return false;
    }
    int col0 = Math.max(0, (int) Math.floor((shapeBox.ll.x - box.ll.x) / cell));
    int col1 = Math.min(cols - 1, (int) Math.ceil((shapeBox.ur.x - box.ll.x) / cell));
    int row0 = Math.max(0, (int) Math.floor((shapeBox.ll.y - box.ll.y) / cell));
    int row1 = Math.min(rows - 1, (int) Math.ceil((shapeBox.ur.y - box.ll.y) / cell));
    boolean any = false;
    for (int row = row0; row <= row1; row++) {
      for (int col = col0; col <= col1; col++) {
        if (viaFree[row * cols + col] && inside.test(center(col, row))) {
          result[(layer * rows + row) * cols + col] = true;
          any = true;
        }
      }
    }
    return any;
  }

  private FloatPoint center(int col, int row) {
    return new FloatPoint(box.ll.x + (col + 0.5) * cell, box.ll.y + (row + 0.5) * cell);
  }

  /**
   * Whether every point of the segment lies in a free cell of the layer, sampled every half cell. A
   * path end is extended from its cell to the pad centre or trace corner it must end on; when a
   * keepout or foreign copper covers that point (as at a net tie), the extension would cross it.
   */
  private boolean segmentFree(int layer, FloatPoint from, FloatPoint to) {
    double length = from.distance(to);
    int steps = Math.max(1, (int) Math.ceil(2 * length / cell));
    for (int i = 0; i <= steps; i++) {
      double t = (double) i / steps;
      double x = from.x + (to.x - from.x) * t;
      double y = from.y + (to.y - from.y) * t;
      int col = (int) Math.floor((x - box.ll.x) / cell);
      int row = (int) Math.floor((y - box.ll.y) / cell);
      if (col < 0 || row < 0 || col >= cols || row >= rows || !free[layer].isFree(col, row)) {
        return false;
      }
    }
    return true;
  }

  /**
   * Dijkstra from all seed cells to the nearest target cell (the lowest numbered of the nearest),
   * and the path back to a seed (see {@link #backtrack}).
   */
  private int[] search() {
    int[] stepCost = new int[8 * layers];
    for (int layer = 0; layer < layers; layer++) {
      double horizontal = 1.0;
      double vertical = 1.0;
      if (ctrl.traceCosts != null && layer < ctrl.traceCosts.length) {
        horizontal = ctrl.traceCosts[layer].horizontal();
        vertical = ctrl.traceCosts[layer].vertical();
      }
      for (int d = 0; d < 8; d++) {
        double cost =
            DX[d] != 0 && DY[d] != 0
                ? DIAGONAL * (horizontal + vertical) / 2
                : ORTHOGONAL * (DX[d] != 0 ? horizontal : vertical);
        stepCost[8 * layer + d] = Math.max(1, (int) Math.round(cost));
      }
    }
    int viaCost = Math.max(1, (int) Math.round(ORTHOGONAL * ctrl.minNormalViaCost / cell));
    timing.cells += (long) layers * rows * cols;
    GpuRescueSearch gpu = gpuSearch;
    if (gpu != null) {
      int[] path = searchOnGpu(gpu, stepCost, viaCost);
      if (path != null) {
        timing.onGpu++;
        int[] result = path.length == 0 ? null : path;
        if (VERIFY_GPU) {
          int[] reference = searchOnCpu(stepCost, viaCost);
          if (!Arrays.equals(result, reference)) {
            FRLogger.warn(
                "GPU rescue search differs from the CPU reference ("
                    + (result == null ? "no path" : result.length + " nodes")
                    + " instead of "
                    + (reference == null ? "no path" : reference.length + " nodes")
                    + "); the CPU path is used.");
            return reference;
          }
        }
        return result;
      }
    }
    return searchOnCpu(stepCost, viaCost);
  }

  /** The search on the GPU; null if the GPU failed. */
  private int[] searchOnGpu(GpuRescueSearch gpu, int[] stepCost, int viaCost) {
    int words = (cols + 63) >>> 6;
    int layerWords = rows * words;
    long[] freeBits = new long[layers * layerWords];
    byte[] used = new byte[layers];
    for (int layer = 0; layer < layers; layer++) {
      if (free[layer] != null) {
        free[layer].copyBits(freeBits, layer * layerWords);
        used[layer] = 1;
      }
    }
    long[] viaBits = via == null ? null : bits(viaFree, 1, words);
    return gpu.search(
        layers,
        rows,
        cols,
        freeBits,
        used,
        viaBits,
        viaFirst,
        viaLast,
        stepCost,
        viaCost,
        bits(seed, layers, words),
        bits(target, layers, words));
  }

  /** The cells as rows of words, bit (col & 63) of word col / 64. */
  private long[] bits(boolean[] cells, int planes, int words) {
    long[] result = new long[planes * rows * words];
    for (int plane = 0; plane < planes; plane++) {
      for (int row = 0; row < rows; row++) {
        int from = (plane * rows + row) * cols;
        int to = (plane * rows + row) * words;
        for (int col = 0; col < cols; col++) {
          if (cells[from + col]) {
            result[to + (col >>> 6)] |= 1L << (col & 63);
          }
        }
      }
    }
    return result;
  }

  /** Dijkstra on the CPU: the reference the GPU search must match. */
  private int[] searchOnCpu(int[] stepCost, int viaCost) {
    int nodes = layers * rows * cols;
    int[] distance = new int[nodes];
    Arrays.fill(distance, Integer.MAX_VALUE);
    long explored = 0;
    LongHeap heap = new LongHeap();
    for (int node = 0; node < nodes; node++) {
      if (seed[node]) {
        distance[node] = 0;
        heap.push(node);
      }
    }
    int layerCells = rows * cols;
    while (!heap.isEmpty()) {
      long key = heap.pop();
      int node = (int) (key & NODE_MASK);
      int g = (int) (key >>> NODE_BITS);
      if (g != distance[node]) {
        continue;
      }
      explored++;
      if (target[node]) {
        timing.explored += explored;
        return backtrack(distance, node, stepCost, viaCost);
      }
      int layer = node / layerCells;
      int rest = node - layer * layerCells;
      int row = rest / cols;
      int col = rest - row * cols;
      // A layer without a raster (a start on a power layer) is left through a via only.
      for (int d = 0; d < 8 && free[layer] != null; d++) {
        int nc = col + DX[d];
        int nr = row + DY[d];
        if (nc < 0 || nr < 0 || nc >= cols || nr >= rows || !free[layer].isFree(nc, nr)) {
          continue;
        }
        relax(heap, distance, (layer * rows + nr) * cols + nc, g + stepCost[8 * layer + d]);
      }
      if (via != null && layer >= viaFirst && layer <= viaLast && viaFree[rest]) {
        for (int other = viaFirst; other <= viaLast; other++) {
          // On a layer without a raster (a power layer) a via lands only on a target.
          int landing = other * layerCells + rest;
          if (other != layer
              && (free[other] != null ? free[other].isFree(col, row) : target[landing])) {
            relax(heap, distance, landing, g + viaCost);
          }
        }
      }
    }
    timing.explored += explored;
    return null;
  }

  private static void relax(LongHeap heap, int[] distance, int node, int g) {
    if (g < distance[node]) {
      distance[node] = g;
      heap.push(((long) g << NODE_BITS) | node);
    }
  }

  /**
   * The path from a seed to the end, walked back from the end: each step goes to the lowest
   * numbered neighbour whose distance plus the cost of the step equals the distance of the node.
   * Every node closer than the end is final when the search stops there, so the path depends only
   * on the distances, not on the order the search took: a search that computes the same distances
   * another way (a GPU wavefront) finds the same path.
   */
  private int[] backtrack(int[] distance, int end, int[] stepCost, int viaCost) {
    int layerCells = rows * cols;
    List<Integer> reversed = new ArrayList<>();
    int node = end;
    reversed.add(node);
    while (distance[node] != 0) {
      int layer = node / layerCells;
      int rest = node - layer * layerCells;
      int row = rest / cols;
      int col = rest - row * cols;
      int best = -1;
      for (int d = 0; d < 8; d++) {
        int pc = col - DX[d];
        int pr = row - DY[d];
        if (pc < 0 || pr < 0 || pc >= cols || pr >= rows) {
          continue;
        }
        int from = (layer * rows + pr) * cols + pc;
        if (distance[from] != Integer.MAX_VALUE
            && distance[from] + stepCost[8 * layer + d] == distance[node]
            && (best < 0 || from < best)) {
          best = from;
        }
      }
      if (via != null && layer >= viaFirst && layer <= viaLast && viaFree[rest]) {
        for (int other = viaFirst; other <= viaLast; other++) {
          int from = other * layerCells + rest;
          if (other != layer
              && distance[from] != Integer.MAX_VALUE
              && distance[from] + viaCost == distance[node]
              && (best < 0 || from < best)) {
            best = from;
          }
        }
      }
      node = best;
      reversed.add(node);
    }
    int[] result = new int[reversed.size()];
    for (int i = 0; i < result.length; i++) {
      result[i] = reversed.get(result.length - 1 - i);
    }
    return result;
  }

  /** Inserts the path as traces and vias; keeps it only if it is clean and connects. */
  private Result insert(int[] path) {
    int layerCells = rows * cols;
    int[] nets = {netNo};
    board.generateSnapshot();
    int maxIdBefore = board.communication.idGenerator.maxGeneratedId();
    int runStart = 0;
    for (int i = 1; i <= path.length; i++) {
      boolean layerChange = i == path.length || path[i] / layerCells != path[i - 1] / layerCells;
      if (!layerChange) {
        continue;
      }
      int layer = path[runStart] / layerCells;
      Point[] corners = corners(path, runStart, i - 1, layerCells);
      if (runStart == 0) {
        corners = extend(connectionPoint(path[0], start), corners, true);
      }
      if (i == path.length) {
        corners = extend(connectionPoint(path[path.length - 1], destination), corners, false);
      }
      if (corners.length >= 2) {
        // Marked like a maze route, so the caller pulls the new trace tight in the changed area.
        for (Point corner : corners) {
          board.joinChangedArea(corner.toFloat(), layer);
        }
        board.insertTrace(
            new Polyline(corners),
            layer,
            ctrl.traceHalfWidth[layer],
            nets,
            ctrl.traceClearanceClassIndex,
            FixedState.UNFIXED);
      }
      if (i < path.length) {
        board.insertVia(
            via.getPadstack(),
            point(path[i - 1] % layerCells),
            nets,
            via.getClearanceClassIndex(),
            FixedState.UNFIXED,
            via.attachSmdAllowed());
      }
      runStart = i;
    }
    for (Item current : board.getConnectableItems(netNo)) {
      if (current.getId() > maxIdBefore && (current instanceof Trace || current instanceof Via)) {
        Collection<ClearanceViolation> violations = current.clearanceViolations();
        if (!violations.isEmpty()) {
          ClearanceViolation first = violations.iterator().next();
          String detail =
              String.format(
                  Locale.ROOT,
                  "%s and %s on layer %d: %.0f of %.0f",
                  first.firstItem,
                  first.secondItem,
                  first.layer,
                  first.actualClearance,
                  first.expectedClearance);
          board.undo(null);
          return new Result(Outcome.REJECTED, detail);
        }
      }
    }
    Set<Item> connected = item.getConnectedSet(netNo);
    if (destination.stream().noneMatch(connected::contains)) {
      StringBuilder added = new StringBuilder();
      for (Item current : board.getConnectableItems(netNo)) {
        if (current.getId() > maxIdBefore && current instanceof Trace trace) {
          added.append(
              String.format(
                  Locale.ROOT,
                  "[trace %s-%s on %d: %d/%d contacts] ",
                  trace.firstCorner(),
                  trace.lastCorner(),
                  trace.getLayer(),
                  trace.getStartContacts().size(),
                  trace.getEndContacts().size()));
        } else if (current.getId() > maxIdBefore && current instanceof Via v) {
          added.append("[via " + v.getCenter() + ": " + v.getNormalContacts().size() + "] ");
        }
      }
      board.undo(null);
      return new Result(
          Outcome.REJECTED,
          "the new copper does not reach the rest of the net " + describe(path) + " new: " + added);
    }
    board.popSnapshot();
    return new Result(Outcome.ROUTED);
  }

  /**
   * Where the path must end to connect at its end cell: a trace contacts a pad or via only at its
   * centre, and another trace only at its end corner. Null on a pour (any point inside connects).
   */
  private Point connectionPoint(int node, Set<Item> items) {
    int layerCells = rows * cols;
    int layer = node / layerCells;
    FloatPoint at = point(node % layerCells).toFloat();
    for (Item current : items) {
      if (current instanceof DrillItem drill
          && drill.firstLayer() <= layer
          && layer <= drill.lastLayer()) {
        Shape shape = drill.getShapeOnLayer(layer);
        if (shape != null
            && deepInside(shape, at)
            && segmentFree(layer, at, drill.getCenter().toFloat())) {
          return drill.getCenter();
        }
      }
    }
    for (Item current : items) {
      if (current instanceof Trace trace && trace.getLayer() == layer) {
        for (Point corner : new Point[] {trace.firstCorner(), trace.lastCorner()}) {
          if (corner.toFloat().distance(at) <= cell && segmentFree(layer, at, corner.toFloat())) {
            return corner;
          }
        }
      }
    }
    return null;
  }

  /** The ends of the path and the copper under its last cell (diagnostics). */
  private String describe(int[] path) {
    int layerCells = rows * cols;
    int first = path[0];
    int last = path[path.length - 1];
    IntPoint a = point(first % layerCells);
    IntPoint b = point(last % layerCells);
    StringBuilder under = new StringBuilder();
    for (Item current : destination) {
      for (int i = 0; i < current.tileShapeCount(); i++) {
        if (current.shapeLayer(i) == last / layerCells
            && current.getTileShape(i).contains(b.toFloat())) {
          under.append(current).append("; ");
          break;
        }
      }
      if (current instanceof ConductionArea area && area.getLayer() == last / layerCells) {
        under.append(current).append(" island ").append(area.islandAt(b.toFloat())).append("; ");
      }
    }
    return String.format(
        Locale.ROOT,
        "(from %s on layer %d to %s on layer %d, %d cells; under the end: %s)",
        a,
        first / layerCells,
        b,
        last / layerCells,
        path.length,
        under);
  }

  /** The corners with a trace's end corner added before the first or after the last. */
  private static Point[] extend(Point corner, Point[] corners, boolean atStart) {
    if (corner == null
        || corners.length == 0
        || corner.equals(corners[atStart ? 0 : corners.length - 1])) {
      return corners;
    }
    Point[] result = new Point[corners.length + 1];
    if (atStart) {
      result[0] = corner;
      System.arraycopy(corners, 0, result, 1, corners.length);
    } else {
      System.arraycopy(corners, 0, result, 0, corners.length);
      result[corners.length] = corner;
    }
    return result;
  }

  /** The corners of a run of cells on one layer: its ends and where the direction changes. */
  private Point[] corners(int[] path, int from, int to, int layerCells) {
    List<Point> result = new ArrayList<>();
    result.add(point(path[from] % layerCells));
    for (int i = from + 1; i < to; i++) {
      int a = path[i - 1] % layerCells;
      int b = path[i] % layerCells;
      int c = path[i + 1] % layerCells;
      if (b - a != c - b) {
        result.add(point(b));
      }
    }
    if (to > from) {
      result.add(point(path[to] % layerCells));
    }
    return result.toArray(new Point[0]);
  }

  private IntPoint point(int cellIndex) {
    int row = cellIndex / cols;
    int col = cellIndex - row * cols;
    return new IntPoint(
        (int) Math.round(box.ll.x + (col + 0.5) * cell),
        (int) Math.round(box.ll.y + (row + 0.5) * cell));
  }

  /** A binary min-heap of longs. */
  private static final class LongHeap {
    private long[] heap = new long[1024];
    private int size;

    boolean isEmpty() {
      return size == 0;
    }

    void push(long key) {
      if (size == heap.length) {
        heap = Arrays.copyOf(heap, size * 2);
      }
      int i = size++;
      while (i > 0) {
        int up = (i - 1) >>> 1;
        if (heap[up] <= key) {
          break;
        }
        heap[i] = heap[up];
        i = up;
      }
      heap[i] = key;
    }

    long pop() {
      long top = heap[0];
      long last = heap[--size];
      int i = 0;
      while (true) {
        int child = 2 * i + 1;
        if (child >= size) {
          break;
        }
        if (child + 1 < size && heap[child + 1] < heap[child]) {
          child++;
        }
        if (heap[child] >= last) {
          break;
        }
        heap[i] = heap[child];
        i = child;
      }
      if (size > 0) {
        heap[i] = last;
      }
      return top;
    }
  }
}
