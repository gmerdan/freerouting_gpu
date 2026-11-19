package app.freerouting.autoroute.pipeline;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;

/**
 * Bounds the optimizer's worker threads by the heap. Each worker keeps its own deep copy of the
 * board, and as the worker routes in it, the copy's search trees and caches grow to roughly a third
 * of the routing heap (measured: about 140 MB per worker for a board routing in 450 MB). Starting
 * more workers than the heap holds makes the JVM claim all of its maximum heap and spend its time
 * collecting garbage, or fail.
 *
 * <p>The optimizer reads candidate results in candidate order, so the number of workers changes how
 * long a pass takes, not what it finds.
 */
final class OptimizerMemoryBudget {

  /** The share of the maximum heap the workers may fill together with the live data. */
  private static final double HEAP_SHARE = 0.7;

  /** A worker's copy, relative to the live heap of the routing job. */
  private static final double WORKER_SHARE = 0.4;

  private static final long MIN_WORKER_BYTES = 32L << 20;

  private OptimizerMemoryBudget() {}

  /**
   * The number of workers to start: at most {@code configured}, and no more than the heap holds.
   *
   * @param configured the configured number of optimizer threads
   * @return the number of workers, at least 1
   */
  static int workers(int configured) {
    long maxHeap = Runtime.getRuntime().maxMemory();
    long live = liveHeap();
    if (maxHeap == Long.MAX_VALUE || live <= 0) {
      return Math.max(1, configured);
    }
    return workers(configured, maxHeap, live);
  }

  /** The bound for a given maximum heap and live heap (bytes). */
  static int workers(int configured, long maxHeap, long live) {
    long perWorker = Math.max(MIN_WORKER_BYTES, (long) (live * WORKER_SHARE));
    long budget = (long) (maxHeap * HEAP_SHARE) - live;
    long byMemory = Math.max(1, budget / perWorker);
    return (int) Math.max(1, Math.min(configured, byMemory));
  }

  /**
   * The heap in use after the last garbage collection (the live data), or the heap in use now if
   * the JVM does not tell; 0 if neither is available (a stripped runtime).
   */
  static long liveHeap() {
    try {
      long afterGc = 0;
      for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
        if (pool.getType() != MemoryType.HEAP) {
          continue;
        }
        MemoryUsage usage = pool.getCollectionUsage();
        if (usage != null) {
          afterGc += usage.getUsed();
        }
      }
      if (afterGc > 0) {
        return afterGc;
      }
      return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    } catch (Throwable e) {
      return 0;
    }
  }
}
