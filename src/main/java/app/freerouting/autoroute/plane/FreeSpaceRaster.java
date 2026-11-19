package app.freerouting.autoroute.plane;

import app.freerouting.board.facade.BasicBoard;
import app.freerouting.board.model.items.DrillItem;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.structure.BoardOutline;
import app.freerouting.board.searchtree.SearchTreeObject;
import app.freerouting.geometry.planar.FloatPoint;
import app.freerouting.geometry.planar.IntBox;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Where the centre line of a new trace may run on one layer: inside the board outline and far
 * enough from every item that is an obstacle to traces for the trace's shape to keep the clearance
 * to the item's shapes, as the design rule check measures them. The pour engine rasterizes it (on
 * the GPU when that engine is in use) with the same capsule and polygon cuts as a pour, so a cell
 * is free exactly when its centre is outside every cut.
 */
public final class FreeSpaceRaster {

  /** The largest raster built; a larger region gets coarser cells. */
  static final long MAX_CELLS = 16L << 20;

  /** The x of the left border of the raster. */
  public final double originX;

  /** The y of the lower border of the raster. */
  public final double originY;

  /** The cell size. */
  public final double cell;

  /** The number of columns. */
  public final int cols;

  /** The number of rows. */
  public final int rows;

  private final int words;
  private final long[] fill;

  private FreeSpaceRaster(PourRasterJob job, long[] fill) {
    this.originX = job.originX;
    this.originY = job.originY;
    this.cell = job.cell;
    this.cols = job.cols;
    this.rows = job.rows;
    this.words = (job.cols + 63) >>> 6;
    this.fill = fill;
  }

  /** Whether the centre line of a trace may pass the centre of the cell; false outside. */
  public boolean isFree(int col, int row) {
    if (col < 0 || row < 0 || col >= cols || row >= rows) {
      return false;
    }
    return (fill[row * words + (col >>> 6)] & (1L << (col & 63))) != 0;
  }

  /**
   * Copies the free cells, rows of (cols + 63) / 64 words with bit (col &amp; 63) of word col / 64
   * set where a cell is free, into dest from offset on.
   */
  public void copyBits(long[] dest, int offset) {
    System.arraycopy(fill, 0, dest, offset, rows * words);
  }

  /** Rasterizes the free space of a layer for a trace of no net: all copper is an obstacle. */
  public static FreeSpaceRaster build(
      BasicBoard board, int layer, IntBox box, double cell, double halfWidth, int clearanceClass) {
    return build(board, layer, box, cell, halfWidth, clearanceClass, -1);
  }

  /**
   * Rasterizes the free space of a layer.
   *
   * @param box the region; the raster starts at its lower left corner
   * @param cell the cell size, made coarser if the region would exceed {@link #MAX_CELLS}
   * @param halfWidth half the width of the trace
   * @param clearanceClass the clearance class of the trace
   * @param netNumber the net of the trace: its own copper is no obstacle (-1 for none)
   */
  public static FreeSpaceRaster build(
      BasicBoard board,
      int layer,
      IntBox box,
      double cell,
      double halfWidth,
      int clearanceClass,
      int netNumber) {
    PourRasterJob job = new PourRasterJob();
    double width = Math.max(1, box.width());
    double height = Math.max(1, box.height());
    double size = cell;
    double cells = Math.ceil(width / size) * Math.ceil(height / size);
    if (cells > MAX_CELLS) {
      size *= Math.sqrt(cells / MAX_CELLS) * 1.0001;
    }
    job.cell = Math.max(1.0, size);
    job.originX = box.ll.x;
    job.originY = box.ll.y;
    job.cols = (int) Math.ceil(width / job.cell) + 1;
    job.rows = (int) Math.ceil(height / job.cell) + 1;
    double x1 = job.originX + job.cols * job.cell;
    double y1 = job.originY + job.rows * job.cell;
    job.area.addChain(
        new double[] {job.originX, job.originY, x1, job.originY, x1, y1, job.originX, y1});

    BoardOutline outline = board.getOutline();
    if (outline != null && outline.shapeCount() > 0) {
      List<FloatPoint[]> chains = new ArrayList<>();
      for (int i = 0; i < outline.shapeCount(); i++) {
        chains.add(outline.getShape(i).cornerApproxArr());
      }
      job.board = PourFillModel.polygon(chains);
      double edge =
          board.clearanceValue(outline.clearanceClassIndex(), clearanceClass, layer) + halfWidth;
      for (FloatPoint[] chain : chains) {
        cutChain(job, chain, edge);
      }
    }

    // A sorted set keeps the order of the cuts independent of hashing.
    Set<Item> items = new TreeSet<>();
    for (SearchTreeObject object : board.overlappingObjects(box, layer)) {
      if (object instanceof Item item
          && item.firstLayer() <= layer
          && layer <= item.lastLayer()
          && item.isTraceObstacle(netNumber)) {
        items.add(item);
      }
    }
    // The design rule check measures between the tile shapes of the items: polygons, octagons
    // around round pads and trace ends. The trace's own shape reaches up to its half width over
    // cos(22.5 degrees) from its centre line.
    double reach = halfWidth / Math.cos(Math.PI / 8);
    int holeClearance = Math.max(0, board.rules.getHoleClearance());
    for (Item item : items) {
      double clearance = board.clearanceValue(clearanceClass, item.clearanceClassIndex(), layer);
      for (int i = 0; i < item.tileShapeCount(); i++) {
        if (item.shapeLayer(i) == layer) {
          FloatPoint[] corners = item.getTileShape(i).cornerApproxArr();
          if (corners.length >= 3) {
            List<FloatPoint[]> chains = new ArrayList<>();
            chains.add(corners);
            job.addCutPolygon(PourFillModel.polygon(chains), false);
          }
          if (corners.length == 1) {
            job.addCapsule(
                corners[0].x, corners[0].y, corners[0].x, corners[0].y, clearance + reach, 0);
          } else {
            cutChain(job, corners, clearance + reach);
          }
        }
      }
      if (item instanceof DrillItem drill) {
        double drillRadius = drill.getPadstack() == null ? 0 : drill.getPadstack().getDrillRadius();
        if (drillRadius > 0) {
          FloatPoint center = drill.getCenter().toFloat();
          job.addCapsule(
              center.x,
              center.y,
              center.x,
              center.y,
              drillRadius + Math.max(clearance, holeClearance) + reach,
              0);
        }
      }
    }
    return new FreeSpaceRaster(job, PourFillModel.engine().fill(job));
  }

  /** Cuts everything closer than radius to the closed chain. */
  private static void cutChain(PourRasterJob job, FloatPoint[] chain, double radius) {
    for (int i = 0, j = chain.length - 1; i < chain.length; j = i++) {
      job.addCapsule(chain[j].x, chain[j].y, chain[i].x, chain[i].y, radius, 0);
    }
  }
}
