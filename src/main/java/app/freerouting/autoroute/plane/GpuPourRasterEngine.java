package app.freerouting.autoroute.plane;

import app.freerouting.autoroute.gpu.GpuRuntime;
import app.freerouting.logger.FRLogger;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs the raster stage of the KiCad pour model on the GPU ({@code frgpu_pour_run} in the native
 * {@code frgpu} library). The result equals that of {@link JavaPourRasterEngine} bit for bit; any
 * native failure falls back to that engine for the job.
 */
final class GpuPourRasterEngine implements PourRasterEngine {

  // Indices of the counts array (native/frgpu/src/pour.h).
  private static final int COLS = 0;
  private static final int ROWS = 1;
  private static final int AREA_POINTS = 2;
  private static final int AREA_CHAINS = 3;
  private static final int BOARD_POINTS = 4;
  private static final int BOARD_CHAINS = 5;
  private static final int CAPSULES = 6;
  private static final int CUT_POLYGONS = 7;
  private static final int CUT_CHAINS = 8;
  private static final int CUT_POINTS = 9;
  private static final int PROBES = 10;
  private static final int PROBE_POLYGONS = 11;
  private static final int PROBE_CHAINS = 12;
  private static final int PROBE_POINTS = 13;
  private static final int COUNT_SLOTS = 14;

  private final MethodHandle run;
  private final MethodHandle free;
  private final AtomicBoolean warned = new AtomicBoolean();

  private GpuPourRasterEngine(MethodHandle run, MethodHandle free) {
    this.run = run;
    this.free = free;
  }

  /** The GPU engine, or null if no usable GPU library is loaded. */
  static GpuPourRasterEngine create() {
    GpuRuntime runtime = GpuRuntime.get();
    if (!runtime.isAvailable()) {
      return null;
    }
    ValueLayout a = ValueLayout.ADDRESS;
    ValueLayout i = ValueLayout.JAVA_INT;
    FunctionDescriptor descriptor =
        FunctionDescriptor.of(
            i, a, a, a, a, a, a, a, a, a, a, a, a, a, a, a, a, a, a, a, a, a, a, a, a);
    try {
      return new GpuPourRasterEngine(
          runtime.downcall("frgpu_pour_run", descriptor),
          runtime.downcall("frgpu_free", FunctionDescriptor.ofVoid(a)));
    } catch (RuntimeException e) {
      FRLogger.warn("GPU pour engine unavailable: " + e.getMessage());
      return null;
    }
  }

  @Override
  public Result run(PourRasterJob job) {
    try {
      Result result = runNative(job);
      if (result != null) {
        return result;
      }
    } catch (Throwable e) {
      if (warned.compareAndSet(false, true)) {
        FRLogger.warn("GPU pour engine failed, using the CPU engine: " + e);
      }
    }
    return new JavaPourRasterEngine().run(job);
  }

  @Override
  public long[] fill(PourRasterJob job) {
    try {
      long[] fill = debugFill(job);
      if (fill != null) {
        return fill;
      }
    } catch (Throwable e) {
      if (warned.compareAndSet(false, true)) {
        FRLogger.warn("GPU pour engine failed, using the CPU engine: " + e);
      }
    }
    return new JavaPourRasterEngine().rasterize(job);
  }

  /** A polygon list flattened for the native side. */
  private record Flat(double[] xy, int[] chainStart, int[] polygonChain, int points, int chains) {}

  private static Flat flatten(PourRasterJob.Polygon[] polygons, int count) {
    int points = 0;
    int chains = 0;
    for (int k = 0; k < count; k++) {
      if (polygons[k] != null) {
        points += polygons[k].points;
        chains += polygons[k].chains();
      }
    }
    double[] xy = new double[Math.max(2, points * 2)];
    int[] chainStart = new int[chains + 1];
    int[] polygonChain = new int[count + 1];
    int p = 0;
    int c = 0;
    for (int k = 0; k < count; k++) {
      polygonChain[k] = c;
      PourRasterJob.Polygon polygon = polygons[k];
      if (polygon == null) {
        continue;
      }
      System.arraycopy(polygon.xy, 0, xy, p * 2, polygon.points * 2);
      for (int chain = 0; chain < polygon.chains(); chain++) {
        chainStart[c++] = p + polygon.chainStart[chain];
      }
      p += polygon.points;
    }
    polygonChain[count] = c;
    chainStart[chains] = p;
    return new Flat(xy, chainStart, polygonChain, points, chains);
  }

  /** The fill bits the GPU computes for a job (tests: compare with the reference raster). */
  long[] debugFill(PourRasterJob job) throws Throwable {
    long[][] holder = new long[1][];
    runNative(job, holder);
    return holder[0];
  }

  private static final boolean PROFILE = System.getenv("FRGPU_PROFILE") != null;

  private Result runNative(PourRasterJob job) throws Throwable {
    return runNative(job, null);
  }

  private Result runNative(PourRasterJob job, long[][] debugFill) throws Throwable {
    final long t0 = System.nanoTime();
    final Flat cuts = flatten(job.cutPolygons, job.cutPolygonCount);
    // interior probes refer to their polygon by index
    int[] probePolygon = new int[Math.max(1, job.probeCount)];
    Arrays.fill(probePolygon, -1);
    PourRasterJob.Polygon[] interiors = new PourRasterJob.Polygon[Math.max(1, job.probeCount)];
    int interiorCount = 0;
    for (int k = 0; k < job.probeCount; k++) {
      if (job.probeKinds[k] == PourRasterJob.PROBE_INTERIOR) {
        probePolygon[k] = interiorCount;
        interiors[interiorCount++] = job.probePolygons[k];
      }
    }
    final Flat probes = flatten(interiors, interiorCount);
    int[] counts = new int[COUNT_SLOTS];
    counts[COLS] = job.cols;
    counts[ROWS] = job.rows;
    counts[AREA_POINTS] = job.area.points;
    counts[AREA_CHAINS] = job.area.chains();
    counts[BOARD_POINTS] = job.board == null ? 0 : job.board.points;
    counts[BOARD_CHAINS] = job.board == null ? 0 : job.board.chains();
    counts[CAPSULES] = job.capsuleCount;
    counts[CUT_POLYGONS] = job.cutPolygonCount;
    counts[CUT_CHAINS] = cuts.chains();
    counts[CUT_POINTS] = cuts.points();
    counts[PROBES] = job.probeCount;
    counts[PROBE_POLYGONS] = interiorCount;
    counts[PROBE_CHAINS] = probes.chains();
    counts[PROBE_POINTS] = probes.points();
    int[] cutMarks = new int[Math.max(1, job.cutPolygonCount)];
    for (int k = 0; k < job.cutPolygonCount; k++) {
      cutMarks[k] = job.cutPolygonMarks[k] ? 1 : 0;
    }

    try (Arena arena = Arena.ofConfined()) {
      MemorySegment outPairs = arena.allocate(ValueLayout.ADDRESS);
      MemorySegment outPairCount = arena.allocate(ValueLayout.JAVA_INT);
      MemorySegment outKeptRowStart = arena.allocate(ValueLayout.JAVA_INT, job.rows + 1L);
      MemorySegment outKept = arena.allocate(ValueLayout.ADDRESS);
      MemorySegment outKeptCount = arena.allocate(ValueLayout.JAVA_INT);
      // invokeExact matches static types: no conditional expressions in its arguments.
      MemorySegment boardXy = job.board == null ? MemorySegment.NULL : doubles(arena, job.board.xy);
      MemorySegment boardChainStart =
          job.board == null ? MemorySegment.NULL : ints(arena, job.board.chainStart);
      long fillWords = (long) ((job.cols + 63) >>> 6) * job.rows;
      MemorySegment fill =
          debugFill == null ? MemorySegment.NULL : arena.allocate(ValueLayout.JAVA_LONG, fillWords);
      // the capsule and probe arrays grow by doubling: pass only the used part
      MemorySegment capsules = doubles(arena, job.capsules, 6L * job.capsuleCount);
      MemorySegment probeData = doubles(arena, job.probes, 12L * job.probeCount);
      MemorySegment probeOwners = ints(arena, job.probeOwners, job.probeCount);
      MemorySegment probeKinds = ints(arena, job.probeKinds, job.probeCount);
      long t1 = System.nanoTime();
      int status =
          (int)
              run.invokeExact(
                  doubles(arena, new double[] {job.originX, job.originY, job.cell}),
                  ints(arena, counts),
                  doubles(arena, job.area.xy),
                  ints(arena, job.area.chainStart),
                  boardXy,
                  boardChainStart,
                  capsules,
                  doubles(arena, cuts.xy()),
                  ints(arena, cuts.chainStart()),
                  ints(arena, cuts.polygonChain()),
                  ints(arena, cutMarks),
                  probeData,
                  probeOwners,
                  probeKinds,
                  ints(arena, probePolygon),
                  doubles(arena, probes.xy()),
                  ints(arena, probes.chainStart()),
                  ints(arena, probes.polygonChain()),
                  outPairs,
                  outPairCount,
                  outKeptRowStart,
                  outKept,
                  outKeptCount,
                  fill);
      long t2 = System.nanoTime();
      MemorySegment pairs = outPairs.get(ValueLayout.ADDRESS, 0);
      MemorySegment kept = outKept.get(ValueLayout.ADDRESS, 0);
      try {
        if (status != 0) {
          if (warned.compareAndSet(false, true)) {
            FRLogger.warn("GPU pour engine returned " + status + ", using the CPU engine");
          }
          return null;
        }
        if (debugFill != null) {
          debugFill[0] = fill.toArray(ValueLayout.JAVA_LONG);
        }
        int pairCount = outPairCount.get(ValueLayout.JAVA_INT, 0);
        int keptCount = outKeptCount.get(ValueLayout.JAVA_INT, 0);
        int[] pairValues =
            pairCount == 0
                ? new int[0]
                : pairs.reinterpret(8L * pairCount).toArray(ValueLayout.JAVA_INT);
        int[] keptValues =
            keptCount == 0
                ? new int[0]
                : kept.reinterpret(8L * keptCount).toArray(ValueLayout.JAVA_INT);
        Result result =
            result(
                job,
                pairValues,
                pairCount,
                outKeptRowStart.toArray(ValueLayout.JAVA_INT),
                keptValues,
                keptCount);
        if (PROFILE) {
          System.err.printf(
              java.util.Locale.ROOT,
              "java pour wrapper: prepare %.2f ms, native %.2f ms, results %.2f ms%n",
              (t1 - t0) / 1e6,
              (t2 - t1) / 1e6,
              (System.nanoTime() - t2) / 1e6);
        }
        return result;
      } finally {
        free.invokeExact(pairs);
        free.invokeExact(kept);
      }
    }
  }

  /**
   * The result from the native buffers: each contact's components sorted without repeats, and the
   * kept runs.
   *
   * @param pairs (contact, component) pairs, in any order and possibly repeated
   * @param kept the first columns of the kept runs, then their last columns
   */
  private static Result result(
      PourRasterJob job, int[] pairs, int pairCount, int[] rowStart, int[] kept, int keptCount) {
    long[] keys = new long[pairCount];
    for (int i = 0; i < pairCount; i++) {
      keys[i] = ((long) pairs[2 * i] << 32) | (pairs[2 * i + 1] & 0xFFFFFFFFL);
    }
    Arrays.sort(keys);
    int[] perContact = new int[job.contactCount];
    int unique = 0;
    for (int i = 0; i < pairCount; i++) {
      if (i == 0 || keys[i] != keys[i - 1]) {
        keys[unique++] = keys[i];
        perContact[(int) (keys[i] >>> 32)]++;
      }
    }
    int[][] contactComponents = new int[job.contactCount][];
    for (int c = 0; c < job.contactCount; c++) {
      contactComponents[c] = new int[perContact[c]];
    }
    int[] filled = new int[job.contactCount];
    for (int i = 0; i < unique; i++) {
      int contact = (int) (keys[i] >>> 32);
      contactComponents[contact][filled[contact]++] = (int) keys[i];
    }
    int[] from = Arrays.copyOfRange(kept, 0, keptCount);
    int[] to = Arrays.copyOfRange(kept, keptCount, 2 * keptCount);
    return new Result(contactComponents, rowStart, from, to);
  }

  private static MemorySegment doubles(Arena arena, double[] values) {
    return arena.allocateFrom(ValueLayout.JAVA_DOUBLE, values);
  }

  /** The first {@code count} values, at least one slot so the pointer is never null. */
  private static MemorySegment doubles(Arena arena, double[] values, long count) {
    if (count == 0) {
      return arena.allocate(ValueLayout.JAVA_DOUBLE);
    }
    return arena.allocateFrom(
        ValueLayout.JAVA_DOUBLE, MemorySegment.ofArray(values), ValueLayout.JAVA_DOUBLE, 0, count);
  }

  private static MemorySegment ints(Arena arena, int[] values) {
    return arena.allocateFrom(ValueLayout.JAVA_INT, values.length == 0 ? new int[1] : values);
  }

  /** The first {@code count} values, at least one slot so the pointer is never null. */
  private static MemorySegment ints(Arena arena, int[] values, long count) {
    if (count == 0) {
      return arena.allocate(ValueLayout.JAVA_INT);
    }
    return arena.allocateFrom(
        ValueLayout.JAVA_INT, MemorySegment.ofArray(values), ValueLayout.JAVA_INT, 0, count);
  }
}
