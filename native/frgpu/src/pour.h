// C ABI of the GPU pour engine (see pour.cu). Mirrored by
// app.freerouting.autoroute.plane.GpuPourRasterEngine.
#pragma once

#if defined(_WIN32)
#define FRGPU_API extern "C" __declspec(dllexport)
#else
#define FRGPU_API extern "C" __attribute__((visibility("default")))
#endif

// Indices into the counts array of frgpu_pour_run.
enum {
  FRGPU_COLS = 0,
  FRGPU_ROWS = 1,
  FRGPU_AREA_POINTS = 2,
  FRGPU_AREA_CHAINS = 3,
  FRGPU_BOARD_POINTS = 4,  // 0: no board clip
  FRGPU_BOARD_CHAINS = 5,
  FRGPU_CAPSULES = 6,
  FRGPU_CUT_POLYGONS = 7,
  FRGPU_CUT_CHAINS = 8,
  FRGPU_CUT_POINTS = 9,
  FRGPU_PROBES = 10,
  FRGPU_PROBE_POLYGONS = 11,
  FRGPU_PROBE_CHAINS = 12,
  FRGPU_PROBE_POINTS = 13,
  FRGPU_COUNT_SLOTS = 14
};

// Probe kinds (PourRasterJob.PROBE_*).
enum { FRGPU_PROBE_CAPSULE = 0, FRGPU_PROBE_INTERIOR = 1, FRGPU_PROBE_SPOKE = 2 };

// Status of a job after frgpu_close: the library no longer uses the device.
#define FRGPU_CLOSED (-4)

// Runs a pour job. Returns 0, FRGPU_CLOSED or -100 - cudaError. The library allocates the
// variable-size results in host memory: *outPairs receives *outPairCount (contact, component)
// pairs (2 ints each) and *outKept the *outKeptCount first columns of the kept runs followed by
// their last columns; both are null when empty and are released with frgpu_free. outKeptRowStart (rows + 1 ints) belongs
// to the caller. debugFill, if not null, receives the fill bits (rows * ((cols + 63) / 64) words).
FRGPU_API int frgpu_pour_run(const double* grid, const int* counts, const double* areaXy,
                             const int* areaChainStart, const double* boardXy,
                             const int* boardChainStart, const double* capsules,
                             const double* cutXy, const int* cutChainStart,
                             const int* cutPolygonChain, const int* cutMarks,
                             const double* probes, const int* probeOwners, const int* probeKinds,
                             const int* probePolygons, const double* probeXy,
                             const int* probeChainStart, const int* probePolygonChain,
                             int** outPairs, int* outPairCount, int* outKeptRowStart,
                             int** outKept, int* outKeptCount, unsigned long long* debugFill);

// Releases a result buffer of frgpu_pour_run (null is ignored).
FRGPU_API void frgpu_free(void* buffer);

// Status of frgpu_close.
#define FRGPU_RELEASED 0  // the device is released
#define FRGPU_BUSY 1      // a job was still running at the deadline
#define FRGPU_STUCK 2     // work queued on the device did not finish by the deadline

// Closes the library: later jobs return FRGPU_CLOSED. Waits up to timeoutMs for the running jobs
// and the work they queued, then destroys the streams and buffers kept between jobs and releases
// the device (cudaDeviceReset). Called from a JVM shutdown hook: tearing the CUDA context down
// while the process is healthy leaves nothing for the runtime's own cleanup at process exit, which
// runs under the loader lock after the other threads are gone. When it returns FRGPU_BUSY or
// FRGPU_STUCK the device is left as it is, and the caller ends the process without that cleanup
// (it would wait for the device forever, in a process that can no longer be terminated).
FRGPU_API int frgpu_close(int timeoutMs);

// frgpu_close without a deadline (ABI 3 callers that predate it).
FRGPU_API void frgpu_shutdown();
