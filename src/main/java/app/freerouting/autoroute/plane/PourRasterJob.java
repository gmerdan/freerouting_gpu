package app.freerouting.autoroute.plane;

import java.util.Arrays;

/**
 * Everything the raster stage of the KiCad pour model needs, as plain numbers, so that a CPU or a
 * GPU engine can execute it ({@link PourRasterEngine}).
 *
 * <p>The fill is the set of grid cells whose center lies inside the pour outline and inside the
 * board outline (both even-odd), less every cut: a cell is cut if its center is closer than a
 * capsule's radius to the capsule's segment, or inside a cut polygon. A cut may also mark cells as
 * blocked (closer than the clearance to copper of another net): those closer than its mark radius,
 * or inside it for a polygon. Cuts and marks commute, so an engine may apply them in any order.
 *
 * <p>Then the fill is split into 4-connected components, and each contact of the pour collects the
 * components its probes reach: a capsule probe takes the components of the fill cells within its
 * radius of its segment (borders included), an interior probe those of the fill cells inside its
 * polygon, and a spoke probe acts as a capsule probe unless a blocked cell lies within the spoke's
 * half width of its check segment.
 *
 * <p>Polygons are flat arrays of chains: chain {@code k} has the points {@code (xy[2i], xy[2i+1])}
 * for {@code chainStart[k] <= i < chainStart[k + 1]}.
 */
final class PourRasterJob {

  /** A probe that takes the components within its radius of its segment. */
  static final int PROBE_CAPSULE = 0;

  /** A probe that takes the components inside its polygon. */
  static final int PROBE_INTERIOR = 1;

  /** A capsule probe that counts only if no blocked cell lies near its check segment. */
  static final int PROBE_SPOKE = 2;

  double originX;
  double originY;
  double cell;
  int cols;
  int rows;

  /** Polygons, as flat chains (see the class comment). */
  static final class Polygon {
    double[] xy = new double[16];
    int[] chainStart = {0};
    int points;

    void addChain(double[] chainXy) {
      ensure(points + chainXy.length / 2);
      System.arraycopy(chainXy, 0, xy, points * 2, chainXy.length);
      points += chainXy.length / 2;
      chainStart = Arrays.copyOf(chainStart, chainStart.length + 1);
      chainStart[chainStart.length - 1] = points;
    }

    int chains() {
      return chainStart.length - 1;
    }

    private void ensure(int pointCount) {
      if (pointCount * 2 > xy.length) {
        xy = Arrays.copyOf(xy, Math.max(pointCount * 2, xy.length * 2));
      }
    }
  }

  /** The pour outline. */
  final Polygon area = new Polygon();

  /** The board outline, or null to skip the clip. */
  Polygon board;

  /** Cut capsules: ax, ay, bx, by, radius, mark radius (0: no mark). */
  double[] capsules = new double[6 * 64];

  int capsuleCount;

  /** Cut polygons and whether each marks its interior blocked. */
  Polygon[] cutPolygons = new Polygon[8];

  boolean[] cutPolygonMarks = new boolean[8];
  int cutPolygonCount;

  /** Probes: owner contact, kind, segment ax, ay, bx, by, radius, check ax, ay, bx, by, radius. */
  double[] probes = new double[12 * 32];

  int[] probeOwners = new int[32];
  int[] probeKinds = new int[32];
  Polygon[] probePolygons = new Polygon[32];
  int probeCount;

  /** The number of contacts the probes belong to. */
  int contactCount;

  void addCapsule(double ax, double ay, double bx, double by, double radius, double mark) {
    if (radius <= 0) {
      return;
    }
    if ((capsuleCount + 1) * 6 > capsules.length) {
      capsules = Arrays.copyOf(capsules, capsules.length * 2);
    }
    int base = capsuleCount * 6;
    capsules[base] = ax;
    capsules[base + 1] = ay;
    capsules[base + 2] = bx;
    capsules[base + 3] = by;
    capsules[base + 4] = radius;
    capsules[base + 5] = mark;
    capsuleCount++;
  }

  void addCutPolygon(Polygon polygon, boolean mark) {
    if (cutPolygonCount == cutPolygons.length) {
      cutPolygons = Arrays.copyOf(cutPolygons, cutPolygonCount * 2);
      cutPolygonMarks = Arrays.copyOf(cutPolygonMarks, cutPolygonCount * 2);
    }
    cutPolygons[cutPolygonCount] = polygon;
    cutPolygonMarks[cutPolygonCount] = mark;
    cutPolygonCount++;
  }

  private int newProbe(int owner, int kind) {
    if (probeCount == probeOwners.length) {
      int capacity = probeCount * 2;
      probes = Arrays.copyOf(probes, capacity * 12);
      probeOwners = Arrays.copyOf(probeOwners, capacity);
      probeKinds = Arrays.copyOf(probeKinds, capacity);
      probePolygons = Arrays.copyOf(probePolygons, capacity);
    }
    probeOwners[probeCount] = owner;
    probeKinds[probeCount] = kind;
    return probeCount++;
  }

  void addCapsuleProbe(int owner, double ax, double ay, double bx, double by, double radius) {
    int index = newProbe(owner, PROBE_CAPSULE);
    setSegment(index, 0, ax, ay, bx, by, radius);
  }

  void addInteriorProbe(int owner, Polygon polygon) {
    int index = newProbe(owner, PROBE_INTERIOR);
    probePolygons[index] = polygon;
  }

  void addSpokeProbe(
      int owner,
      double[] check,
      double checkRadius,
      double ax,
      double ay,
      double bx,
      double by,
      double radius) {
    int index = newProbe(owner, PROBE_SPOKE);
    setSegment(index, 0, ax, ay, bx, by, radius);
    setSegment(index, 6, check[0], check[1], check[2], check[3], checkRadius);
  }

  private void setSegment(
      int index, int offset, double ax, double ay, double bx, double by, double radius) {
    int base = index * 12 + offset;
    probes[base] = ax;
    probes[base + 1] = ay;
    probes[base + 2] = bx;
    probes[base + 3] = by;
    probes[base + 4] = radius;
  }
}
