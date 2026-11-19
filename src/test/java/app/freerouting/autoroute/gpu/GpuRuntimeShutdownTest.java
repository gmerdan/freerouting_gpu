package app.freerouting.autoroute.gpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.function.IntConsumer;
import org.junit.jupiter.api.Test;

/** The shutdown hook either releases the device or ends the process; it never waits for good. */
class GpuRuntimeShutdownTest {

  private final List<Integer> ends = new ArrayList<>();
  private final IntConsumer end = ends::add;

  @Test
  void releasedDeviceLetsTheProcessExitNormally() {
    GpuRuntime.releaseOrEnd(timeoutMs -> GpuRuntime.RELEASED, 100, 1_000, end);
    assertEquals(List.of(), ends);
  }

  @Test
  void deviceThatDoesNotFinishItsWorkEndsTheProcess() {
    GpuRuntime.releaseOrEnd(timeoutMs -> GpuRuntime.STUCK, 100, 1_000, end);
    assertEquals(List.of(GpuRuntime.DEVICE_NOT_RELEASED_EXIT_STATUS), ends);
  }

  @Test
  void jobStillRunningAtTheDeadlineEndsTheProcess() {
    GpuRuntime.releaseOrEnd(timeoutMs -> GpuRuntime.BUSY, 100, 1_000, end);
    assertEquals(List.of(GpuRuntime.DEVICE_NOT_RELEASED_EXIT_STATUS), ends);
  }

  @Test
  void releaseThatNeverReturnsEndsTheProcessInTime() {
    CountDownLatch never = new CountDownLatch(1);
    assertTimeoutPreemptively(
        Duration.ofSeconds(5),
        () ->
            GpuRuntime.releaseOrEnd(
                timeoutMs -> {
                  never.await();
                  return GpuRuntime.RELEASED;
                },
                50,
                200,
                end));
    assertEquals(List.of(GpuRuntime.DEVICE_NOT_RELEASED_EXIT_STATUS), ends);
  }

  @Test
  void failingReleaseEndsTheProcess() {
    GpuRuntime.releaseOrEnd(
        timeoutMs -> {
          throw new IllegalStateException("driver gone");
        },
        100,
        1_000,
        end);
    assertEquals(List.of(GpuRuntime.DEVICE_NOT_RELEASED_EXIT_STATUS), ends);
  }

  @Test
  void theReleaseGetsTheConfiguredTimeout() {
    List<Integer> given = new ArrayList<>();
    int status =
        GpuRuntime.releaseWithin(
            timeoutMs -> {
              given.add(timeoutMs);
              return GpuRuntime.RELEASED;
            },
            1234,
            1_000);
    assertEquals(GpuRuntime.RELEASED, status);
    assertEquals(List.of(1234), given);
    assertTrue(GpuRuntime.shutdownTimeoutMs() >= 0);
  }
}
