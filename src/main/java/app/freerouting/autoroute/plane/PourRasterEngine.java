package app.freerouting.autoroute.plane;

/**
 * Executes the raster stage of the KiCad pour model ({@link PourRasterJob}). Every engine returns
 * the same result for the same job: the Java engine is the reference, a GPU engine must match it.
 */
interface PourRasterEngine {

  /**
   * The outcome of a job.
   *
   * @param contactComponents for each contact, the sorted components its probes reach; a component
   *     is named by its first cell in row order ({@code row * cols + col})
   * @param keptRowStart for each row, the index of its first kept run (rows + 1 entries): the runs
   *     of the components that some contact reaches
   * @param keptFrom the first column of each kept run
   * @param keptTo the last column of each kept run
   */
  record Result(int[][] contactComponents, int[] keptRowStart, int[] keptFrom, int[] keptTo) {}

  /** Runs the job. */
  Result run(PourRasterJob job);

  /**
   * The fill of the job only (no labeling, no probes): {@code (cols + 63) / 64} words per row, rows
   * from the bottom.
   */
  default long[] fill(PourRasterJob job) {
    return new JavaPourRasterEngine().rasterize(job);
  }
}
