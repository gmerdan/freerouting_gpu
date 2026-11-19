// Raster rescue search on the GPU (see rescue.h): a frontier wavefront (Bellman-Ford over the
// nodes whose distance dropped in the previous round) with integer costs and atomicMin, pruned at
// the nearest target found so far. The minimum is independent of the order the threads take, so
// the distances, the end and the path walked back from it equal the Java reference's.

#include <cuda_runtime.h>

#include <climits>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <shared_mutex>
#include <vector>

#include "gate.h"
#include "rescue.h"

namespace {

constexpr int MAX_LAYERS = 32;
constexpr int THREADS = 256;

__constant__ int kDx[8] = {1, -1, 0, 0, 1, 1, -1, -1};
__constant__ int kDy[8] = {0, 0, 1, -1, 1, -1, 1, -1};

struct Grid {
  int layers;
  int rows;
  int cols;
  int words;
  int layerCells;
  int viaFirst;
  int viaLast;
  int viaCost;
  int hasVia;
  unsigned char used[MAX_LAYERS];
  int stepCost[8 * MAX_LAYERS];
};

__device__ __forceinline__ bool bitAt(const unsigned long long* bits, long long rowIndex, int col,
                                      int words) {
  return (bits[rowIndex * words + (col >> 6)] >> (col & 63)) & 1ULL;
}

__global__ void initKernel(int nodes, int* dist, int* stamp) {
  int n = blockIdx.x * blockDim.x + threadIdx.x;
  if (n >= nodes) return;
  dist[n] = INT_MAX;
  stamp[n] = -1;
}

__global__ void seedKernel(Grid g, const unsigned long long* seeds,
                           const unsigned long long* targets, int* dist, int* queue, int* count,
                           int* best) {
  int n = blockIdx.x * blockDim.x + threadIdx.x;
  if (n >= g.layers * g.layerCells) return;
  int layer = n / g.layerCells;
  int rest = n - layer * g.layerCells;
  int row = rest / g.cols;
  int col = rest - row * g.cols;
  long long rowIndex = static_cast<long long>(layer) * g.rows + row;
  if (!bitAt(seeds, rowIndex, col, g.words)) return;
  dist[n] = 0;
  queue[atomicAdd(count, 1)] = n;
  if (bitAt(targets, rowIndex, col, g.words)) atomicMin(best, 0);
}

__device__ __forceinline__ void relaxTo(int m, int cand, int* dist, int* stamp, int iteration,
                                        int* next, int* nextCount, bool target, int* best) {
  if (cand < atomicMin(&dist[m], cand)) {
    if (target) atomicMin(best, cand);
    if (atomicExch(&stamp[m], iteration) != iteration) next[atomicAdd(nextCount, 1)] = m;
  }
}

__global__ void relaxKernel(Grid g, const unsigned long long* freeBits,
                            const unsigned long long* viaBits,
                            const unsigned long long* targets, int* dist, const int* queue,
                            int count, int* next, int* nextCount, int* stamp, int iteration,
                            int* best) {
  int i = blockIdx.x * blockDim.x + threadIdx.x;
  if (i >= count) return;
  int n = queue[i];
  int d = dist[n];
  // A node at or beyond the nearest target found so far cannot shorten a path to a target.
  if (d >= *reinterpret_cast<volatile int*>(best)) return;
  int layer = n / g.layerCells;
  int rest = n - layer * g.layerCells;
  int row = rest / g.cols;
  int col = rest - row * g.cols;
  for (int k = 0; k < 8; k++) {
    int nc = col + kDx[k];
    int nr = row + kDy[k];
    if (nc < 0 || nr < 0 || nc >= g.cols || nr >= g.rows) continue;
    long long rowIndex = static_cast<long long>(layer) * g.rows + nr;
    if (!bitAt(freeBits, rowIndex, nc, g.words)) continue;
    int m = (layer * g.rows + nr) * g.cols + nc;
    relaxTo(m, d + g.stepCost[8 * layer + k], dist, stamp, iteration, next, nextCount,
            bitAt(targets, rowIndex, nc, g.words), best);
  }
  if (g.hasVia && layer >= g.viaFirst && layer <= g.viaLast &&
      bitAt(viaBits, row, col, g.words)) {
    for (int other = g.viaFirst; other <= g.viaLast; other++) {
      if (other == layer) continue;
      long long rowIndex = static_cast<long long>(other) * g.rows + row;
      bool target = bitAt(targets, rowIndex, col, g.words);
      // On a layer without a raster (a power layer) a via lands only on a target.
      if (!(g.used[other] ? bitAt(freeBits, rowIndex, col, g.words) : target)) continue;
      relaxTo(other * g.layerCells + rest, d + g.viaCost, dist, stamp, iteration, next,
              nextCount, target, best);
    }
  }
}

// The lowest numbered target at the nearest distance.
__global__ void endKernel(Grid g, const unsigned long long* targets, const int* dist,
                         const int* best, int* end) {
  int n = blockIdx.x * blockDim.x + threadIdx.x;
  if (n >= g.layers * g.layerCells || dist[n] != *best) return;
  int layer = n / g.layerCells;
  int rest = n - layer * g.layerCells;
  int row = rest / g.cols;
  int col = rest - row * g.cols;
  if (bitAt(targets, static_cast<long long>(layer) * g.rows + row, col, g.words)) {
    atomicMin(end, n);
  }
}

// Walks back from the end (one thread), as RasterRescueRouter.backtrack does.
__global__ void backtrackKernel(Grid g, const unsigned long long* viaBits, const int* dist,
                                const int* end, int* path, int capacity, int* length) {
  int node = *end;
  int count = 0;
  path[count++] = node;
  while (dist[node] != 0) {
    int layer = node / g.layerCells;
    int rest = node - layer * g.layerCells;
    int row = rest / g.cols;
    int col = rest - row * g.cols;
    int best = -1;
    for (int k = 0; k < 8; k++) {
      int pc = col - kDx[k];
      int pr = row - kDy[k];
      if (pc < 0 || pr < 0 || pc >= g.cols || pr >= g.rows) continue;
      int from = (layer * g.rows + pr) * g.cols + pc;
      if (dist[from] != INT_MAX && dist[from] + g.stepCost[8 * layer + k] == dist[node] &&
          (best < 0 || from < best)) {
        best = from;
      }
    }
    if (g.hasVia && layer >= g.viaFirst && layer <= g.viaLast &&
        bitAt(viaBits, row, col, g.words)) {
      for (int other = g.viaFirst; other <= g.viaLast; other++) {
        int from = other * g.layerCells + rest;
        if (other != layer && dist[from] != INT_MAX &&
            dist[from] + g.viaCost == dist[node] && (best < 0 || from < best)) {
          best = from;
        }
      }
    }
    if (best < 0 || count >= capacity) {
      *length = -1;
      return;
    }
    node = best;
    path[count++] = node;
  }
  *length = count;
}

// Device buffers and the stream of one search, grown as needed and kept for a later search.
struct Buffers {
  cudaStream_t stream = nullptr;
  size_t nodes = 0;
  size_t bitWords = 0;
  size_t viaWords = 0;
  int* dist = nullptr;
  int* stamp = nullptr;
  int* queueA = nullptr;
  int* queueB = nullptr;
  int* scalars = nullptr;  // count, best, end, length
  unsigned long long* freeBits = nullptr;
  unsigned long long* seedBits = nullptr;
  unsigned long long* targetBits = nullptr;
  unsigned long long* viaBits = nullptr;
  int* path = nullptr;
  size_t pathCapacity = 0;
};

// A search borrows a set and gives it back, so there are never more sets than searches that ran at
// the same time, however many threads called in over the run, and frgpu_close can wait for and
// free every one of them. Which set a search gets does not matter: it initializes what it reads.
std::mutex buffersMutex;
std::vector<Buffers*> idleBuffers;
std::vector<Buffers*> allBuffers;

struct BuffersLoan {
  Buffers* buffers;
  BuffersLoan() {
    std::lock_guard<std::mutex> lock(buffersMutex);
    if (idleBuffers.empty()) {
      buffers = new Buffers();
      allBuffers.push_back(buffers);
    } else {
      buffers = idleBuffers.back();
      idleBuffers.pop_back();
    }
  }
  ~BuffersLoan() {
    std::lock_guard<std::mutex> lock(buffersMutex);
    idleBuffers.push_back(buffers);
  }
  BuffersLoan(const BuffersLoan&) = delete;
  BuffersLoan& operator=(const BuffersLoan&) = delete;
};

template <typename T>
cudaError_t grow(T** pointer, size_t* have, size_t need) {
  if (*have >= need) return cudaSuccess;
  if (*pointer != nullptr) cudaFree(*pointer);
  *pointer = nullptr;
  *have = 0;
  cudaError_t error = cudaMalloc(reinterpret_cast<void**>(pointer), need * sizeof(T));
  if (error == cudaSuccess) *have = need;
  return error;
}

cudaError_t ensure(Buffers& b, size_t nodes, size_t bitWords, size_t viaWords) {
  cudaError_t error = cudaSuccess;
  if (b.stream == nullptr) {
    error = cudaStreamCreateWithFlags(&b.stream, cudaStreamNonBlocking);
    if (error != cudaSuccess) return error;
  }
  if (b.scalars == nullptr) {
    error = cudaMalloc(reinterpret_cast<void**>(&b.scalars), 4 * sizeof(int));
    if (error != cudaSuccess) return error;
  }
  if (b.nodes < nodes) {
    size_t have = 0;
    cudaFree(b.dist);
    cudaFree(b.stamp);
    cudaFree(b.queueA);
    cudaFree(b.queueB);
    b.dist = b.stamp = b.queueA = b.queueB = nullptr;
    b.nodes = 0;
    if ((error = grow(&b.dist, &have, nodes)) != cudaSuccess) return error;
    have = 0;
    if ((error = grow(&b.stamp, &have, nodes)) != cudaSuccess) return error;
    have = 0;
    if ((error = grow(&b.queueA, &have, nodes)) != cudaSuccess) return error;
    have = 0;
    if ((error = grow(&b.queueB, &have, nodes)) != cudaSuccess) return error;
    b.nodes = nodes;
  }
  if (b.bitWords < bitWords) {
    size_t have = 0;
    cudaFree(b.freeBits);
    cudaFree(b.seedBits);
    cudaFree(b.targetBits);
    b.freeBits = b.seedBits = b.targetBits = nullptr;
    b.bitWords = 0;
    if ((error = grow(&b.freeBits, &have, bitWords)) != cudaSuccess) return error;
    have = 0;
    if ((error = grow(&b.seedBits, &have, bitWords)) != cudaSuccess) return error;
    have = 0;
    if ((error = grow(&b.targetBits, &have, bitWords)) != cudaSuccess) return error;
    b.bitWords = bitWords;
  }
  return grow(&b.viaBits, &b.viaWords, viaWords);
}

int fail(cudaError_t error) {
  cudaGetLastError();
  return -100 - static_cast<int>(error);
}

int blocks(long long work) { return static_cast<int>((work + THREADS - 1) / THREADS); }

}  // namespace

FRGPU_API int frgpu_rescue_search(int layers, int rows, int cols,
                                  const unsigned long long* freeBits,
                                  const unsigned char* layerUsed,
                                  const unsigned long long* viaBits, int viaFirst, int viaLast,
                                  const int* stepCost, int viaCost,
                                  const unsigned long long* seedBits,
                                  const unsigned long long* targetBits, int** outPath) {
  *outPath = nullptr;
  if (layers <= 0 || layers > MAX_LAYERS || rows <= 0 || cols <= 0) return -2;
  long long nodes = static_cast<long long>(layers) * rows * cols;
  if (nodes > INT_MAX / 2) return -2;
  std::shared_lock<std::shared_timed_mutex> lock(frgpu::gate());
  if (frgpu::closed()) return FRGPU_CLOSED;
  BuffersLoan loan;

  Grid g;
  std::memset(&g, 0, sizeof(g));
  g.layers = layers;
  g.rows = rows;
  g.cols = cols;
  g.words = (cols + 63) / 64;
  g.layerCells = rows * cols;
  g.viaFirst = viaFirst;
  g.viaLast = viaLast;
  g.viaCost = viaCost;
  g.hasVia = viaBits != nullptr;
  int minCost = viaBits != nullptr ? viaCost : INT_MAX;
  for (int layer = 0; layer < layers; layer++) {
    g.used[layer] = layerUsed[layer];
    for (int k = 0; k < 8; k++) {
      g.stepCost[8 * layer + k] = stepCost[8 * layer + k];
      if (stepCost[8 * layer + k] < minCost) minCost = stepCost[8 * layer + k];
    }
  }
  if (minCost < 1) return -2;

  Buffers& b = *loan.buffers;
  size_t bitWords = static_cast<size_t>(layers) * rows * g.words;
  size_t viaWords = viaBits != nullptr ? static_cast<size_t>(rows) * g.words : 1;
  cudaError_t error = ensure(b, static_cast<size_t>(nodes), bitWords, viaWords);
  if (error != cudaSuccess) return fail(error);
  cudaStream_t s = b.stream;
  size_t bitBytes = bitWords * sizeof(unsigned long long);
  if ((error = cudaMemcpyAsync(b.freeBits, freeBits, bitBytes, cudaMemcpyHostToDevice, s)) ||
      (error = cudaMemcpyAsync(b.seedBits, seedBits, bitBytes, cudaMemcpyHostToDevice, s)) ||
      (error = cudaMemcpyAsync(b.targetBits, targetBits, bitBytes, cudaMemcpyHostToDevice, s))) {
    return fail(error);
  }
  if (viaBits != nullptr &&
      (error = cudaMemcpyAsync(b.viaBits, viaBits, viaWords * sizeof(unsigned long long),
                               cudaMemcpyHostToDevice, s))) {
    return fail(error);
  }
  int initial[4] = {0, INT_MAX, INT_MAX, 0};  // count, best, end, length
  if ((error = cudaMemcpyAsync(b.scalars, initial, sizeof(initial), cudaMemcpyHostToDevice, s))) {
    return fail(error);
  }
  int* count = b.scalars;
  int* best = b.scalars + 1;
  int* end = b.scalars + 2;
  int* length = b.scalars + 3;
  initKernel<<<blocks(nodes), THREADS, 0, s>>>(static_cast<int>(nodes), b.dist, b.stamp);
  seedKernel<<<blocks(nodes), THREADS, 0, s>>>(g, b.seedBits, b.targetBits, b.dist, b.queueA,
                                               count, best);
  int frontier = 0;
  if ((error = cudaMemcpyAsync(&frontier, count, sizeof(int), cudaMemcpyDeviceToHost, s)) ||
      (error = cudaStreamSynchronize(s))) {
    return fail(error);
  }
  int* in = b.queueA;
  int* out = b.queueB;
  for (int iteration = 0; frontier > 0; iteration++) {
    cudaMemsetAsync(count, 0, sizeof(int), s);
    relaxKernel<<<blocks(frontier), THREADS, 0, s>>>(g, b.freeBits, b.viaBits, b.targetBits,
                                                     b.dist, in, frontier, out, count, b.stamp,
                                                     iteration, best);
    if ((error = cudaMemcpyAsync(&frontier, count, sizeof(int), cudaMemcpyDeviceToHost, s)) ||
        (error = cudaStreamSynchronize(s))) {
      return fail(error);
    }
    int* swap = in;
    in = out;
    out = swap;
  }
  int nearest = INT_MAX;
  if ((error = cudaMemcpyAsync(&nearest, best, sizeof(int), cudaMemcpyDeviceToHost, s)) ||
      (error = cudaStreamSynchronize(s))) {
    return fail(error);
  }
  if (nearest == INT_MAX) return 0;
  endKernel<<<blocks(nodes), THREADS, 0, s>>>(g, b.targetBits, b.dist, best, end);
  size_t capacity = static_cast<size_t>(nearest / minCost) + 2;
  if ((error = grow(&b.path, &b.pathCapacity, capacity))) return fail(error);
  backtrackKernel<<<1, 1, 0, s>>>(g, b.viaBits, b.dist, end, b.path,
                                  static_cast<int>(b.pathCapacity), length);
  int pathLength = 0;
  if ((error = cudaMemcpyAsync(&pathLength, length, sizeof(int), cudaMemcpyDeviceToHost, s)) ||
      (error = cudaStreamSynchronize(s))) {
    return fail(error);
  }
  if (pathLength <= 0) return -3;
  int* reversed = static_cast<int*>(std::malloc(static_cast<size_t>(pathLength) * sizeof(int)));
  if (reversed == nullptr) return -4;
  if ((error = cudaMemcpyAsync(reversed, b.path, static_cast<size_t>(pathLength) * sizeof(int),
                               cudaMemcpyDeviceToHost, s)) ||
      (error = cudaStreamSynchronize(s))) {
    std::free(reversed);
    return fail(error);
  }
  // From the seed to the end.
  for (int i = 0, j = pathLength - 1; i < j; i++, j--) {
    int t = reversed[i];
    reversed[i] = reversed[j];
    reversed[j] = t;
  }
  *outPath = reversed;
  return pathLength;
}

namespace frgpu {

bool rescueBuffersIdle(Deadline deadline) {
  std::lock_guard<std::mutex> lock(buffersMutex);
  for (Buffers* b : allBuffers) {
    if (b->stream != nullptr && !drain(b->stream, deadline)) return false;
  }
  return true;
}

void releaseRescueBuffers() {
  std::lock_guard<std::mutex> lock(buffersMutex);
  for (Buffers* b : allBuffers) {
    cudaFree(b->dist);
    cudaFree(b->stamp);
    cudaFree(b->queueA);
    cudaFree(b->queueB);
    cudaFree(b->scalars);
    cudaFree(b->freeBits);
    cudaFree(b->seedBits);
    cudaFree(b->targetBits);
    cudaFree(b->viaBits);
    cudaFree(b->path);
    if (b->stream != nullptr) cudaStreamDestroy(b->stream);
    delete b;
  }
  allBuffers.clear();
  idleBuffers.clear();
  cudaGetLastError();
}

}  // namespace frgpu
