package app.freerouting.autoroute.global;

import app.freerouting.autoroute.plane.FreeSpaceRaster;
import app.freerouting.board.facade.BasicBoard;
import app.freerouting.board.model.structure.BoardOutline;
import app.freerouting.geometry.planar.IntBox;
import app.freerouting.geometry.planar.IntPoint;
import app.freerouting.rules.NetClass;
import app.freerouting.settings.RouterSettings;

/**
 * The G-cell grid of the global router: square cells a few routing pitches wide over the board, per
 * layer, and the number of tracks that can cross each cell edge. Nodes are numbered {@code (layer *
 * rows + row) * cols + col}; an edge is numbered by the node at its lower left end.
 */
public final class GlobalGrid {

  /** The number of layers (all board layers; see {@link #active}). */
  public final int layers;

  /** The number of cell columns. */
  public final int cols;

  /** The number of cell rows. */
  public final int rows;

  /** The x of the left border of the grid. */
  public final double originX;

  /** The y of the lower border of the grid. */
  public final double originY;

  /** The cell size (board units). */
  public final double size;

  /** Per layer, whether traces may be routed on it. */
  final boolean[] active;

  /** Tracks that can cross from node n to the node east of it, per node. */
  final int[] capEast;

  /** Tracks that can cross from node n to the node north of it, per node. */
  final int[] capNorth;

  GlobalGrid(
      int layers,
      int cols,
      int rows,
      double originX,
      double originY,
      double size,
      boolean[] active,
      int[] capEast,
      int[] capNorth) {
    this.layers = layers;
    this.cols = cols;
    this.rows = rows;
    this.originX = originX;
    this.originY = originY;
    this.size = size;
    this.active = active;
    this.capEast = capEast;
    this.capNorth = capNorth;
  }

  int node(int layer, int col, int row) {
    return (layer * rows + row) * cols + col;
  }

  int nodeCount() {
    return layers * rows * cols;
  }

  /** The column of the cell holding x, clamped to the grid. */
  int col(double x) {
    return Math.clamp((long) Math.floor((x - originX) / size), 0, cols - 1);
  }

  /** The row of the cell holding y, clamped to the grid. */
  int row(double y) {
    return Math.clamp((long) Math.floor((y - originY) / size), 0, rows - 1);
  }

  /** Whether traces may be routed on the layer. */
  public boolean isActive(int layer) {
    return active[layer];
  }

  /**
   * Builds the grid of a board. The cells are {@code tracksPerCell} pitches (default trace width
   * plus clearance) of the widest layer; the capacity of a cell edge is the number of tracks the
   * free space of the layer lets cross it, counted on a raster of {@code rasterPerCell} cells per
   * G-cell side.
   */
  public static GlobalGrid build(
      BasicBoard board, RouterSettings settings, int tracksPerCell, int rasterPerCell) {
    int layers = board.getLayerCount();
    NetClass netClass = board.rules.getDefaultNetClass();
    int clearanceClass = netClass.getTraceClearanceClass();
    boolean[] active = new boolean[layers];
    double[] halfWidth = new double[layers];
    double[] pitch = new double[layers];
    double maxPitch = 1;
    for (int layer = 0; layer < layers; layer++) {
      active[layer] = board.layerStructure.layers[layer].isSignal && settings.getLayerActive(layer);
      halfWidth[layer] = netClass.getTraceHalfWidth(layer);
      pitch[layer] =
          2 * halfWidth[layer] + board.clearanceValue(clearanceClass, clearanceClass, layer);
      if (active[layer]) {
        maxPitch = Math.max(maxPitch, pitch[layer]);
      }
    }
    double size = Math.ceil(tracksPerCell * maxPitch);
    BoardOutline outline = board.getOutline();
    IntBox bounds =
        outline != null && outline.shapeCount() > 0
            ? outline.boundingBox()
            : board.getBoundingBox();
    int cols = Math.max(1, (int) Math.ceil(bounds.width() / size));
    int rows = Math.max(1, (int) Math.ceil(bounds.height() / size));
    IntBox box =
        new IntBox(
            bounds.ll,
            new IntPoint(
                (int) Math.ceil(bounds.ll.x + cols * size),
                (int) Math.ceil(bounds.ll.y + rows * size)));
    int nodes = layers * rows * cols;
    int[] capEast = new int[nodes];
    int[] capNorth = new int[nodes];
    for (int layer = 0; layer < layers; layer++) {
      if (!active[layer]) {
        continue;
      }
      FreeSpaceRaster raster =
          FreeSpaceRaster.build(
              board, layer, box, size / rasterPerCell, halfWidth[layer], clearanceClass);
      for (int row = 0; row < rows; row++) {
        for (int col = 0; col < cols; col++) {
          int node = (layer * rows + row) * cols + col;
          double x0 = bounds.ll.x + col * size;
          double y0 = bounds.ll.y + row * size;
          if (col + 1 < cols) {
            capEast[node] = tracksAcrossVertical(raster, x0 + size, y0, y0 + size, pitch[layer]);
          }
          if (row + 1 < rows) {
            capNorth[node] = tracksAcrossHorizontal(raster, y0 + size, x0, x0 + size, pitch[layer]);
          }
        }
      }
    }
    return new GlobalGrid(
        layers, cols, rows, bounds.ll.x, bounds.ll.y, size, active, capEast, capNorth);
  }

  /** The tracks that can cross the vertical line x between y0 and y1. */
  private static int tracksAcrossVertical(
      FreeSpaceRaster raster, double x, double y0, double y1, double pitch) {
    int col = (int) Math.round((x - raster.originX) / raster.cell - 0.5);
    int first = (int) Math.ceil((y0 - raster.originY) / raster.cell - 0.5);
    int last = (int) Math.ceil((y1 - raster.originY) / raster.cell - 0.5) - 1;
    int tracks = 0;
    int run = 0;
    for (int row = first; row <= last + 1; row++) {
      if (row <= last && raster.isFree(col, row)) {
        run++;
      } else if (run > 0) {
        tracks += tracksInRun(run, raster.cell, pitch);
        run = 0;
      }
    }
    return tracks;
  }

  /** The tracks that can cross the horizontal line y between x0 and x1. */
  private static int tracksAcrossHorizontal(
      FreeSpaceRaster raster, double y, double x0, double x1, double pitch) {
    int row = (int) Math.round((y - raster.originY) / raster.cell - 0.5);
    int first = (int) Math.ceil((x0 - raster.originX) / raster.cell - 0.5);
    int last = (int) Math.ceil((x1 - raster.originX) / raster.cell - 0.5) - 1;
    int tracks = 0;
    int run = 0;
    for (int col = first; col <= last + 1; col++) {
      if (col <= last && raster.isFree(col, row)) {
        run++;
      } else if (run > 0) {
        tracks += tracksInRun(run, raster.cell, pitch);
        run = 0;
      }
    }
    return tracks;
  }

  /**
   * The centre lines that fit, a pitch apart, on a free run of cells: one at its first cell and one
   * per further pitch.
   */
  private static int tracksInRun(int cells, double cell, double pitch) {
    return 1 + (int) Math.floor((cells - 1) * cell / pitch);
  }
}
