package app.freerouting.autoroute.pipeline;

/**
 * Bounds the fallback attempts that run at the same time by the processors and the heap. Each
 * attempt routes a whole copy of the board, so it needs about as much heap as the job uses when
 * routing.
 */
final class FallbackMemoryBudget {

  private static final double HEAP_SHARE = 0.7;
  private static final long MIN_ATTEMPT_BYTES = 64L << 20;

  private FallbackMemoryBudget() {}

  /** The number of attempts to run at once: at most {@code wanted}, at least 1. */
  static int workers(int wanted) {
    int processors = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
    long maxHeap = Runtime.getRuntime().maxMemory();
    long live = OptimizerMemoryBudget.liveHeap();
    if (maxHeap == Long.MAX_VALUE || live <= 0) {
      return Math.max(1, Math.min(wanted, processors));
    }
    return workers(wanted, processors, maxHeap, live);
  }

  /** The bound for given processors, maximum heap and live heap (bytes). */
  static int workers(int wanted, int processors, long maxHeap, long live) {
    long perAttempt = Math.max(MIN_ATTEMPT_BYTES, live);
    long byMemory = Math.max(1, ((long) (maxHeap * HEAP_SHARE) - live) / perAttempt);
    return (int) Math.max(1, Math.min(Math.min(wanted, processors), byMemory));
  }
}
