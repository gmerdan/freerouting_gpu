package app.freerouting.autoroute.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class FallbackMemoryBudgetTest {

  private static final long MB = 1L << 20;

  @Test
  void allAlternativesRunWhenProcessorsAndHeapAllow() {
    assertEquals(5, FallbackMemoryBudget.workers(5, 23, 16_384 * MB, 500 * MB));
  }

  @Test
  void eachAttemptNeedsAboutTheJobsLiveHeap() {
    // 2 GB heap, 500 MB live: (0.7 * 2048 - 500) / 500 = 1.8, so one attempt at a time
    assertEquals(1, FallbackMemoryBudget.workers(5, 23, 2_048 * MB, 500 * MB));
    // 6 GB heap: (0.7 * 6144 - 500) / 500 = 7.6, so all five
    assertEquals(5, FallbackMemoryBudget.workers(5, 23, 6_144 * MB, 500 * MB));
  }

  @Test
  void processorsBoundTheAttempts() {
    assertEquals(3, FallbackMemoryBudget.workers(5, 3, 16_384 * MB, 100 * MB));
  }
}
