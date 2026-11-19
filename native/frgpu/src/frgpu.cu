// frgpu: CUDA acceleration library for Freerouting.
//
// Exposes a small C ABI that the Java side binds through the Foreign Function and Memory API
// (app.freerouting.autoroute.gpu.GpuRuntime). Every entry point returns a status code instead of
// throwing, so a missing driver or device makes Freerouting fall back to its CPU implementation.
//
// Determinism: kernels added here must produce bit-identical results for identical inputs
// (integer arithmetic for labels, no order-dependent floating-point reductions).

#include <cuda_runtime.h>

#include <cstdio>

#include "gate.h"
#include "pour.h"

// Bumped whenever an exported signature or its semantics change; the Java binding checks it.
#define FRGPU_ABI_VERSION 3

namespace {

__global__ void probeKernel(int* out) { out[threadIdx.x] = static_cast<int>(threadIdx.x) * 2; }

}  // namespace

FRGPU_API int frgpu_abi_version() { return FRGPU_ABI_VERSION; }

// Writes a one-line device description into buf and runs a trivial kernel round trip.
// Returns the number of streaming multiprocessors on success, or a negative error code:
//   -1 no CUDA device, -2 device query failed, -3 kernel round trip failed, FRGPU_CLOSED after
//   frgpu_close.
FRGPU_API int frgpu_probe(char* buf, int len) {
  std::shared_lock<std::shared_timed_mutex> lock(frgpu::gate());
  if (frgpu::closed()) return FRGPU_CLOSED;
  int deviceCount = 0;
  if (cudaGetDeviceCount(&deviceCount) != cudaSuccess || deviceCount == 0) {
    cudaGetLastError();
    return -1;
  }
  cudaDeviceProp prop;
  if (cudaGetDeviceProperties(&prop, 0) != cudaSuccess) {
    return -2;
  }
  int* device = nullptr;
  int host[32] = {0};
  bool ok = cudaMalloc(&device, sizeof(host)) == cudaSuccess;
  if (ok) {
    probeKernel<<<1, 32>>>(device);
    ok = cudaMemcpy(host, device, sizeof(host), cudaMemcpyDeviceToHost) == cudaSuccess &&
         host[31] == 62;
    cudaFree(device);
  }
  if (!ok) {
    cudaGetLastError();
    return -3;
  }
  if (buf != nullptr && len > 0) {
    snprintf(buf, static_cast<size_t>(len), "%s (sm_%d%d, %d SMs, %zu MB)", prop.name, prop.major,
             prop.minor, prop.multiProcessorCount, prop.totalGlobalMem >> 20);
  }
  return prop.multiProcessorCount;
}
