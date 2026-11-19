package app.freerouting.autoroute.plane;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Results of pour raster jobs by the content of the job, shared by every board of the process.
 *
 * <p>A job holds every number its result depends on (the grid, the outline, the cuts, the probes),
 * and its engines are exact, so equal jobs have equal results. The optimizer's workers each route
 * in their own copy of the board and undo most of what they try: the same pour states recur, in one
 * copy after an undo and across copies. The key is a 128-bit hash of the job; a collision is far
 * less likely than a hardware fault.
 */
final class PourResultCache {

  /** The memory the cached results may hold, in bytes. */
  private static final long MAX_BYTES = 256L << 20;

  private record Key(long high, long low) {}

  private static final LinkedHashMap<Key, PourRasterEngine.Result> RESULTS =
      new LinkedHashMap<>(256, 0.75f, true);

  private static long bytes;

  private PourResultCache() {}

  /** The key of a job. */
  static Object keyOf(PourRasterJob job) {
    Hasher h = new Hasher();
    h.add(job.originX).add(job.originY).add(job.cell).add(job.cols).add(job.rows);
    h.add(job.area);
    if (job.board != null) {
      h.add(1).add(job.board);
    } else {
      h.add(0);
    }
    h.add(job.capsuleCount);
    for (int i = 0; i < job.capsuleCount * 6; i++) {
      h.add(job.capsules[i]);
    }
    h.add(job.cutPolygonCount);
    for (int k = 0; k < job.cutPolygonCount; k++) {
      h.add(job.cutPolygonMarks[k] ? 1 : 0).add(job.cutPolygons[k]);
    }
    h.add(job.contactCount).add(job.probeCount);
    for (int k = 0; k < job.probeCount; k++) {
      h.add(job.probeOwners[k]).add(job.probeKinds[k]);
      for (int i = 0; i < 12; i++) {
        h.add(job.probes[k * 12 + i]);
      }
      if (job.probeKinds[k] == PourRasterJob.PROBE_INTERIOR) {
        h.add(job.probePolygons[k]);
      }
    }
    return new Key(h.high, h.low);
  }

  /** The cached result of a job with this key, or null. */
  static synchronized PourRasterEngine.Result get(Object key) {
    return RESULTS.get(key);
  }

  /** Caches a result, evicting the least recently used ones beyond the memory bound. */
  static synchronized void put(Object key, PourRasterEngine.Result result) {
    long size = sizeOf(result);
    if (size > MAX_BYTES / 4 || RESULTS.containsKey(key)) {
      return;
    }
    RESULTS.put((Key) key, result);
    bytes += size;
    Iterator<Map.Entry<Key, PourRasterEngine.Result>> oldest = RESULTS.entrySet().iterator();
    while (bytes > MAX_BYTES && oldest.hasNext()) {
      bytes -= sizeOf(oldest.next().getValue());
      oldest.remove();
    }
  }

  private static long sizeOf(PourRasterEngine.Result result) {
    long size = 64L + 4L * (result.keptRowStart().length + 2L * result.keptFrom().length);
    for (int[] components : result.contactComponents()) {
      size += 16L + 4L * components.length;
    }
    return size;
  }

  /** Two independent 64-bit mixes of the job's numbers. */
  private static final class Hasher {
    long high = 0x9E3779B97F4A7C15L;
    long low = 0xC2B2AE3D27D4EB4FL;

    Hasher add(long value) {
      high = Long.rotateLeft((high ^ value) * 0x9E3779B97F4A7C15L, 31) + 0x632BE59BD9B4E019L;
      low = Long.rotateLeft((low + value) * 0xC2B2AE3D27D4EB4FL, 27) ^ 0x85EBCA77C2B2AE63L;
      return this;
    }

    Hasher add(double value) {
      return add(Double.doubleToRawLongBits(value));
    }

    Hasher add(PourRasterJob.Polygon polygon) {
      add(polygon.points).add(polygon.chains());
      for (int i = 0; i <= polygon.chains(); i++) {
        add(polygon.chainStart[i]);
      }
      for (int i = 0; i < polygon.points * 2; i++) {
        add(polygon.xy[i]);
      }
      return this;
    }
  }
}
