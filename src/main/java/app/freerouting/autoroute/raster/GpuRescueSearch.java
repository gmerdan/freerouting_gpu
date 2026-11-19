package app.freerouting.autoroute.raster;

import app.freerouting.autoroute.gpu.GpuRuntime;
import app.freerouting.logger.FRLogger;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The raster rescue search on the GPU ({@code frgpu_rescue_search} in the native library): the same
 * distances, end and path as the Java search in {@link RasterRescueRouter}.
 */
final class GpuRescueSearch {

  private final MethodHandle search;
  private final MethodHandle free;
  private final AtomicBoolean warned = new AtomicBoolean();

  private GpuRescueSearch(MethodHandle search, MethodHandle free) {
    this.search = search;
    this.free = free;
  }

  /** The GPU search, or null if no usable GPU library with the search is loaded. */
  static GpuRescueSearch create() {
    GpuRuntime runtime = GpuRuntime.get();
    if (!runtime.isAvailable()) {
      return null;
    }
    ValueLayout a = ValueLayout.ADDRESS;
    ValueLayout i = ValueLayout.JAVA_INT;
    FunctionDescriptor descriptor = FunctionDescriptor.of(i, i, i, i, a, a, a, i, i, a, i, a, a, a);
    try {
      return new GpuRescueSearch(
          runtime.downcall("frgpu_rescue_search", descriptor),
          runtime.downcall("frgpu_free", FunctionDescriptor.ofVoid(a)));
    } catch (RuntimeException e) {
      FRLogger.debug("GPU rescue search unavailable: " + e.getMessage());
      return null;
    }
  }

  /**
   * The path from a seed to the end, an empty array when no target is reachable, or null when the
   * GPU failed (the caller then searches on the CPU).
   */
  int[] search(
      int layers,
      int rows,
      int cols,
      long[] freeBits,
      byte[] layerUsed,
      long[] viaBits,
      int viaFirst,
      int viaLast,
      int[] stepCost,
      int viaCost,
      long[] seedBits,
      long[] targetBits) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment outPath = arena.allocate(ValueLayout.ADDRESS);
      // A local of the exact type: invokeExact takes the static types of its arguments.
      MemorySegment via =
          viaBits == null ? MemorySegment.NULL : arena.allocateFrom(ValueLayout.JAVA_LONG, viaBits);
      int length =
          (int)
              search.invokeExact(
                  layers,
                  rows,
                  cols,
                  arena.allocateFrom(ValueLayout.JAVA_LONG, freeBits),
                  arena.allocateFrom(ValueLayout.JAVA_BYTE, layerUsed),
                  via,
                  viaFirst,
                  viaLast,
                  arena.allocateFrom(ValueLayout.JAVA_INT, stepCost),
                  viaCost,
                  arena.allocateFrom(ValueLayout.JAVA_LONG, seedBits),
                  arena.allocateFrom(ValueLayout.JAVA_LONG, targetBits),
                  outPath);
      if (length < 0) {
        warnOnce("frgpu_rescue_search returned " + length);
        return null;
      }
      if (length == 0) {
        return new int[0];
      }
      MemorySegment path =
          outPath.get(ValueLayout.ADDRESS, 0).reinterpret((long) length * Integer.BYTES);
      try {
        return path.toArray(ValueLayout.JAVA_INT);
      } finally {
        free.invokeExact(path);
      }
    } catch (Throwable e) {
      warnOnce(e.toString());
      return null;
    }
  }

  private void warnOnce(String message) {
    if (warned.compareAndSet(false, true)) {
      FRLogger.warn("GPU rescue search failed, searching on the CPU: " + message);
    }
  }
}
