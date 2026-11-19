// The gate every entry point that uses the device shares with frgpu_close (defined in pour.cu),
// and the release of what the engines keep between jobs.
#pragma once

#include <cuda_runtime.h>

#include <atomic>
#include <chrono>
#include <shared_mutex>
#include <thread>

namespace frgpu {

using Deadline = std::chrono::steady_clock::time_point;

// Jobs share the gate; frgpu_close takes it alone, so it never releases the device under a job.
std::shared_timed_mutex& gate();

// Set by frgpu_close. Jobs that find it set return FRGPU_CLOSED.
std::atomic<bool>& closed();

// Waits for the work queued on a stream by polling, so a device that no longer answers cannot
// hold the caller: false when the deadline passes first, true when the work finished (or failed).
inline bool drain(cudaStream_t stream, Deadline deadline) {
  for (;;) {
    cudaError_t status = cudaStreamQuery(stream);
    if (status != cudaErrorNotReady) {
      cudaGetLastError();
      return true;
    }
    if (std::chrono::steady_clock::now() >= deadline) return false;
    std::this_thread::sleep_for(std::chrono::milliseconds(1));
  }
}

// The streams of the pour engine (pour.cu) and the buffers of the rescue search (rescue.cu). Called
// by frgpu_close with the gate held alone: ...Idle waits for their queued work (false when the
// deadline passes first), release... destroys them.
bool pourStreamsIdle(Deadline deadline);
void releasePourStreams();
bool rescueBuffersIdle(Deadline deadline);
void releaseRescueBuffers();

}  // namespace frgpu
