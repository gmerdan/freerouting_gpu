package app.freerouting.autoroute.plane;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;

/**
 * The reference engine of the KiCad pour model: rasterizes, labels and probes a {@link
 * PourRasterJob} on the CPU. All arithmetic is in double precision in a fixed order, so a GPU
 * engine that evaluates the same expressions (without fused multiply-adds) gets the same cells.
 */
final class JavaPourRasterEngine implements PourRasterEngine {

  private PourRasterJob job;
  private int words;
  private long[] fill;
  private long[] blocked;

  private int[] rowRunStart;
  private int[] runFrom;
  private int[] runTo;
  private int[] parent;

  // Diagnostics: the operation that last cleared the watched cell.
  private int watchCol = -1;
  private int watchRow = -1;
  private List<String> watch;
  private String[] capsuleLabels;
  private String[] polygonLabels;
  private String stage = "";

  @Override
  public Result run(PourRasterJob job) {
    rasterize(job);
    label();
    return probe();
  }

  /** Rasterizes the fill and the blocked cells only (diagnostics). */
  long[] rasterize(PourRasterJob job) {
    this.job = job;
    this.words = (job.cols + 63) >>> 6;
    this.fill = new long[words * job.rows];
    this.blocked = new long[words * job.rows];
    stage = "area border (minimum width)";
    scanInterior(fill, job.area, true);
    if (job.board != null) {
      long[] inside = new long[fill.length];
      scanInterior(inside, job.board, true);
      for (int i = 0; i < fill.length; i++) {
        if (watch != null && i == watchRow * words + (watchCol >>> 6)) {
          long bit = 1L << (watchCol & 63);
          if ((fill[i] & bit) != 0 && (inside[i] & bit) == 0) {
            watch.add("board outline");
          }
        }
        fill[i] &= inside[i];
      }
    }
    for (int k = 0; k < job.cutPolygonCount; k++) {
      stage = polygonLabels != null ? polygonLabels[k] : "";
      if (job.cutPolygonMarks[k]) {
        scanInterior(blocked, job.cutPolygons[k], true);
      }
      scanInterior(fill, job.cutPolygons[k], false);
    }
    double[] c = job.capsules;
    for (int k = 0; k < job.capsuleCount; k++) {
      stage = capsuleLabels != null ? capsuleLabels[k] : "";
      int b = k * 6;
      cutCapsule(c[b], c[b + 1], c[b + 2], c[b + 3], c[b + 4], c[b + 5]);
    }
    return fill;
  }

  /** Watches a cell during rasterize: which labelled operation cleared it. */
  void watch(int col, int row, List<String> out, String[] capsuleLabels, String[] polygonLabels) {
    this.watchCol = col;
    this.watchRow = row;
    this.watch = out;
    this.capsuleLabels = capsuleLabels;
    this.polygonLabels = polygonLabels;
  }

  boolean get(int col, int row) {
    return (fill[row * words + (col >>> 6)] & (1L << (col & 63))) != 0;
  }

  // ------------------------------------------------------------------------------------------
  // Grid

  private double cx(int col) {
    return job.originX + (col + 0.5) * job.cell;
  }

  private double cy(int row) {
    return job.originY + (row + 0.5) * job.cell;
  }

  /** The first column whose center is at or right of x. */
  private int colFrom(double x) {
    return Math.max(0, (int) Math.ceil((x - job.originX) / job.cell - 0.5));
  }

  /** The last column whose center is at or left of x. */
  private int colTo(double x) {
    return Math.min(job.cols - 1, (int) Math.floor((x - job.originX) / job.cell - 0.5));
  }

  private int rowFrom(double y) {
    return Math.max(0, (int) Math.ceil((y - job.originY) / job.cell - 0.5));
  }

  private int rowTo(double y) {
    return Math.min(job.rows - 1, (int) Math.floor((y - job.originY) / job.cell - 0.5));
  }

  private void clearCell(int col, int row) {
    if (watch != null && col == watchCol && row == watchRow && get(col, row)) {
      watch.add(stage);
    }
    fill[row * words + (col >>> 6)] &= ~(1L << (col & 63));
  }

  private void setRange(long[] target, int row, int from, int to, boolean value) {
    for (int col = from; col <= to; col++) {
      int index = row * words + (col >>> 6);
      if (value) {
        target[index] |= 1L << (col & 63);
      } else {
        if (target == fill && watch != null && row == watchRow && col == watchCol) {
          if ((target[index] & (1L << (col & 63))) != 0) {
            watch.add(stage);
          }
        }
        target[index] &= ~(1L << (col & 63));
      }
    }
  }

  // ------------------------------------------------------------------------------------------
  // Shapes

  /** Sets or clears the cells whose center is inside the polygon (even-odd). */
  private void scanInterior(long[] target, PourRasterJob.Polygon polygon, boolean value) {
    double minY = Double.MAX_VALUE;
    double maxY = -Double.MAX_VALUE;
    for (int i = 0; i < polygon.points; i++) {
      minY = Math.min(minY, polygon.xy[2 * i + 1]);
      maxY = Math.max(maxY, polygon.xy[2 * i + 1]);
    }
    double[] crossings = new double[16];
    for (int row = rowFrom(minY); row <= rowTo(maxY); row++) {
      double y = cy(row);
      int count = 0;
      for (int chain = 0; chain < polygon.chains(); chain++) {
        int first = polygon.chainStart[chain];
        int last = polygon.chainStart[chain + 1] - 1;
        for (int i = first, j = last; i <= last; j = i++) {
          double ay = polygon.xy[2 * j + 1];
          double by = polygon.xy[2 * i + 1];
          if ((ay > y) != (by > y)) {
            double ax = polygon.xy[2 * j];
            double bx = polygon.xy[2 * i];
            if (count == crossings.length) {
              crossings = Arrays.copyOf(crossings, count * 2);
            }
            crossings[count++] = ax + (y - ay) * (bx - ax) / (by - ay);
          }
        }
      }
      Arrays.sort(crossings, 0, count);
      for (int k = 0; k + 1 < count; k += 2) {
        int from = colFrom(crossings[k]);
        int to = colTo(crossings[k + 1]);
        if (from <= to) {
          setRange(target, row, from, to, value);
        }
      }
    }
  }

  /**
   * Clears the cells whose center is closer than radius to the segment a-b, and marks blocked those
   * closer than mark.
   */
  private void cutCapsule(double ax, double ay, double bx, double by, double radius, double mark) {
    double radiusSq = radius * radius;
    double markSq = mark * mark;
    int rowFrom = rowFrom(Math.min(ay, by) - radius);
    int rowTo = rowTo(Math.max(ay, by) + radius);
    for (int row = rowFrom; row <= rowTo; row++) {
      double y = cy(row);
      double[] span = capsuleSpan(ax, ay, bx, by, radius, y);
      if (span == null) {
        continue;
      }
      int from = Math.max(0, colFrom(span[0]) - 1);
      int to = Math.min(job.cols - 1, colTo(span[1]) + 1);
      for (int col = from; col <= to; col++) {
        double distanceSq = segmentDistanceSq(cx(col), y, ax, ay, bx, by);
        if (distanceSq < radiusSq) {
          if (get(col, row)) {
            clearCell(col, row);
          }
          if (mark > 0 && distanceSq < markSq) {
            blocked[row * words + (col >>> 6)] |= 1L << (col & 63);
          }
        }
      }
    }
  }

  /**
   * The x range of the points of the line at height y within radius of the segment a-b, or null.
   * The capsule is convex, so the ends of the range lie on its border: on the circle around an end
   * of the segment, or on one of the two sides parallel to it.
   */
  static double[] capsuleSpan(double ax, double ay, double bx, double by, double radius, double y) {
    double min = Double.MAX_VALUE;
    double max = -Double.MAX_VALUE;
    for (int end = 0; end < 2; end++) {
      double px = end == 0 ? ax : bx;
      double py = end == 0 ? ay : by;
      double dy = y - py;
      if (Math.abs(dy) < radius) {
        double half = Math.sqrt(radius * radius - dy * dy);
        min = Math.min(min, px - half);
        max = Math.max(max, px + half);
      }
    }
    double dx = bx - ax;
    double dy = by - ay;
    double length = Math.sqrt(dx * dx + dy * dy);
    if (length > 0 && dy != 0) {
      double nx = -dy / length * radius;
      double ny = dx / length * radius;
      for (int side = -1; side <= 1; side += 2) {
        double sx = ax + side * nx;
        double sy = ay + side * ny;
        double t = (y - sy) / dy;
        if (t >= 0 && t <= 1) {
          double x = sx + t * dx;
          min = Math.min(min, x);
          max = Math.max(max, x);
        }
      }
    }
    return min <= max ? new double[] {min, max} : null;
  }

  static double segmentDistanceSq(
      double px, double py, double ax, double ay, double bx, double by) {
    double dx = bx - ax;
    double dy = by - ay;
    double lengthSq = dx * dx + dy * dy;
    double t = lengthSq > 0 ? ((px - ax) * dx + (py - ay) * dy) / lengthSq : 0;
    if (t < 0) {
      t = 0;
    } else if (t > 1) {
      t = 1;
    }
    double qx = ax + t * dx - px;
    double qy = ay + t * dy - py;
    return qx * qx + qy * qy;
  }

  // ------------------------------------------------------------------------------------------
  // Components: runs of fill cells per row, joined by union-find (4-connectivity)

  private void label() {
    int rows = job.rows;
    rowRunStart = new int[rows + 1];
    int capacity = Math.max(16, rows * 2);
    runFrom = new int[capacity];
    runTo = new int[capacity];
    int count = 0;
    for (int row = 0; row < rows; row++) {
      rowRunStart[row] = count;
      int col = 0;
      while (col < job.cols) {
        int start = nextSet(row, col);
        if (start < 0) {
          break;
        }
        int end = nextClear(row, start);
        if (count == runFrom.length) {
          runFrom = Arrays.copyOf(runFrom, count * 2);
          runTo = Arrays.copyOf(runTo, count * 2);
        }
        runFrom[count] = start;
        runTo[count] = end - 1;
        count++;
        col = end;
      }
    }
    rowRunStart[rows] = count;
    parent = new int[count];
    for (int i = 0; i < count; i++) {
      parent[i] = i;
    }
    for (int row = 1; row < rows; row++) {
      int above = rowRunStart[row - 1];
      int aboveEnd = rowRunStart[row];
      for (int run = rowRunStart[row]; run < rowRunStart[row + 1]; run++) {
        while (above < aboveEnd && runTo[above] < runFrom[run]) {
          above++;
        }
        for (int k = above; k < aboveEnd && runFrom[k] <= runTo[run]; k++) {
          union(run, k);
        }
      }
    }
  }

  private int nextSet(int row, int from) {
    int base = row * words;
    int word = from >>> 6;
    long bits = fill[base + word] & (-1L << (from & 63));
    while (true) {
      if (bits != 0) {
        int col = (word << 6) + Long.numberOfTrailingZeros(bits);
        return col < job.cols ? col : -1;
      }
      word++;
      if (word >= words) {
        return -1;
      }
      bits = fill[base + word];
    }
  }

  private int nextClear(int row, int from) {
    int base = row * words;
    int word = from >>> 6;
    long bits = ~fill[base + word] & (-1L << (from & 63));
    while (true) {
      if (bits != 0) {
        return Math.min(job.cols, (word << 6) + Long.numberOfTrailingZeros(bits));
      }
      word++;
      if (word >= words) {
        return job.cols;
      }
      bits = ~fill[base + word];
    }
  }

  private int find(int run) {
    int root = run;
    while (parent[root] != root) {
      root = parent[root];
    }
    while (parent[run] != root) {
      int next = parent[run];
      parent[run] = root;
      run = next;
    }
    return root;
  }

  /** Joins two runs; the root is always the first run in row order. */
  private void union(int a, int b) {
    int rootA = find(a);
    int rootB = find(b);
    if (rootA < rootB) {
      parent[rootB] = rootA;
    } else if (rootB < rootA) {
      parent[rootA] = rootB;
    }
  }

  /** The row of a run. */
  private int rowOfRun(int run) {
    int low = 0;
    int high = job.rows - 1;
    while (low < high) {
      int mid = (low + high + 1) >>> 1;
      if (rowRunStart[mid] <= run) {
        low = mid;
      } else {
        high = mid - 1;
      }
    }
    return low;
  }

  /** The root run of the component of a fill cell, or -1. */
  private int rootAt(int col, int row) {
    if (!get(col, row)) {
      return -1;
    }
    int low = rowRunStart[row];
    int high = rowRunStart[row + 1] - 1;
    while (low <= high) {
      int mid = (low + high) >>> 1;
      if (runTo[mid] < col) {
        low = mid + 1;
      } else if (runFrom[mid] > col) {
        high = mid - 1;
      } else {
        return find(mid);
      }
    }
    return -1;
  }

  // ------------------------------------------------------------------------------------------
  // Probes

  private Result probe() {
    List<TreeSet<Integer>> roots = new ArrayList<>();
    for (int i = 0; i < job.contactCount; i++) {
      roots.add(new TreeSet<>());
    }
    double[] p = job.probes;
    for (int k = 0; k < job.probeCount; k++) {
      TreeSet<Integer> out = roots.get(job.probeOwners[k]);
      int b = k * 12;
      switch (job.probeKinds[k]) {
        case PourRasterJob.PROBE_CAPSULE ->
            probeCapsule(p[b], p[b + 1], p[b + 2], p[b + 3], p[b + 4], out);
        case PourRasterJob.PROBE_INTERIOR -> probeInterior(job.probePolygons[k], out);
        case PourRasterJob.PROBE_SPOKE -> {
          if (!anyBlocked(p[b + 6], p[b + 7], p[b + 8], p[b + 9], p[b + 10])) {
            probeCapsule(p[b], p[b + 1], p[b + 2], p[b + 3], p[b + 4], out);
          }
        }
        default -> throw new IllegalStateException("unknown probe kind");
      }
    }
    // components by their first cell; kept runs: those of the reached components
    boolean[] keptRoot = new boolean[parent.length];
    int[][] components = new int[job.contactCount][];
    for (int i = 0; i < job.contactCount; i++) {
      TreeSet<Integer> cells = new TreeSet<>();
      for (int root : roots.get(i)) {
        keptRoot[root] = true;
        cells.add(rowOfRun(root) * job.cols + runFrom[root]);
      }
      components[i] = cells.stream().mapToInt(Integer::intValue).toArray();
    }
    int[] keptRowStart = new int[job.rows + 1];
    int[] from = new int[Math.max(16, runFrom.length)];
    int[] to = new int[from.length];
    int count = 0;
    for (int row = 0; row < job.rows; row++) {
      keptRowStart[row] = count;
      for (int run = rowRunStart[row]; run < rowRunStart[row + 1]; run++) {
        if (keptRoot[find(run)]) {
          from[count] = runFrom[run];
          to[count] = runTo[run];
          count++;
        }
      }
    }
    keptRowStart[job.rows] = count;
    return new Result(
        components, keptRowStart, Arrays.copyOf(from, count), Arrays.copyOf(to, count));
  }

  private void probeCapsule(
      double ax, double ay, double bx, double by, double radius, TreeSet<Integer> out) {
    double radiusSq = radius * radius;
    int rowFrom = rowFrom(Math.min(ay, by) - radius);
    int rowTo = rowTo(Math.max(ay, by) + radius);
    for (int row = rowFrom; row <= rowTo; row++) {
      double y = cy(row);
      double[] span = capsuleSpan(ax, ay, bx, by, radius, y);
      if (span == null) {
        continue;
      }
      int from = Math.max(0, colFrom(span[0]) - 1);
      int to = Math.min(job.cols - 1, colTo(span[1]) + 1);
      for (int col = from; col <= to; col++) {
        if (get(col, row) && segmentDistanceSq(cx(col), y, ax, ay, bx, by) <= radiusSq) {
          int root = rootAt(col, row);
          if (root >= 0) {
            out.add(root);
          }
        }
      }
    }
  }

  private void probeInterior(PourRasterJob.Polygon polygon, TreeSet<Integer> out) {
    double minX = Double.MAX_VALUE;
    double minY = Double.MAX_VALUE;
    double maxX = -Double.MAX_VALUE;
    double maxY = -Double.MAX_VALUE;
    for (int i = 0; i < polygon.points; i++) {
      minX = Math.min(minX, polygon.xy[2 * i]);
      maxX = Math.max(maxX, polygon.xy[2 * i]);
      minY = Math.min(minY, polygon.xy[2 * i + 1]);
      maxY = Math.max(maxY, polygon.xy[2 * i + 1]);
    }
    for (int row = rowFrom(minY); row <= rowTo(maxY); row++) {
      for (int col = colFrom(minX); col <= colTo(maxX); col++) {
        if (get(col, row) && inside(polygon, cx(col), cy(row))) {
          int root = rootAt(col, row);
          if (root >= 0) {
            out.add(root);
          }
        }
      }
    }
  }

  private static boolean inside(PourRasterJob.Polygon polygon, double x, double y) {
    boolean result = false;
    for (int chain = 0; chain < polygon.chains(); chain++) {
      int first = polygon.chainStart[chain];
      int last = polygon.chainStart[chain + 1] - 1;
      for (int i = first, j = last; i <= last; j = i++) {
        double ax = polygon.xy[2 * j];
        double ay = polygon.xy[2 * j + 1];
        double bx = polygon.xy[2 * i];
        double by = polygon.xy[2 * i + 1];
        if ((ay > y) != (by > y) && x < (bx - ax) * (y - ay) / (by - ay) + ax) {
          result = !result;
        }
      }
    }
    return result;
  }

  /** Whether a blocked cell lies within radius of the segment a-b. */
  private boolean anyBlocked(double ax, double ay, double bx, double by, double radius) {
    double radiusSq = radius * radius;
    int rowFrom = rowFrom(Math.min(ay, by) - radius);
    int rowTo = rowTo(Math.max(ay, by) + radius);
    for (int row = rowFrom; row <= rowTo; row++) {
      double y = cy(row);
      double[] span = capsuleSpan(ax, ay, bx, by, radius, y);
      if (span == null) {
        continue;
      }
      int from = Math.max(0, colFrom(span[0]) - 1);
      int to = Math.min(job.cols - 1, colTo(span[1]) + 1);
      for (int col = from; col <= to; col++) {
        if ((blocked[row * words + (col >>> 6)] & (1L << (col & 63))) != 0
            && segmentDistanceSq(cx(col), y, ax, ay, bx, by) <= radiusSq) {
          return true;
        }
      }
    }
    return false;
  }
}
