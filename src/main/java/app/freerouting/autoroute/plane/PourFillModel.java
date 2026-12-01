package app.freerouting.autoroute.plane;

import app.freerouting.autoroute.plane.FastPlaneConnectivityGrid.PlaneFractureResult;
import app.freerouting.board.facade.BasicBoard;
import app.freerouting.board.model.items.ConductionArea;
import app.freerouting.board.model.items.DrillItem;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.ObstacleArea;
import app.freerouting.board.model.items.Pin;
import app.freerouting.board.model.items.Trace;
import app.freerouting.board.model.items.Via;
import app.freerouting.board.model.structure.BoardOutline;
import app.freerouting.board.model.structure.Component;
import app.freerouting.board.model.structure.Unit;
import app.freerouting.board.searchtree.SearchTreeObject;
import app.freerouting.board.trace.PolylineTrace;
import app.freerouting.geometry.planar.Area;
import app.freerouting.geometry.planar.Circle;
import app.freerouting.geometry.planar.FloatPoint;
import app.freerouting.geometry.planar.IntBox;
import app.freerouting.geometry.planar.Point;
import app.freerouting.geometry.planar.PolylineShape;
import app.freerouting.geometry.planar.Shape;
import app.freerouting.rules.PourRules;
import app.freerouting.rules.PourSettings;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;

/**
 * The connectivity of a copper pour as KiCad's zone filler makes it (router.plane_model=kicad).
 *
 * <p>KiCad fills a zone with its outline less the copper of other nets grown by the clearance,
 * clipped to the board, then removes copper narrower than the minimum width (it shrinks the fill by
 * half that width and grows it back). Pads of the zone's net connect solidly, through thermal
 * spokes, or not at all. This model rasterizes the same construction on a grid: a cell belongs to
 * the shrunk fill if its center keeps half the minimum width from the zone border and the clearance
 * plus half the minimum width from every obstacle. Two items are connected through the pour if they
 * reach the same component of that shrunk fill grown back, which is the case when a cell of the
 * component lies within half the minimum width of the item's copper (for a thermal pad, of the end
 * of one of its spokes).
 *
 * <p>This class gathers the geometry from the board into a {@link PourRasterJob}; an engine (the
 * CPU reference, or the GPU) executes it. All arithmetic is in double precision in a fixed order,
 * and components are named by their first cell in row order, so the result depends only on the
 * board.
 */
public final class PourFillModel {

  /** The finest cell the model uses, in micrometers. */
  static final double MIN_CELL_UM = 20.0;

  /**
   * How far, in cells, beyond a point KiCad hit-tests against the fill (the end of a spoke or of a
   * track) the model looks for fill: the cells are tested at their centers, and the cell holding
   * the point has its center within half a diagonal.
   */
  static final double SPOKE_END_CELLS = 0.75;

  /** The feature size assumed when a pour has neither minimum width nor clearance. */
  static final double DEFAULT_FEATURE_UM = 250.0;

  /** Cells per smallest feature (minimum width or clearance). */
  static final double CELLS_PER_FEATURE = 5.0;

  /** The largest grid the model rasterizes; a larger pour gets coarser cells. */
  static final long MAX_CELLS = 32L << 20;

  private static volatile PourRasterEngine engine = new JavaPourRasterEngineFactory();

  /**
   * Experiment, off by default: a thermal pad counts as connected only with KiCad's minimum number
   * of spokes ({@link #starved}). Measured on 20 PCBench Tier T boards with pours, it removed a
   * quarter of the starved thermals but left more connections open: a pad the router cannot give
   * its spokes keeps the board incomplete, which sends routing into its fallbacks and stops it
   * without its final cleanup. Not a user setting.
   */
  private static volatile boolean spokeMinimum =
      Boolean.getBoolean("freerouting.experiment.thermal_spoke_minimum");

  private final ConductionArea area;
  private final BasicBoard board;
  private final int layer;
  private final PourSettings settings;
  private final PourRules rules;
  private final double umToBoard;
  private final double erosion;
  private final double zoneClearance;
  private final double holeClearance;
  private final PourRasterJob job = new PourRasterJob();

  /** True while the obstacles being cut out are copper of another net (they also mark blocked). */
  private boolean markingForeign;

  /**
   * True for the fill before any routing: traces and vias are left out (see {@link
   * #evaluateWithoutRouting}).
   */
  private boolean withoutRouting;

  /**
   * The probe owners of each contact, in contact order: one per contact, except a thermal pad,
   * which has one per spoke so that its resolved spokes can be counted.
   */
  private final List<int[]> ownersOfContact = new ArrayList<>();

  /** Whether each contact is a pad that connects through thermal spokes. */
  private final List<Boolean> thermalContact = new ArrayList<>();

  /** The strip of each spoke probe, by owner, as {@link Copper#spokes} holds it. */
  private final Map<Integer, double[]> spokeStripOfOwner = new HashMap<>();

  private int nextOwner;

  // Diagnostics: a label for each cut, when explaining a cell.
  private List<String> capsuleLabels;
  private List<String> polygonLabels;
  private String stage = "";

  private PourFillModel(ConductionArea area, BasicBoard board) {
    this.area = area;
    this.board = board;
    this.layer = area.getLayer();
    this.settings =
        area.getPourSettings() != null ? area.getPourSettings() : PourSettings.defaults();
    this.rules = board.rules.getPourRules();
    this.umToBoard = board.communication.getResolution(Unit.UM);
    this.erosion = Math.max(0.0, settings.minThicknessUm() / 2.0 * umToBoard);
    this.zoneClearance = Math.max(0.0, settings.clearanceUm() * umToBoard);
    this.holeClearance = Math.max(0, board.rules.getHoleClearance());
  }

  /** Turns the thermal spoke minimum experiment on or off (see {@link #spokeMinimum}). */
  static void setSpokeMinimum(boolean value) {
    spokeMinimum = value;
  }

  /** Selects the engine that executes the raster stage (the CPU reference by default). */
  static void setEngine(PourRasterEngine value) {
    engine = value == null ? new JavaPourRasterEngineFactory() : value;
  }

  /** The engine in use (see {@link #useGpu}). */
  static PourRasterEngine engine() {
    return engine;
  }

  /**
   * Runs the raster stage on the GPU when {@code gpu} is true and a usable GPU library is loaded,
   * otherwise on the CPU. Both give the same result.
   *
   * @return whether the GPU engine is in use
   */
  public static boolean useGpu(boolean gpu) {
    if (gpu) {
      GpuPourRasterEngine gpuEngine = GpuPourRasterEngine.create();
      if (gpuEngine != null) {
        engine = gpuEngine;
        return true;
      }
    }
    engine = new JavaPourRasterEngineFactory();
    return false;
  }

  /** A new reference engine per job: the reference engine keeps its state in fields. */
  private static final class JavaPourRasterEngineFactory implements PourRasterEngine {
    @Override
    public Result run(PourRasterJob job) {
      return new JavaPourRasterEngine().run(job);
    }
  }

  /**
   * The copper a pour keeps after filling: the rows of shrunk-fill cells of its islands that
   * connect something of its net (KiCad removes the other islands). A pour of lower priority keeps
   * its clearance from this copper, not from the outline.
   *
   * @param originX the x of the left border of the grid
   * @param originY the y of the lower border of the grid
   * @param cell the cell size
   * @param erosion half the minimum width: the copper reaches this far around each cell center
   * @param rowStart for each row, the index of its first run (one more entry than rows)
   * @param from the first column of each run
   * @param to the last column of each run
   * @param spokes the thermal spokes that reach the copper, five numbers each: the ends of the
   *     strip's center line, from the pad's edge across the gap, and the strip's half width
   */
  public record Copper(
      double originX,
      double originY,
      double cell,
      double erosion,
      int[] rowStart,
      int[] from,
      int[] to,
      double[] spokes) {

    /** Copper without thermal spokes. */
    public Copper(
        double originX,
        double originY,
        double cell,
        double erosion,
        int[] rowStart,
        int[] from,
        int[] to) {
      this(originX, originY, cell, erosion, rowStart, from, to, new double[0]);
    }

    /** The number of kept runs. */
    public int runCount() {
      return rowStart[rowStart.length - 1];
    }

    /** The kept run whose cells contain the point, or -1 if no kept cell contains it. */
    public int runAt(double x, double y) {
      double rowPosition = Math.floor((y - originY) / cell);
      double colPosition = Math.floor((x - originX) / cell);
      if (rowPosition < 0 || rowPosition >= rowStart.length - 1 || colPosition < 0) {
        return -1;
      }
      int row = (int) rowPosition;
      int col = (int) Math.min(colPosition, Integer.MAX_VALUE);
      int low = rowStart[row];
      int high = rowStart[row + 1] - 1;
      while (low <= high) {
        int middle = (low + high) >>> 1;
        if (to[middle] < col) {
          low = middle + 1;
        } else if (from[middle] > col) {
          high = middle - 1;
        } else {
          return middle;
        }
      }
      return -1;
    }

    /**
     * Whether the fill comes within {@code reach} of the point, as KiCad hit-tests the end of a
     * track against the fill with half the track's width: the kept cells are the shrunk fill, and
     * the fill reaches {@link #erosion} around each cell center, so a point on the fill near its
     * edge lies on no kept cell ({@link #runAt}). The cell holding the point is tested at its
     * center ({@link #SPOKE_END_CELLS}). KiCad's fill also holds the thermal spokes that reach it,
     * the part of a spoke beyond a keepout it crosses too, so a track that ends on a spoke ends on
     * the fill.
     */
    public boolean reaches(double x, double y, double reach) {
      double radius = erosion + reach + SPOKE_END_CELLS * cell;
      int rows = rowStart.length - 1;
      double rowLow = Math.max(0.0, Math.ceil((y - radius - originY) / cell - 0.5));
      double rowHigh = Math.min(rows - 1.0, Math.floor((y + radius - originY) / cell - 0.5));
      for (int row = (int) rowLow; row <= rowHigh; row++) {
        double dy = originY + (row + 0.5) * cell - y;
        double halfChord = Math.sqrt(Math.max(0.0, radius * radius - dy * dy));
        double colLow = Math.max(0.0, Math.ceil((x - halfChord - originX) / cell - 0.5));
        double colHigh = Math.floor((x + halfChord - originX) / cell - 0.5);
        if (colHigh >= colLow
            && overlapsRun(row, (int) colLow, (int) Math.min(colHigh, Integer.MAX_VALUE))) {
          return true;
        }
      }
      for (int i = 0; i + 4 < spokes.length; i += 5) {
        double within = spokes[i + 4] + reach;
        if (distanceSquared(x, y, spokes[i], spokes[i + 1], spokes[i + 2], spokes[i + 3])
            <= within * within) {
          return true;
        }
      }
      return false;
    }

    /** The squared distance from the point (x, y) to the segment a-b. */
    private static double distanceSquared(
        double x, double y, double ax, double ay, double bx, double by) {
      double dx = bx - ax;
      double dy = by - ay;
      double lengthSquared = dx * dx + dy * dy;
      double t =
          lengthSquared <= 0.0
              ? 0.0
              : Math.max(0.0, Math.min(1.0, ((x - ax) * dx + (y - ay) * dy) / lengthSquared));
      double ex = x - (ax + t * dx);
      double ey = y - (ay + t * dy);
      return ex * ex + ey * ey;
    }

    /** Whether a kept run of the row has a cell in the columns from colLow to colHigh. */
    private boolean overlapsRun(int row, int colLow, int colHigh) {
      int low = rowStart[row];
      int high = rowStart[row + 1] - 1;
      while (low <= high) {
        int middle = (low + high) >>> 1;
        if (to[middle] < colLow) {
          low = middle + 1;
        } else {
          high = middle - 1;
        }
      }
      return low < rowStart[row + 1] && from[low] <= colHigh;
    }

    /**
     * The island of each kept run. Runs whose cells touch (4-connected, as the model labels cells)
     * form one island, and the islands are numbered in the order of their first cell, as {@link
     * PlaneFractureResult#islandItems} numbers them: every kept island connects some contact.
     */
    public int[] runIslands() {
      int count = runCount();
      int[] parent = new int[count];
      for (int i = 0; i < count; i++) {
        parent[i] = i;
      }
      int rows = rowStart.length - 1;
      for (int row = 0; row < rows; row++) {
        for (int i = rowStart[row] + 1; i < rowStart[row + 1]; i++) {
          if (from[i] <= to[i - 1] + 1) {
            union(parent, i - 1, i);
          }
        }
        if (row == 0) {
          continue;
        }
        int a = rowStart[row - 1];
        int b = rowStart[row];
        while (a < rowStart[row] && b < rowStart[row + 1]) {
          if (from[a] <= to[b] && from[b] <= to[a]) {
            union(parent, a, b);
          }
          if (to[a] < to[b]) {
            a++;
          } else {
            b++;
          }
        }
      }
      // the root of a run is the first run of its island, so islands appear in order
      int[] island = new int[count];
      int next = 0;
      for (int i = 0; i < count; i++) {
        int root = find(parent, i);
        island[i] = root == i ? next++ : island[root];
      }
      return island;
    }

    private static int find(int[] parent, int i) {
      while (parent[i] != i) {
        parent[i] = parent[parent[i]];
        i = parent[i];
      }
      return i;
    }

    private static void union(int[] parent, int a, int b) {
      int rootA = find(parent, a);
      int rootB = find(parent, b);
      if (rootA < rootB) {
        parent[rootB] = rootA;
      } else if (rootB < rootA) {
        parent[rootA] = rootB;
      }
    }
  }

  /** The result of a model run: connectivity, kept copper, and the number of cells. */
  public record Evaluation(PlaneFractureResult result, Copper copper, long cells) {}

  /**
   * The fill of a pour before any routing (no trace or via of any net): the copper it keeps then,
   * which pours of lower priority keep their clearance from in their own fill before routing, and
   * the spokes of each of its thermal pads that reach the fill then, by item id.
   */
  public record FillWithoutRouting(Copper copper, Map<Integer, Integer> spokeMasks) {

    /** The spokes of the pad that reach the fill before routing, or -1 if it is not known. */
    public int resolvedSpokes(Item pad) {
      Integer mask = spokeMasks.get(pad.getId());
      return mask == null ? -1 : Integer.bitCount(mask);
    }
  }

  /**
   * A spoke a thermal pad needs: the strip from the pad's edge across the thermal gap into the
   * fill, as the corners of a quadrilateral.
   */
  public record SpokeStrip(Pin pad, FloatPoint[] corners) {}

  /**
   * Computes which contacts of the pour are connected through its fill.
   *
   * @param area the pour
   * @param board its board
   * @param contacts the items of the pour's net that touch its outline
   */
  public static Evaluation evaluate(
      ConductionArea area, BasicBoard board, Collection<? extends Item> contacts) {
    IntBox box = area.boundingBox();
    if (box == null || contacts.isEmpty()) {
      return new Evaluation(PlaneFractureResult.strict(Map.of(), Set.of()), null, 0);
    }
    long started = System.nanoTime();
    PourFillModel model = new PourFillModel(area, board);
    List<Item> contactList = new ArrayList<>(contacts);
    model.build(box, contactList);
    long built = System.nanoTime();
    // Equal jobs have equal results: board states recur (undo, the optimizer's board copies).
    Object key = PourResultCache.keyOf(model.job);
    PourRasterEngine.Result result = PourResultCache.get(key);
    if (result == null) {
      result = engine.run(model.job);
      PourResultCache.put(key, result);
    } else {
      PlaneConnectivityStats.recordJobCacheHit();
    }
    PlaneConnectivityStats.recordPourStages(built - started, System.nanoTime() - built);
    return model.evaluation(contactList, result);
  }

  /**
   * The fill of the pour before any routing: the board without traces and vias, pours of higher
   * priority with their own fill before routing. It depends only on what routing does not change,
   * so a pour computes it once.
   *
   * @param area the pour
   * @param board its board
   * @param contacts the items of the pour's net that touch its outline, other than traces and vias
   */
  public static FillWithoutRouting evaluateWithoutRouting(
      ConductionArea area, BasicBoard board, Collection<? extends Item> contacts) {
    IntBox box = area.boundingBox();
    if (box == null || contacts.isEmpty()) {
      return new FillWithoutRouting(null, Map.of());
    }
    PourFillModel model = new PourFillModel(area, board);
    model.withoutRouting = true;
    List<Item> contactList = new ArrayList<>(contacts);
    model.build(box, contactList);
    Object key = PourResultCache.keyOf(model.job);
    PourRasterEngine.Result result = PourResultCache.get(key);
    if (result == null) {
      result = engine.run(model.job);
      PourResultCache.put(key, result);
    }
    Map<Integer, Integer> reach = model.contactsReaching(result);
    Map<Integer, Integer> spokes = new LinkedHashMap<>();
    for (int i = 0; i < contactList.size(); i++) {
      if (model.thermalContact.get(i)) {
        spokes.put(contactList.get(i).getId(), model.resolvedSpokeMask(i, result, reach));
      }
    }
    return new FillWithoutRouting(
        model.evaluation(contactList, result).copper(), Map.copyOf(spokes));
  }

  /**
   * The spokes of the thermal pad {@code contact} that KiCad counts: those that reach an island
   * which also connects something else. KiCad ignores a spoke into an island that only the pad
   * connects ("spokes connected to isolated island").
   *
   * @param reach for each component, the number of contacts whose probes reach it
   */
  private int resolvedSpokes(
      int contact, PourRasterEngine.Result result, Map<Integer, Integer> reach) {
    return Integer.bitCount(resolvedSpokeMask(contact, result, reach));
  }

  /** The spokes {@link #resolvedSpokes} counts, as bits by spoke index. */
  private int resolvedSpokeMask(
      int contact, PourRasterEngine.Result result, Map<Integer, Integer> reach) {
    int[] owners = ownersOfContact.get(contact);
    int mask = 0;
    for (int k = 0; k < owners.length; k++) {
      for (int component : result.contactComponents()[owners[k]]) {
        if (reach.getOrDefault(component, 0) > 1) {
          mask |= 1 << k;
          break;
        }
      }
    }
    return mask;
  }

  /**
   * The spokes the thermal pads of a pour need: for each pad, as many of the spokes that reach the
   * fill before routing as KiCad's minimum asks for ({@link PourRules#minResolvedSpokes()}). Among
   * them, those that point towards the middle of the pad's component come first: they lie under the
   * part, where traces seldom go, rather than across its escape routes. A spoke whose strip {@code
   * usable} rejects is passed over for the next one; a pad with too few usable spokes gets only
   * those. In the order of the pads' ids, so the result depends only on the board.
   */
  public static List<SpokeStrip> spokeStrips(
      ConductionArea area, BasicBoard board, Predicate<SpokeStrip> usable) {
    FillWithoutRouting before = area.getFillWithoutRouting();
    if (before == null || before.spokeMasks().isEmpty()) {
      return List.of();
    }
    PourFillModel model = new PourFillModel(area, board);
    int minimum =
        model.rules == null
            ? PourRules.DEFAULT_MIN_RESOLVED_SPOKES
            : model.rules.minResolvedSpokes();
    TreeMap<Integer, Pin> pads = new TreeMap<>();
    for (Item contact : area.getNormalContacts()) {
      if (contact instanceof Pin pin && before.spokeMasks().containsKey(pin.getId())) {
        pads.put(pin.getId(), pin);
      }
    }
    List<SpokeStrip> result = new ArrayList<>();
    for (Pin pad : pads.values()) {
      int mask = before.spokeMasks().get(pad.getId());
      int needed = Math.min(minimum, Integer.bitCount(mask));
      Shape shape = pad.getShapeOnLayer(model.layer);
      if (needed <= 0 || shape == null) {
        continue;
      }
      result.addAll(model.strips(pad, shape, mask, needed, usable));
    }
    return result;
  }

  private List<SpokeStrip> strips(
      Pin pad, Shape shape, int mask, int needed, Predicate<SpokeStrip> usable) {
    FloatPoint center = pad.getCenter().toFloat();
    final double gap = thermalGapOf(pad);
    double width = spokeWidthOf(pad);
    if (width <= 0) {
      return List.of();
    }
    double landing = Math.max(width, 2 * erosion);
    double baseAngle = spokeBaseAngle(pad, shape);
    Component component = board.components.get(pad.getComponentId());
    FloatPoint middle = component == null ? center : component.getExactLocation();
    double towardsX = middle.x - center.x;
    double towardsY = middle.y - center.y;
    // the spokes by preference: towards the middle of the part first, then by index
    List<Integer> order = new ArrayList<>();
    for (int k = 0; k < 4; k++) {
      if ((mask & (1 << k)) != 0) {
        order.add(k);
      }
    }
    order.sort(
        (a, b) -> {
          double da =
              towardsX * Math.cos(baseAngle + a * Math.PI / 2.0)
                  + towardsY * Math.sin(baseAngle + a * Math.PI / 2.0);
          double db =
              towardsX * Math.cos(baseAngle + b * Math.PI / 2.0)
                  + towardsY * Math.sin(baseAngle + b * Math.PI / 2.0);
          int byDirection = Double.compare(Math.round(db * 1e3), Math.round(da * 1e3));
          return byDirection != 0 ? byDirection : Integer.compare(a, b);
        });
    List<SpokeStrip> result = new ArrayList<>();
    for (int k : order) {
      if (result.size() == needed) {
        break;
      }
      double angle = baseAngle + k * Math.PI / 2.0;
      double ux = Math.cos(angle);
      double uy = Math.sin(angle);
      double extent = extentAlong(shape, center, ux, uy);
      double from = extent;
      double to = extent + gap + landing;
      double nx = -uy * width / 2.0;
      double ny = ux * width / 2.0;
      SpokeStrip strip =
          new SpokeStrip(
              pad,
              new FloatPoint[] {
                new FloatPoint(center.x + ux * from + nx, center.y + uy * from + ny),
                new FloatPoint(center.x + ux * to + nx, center.y + uy * to + ny),
                new FloatPoint(center.x + ux * to - nx, center.y + uy * to - ny),
                new FloatPoint(center.x + ux * from - nx, center.y + uy * from - ny)
              });
      if (usable.test(strip)) {
        result.add(strip);
      }
    }
    return result;
  }

  /** For each component, the number of contacts whose probes reach it. */
  private Map<Integer, Integer> contactsReaching(PourRasterEngine.Result result) {
    Map<Integer, Integer> reach = new java.util.HashMap<>();
    for (int[] owners : ownersOfContact) {
      Set<Integer> reached = new TreeSet<>();
      for (int owner : owners) {
        for (int component : result.contactComponents()[owner]) {
          reached.add(component);
        }
      }
      for (int component : reached) {
        reach.merge(component, 1, Integer::sum);
      }
    }
    return reach;
  }

  /**
   * The shrunk fill of a pour as a raster (diagnostics and validation against KiCad's fill).
   *
   * @param originX the x of the left border of the grid
   * @param originY the y of the lower border of the grid
   * @param cell the cell size
   * @param cols the number of columns
   * @param rows the number of rows
   * @param erosion half the minimum width
   * @param fill the cells of the shrunk fill, row by row, 64 cells per word
   */
  public record Raster(
      double originX,
      double originY,
      double cell,
      int cols,
      int rows,
      double erosion,
      long[] fill) {}

  /** Diagnostic: the shrunk fill of the pour as the model computes it. */
  public static Raster raster(ConductionArea area, BasicBoard board) {
    PourFillModel model = new PourFillModel(area, board);
    model.build(area.boundingBox(), List.of());
    long[] fill = new JavaPourRasterEngine().rasterize(model.job);
    PourRasterJob job = model.job;
    return new Raster(job.originX, job.originY, job.cell, job.cols, job.rows, model.erosion, fill);
  }

  /**
   * Diagnostic: whether the cell nearest (x, y) belongs to the shrunk fill of the pour, and what
   * removed it if not (the stage, or the item, that cleared it). Does not change the board.
   */
  public static String explain(ConductionArea area, BasicBoard board, double x, double y) {
    PourFillModel model = new PourFillModel(area, board);
    model.capsuleLabels = new ArrayList<>();
    model.polygonLabels = new ArrayList<>();
    model.build(area.boundingBox(), List.of());
    PourRasterJob job = model.job;
    int col = (int) Math.floor((x - job.originX) / job.cell);
    int row = (int) Math.floor((y - job.originY) / job.cell);
    if (col < 0 || col >= job.cols || row < 0 || row >= job.rows) {
      return "outside the pour's bounding box";
    }
    JavaPourRasterEngine reference = new JavaPourRasterEngine();
    List<String> clearedBy = new ArrayList<>();
    reference.watch(
        col,
        row,
        clearedBy,
        model.capsuleLabels.toArray(new String[0]),
        model.polygonLabels.toArray(new String[0]));
    reference.rasterize(job);
    return String.format(
        java.util.Locale.ROOT,
        "cell %.0f um: fill=%s, cleared by %s",
        job.cell / model.umToBoard,
        reference.get(col, row),
        clearedBy);
  }

  // ------------------------------------------------------------------------------------------
  // Building the job

  private void build(IntBox box, List<Item> contacts) {
    initGrid(box);
    rasterizeArea();
    clipToBoard();
    rasterizeObstacles();
    for (Item contact : contacts) {
      addProbes(contact);
    }
    job.contactCount = nextOwner;
  }

  private void initGrid(IntBox box) {
    double feature = DEFAULT_FEATURE_UM;
    if (settings.minThicknessUm() > 0) {
      feature = Math.min(feature, settings.minThicknessUm());
    }
    if (settings.clearanceUm() > 0) {
      feature = Math.min(feature, settings.clearanceUm());
    }
    double cellSize = Math.max(MIN_CELL_UM, feature / CELLS_PER_FEATURE) * umToBoard;
    double width = Math.max(1, box.width());
    double height = Math.max(1, box.height());
    double cells = Math.ceil(width / cellSize) * Math.ceil(height / cellSize);
    if (cells > MAX_CELLS) {
      cellSize *= Math.sqrt(cells / MAX_CELLS) * 1.0001;
    }
    job.cell = Math.max(1.0, Math.floor(cellSize));
    job.originX = box.ll.x;
    job.originY = box.ll.y;
    job.cols = (int) Math.ceil(width / job.cell) + 1;
    job.rows = (int) Math.ceil(height / job.cell) + 1;
  }

  /** The closed chains (border and holes) of an area; none for a circle. */
  static List<FloatPoint[]> chains(Area shape) {
    List<FloatPoint[]> result = new ArrayList<>();
    if (shape instanceof PolylineShape polyline) {
      result.add(polyline.cornerApproxArr());
    } else if (shape != null && !(shape instanceof Circle)) {
      Shape border = shape.getBorder();
      if (border instanceof PolylineShape borderPolyline) {
        result.add(borderPolyline.cornerApproxArr());
      } else if (border != null) {
        result.add(border.boundingOctagon().cornerApproxArr());
      }
      Shape[] holes = shape.getHoles();
      for (int i = 0; holes != null && i < holes.length; i++) {
        if (holes[i] instanceof PolylineShape hole) {
          result.add(hole.cornerApproxArr());
        }
      }
    }
    return result;
  }

  static PourRasterJob.Polygon polygon(List<FloatPoint[]> chains) {
    PourRasterJob.Polygon result = new PourRasterJob.Polygon();
    for (FloatPoint[] chain : chains) {
      double[] xy = new double[chain.length * 2];
      for (int i = 0; i < chain.length; i++) {
        xy[2 * i] = chain[i].x;
        xy[2 * i + 1] = chain[i].y;
      }
      result.addChain(xy);
    }
    return result;
  }

  /** Cuts the cells closer than radius to the segment a-b (and marks them, see markingForeign). */
  private void cutCapsule(double ax, double ay, double bx, double by, double radius) {
    if (radius <= 0) {
      return;
    }
    double mark = markingForeign ? Math.max(0.0, radius - erosion) : 0.0;
    job.addCapsule(ax, ay, bx, by, radius, mark);
    if (capsuleLabels != null) {
      capsuleLabels.add(stage);
    }
  }

  /** Cuts the polygon: its interior and everything closer than radius to its border. */
  private void cutPolygon(List<FloatPoint[]> chains, double radius) {
    job.addCutPolygon(polygon(chains), markingForeign);
    if (polygonLabels != null) {
      polygonLabels.add(stage);
    }
    for (FloatPoint[] chain : chains) {
      for (int i = 0, j = chain.length - 1; i < chain.length; j = i++) {
        cutCapsule(chain[j].x, chain[j].y, chain[i].x, chain[i].y, radius);
      }
    }
  }

  /** Cuts a shape grown by radius. */
  private void cutShape(Shape shape, double radius) {
    if (shape instanceof Circle circle) {
      cutCapsule(
          circle.center.x,
          circle.center.y,
          circle.center.x,
          circle.center.y,
          circle.radius + radius);
      return;
    }
    cutPolygon(chains(shape), radius);
  }

  private void rasterizeArea() {
    stage = "area border (minimum width)";
    List<FloatPoint[]> chains = chains(area.getArea());
    PourRasterJob.Polygon outline = polygon(chains);
    job.area.xy = outline.xy;
    job.area.chainStart = outline.chainStart;
    job.area.points = outline.points;
    for (FloatPoint[] chain : chains) {
      for (int i = 0, j = chain.length - 1; i < chain.length; j = i++) {
        cutCapsule(chain[j].x, chain[j].y, chain[i].x, chain[i].y, erosion);
      }
    }
  }

  /** Keeps the fill inside the board and the edge clearance away from its border. */
  private void clipToBoard() {
    BoardOutline outline = board.getOutline();
    if (outline == null || outline.shapeCount() == 0) {
      return;
    }
    stage = "board outline";
    List<FloatPoint[]> chains = new ArrayList<>();
    for (int i = 0; i < outline.shapeCount(); i++) {
      chains.add(outline.getShape(i).cornerApproxArr());
    }
    job.board = polygon(chains);
    double edge =
        Math.max(
            zoneClearance,
            board.clearanceValue(outline.clearanceClassIndex(), area.clearanceClassIndex(), layer));
    markingForeign = true;
    for (FloatPoint[] chain : chains) {
      for (int i = 0, j = chain.length - 1; i < chain.length; j = i++) {
        cutCapsule(chain[j].x, chain[j].y, chain[i].x, chain[i].y, edge + erosion);
      }
    }
    markingForeign = false;
  }

  /** The clearance the fill keeps from an item of another net. */
  private double clearanceTo(Item item) {
    return Math.max(
        zoneClearance,
        board.clearanceValue(area.clearanceClassIndex(), item.clearanceClassIndex(), layer));
  }

  private void rasterizeObstacles() {
    IntBox box = area.boundingBox();
    double reach = 4 * Math.max(zoneClearance, board.rules.clearanceMatrix.maxValue(layer)) + 2;
    reach += erosion + job.cell + settings.thermalGapUm() * umToBoard;
    int margin = (int) Math.ceil(reach);
    IntBox query =
        new IntBox(box.ll.x - margin, box.ll.y - margin, box.ur.x + margin, box.ur.y + margin);
    // A sorted set keeps the order of the work independent of hashing.
    Set<Item> items = new TreeSet<>();
    for (SearchTreeObject object : board.overlappingObjects(query, layer)) {
      if (object instanceof Item item
          && item != area
          && item.firstLayer() <= layer
          && layer <= item.lastLayer()) {
        items.add(item);
      }
    }
    boolean fromKiCad = rules != null && rules.isFromKiCad();
    for (Item item : items) {
      if (withoutRouting && (item instanceof Trace || item instanceof Via)) {
        continue;
      }
      boolean sameNet = item.sharesNet(area);
      stage = item.getClass().getSimpleName() + "#" + item.getId();
      markingForeign = !sameNet && !(item.getClass() == ObstacleArea.class);
      if (item instanceof ConductionArea other) {
        if (sameNet) {
          continue;
        }
        PourSettings otherSettings =
            other.getPourSettings() != null ? other.getPourSettings() : PourSettings.defaults();
        if (otherSettings.priority() > settings.priority()) {
          // KiCad fills the pour of higher priority first; this one keeps the clearance from the
          // copper that pour keeps.
          double clearance = Math.max(clearanceTo(other), otherSettings.clearanceUm() * umToBoard);
          Copper copper =
              withoutRouting ? other.getPourCopperWithoutRouting() : other.getPourCopper();
          if (copper != null) {
            cutCopper(copper, clearance + erosion);
          }
        }
      } else if (item instanceof Trace trace) {
        if (!sameNet) {
          cutTrace(trace, trace.getHalfWidth() + clearanceTo(trace) + erosion);
        }
      } else if (item instanceof DrillItem drill) {
        rasterizeDrillItem(drill, sameNet);
      } else if (item.getClass() == ObstacleArea.class && !fromKiCad && item.netCount() == 0) {
        ObstacleArea keepout = (ObstacleArea) item;
        // Without the KiCad board, the design's keepouts stand in for rule areas and holes.
        cutPolygon(chains(keepout.getArea()), clearanceTo(keepout) + erosion);
      }
    }
    markingForeign = false;
    if (rules != null) {
      for (PourRules.FillObstacle obstacle : rules.obstacles()) {
        stage = "fill obstacle " + obstacle.kind();
        if (obstacle.layer() != layer || joinsNetOfArea(obstacle)) {
          continue;
        }
        // KiCad keeps the hole clearance (Board Setup), not the zone clearance, from a hole, or
        // the pad's own clearance where it is larger.
        final double clearance =
            switch (obstacle.kind()) {
              case KEEPOUT -> 0.0;
              case HOLE -> Math.max(holeClearance, obstacle.clearance());
              case COPPER -> zoneClearance;
            };
        List<FloatPoint[]> chains = new ArrayList<>();
        chains.add(points(obstacle.outline()));
        for (int[] hole : obstacle.holes()) {
          chains.add(points(hole));
        }
        markingForeign = obstacle.kind() != PourRules.ObstacleKind.KEEPOUT;
        cutPolygon(chains, clearance + erosion);
        markingForeign = false;
      }
    }
  }

  /** Cuts what lies within radius of the copper of another pour. */
  private void cutCopper(Copper copper, double radius) {
    int copperRows = copper.rowStart().length - 1;
    for (int row = 0; row < copperRows; row++) {
      double y = copper.originY() + (row + 0.5) * copper.cell();
      for (int run = copper.rowStart()[row]; run < copper.rowStart()[row + 1]; run++) {
        double x0 = copper.originX() + (copper.from()[run] + 0.5) * copper.cell();
        double x1 = copper.originX() + (copper.to()[run] + 0.5) * copper.cell();
        cutCapsule(x0, y, x1, y, copper.erosion() + radius);
      }
    }
  }

  /** Whether the obstacle is copper of a net tie that joins the pour's net. */
  private boolean joinsNetOfArea(PourRules.FillObstacle obstacle) {
    for (int net : obstacle.netNumbers()) {
      if (area.containsNet(net)) {
        return true;
      }
    }
    return false;
  }

  private static FloatPoint[] points(int[] xy) {
    FloatPoint[] result = new FloatPoint[xy.length / 2];
    for (int i = 0; i < result.length; i++) {
      result[i] = new FloatPoint(xy[2 * i], xy[2 * i + 1]);
    }
    return result;
  }

  private void cutTrace(Trace trace, double radius) {
    Point[] corners = traceCorners(trace);
    for (int i = 0; i + 1 < corners.length; i++) {
      FloatPoint a = corners[i].toFloat();
      FloatPoint b = corners[i + 1].toFloat();
      cutCapsule(a.x, a.y, b.x, b.y, radius);
    }
  }

  private static Point[] traceCorners(Trace trace) {
    if (trace instanceof PolylineTrace polylineTrace) {
      return polylineTrace.polyline().corners();
    }
    return new Point[] {trace.firstCorner(), trace.lastCorner()};
  }

  private void rasterizeDrillItem(DrillItem drill, boolean sameNet) {
    Shape shape = drill.getShapeOnLayer(layer);
    if (sameNet) {
      if (drill instanceof Pin pin) {
        PourSettings.Connection connection = connectionOf(pin);
        if (connection == PourSettings.Connection.NONE && shape != null) {
          cutShape(shape, clearanceTo(pin) + erosion);
        } else if (connection == PourSettings.Connection.THERMAL && shape != null) {
          cutShape(shape, thermalGapOf(pin) + erosion);
        }
      }
      return;
    }
    double clearance = clearanceTo(drill);
    if (shape != null) {
      cutShape(shape, clearance + erosion);
    }
    double drillRadius = drill.getPadstack() == null ? 0 : drill.getPadstack().getDrillRadius();
    if (drillRadius > 0) {
      FloatPoint center = drill.getCenter().toFloat();
      cutCapsule(
          center.x,
          center.y,
          center.x,
          center.y,
          drillRadius + Math.max(clearance, holeClearance) + erosion);
    }
  }

  private PourRules.PadOverride overrideOf(Pin pin) {
    if (rules == null) {
      return null;
    }
    Component component = board.components.get(pin.getComponentId());
    if (component == null) {
      return null;
    }
    String padNumber = pin.name();
    if (padNumber != null && padNumber.indexOf('@') > 0) {
      padNumber = padNumber.substring(0, padNumber.indexOf('@')); // duplicated pad numbers
    }
    return rules.padOverride(component.name, padNumber);
  }

  private PourSettings.Connection connectionOf(Pin pin) {
    PourRules.PadOverride override = overrideOf(pin);
    PourSettings.Connection connection =
        override != null && override.connection() != null
            ? override.connection()
            : settings.padConnection();
    if (connection == null) {
      connection = PourSettings.Connection.SOLID;
    }
    boolean throughHole = pin.firstLayer() != pin.lastLayer();
    return connection.forPad(throughHole);
  }

  private double thermalGapOf(Pin pin) {
    PourRules.PadOverride override = overrideOf(pin);
    double gapUm =
        override != null && override.thermalGapUm() != null
            ? override.thermalGapUm()
            : settings.thermalGapUm();
    return Math.max(0.0, gapUm * umToBoard);
  }

  private double spokeWidthOf(Pin pin) {
    PourRules.PadOverride override = overrideOf(pin);
    double widthUm =
        override != null && override.spokeWidthUm() != null
            ? override.spokeWidthUm()
            : settings.spokeWidthUm();
    return Math.max(0.0, widthUm * umToBoard);
  }

  // ------------------------------------------------------------------------------------------
  // Probes

  /** Adds the probes of a contact: one owner, or one per spoke of a thermal pad. */
  private void addProbes(Item item) {
    if (item instanceof Pin pin
        && pin.getShapeOnLayer(layer) != null
        && connectionOf(pin) == PourSettings.Connection.THERMAL) {
      ownersOfContact.add(addSpokeProbes(pin, pin.getShapeOnLayer(layer)));
      thermalContact.add(true);
      return;
    }
    int owner = nextOwner++;
    ownersOfContact.add(new int[] {owner});
    thermalContact.add(false);
    addProbes(owner, item);
  }

  private void addProbes(int owner, Item item) {
    if (item instanceof Trace trace) {
      Point[] corners = traceCorners(trace);
      for (int i = 0; i + 1 < corners.length; i++) {
        FloatPoint a = corners[i].toFloat();
        FloatPoint b = corners[i + 1].toFloat();
        job.addCapsuleProbe(owner, a.x, a.y, b.x, b.y, trace.getHalfWidth() + erosion);
      }
    } else if (item instanceof Pin pin) {
      Shape shape = pin.getShapeOnLayer(layer);
      if (shape == null) {
        return;
      }
      if (connectionOf(pin) == PourSettings.Connection.SOLID) {
        addShapeProbes(owner, shape);
      } // a thermal pad has its own probes (see addProbes(Item)); NONE: no connection
    } else if (item instanceof Via via) {
      Shape shape = via.getShapeOnLayer(layer);
      if (shape != null) {
        addShapeProbes(owner, shape);
      }
    } else if (item instanceof ConductionArea other) {
      addShapeProbes(owner, other.getArea());
    }
  }

  /** Probes the fill inside the shape or within half the minimum width of it. */
  private void addShapeProbes(int owner, Area shape) {
    if (shape instanceof Circle circle) {
      job.addCapsuleProbe(
          owner,
          circle.center.x,
          circle.center.y,
          circle.center.x,
          circle.center.y,
          circle.radius + erosion);
      return;
    }
    List<FloatPoint[]> chains = chains(shape);
    for (FloatPoint[] chain : chains) {
      for (int i = 0, j = chain.length - 1; i < chain.length; j = i++) {
        job.addCapsuleProbe(owner, chain[j].x, chain[j].y, chain[i].x, chain[i].y, erosion);
      }
    }
    job.addInteriorProbe(owner, polygon(chains));
  }

  /**
   * Probes a thermal relief: one spoke in each of four directions from the pad center, crossing the
   * gap, each with an owner of its own. A spoke counts if its path keeps the clearance to copper of
   * other nets (KiCad drops a spoke that would not) and the fill holds the point on its center line
   * just past the gap: KiCad hit-tests that one point of the spoke against the fill. Fill that only
   * reaches the spoke's side, or lies beyond the point, does not count; the probe reaches as far as
   * the fill grows back from its shrunk cells ({@link #erosion}) and to the cell holding the point
   * ({@link #SPOKE_END_CELLS}).
   *
   * @return the owners of the four spokes
   */
  private int[] addSpokeProbes(Pin pin, Shape shape) {
    FloatPoint center = pin.getCenter().toFloat();
    double gap = thermalGapOf(pin);
    double halfSpoke = spokeWidthOf(pin) / 2.0;
    double baseAngle = spokeBaseAngle(pin, shape);
    int[] owners = new int[4];
    for (int k = 0; k < 4; k++) {
      int owner = nextOwner++;
      owners[k] = owner;
      double angle = baseAngle + k * Math.PI / 2.0;
      double ux = Math.cos(angle);
      double uy = Math.sin(angle);
      double extent = extentAlong(shape, center, ux, uy);
      double start = extent + gap;
      // KiCad narrows a spoke to the pad's smaller size.
      double minorHalf = Math.min(extent, extentAlong(shape, center, -uy, ux));
      spokeStripOfOwner.put(
          owner,
          new double[] {
            center.x + ux * extent,
            center.y + uy * extent,
            center.x + ux * start,
            center.y + uy * start,
            Math.min(halfSpoke, minorHalf)
          });
      job.addSpokeProbe(
          owner,
          new double[] {
            center.x + ux * extent,
            center.y + uy * extent,
            center.x + ux * start,
            center.y + uy * start
          },
          halfSpoke,
          center.x + ux * start,
          center.y + uy * start,
          center.x + ux * (start + job.cell),
          center.y + uy * (start + job.cell),
          erosion + SPOKE_END_CELLS * job.cell);
    }
    return owners;
  }

  /** KiCad's spoke angle: 45 degrees for a round pad, along the pad's sides for another one. */
  private double spokeBaseAngle(Pin pin, Shape shape) {
    PourRules.PadOverride override = overrideOf(pin);
    if (override != null) {
      return Math.toRadians(override.spokeAngleDegrees()) + padRotation(shape);
    }
    if (shape instanceof Circle) {
      return Math.PI / 4.0;
    }
    return padRotation(shape);
  }

  /** The direction of the first side of a polygonal pad (0 for a circle). */
  private static double padRotation(Shape shape) {
    if (shape instanceof PolylineShape polyline) {
      FloatPoint[] corners = polyline.cornerApproxArr();
      if (corners.length >= 2) {
        double angle = Math.atan2(corners[1].y - corners[0].y, corners[1].x - corners[0].x);
        // a direction modulo a quarter turn
        double quarter = Math.PI / 2.0;
        return angle - Math.floor(angle / quarter) * quarter;
      }
    }
    return 0.0;
  }

  /** The distance from center to the border of the shape in the direction (ux, uy). */
  private static double extentAlong(Shape shape, FloatPoint center, double ux, double uy) {
    if (shape instanceof Circle circle) {
      return circle.radius;
    }
    double best = 0.0;
    for (FloatPoint[] chain : chains(shape)) {
      for (int i = 0, j = chain.length - 1; i < chain.length; j = i++) {
        // the ray center + t*u against the edge a-b
        double ax = chain[j].x - center.x;
        double ay = chain[j].y - center.y;
        double ex = chain[i].x - chain[j].x;
        double ey = chain[i].y - chain[j].y;
        double denominator = ux * ey - uy * ex;
        if (Math.abs(denominator) < 1e-12) {
          continue;
        }
        double t = (ax * ey - ay * ex) / denominator;
        double s = (ax * uy - ay * ux) / denominator;
        if (t > 0 && s >= 0 && s <= 1) {
          best = Math.max(best, t);
        }
      }
    }
    return best;
  }

  // ------------------------------------------------------------------------------------------
  // Result

  /**
   * The islands and the contacts they connect. Every component a probe reaches is an island (the
   * kept copper), in the order of its first cell; a thermal pad whose spokes are starved belongs to
   * none, so the router connects it with a track, which KiCad counts as a spoke. An island that
   * only such a pad reaches connects nothing.
   */
  private Evaluation evaluation(List<Item> contacts, PourRasterEngine.Result result) {
    TreeMap<Integer, List<Item>> byComponent = new TreeMap<>();
    Set<Item> connected = new LinkedHashSet<>();
    Map<Integer, Integer> reach = contactsReaching(result);
    for (int i = 0; i < contacts.size(); i++) {
      TreeSet<Integer> reached = new TreeSet<>();
      for (int owner : ownersOfContact.get(i)) {
        for (int component : result.contactComponents()[owner]) {
          reached.add(component);
        }
      }
      for (int component : reached) {
        byComponent.computeIfAbsent(component, c -> new ArrayList<>());
      }
      if (reached.isEmpty()
          || (thermalContact.get(i)
              && starved(contacts.get(i), resolvedSpokes(i, result, reach)))) {
        continue;
      }
      for (int component : reached) {
        byComponent.get(component).add(contacts.get(i));
      }
      connected.add(contacts.get(i));
    }
    Map<Integer, List<Item>> islands = new LinkedHashMap<>();
    int id = 0;
    for (List<Item> members : byComponent.values()) {
      islands.put(id++, members);
    }
    Copper copper =
        new Copper(
            job.originX,
            job.originY,
            job.cell,
            erosion,
            result.keptRowStart(),
            result.keptFrom(),
            result.keptTo(),
            spokesReachingCopper(result));
    return new Evaluation(
        PlaneFractureResult.strict(islands, connected), copper, (long) job.cols * job.rows);
  }

  /**
   * The strips of the spokes whose probes reach kept copper, in contact and spoke order, as {@link
   * Copper#spokes} holds them: KiCad adds such a spoke to the fill.
   */
  private double[] spokesReachingCopper(PourRasterEngine.Result result) {
    List<double[]> strips = new ArrayList<>();
    for (int i = 0; i < ownersOfContact.size(); i++) {
      if (!thermalContact.get(i)) {
        continue;
      }
      for (int owner : ownersOfContact.get(i)) {
        double[] strip = spokeStripOfOwner.get(owner);
        if (strip != null && result.contactComponents()[owner].length > 0) {
          strips.add(strip);
        }
      }
    }
    double[] spokes = new double[strips.size() * 5];
    for (int i = 0; i < strips.size(); i++) {
      System.arraycopy(strips.get(i), 0, spokes, i * 5, 5);
    }
    return spokes;
  }

  /**
   * Whether a thermal pad with {@code resolved} spokes that KiCad counts is starved: it has fewer
   * than the minimum ({@link PourRules#minResolvedSpokes()}) and fewer than it has before any
   * routing. Routing need not do better than the pad's place allows; it must not take spokes away
   * below the minimum.
   */
  private boolean starved(Item pad, int resolved) {
    int minimum = rules == null ? PourRules.DEFAULT_MIN_RESOLVED_SPOKES : rules.minResolvedSpokes();
    if (!spokeMinimum || resolved >= minimum || withoutRouting) {
      return false;
    }
    FillWithoutRouting before = area.getFillWithoutRouting();
    int possible = before == null ? -1 : before.resolvedSpokes(pad);
    return resolved < (possible < 0 ? minimum : Math.min(minimum, possible));
  }
}
