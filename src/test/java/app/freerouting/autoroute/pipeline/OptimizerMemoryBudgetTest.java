package app.freerouting.autoroute.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class OptimizerMemoryBudgetTest {

  private static final long MB = 1L << 20;

  @Test
  void aLargeHeapKeepsTheConfiguredThreads() {
    assertEquals(23, OptimizerMemoryBudget.workers(23, 16_384 * MB, 450 * MB));
  }

  @Test
  void aSmallHeapLimitsTheWorkerCopies() {
    // 4 GB heap, 450 MB live: 0.7 * 4096 - 450 = 2417 MB for copies of 180 MB each
    assertEquals(13, OptimizerMemoryBudget.workers(23, 4_096 * MB, 450 * MB));
  }

  @Test
  void thereIsAlwaysOneWorker() {
    assertEquals(1, OptimizerMemoryBudget.workers(23, 512 * MB, 600 * MB));
    assertEquals(1, OptimizerMemoryBudget.workers(0, 16_384 * MB, 450 * MB));
  }

  @Test
  void smallBoardsUseAMinimumCopySize() {
    // 1 GB heap, 20 MB live: copies count as 32 MB, (0.7 * 1024 - 20) / 32 = 21
    assertEquals(21, OptimizerMemoryBudget.workers(23, 1_024 * MB, 20 * MB));
  }
}
