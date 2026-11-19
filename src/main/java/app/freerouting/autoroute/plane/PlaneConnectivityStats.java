package app.freerouting.autoroute.plane;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Process-wide counters of the pour (plane) connectivity analysis: how often a conduction area is
 * analysed, how long it takes and how many raster cells it covers. Diagnostic only: the counters
 * never influence routing.
 */
public final class PlaneConnectivityStats {

  private static final AtomicLong EVALUATIONS = new AtomicLong();
  private static final AtomicLong NANOS = new AtomicLong();
  private static final AtomicLong CELLS = new AtomicLong();
  private static final AtomicLong CACHE_HITS = new AtomicLong();
  private static final AtomicLong BUILD_NANOS = new AtomicLong();
  private static final AtomicLong ENGINE_NANOS = new AtomicLong();
  private static final AtomicLong JOB_CACHE_HITS = new AtomicLong();

  private PlaneConnectivityStats() {}

  /** Records one analysis of a conduction area. */
  public static void recordEvaluation(long nanos, long cells) {
    EVALUATIONS.incrementAndGet();
    NANOS.addAndGet(nanos);
    CELLS.addAndGet(cells);
  }

  /** Records the split of a KiCad pour model evaluation: gathering geometry, then the engine. */
  public static void recordPourStages(long buildNanos, long engineNanos) {
    BUILD_NANOS.addAndGet(buildNanos);
    ENGINE_NANOS.addAndGet(engineNanos);
  }

  /** Records a KiCad pour model job answered from the shared result cache. */
  public static void recordJobCacheHit() {
    JOB_CACHE_HITS.incrementAndGet();
  }

  /** Records a request answered from the cache. */
  public static void recordCacheHit() {
    CACHE_HITS.incrementAndGet();
  }

  /** The number of analyses so far. */
  public static long evaluations() {
    return EVALUATIONS.get();
  }

  /** A one-line summary for the log. */
  public static String summary() {
    long evaluations = EVALUATIONS.get();
    return String.format(
        Locale.US,
        "Plane connectivity: %d evaluations in %.2f seconds (%.1f ms each, %.1f M cells in total),"
            + " %d cache hits; KiCad model: %.2f s gathering geometry, %.2f s in the engine,"
            + " %d jobs answered from the shared cache.",
        evaluations,
        NANOS.get() / 1e9,
        evaluations == 0 ? 0.0 : NANOS.get() / 1e6 / evaluations,
        CELLS.get() / 1e6,
        CACHE_HITS.get(),
        BUILD_NANOS.get() / 1e9,
        ENGINE_NANOS.get() / 1e9,
        JOB_CACHE_HITS.get());
  }
}
