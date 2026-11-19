// GPU engine of the KiCad pour model (app.freerouting.autoroute.plane.JavaPourRasterEngine is the
// reference). The result must equal the reference bit for bit:
//  - cell decisions use the same double-precision expressions in the same order (compiled with
//    -fmad=false, IEEE division and square root), and the same rounding to columns and rows;
//  - polygon crossings are taken in sorted order with ties kept, as the reference sorts them;
//  - components are named by their first cell in row order: union-find keeps the smaller index as
//    root, whatever the order of the atomic operations;
//  - probe results are (contact, component) pairs, deduplicated and sorted by the caller.

#include <cuda_runtime.h>

#include <atomic>
#include <cfloat>
#include <climits>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <mutex>
#include <shared_mutex>
#include <vector>

#include "gate.h"
#include "pour.h"

namespace {

struct Grid {
  double originX, originY, cell;
  int cols, rows, words;
};

// Java's (int) cast of a double: NaN -> 0, saturating at the int range.
__device__ __forceinline__ int javaInt(double v) {
  if (v != v) return 0;
  if (v >= 2147483647.0) return 2147483647;
  if (v <= -2147483648.0) return (-2147483647 - 1);
  return (int)v;
}

__device__ __forceinline__ double cx(const Grid& g, int col) { return g.originX + (col + 0.5) * g.cell; }
__device__ __forceinline__ double cy(const Grid& g, int row) { return g.originY + (row + 0.5) * g.cell; }
__device__ __forceinline__ int colFrom(const Grid& g, double x) {
  return max(0, javaInt(ceil((x - g.originX) / g.cell - 0.5)));
}
__device__ __forceinline__ int colTo(const Grid& g, double x) {
  return min(g.cols - 1, javaInt(floor((x - g.originX) / g.cell - 0.5)));
}
__device__ __forceinline__ int rowFrom(const Grid& g, double y) {
  return max(0, javaInt(ceil((y - g.originY) / g.cell - 0.5)));
}
__device__ __forceinline__ int rowTo(const Grid& g, double y) {
  return min(g.rows - 1, javaInt(floor((y - g.originY) / g.cell - 0.5)));
}

__device__ __forceinline__ bool getBit(const unsigned long long* bits, const Grid& g, int col, int row) {
  return (bits[(size_t)row * g.words + (col >> 6)] >> (col & 63)) & 1ULL;
}

// JavaPourRasterEngine.capsuleSpan
__device__ bool capsuleSpan(double ax, double ay, double bx, double by, double radius, double y,
                            double* outMin, double* outMax) {
  double mn = DBL_MAX;
  double mx = -DBL_MAX;
  for (int end = 0; end < 2; end++) {
    double px = end == 0 ? ax : bx;
    double py = end == 0 ? ay : by;
    double dy = y - py;
    if (fabs(dy) < radius) {
      double half = sqrt(radius * radius - dy * dy);
      mn = fmin(mn, px - half);
      mx = fmax(mx, px + half);
    }
  }
  double dx = bx - ax;
  double dy = by - ay;
  double length = sqrt(dx * dx + dy * dy);
  if (length > 0 && dy != 0) {
    double nx = -dy / length * radius;
    double ny = dx / length * radius;
    for (int side = -1; side <= 1; side += 2) {
      double sx = ax + side * nx;
      double sy = ay + side * ny;
      double t = (y - sy) / dy;
      if (t >= 0 && t <= 1) {
        double x = sx + t * dx;
        mn = fmin(mn, x);
        mx = fmax(mx, x);
      }
    }
  }
  *outMin = mn;
  *outMax = mx;
  return mn <= mx;
}

// JavaPourRasterEngine.segmentDistanceSq
__device__ __forceinline__ double segmentDistanceSq(double px, double py, double ax, double ay,
                                                    double bx, double by) {
  double dx = bx - ax;
  double dy = by - ay;
  double lengthSq = dx * dx + dy * dy;
  double t = lengthSq > 0 ? ((px - ax) * dx + (py - ay) * dy) / lengthSq : 0;
  if (t < 0) {
    t = 0;
  } else if (t > 1) {
    t = 1;
  }
  double qx = ax + t * dx - px;
  double qy = ay + t * dy - py;
  return qx * qx + qy * qy;
}

// The crossing of the row line y with the edge j -> i (the reference's formula), if any.
__device__ __forceinline__ bool crossing(const double* xy, int j, int i, double y, double* x) {
  double ay = xy[2 * j + 1];
  double by = xy[2 * i + 1];
  if ((ay > y) != (by > y)) {
    double ax = xy[2 * j];
    double bx = xy[2 * i];
    *x = ax + (y - ay) * (bx - ax) / (by - ay);
    return true;
  }
  return false;
}

// Visits the crossings of a polygon (chains [chainBegin, chainEnd)) with the row line in sorted
// order, ties repeated, as the reference's sorted array; calls span(c0, c1) for each pair.
template <typename F>
__device__ void forEachSpan(const double* xy, const int* chainStart, int chainBegin, int chainEnd,
                            double y, F span) {
  double previous = -DBL_MAX;
  bool havePrevious = false;
  int index = 0;
  double pending = 0;
  while (true) {
    // the next distinct crossing value above previous, and how often it occurs
    double next = DBL_MAX;
    int count = 0;
    for (int chain = chainBegin; chain < chainEnd; chain++) {
      int first = chainStart[chain];
      int last = chainStart[chain + 1] - 1;
      for (int i = first, j = last; i <= last; j = i++) {
        double x;
        if (crossing(xy, j, i, y, &x) && (!havePrevious || x > previous)) {
          if (x < next) {
            next = x;
            count = 1;
          } else if (x == next) {
            count++;
          }
        }
      }
    }
    if (count == 0) {
      return;
    }
    for (int k = 0; k < count; k++, index++) {
      if ((index & 1) == 0) {
        pending = next;
      } else {
        span(pending, next);
      }
    }
    previous = next;
    havePrevious = true;
  }
}

__device__ __forceinline__ void setRangeBits(unsigned long long* bits, const Grid& g, int row,
                                             int from, int to, bool value, bool atomic) {
  int wordFrom = from >> 6;
  int wordTo = to >> 6;
  for (int w = wordFrom; w <= wordTo; w++) {
    int lo = (w == wordFrom) ? (from & 63) : 0;
    int hi = (w == wordTo) ? (to & 63) : 63;
    unsigned long long mask = (hi == 63 ? ~0ULL : ((1ULL << (hi + 1)) - 1ULL)) & (~0ULL << lo);
    unsigned long long* word = &bits[(size_t)row * g.words + w];
    if (value) {
      if (atomic) atomicOr(word, mask); else *word |= mask;
    } else {
      if (atomic) atomicAnd(word, ~mask); else *word &= ~mask;
    }
  }
}

// One thread per row: the interior of a polygon set (value) or cleared in bits.
__global__ void scanInteriorKernel(Grid g, const double* xy, const int* chainStart, int chains,
                                   int rowLo, int rowHi, unsigned long long* bits, bool value) {
  int row = rowLo + blockIdx.x * blockDim.x + threadIdx.x;
  if (row > rowHi) return;
  double y = cy(g, row);
  forEachSpan(xy, chainStart, 0, chains, y, [&](double c0, double c1) {
    int from = colFrom(g, c0);
    int to = colTo(g, c1);
    if (from <= to) setRangeBits(bits, g, row, from, to, value, true);
  });
}

__global__ void andKernel(unsigned long long* a, const unsigned long long* b, size_t n) {
  size_t i = (size_t)blockIdx.x * blockDim.x + threadIdx.x;
  if (i < n) a[i] &= b[i];
}

// Work items: one per (capsule, row). rowOffset[k] is the first item of capsule k.
// The bits of columns lo..hi that lie in word w.
__device__ __forceinline__ unsigned long long rangeMask(int w, int lo, int hi) {
  int w0 = w << 6;
  int a = max(lo, w0), b = min(hi, w0 + 63);
  if (a > b) return 0ULL;
  int n = b - a + 1;
  unsigned long long m = n == 64 ? ~0ULL : ((1ULL << n) - 1ULL);
  return m << (a - w0);
}

// One work item per (capsule, row). The reference tests every column from one before its span to
// one after it. The squared distance to the segment is convex along the row, so a column two or
// more columns inside the span is closer than the radius by a margin of about a cell squared,
// far above the rounding of the test: only the three columns at each end of the span (and of the
// mark span) are tested here, the columns between them are set as the test would set them.
// verify (FRGPU_VERIFY): tests every column as well and counts the cells that differ.
__global__ void capsuleKernel(Grid g, const double* capsules, const int* firstRow,
                              const long long* itemOffset, int capsuleCount, long long items,
                              unsigned long long* fill, unsigned long long* blocked,
                              unsigned long long* verify) {
  long long item = (long long)blockIdx.x * blockDim.x + threadIdx.x;
  if (item >= items) return;
  int low = 0, high = capsuleCount - 1;
  while (low < high) {
    int mid = (low + high + 1) >> 1;
    if (itemOffset[mid] <= item) low = mid; else high = mid - 1;
  }
  int k = low;
  int row = firstRow[k] + (int)(item - itemOffset[k]);
  const double* c = capsules + 6 * (size_t)k;
  double ax = c[0], ay = c[1], bx = c[2], by = c[3], radius = c[4], mark = c[5];
  double radiusSq = radius * radius;
  double markSq = mark * mark;
  double y = cy(g, row);
  double s0, s1;
  if (!capsuleSpan(ax, ay, bx, by, radius, y, &s0, &s1)) return;
  int first = colFrom(g, s0), last = colTo(g, s1);
  int from = max(0, first - 1);
  int to = min(g.cols - 1, last + 1);
  if (from > to) return;
  int innerFrom = first + 2, innerTo = last - 2;
  // the mark: closer than both the radius and the mark (all of the cut if mark >= radius)
  bool marking = mark > 0;
  int markInnerFrom = 1, markInnerTo = 0;
  int markFirst = 1, markLast = 0;
  bool markEdges = false;
  if (marking) {
    if (mark >= radius) {
      markInnerFrom = innerFrom;
      markInnerTo = innerTo;
    } else {
      double m0, m1;
      if (capsuleSpan(ax, ay, bx, by, mark, y, &m0, &m1)) {
        markFirst = colFrom(g, m0);
        markLast = colTo(g, m1);
        markInnerFrom = markFirst + 2;
        markInnerTo = markLast - 2;
        markEdges = true;
      }
    }
  }
  // tested columns: three at each end of the span and of the mark span
  int testFrom[4] = {from, max(from, last - 1), 0, 0};
  int testTo[4] = {min(to, first + 1), to, -1, -1};
  if (markEdges) {
    testFrom[2] = max(from, markFirst - 1);
    testTo[2] = min(to, markFirst + 1);
    testFrom[3] = max(from, markLast - 1);
    testTo[3] = min(to, markLast + 1);
  }
  int testedCol[12];
  unsigned char testedBits[12];
  int tested = 0;
  for (int r = 0; r < 4; r++) {
    for (int col = testFrom[r]; col <= testTo[r]; col++) {
      double distanceSq = segmentDistanceSq(cx(g, col), y, ax, ay, bx, by);
      unsigned char bits = 0;
      if (distanceSq < radiusSq) {
        bits = 1;
        if (marking && distanceSq < markSq) bits = 3;
      }
      testedCol[tested] = col;
      testedBits[tested] = bits;
      tested++;
    }
  }
  for (int w = from >> 6; w <= (to >> 6); w++) {
    unsigned long long clearMask = rangeMask(w, max(from, innerFrom), min(to, innerTo));
    unsigned long long markMask =
        marking ? rangeMask(w, max(from, markInnerFrom), min(to, markInnerTo)) : 0ULL;
    for (int i = 0; i < tested; i++) {
      if ((testedCol[i] >> 6) != w) continue;
      unsigned long long bit = 1ULL << (testedCol[i] & 63);
      // a tested column is decided by its test alone
      clearMask &= ~bit;
      markMask &= ~bit;
      if (testedBits[i] & 1) clearMask |= bit;
      if (testedBits[i] & 2) markMask |= bit;
    }
    if (verify != nullptr) {
      unsigned long long refClear = 0, refMark = 0;
      int c0 = max(from, w << 6), c1 = min(to, (w << 6) + 63);
      for (int col = c0; col <= c1; col++) {
        double distanceSq = segmentDistanceSq(cx(g, col), y, ax, ay, bx, by);
        if (distanceSq < radiusSq) {
          refClear |= 1ULL << (col & 63);
          if (marking && distanceSq < markSq) refMark |= 1ULL << (col & 63);
        }
      }
      unsigned long long diff = (refClear ^ clearMask) | (refMark ^ markMask);
      if (diff) atomicAdd(verify, (unsigned long long)__popcll(diff));
    }
    if (clearMask) atomicAnd(&fill[(size_t)row * g.words + w], ~clearMask);
    if (markMask) atomicOr(&blocked[(size_t)row * g.words + w], markMask);
  }
}

__global__ void cutPolygonKernel(Grid g, const double* xy, const int* chainStart,
                                 const int* polygonChain, const int* marks, const int* firstRow,
                                 const long long* itemOffset, int polygonCount, long long items,
                                 unsigned long long* fill, unsigned long long* blocked) {
  long long item = (long long)blockIdx.x * blockDim.x + threadIdx.x;
  if (item >= items) return;
  int low = 0, high = polygonCount - 1;
  while (low < high) {
    int mid = (low + high + 1) >> 1;
    if (itemOffset[mid] <= item) low = mid; else high = mid - 1;
  }
  int k = low;
  int row = firstRow[k] + (int)(item - itemOffset[k]);
  double y = cy(g, row);
  bool mark = marks[k] != 0;
  forEachSpan(xy, chainStart, polygonChain[k], polygonChain[k + 1], y, [&](double c0, double c1) {
    int from = colFrom(g, c0);
    int to = colTo(g, c1);
    if (from <= to) {
      if (mark) setRangeBits(blocked, g, row, from, to, true, true);
      setRangeBits(fill, g, row, from, to, false, true);
    }
  });
}

// ---------------------------------------------------------------------------------------------
// Connected components (4-connectivity): union-find, root = smallest linear index

// Labels are read through volatile pointers: concurrent threads on other multiprocessors update
// them, and a stale L1 copy could make a union stop before both roots are joined.
__device__ int findRoot(int* label, int x) {
  volatile int* v = label;
  while (true) {
    int parent = v[x];
    if (parent == x) return x;
    int grand = v[parent];
    v[x] = grand;  // path halving: always points to an ancestor (benign race)
    x = parent;
  }
}

__device__ void unite(int* label, int a, int b) {
  while (true) {
    a = findRoot(label, a);
    b = findRoot(label, b);
    if (a == b) return;
    if (a > b) {
      int t = a;
      a = b;
      b = t;
    }
    int old = atomicMin(&label[b], a);
    if (old == b) return;
    b = old;
  }
}

__global__ void cclInit(Grid g, const unsigned long long* fill, int* label) {
  long long i = (long long)blockIdx.x * blockDim.x + threadIdx.x;
  if (i >= (long long)g.cols * g.rows) return;
  int row = (int)(i / g.cols), col = (int)(i % g.cols);
  label[i] = getBit(fill, g, col, row) ? (int)i : -1;
}

__global__ void cclMerge(Grid g, const unsigned long long* fill, int* label) {
  long long i = (long long)blockIdx.x * blockDim.x + threadIdx.x;
  if (i >= (long long)g.cols * g.rows) return;
  int row = (int)(i / g.cols), col = (int)(i % g.cols);
  if (!getBit(fill, g, col, row)) return;
  if (col > 0 && getBit(fill, g, col - 1, row)) unite(label, (int)i, (int)i - 1);
  if (row > 0 && getBit(fill, g, col, row - 1)) unite(label, (int)i, (int)i - g.cols);
}

// Each thread writes only its own label, after a read-only walk to the root: path halving here
// could overwrite another cell's final root with an intermediate ancestor.
__global__ void cclCompress(Grid g, int* label) {
  long long i = (long long)blockIdx.x * blockDim.x + threadIdx.x;
  if (i >= (long long)g.cols * g.rows) return;
  volatile int* v = label;
  int x = v[i];
  if (x < 0) return;
  while (true) {
    int parent = v[x];
    if (parent == x) break;
    x = parent;
  }
  v[i] = x;
}

// ---------------------------------------------------------------------------------------------
// Probes: one thread per probe; emits (owner, component) pairs, skipping repeats of a row run.

__device__ void emit(int owner, int component, int* lastComponent, int* pairs, int capacity,
                     int* pairCount) {
  if (component == *lastComponent) return;
  *lastComponent = component;
  int slot = atomicAdd(pairCount, 1);
  if (slot < capacity) {
    pairs[2 * slot] = owner;
    pairs[2 * slot + 1] = component;
  }
}

__device__ bool anyBlocked(const Grid& g, const unsigned long long* blocked, double ax, double ay,
                           double bx, double by, double radius) {
  double radiusSq = radius * radius;
  int r0 = rowFrom(g, fmin(ay, by) - radius);
  int r1 = rowTo(g, fmax(ay, by) + radius);
  for (int row = r0; row <= r1; row++) {
    double y = cy(g, row);
    double s0, s1;
    if (!capsuleSpan(ax, ay, bx, by, radius, y, &s0, &s1)) continue;
    int from = max(0, colFrom(g, s0) - 1);
    int to = min(g.cols - 1, colTo(g, s1) + 1);
    for (int col = from; col <= to; col++) {
      if (getBit(blocked, g, col, row) &&
          segmentDistanceSq(cx(g, col), y, ax, ay, bx, by) <= radiusSq) {
        return true;
      }
    }
  }
  return false;
}

__device__ bool insidePolygon(const double* xy, const int* chainStart, int chainBegin,
                              int chainEnd, double x, double y) {
  bool result = false;
  for (int chain = chainBegin; chain < chainEnd; chain++) {
    int first = chainStart[chain];
    int last = chainStart[chain + 1] - 1;
    for (int i = first, j = last; i <= last; j = i++) {
      double ax = xy[2 * j], ay = xy[2 * j + 1];
      double bx = xy[2 * i], by = xy[2 * i + 1];
      if ((ay > y) != (by > y) && x < (bx - ax) * (y - ay) / (by - ay) + ax) result = !result;
    }
  }
  return result;
}

// One thread per probe: whether a spoke's path keeps the clearance (other kinds always count).
__global__ void spokeCheckKernel(Grid g, const unsigned long long* blocked, const double* probes,
                                 const int* kinds, int probeCount, unsigned char* ok) {
  int k = blockIdx.x * blockDim.x + threadIdx.x;
  if (k >= probeCount) return;
  const double* p = probes + 12 * (size_t)k;
  ok[k] = kinds[k] != FRGPU_PROBE_SPOKE || !anyBlocked(g, blocked, p[6], p[7], p[8], p[9], p[10]);
}

// Work items: one per (probe, row) in the probe's rows; emits (owner, component) pairs.
__global__ void probeRowKernel(Grid g, const unsigned long long* fill, const int* label,
                               const double* probes, const int* owners, const int* kinds,
                               const int* polygons, const double* polyXy,
                               const int* polyChainStart, const int* polyPolygonChain,
                               const double* boxes, const unsigned char* ok, const int* firstRow,
                               const long long* itemOffset, int probeCount, long long items,
                               int* pairs, int capacity, int* pairCount) {
  long long item = (long long)blockIdx.x * blockDim.x + threadIdx.x;
  if (item >= items) return;
  int low = 0, high = probeCount - 1;
  while (low < high) {
    int mid = (low + high + 1) >> 1;
    if (itemOffset[mid] <= item) low = mid; else high = mid - 1;
  }
  int k = low;
  if (!ok[k]) return;
  int row = firstRow[k] + (int)(item - itemOffset[k]);
  int owner = owners[k];
  int last = -1;
  double y = cy(g, row);
  if (kinds[k] == FRGPU_PROBE_INTERIOR) {
    int poly = polygons[k];
    int c0 = polyPolygonChain[poly], c1 = polyPolygonChain[poly + 1];
    const double* box = boxes + 4 * (size_t)k;
    for (int col = colFrom(g, box[0]); col <= colTo(g, box[2]); col++) {
      if (getBit(fill, g, col, row) &&
          insidePolygon(polyXy, polyChainStart, c0, c1, cx(g, col), y)) {
        emit(owner, label[(size_t)row * g.cols + col], &last, pairs, capacity, pairCount);
      }
    }
    return;
  }
  const double* p = probes + 12 * (size_t)k;
  double ax = p[0], ay = p[1], bx = p[2], by = p[3], radius = p[4];
  double radiusSq = radius * radius;
  double s0, s1;
  if (!capsuleSpan(ax, ay, bx, by, radius, y, &s0, &s1)) return;
  int from = max(0, colFrom(g, s0) - 1);
  int to = min(g.cols - 1, colTo(g, s1) + 1);
  for (int col = from; col <= to; col++) {
    if (getBit(fill, g, col, row) && segmentDistanceSq(cx(g, col), y, ax, ay, bx, by) <= radiusSq) {
      emit(owner, label[(size_t)row * g.cols + col], &last, pairs, capacity, pairCount);
    }
  }
}

// ---------------------------------------------------------------------------------------------
// Kept runs: maximal runs of fill cells whose component is kept.

__global__ void markKept(const int* pairs, int pairCount, unsigned char* kept) {
  int i = blockIdx.x * blockDim.x + threadIdx.x;
  if (i < pairCount) kept[pairs[2 * i + 1]] = 1;
}

// One thread per cell: the fill cells of kept components. A fill run in a row is one component,
// so the kept runs are exactly the maximal runs of these bits.
__global__ void keptBitsKernel(Grid g, const unsigned long long* fill, const int* label,
                               const unsigned char* kept, unsigned long long* keptBits) {
  long long i = (long long)blockIdx.x * blockDim.x + threadIdx.x;
  if (i >= (long long)g.cols * g.rows) return;
  int row = (int)(i / g.cols), col = (int)(i % g.cols);
  if (getBit(fill, g, col, row) && kept[label[i]]) {
    atomicOr(&keptBits[(size_t)row * g.words + (col >> 6)], 1ULL << (col & 63));
  }
}

// One thread per row: counts (write == false) or writes the kept runs.
__global__ void keptRuns(Grid g, const unsigned long long* keptBits, const int* rowOffset,
                         int* counts, int* from, int* to, bool write) {
  int row = blockIdx.x * blockDim.x + threadIdx.x;
  if (row >= g.rows) return;
  const unsigned long long* words = keptBits + (size_t)row * g.words;
  int count = 0;
  int base = write ? rowOffset[row] : 0;
  int runStart = -1;
  for (int w = 0; w < g.words; w++) {
    unsigned long long bits = words[w];
    unsigned long long previous = w > 0 ? (words[w - 1] >> 63) : 0ULL;
    unsigned long long next = w + 1 < g.words ? (words[w + 1] & 1ULL) : 0ULL;
    unsigned long long starts = bits & ~((bits << 1) | previous);
    unsigned long long ends = bits & ~((bits >> 1) | (next << 63));
    while (starts | ends) {
      int s0 = starts ? __ffsll((long long)starts) - 1 : 64;
      int e0 = ends ? __ffsll((long long)ends) - 1 : 64;
      if (s0 <= e0 && starts) {
        runStart = w * 64 + s0;
        starts &= starts - 1;
        if (s0 == e0) {
          // a run of one cell starts and ends here
          if (write) {
            from[base + count] = runStart;
            to[base + count] = runStart;
          }
          count++;
          ends &= ends - 1;
        }
      } else {
        if (write) {
          from[base + count] = runStart;
          to[base + count] = w * 64 + e0;
        }
        count++;
        ends &= ends - 1;
      }
    }
  }
  if (!write) counts[row] = count;
}

// Streams of the pour jobs. A job borrows one and gives it back, so there are never more streams
// than jobs that ran at the same time, however many threads called in over the run (the optimizer
// starts new threads every pass), and frgpu_close can wait for and destroy every one of them.
std::mutex streamMutex;
std::vector<cudaStream_t> idleStreams;
std::vector<cudaStream_t> allStreams;
std::once_flag poolConfigured;

cudaError_t borrowStream(cudaStream_t* out) {
  {
    std::lock_guard<std::mutex> lock(streamMutex);
    if (!idleStreams.empty()) {
      *out = idleStreams.back();
      idleStreams.pop_back();
      return cudaSuccess;
    }
  }
  // Keep freed blocks in the pool: by default it returns them to the system at every
  // synchronization, and each job would allocate its buffers from scratch.
  std::call_once(poolConfigured, [] {
    cudaMemPool_t pool;
    int device = 0;
    cudaGetDevice(&device);
    if (cudaDeviceGetDefaultMemPool(&pool, device) == cudaSuccess) {
      unsigned long long keep = ~0ULL;
      cudaMemPoolSetAttribute(pool, cudaMemPoolAttrReleaseThreshold, &keep);
    }
  });
  cudaStream_t created = nullptr;
  cudaError_t status = cudaStreamCreateWithFlags(&created, cudaStreamNonBlocking);
  if (status != cudaSuccess) return status;
  std::lock_guard<std::mutex> lock(streamMutex);
  allStreams.push_back(created);
  *out = created;
  return cudaSuccess;
}

// Gives the stream back when the job returns, whichever way it returns.
struct StreamLoan {
  cudaStream_t stream = nullptr;
  ~StreamLoan() {
    if (stream == nullptr) return;
    std::lock_guard<std::mutex> lock(streamMutex);
    idleStreams.push_back(stream);
  }
};

template <typename T>
struct DeviceBuffer {
  T* ptr = nullptr;
  cudaError_t allocate(size_t count, cudaStream_t s) {
    if (count == 0) return cudaSuccess;
    return cudaMallocAsync(&ptr, count * sizeof(T), s);
  }
  cudaError_t upload(const T* host, size_t count, cudaStream_t s) {
    cudaError_t e = allocate(count, s);
    if (e != cudaSuccess || count == 0) return e;
    return cudaMemcpyAsync(ptr, host, count * sizeof(T), cudaMemcpyHostToDevice, s);
  }
  void release(cudaStream_t s) {
    if (ptr) cudaFreeAsync(ptr, s);
    ptr = nullptr;
  }
};

int blocks(long long n, int threads) { return (int)((n + threads - 1) / threads); }

// Host copies of the reference's row bounds (the same expressions, in double).
int hostRowFrom(const Grid& g, double y) {
  double v = std::ceil((y - g.originY) / g.cell - 0.5);
  int r = v >= 2147483647.0 ? 2147483647 : v <= -2147483648.0 ? (-2147483647 - 1) : (int)v;
  return r < 0 ? 0 : r;
}
int hostRowTo(const Grid& g, double y) {
  double v = std::floor((y - g.originY) / g.cell - 0.5);
  int r = v >= 2147483647.0 ? 2147483647 : v <= -2147483648.0 ? (-2147483647 - 1) : (int)v;
  return r > g.rows - 1 ? g.rows - 1 : r;
}

}  // namespace

#define CHECK(call)                     \
  do {                                  \
    cudaError_t e_ = (call);            \
    if (e_ != cudaSuccess) {            \
      status = -100 - (int)e_;          \
      goto done;                        \
    }                                   \
  } while (0)

FRGPU_API int frgpu_pour_run(const double* grid, const int* counts, const double* areaXy,
                             const int* areaChainStart, const double* boardXy,
                             const int* boardChainStart, const double* capsules,
                             const double* cutXy, const int* cutChainStart,
                             const int* cutPolygonChain, const int* cutMarks,
                             const double* probes, const int* probeOwners, const int* probeKinds,
                             const int* probePolygons, const double* probeXy,
                             const int* probeChainStart, const int* probePolygonChain,
                             int** outPairs, int* outPairCount, int* outKeptRowStart,
                             int** outKept, int* outKeptCount, unsigned long long* debugFill) {
  std::shared_lock<std::shared_timed_mutex> lock(frgpu::gate());
  if (frgpu::closed()) return FRGPU_CLOSED;
  StreamLoan loan;
  if (cudaError_t borrowed = borrowStream(&loan.stream); borrowed != cudaSuccess) {
    cudaGetLastError();
    return -100 - (int)borrowed;
  }
  Grid g;
  g.originX = grid[0];
  g.originY = grid[1];
  g.cell = grid[2];
  g.cols = counts[FRGPU_COLS];
  g.rows = counts[FRGPU_ROWS];
  g.words = (g.cols + 63) >> 6;
  const int areaPoints = counts[FRGPU_AREA_POINTS], areaChains = counts[FRGPU_AREA_CHAINS];
  const int boardPoints = counts[FRGPU_BOARD_POINTS], boardChains = counts[FRGPU_BOARD_CHAINS];
  const int capsuleCount = counts[FRGPU_CAPSULES];
  const int cutPolygons = counts[FRGPU_CUT_POLYGONS], cutChains = counts[FRGPU_CUT_CHAINS],
            cutPoints = counts[FRGPU_CUT_POINTS];
  const int probeCount = counts[FRGPU_PROBES];
  const int probePolygonCount = counts[FRGPU_PROBE_POLYGONS],
            probeChains = counts[FRGPU_PROBE_CHAINS], probePoints = counts[FRGPU_PROBE_POINTS];
  const size_t cells = (size_t)g.cols * g.rows;
  const size_t wordsTotal = (size_t)g.words * g.rows;
  cudaStream_t s = loan.stream;
  int status = 0;

  DeviceBuffer<unsigned long long> fill, blocked, inside, keptBits;
  DeviceBuffer<double> dAreaXy, dBoardXy, dCaps, dCutXy, dProbes, dProbeXy, dProbeBoxes;
  DeviceBuffer<int> dAreaCS, dBoardCS, dCutCS, dCutPC, dCutMarks, dCapRow, dCutRow, dOwners,
      dKinds, dPolys, dProbeCS, dProbePC, label, dPairs, dPairCount, dRowCounts, dRowOffset,
      dFrom, dTo;
  DeviceBuffer<long long> dCapOff, dCutOff, dProbeOff;
  DeviceBuffer<unsigned char> kept, dProbeOk;
  DeviceBuffer<int> dProbeRow;
  DeviceBuffer<unsigned long long> dVerify;
  std::vector<int> capRow, cutRow, rowCounts, rowOffset, probeRow;
  std::vector<long long> capOff, cutOff, probeOff;
  std::vector<double> probeBoxes;
  long long capItems = 0, cutItems = 0, probeItems = 0;
  int pairCount = 0;
  // Device room for the pairs; a job that finds more runs its probes once more with exact room.
  int pairCapacity = probeCount * 16 > 4096 ? probeCount * 16 : 4096;
  // Results in host memory, handed to the caller (frgpu_free) only on success.
  int* hostPairs = nullptr;
  int* hostKept = nullptr;
  *outPairs = nullptr;
  *outPairCount = 0;
  *outKept = nullptr;
  *outKeptCount = 0;
  const int T = 256;
  // FRGPU_PROFILE=1: time the stages with events and print them to stderr.
  static const bool profile = std::getenv("FRGPU_PROFILE") != nullptr;
  // FRGPU_VERIFY=1: the capsule cut also tests every column and counts the cells that differ.
  static const bool verify = std::getenv("FRGPU_VERIFY") != nullptr;
  unsigned long long verifyCount = 0;
  auto wallStart = std::chrono::steady_clock::now();
  cudaEvent_t ev[7] = {};
  if (profile) {
    for (auto& e : ev) cudaEventCreate(&e);
    cudaEventRecord(ev[0], s);
  }

  CHECK(fill.allocate(wordsTotal, s));
  CHECK(blocked.allocate(wordsTotal, s));
  CHECK(cudaMemsetAsync(fill.ptr, 0, wordsTotal * 8, s));
  CHECK(cudaMemsetAsync(blocked.ptr, 0, wordsTotal * 8, s));

  // 1. the pour outline, clipped to the board outline
  CHECK(dAreaXy.upload(areaXy, 2 * (size_t)areaPoints, s));
  CHECK(dAreaCS.upload(areaChainStart, (size_t)areaChains + 1, s));
  {
    double minY = DBL_MAX, maxY = -DBL_MAX;
    for (int i = 0; i < areaPoints; i++) {
      minY = std::fmin(minY, areaXy[2 * i + 1]);
      maxY = std::fmax(maxY, areaXy[2 * i + 1]);
    }
    int r0 = hostRowFrom(g, minY), r1 = hostRowTo(g, maxY);
    if (r0 <= r1)
      scanInteriorKernel<<<blocks(r1 - r0 + 1, T), T, 0, s>>>(g, dAreaXy.ptr, dAreaCS.ptr,
                                                              areaChains, r0, r1, fill.ptr, true);
  }
  if (boardPoints > 0) {
    CHECK(inside.allocate(wordsTotal, s));
    CHECK(cudaMemsetAsync(inside.ptr, 0, wordsTotal * 8, s));
    CHECK(dBoardXy.upload(boardXy, 2 * (size_t)boardPoints, s));
    CHECK(dBoardCS.upload(boardChainStart, (size_t)boardChains + 1, s));
    double minY = DBL_MAX, maxY = -DBL_MAX;
    for (int i = 0; i < boardPoints; i++) {
      minY = std::fmin(minY, boardXy[2 * i + 1]);
      maxY = std::fmax(maxY, boardXy[2 * i + 1]);
    }
    int r0 = hostRowFrom(g, minY), r1 = hostRowTo(g, maxY);
    if (r0 <= r1)
      scanInteriorKernel<<<blocks(r1 - r0 + 1, T), T, 0, s>>>(
          g, dBoardXy.ptr, dBoardCS.ptr, boardChains, r0, r1, inside.ptr, true);
    andKernel<<<blocks((long long)wordsTotal, T), T, 0, s>>>(fill.ptr, inside.ptr, wordsTotal);
  }

  if (profile) cudaEventRecord(ev[1], s);
  // 2. cut polygons (interiors) and capsules, in any order
  if (cutPolygons > 0) {
    cutRow.resize(cutPolygons);
    cutOff.resize(cutPolygons);
    for (int k = 0; k < cutPolygons; k++) {
      double minY = DBL_MAX, maxY = -DBL_MAX;
      for (int i = cutChainStart[cutPolygonChain[k]]; i < cutChainStart[cutPolygonChain[k + 1]];
           i++) {
        minY = std::fmin(minY, cutXy[2 * i + 1]);
        maxY = std::fmax(maxY, cutXy[2 * i + 1]);
      }
      int r0 = hostRowFrom(g, minY), r1 = hostRowTo(g, maxY);
      cutRow[k] = r0;
      cutOff[k] = cutItems;
      cutItems += r1 >= r0 ? (r1 - r0 + 1) : 0;
    }
    if (cutItems > 0) {
      CHECK(dCutXy.upload(cutXy, 2 * (size_t)cutPoints, s));
      CHECK(dCutCS.upload(cutChainStart, (size_t)cutChains + 1, s));
      CHECK(dCutPC.upload(cutPolygonChain, (size_t)cutPolygons + 1, s));
      CHECK(dCutMarks.upload(cutMarks, (size_t)cutPolygons, s));
      CHECK(dCutRow.upload(cutRow.data(), cutRow.size(), s));
      CHECK(dCutOff.upload(cutOff.data(), cutOff.size(), s));
      cutPolygonKernel<<<blocks(cutItems, T), T, 0, s>>>(
          g, dCutXy.ptr, dCutCS.ptr, dCutPC.ptr, dCutMarks.ptr, dCutRow.ptr, dCutOff.ptr,
          cutPolygons, cutItems, fill.ptr, blocked.ptr);
    }
  }
  if (profile) cudaEventRecord(ev[2], s);
  if (capsuleCount > 0) {
    capRow.resize(capsuleCount);
    capOff.resize(capsuleCount);
    for (int k = 0; k < capsuleCount; k++) {
      const double* c = capsules + 6 * (size_t)k;
      int r0 = hostRowFrom(g, std::fmin(c[1], c[3]) - c[4]);
      int r1 = hostRowTo(g, std::fmax(c[1], c[3]) + c[4]);
      capRow[k] = r0;
      capOff[k] = capItems;
      capItems += r1 >= r0 ? (r1 - r0 + 1) : 0;
    }
    if (capItems > 0) {
      CHECK(dCaps.upload(capsules, 6 * (size_t)capsuleCount, s));
      CHECK(dCapRow.upload(capRow.data(), capRow.size(), s));
      CHECK(dCapOff.upload(capOff.data(), capOff.size(), s));
      if (verify) {
        CHECK(dVerify.allocate(1, s));
        CHECK(cudaMemsetAsync(dVerify.ptr, 0, sizeof(unsigned long long), s));
      }
      capsuleKernel<<<blocks(capItems, T), T, 0, s>>>(g, dCaps.ptr, dCapRow.ptr, dCapOff.ptr,
                                                       capsuleCount, capItems, fill.ptr,
                                                       blocked.ptr, dVerify.ptr);
      if (verify) {
        CHECK(cudaMemcpyAsync(&verifyCount, dVerify.ptr, sizeof(unsigned long long),
                              cudaMemcpyDeviceToHost, s));
      }
    }
  }

  if (profile) cudaEventRecord(ev[3], s);
  // 3. components
  CHECK(label.allocate(cells, s));
  cclInit<<<blocks((long long)cells, T), T, 0, s>>>(g, fill.ptr, label.ptr);
  cclMerge<<<blocks((long long)cells, T), T, 0, s>>>(g, fill.ptr, label.ptr);
  cclCompress<<<blocks((long long)cells, T), T, 0, s>>>(g, label.ptr);

  if (profile) cudaEventRecord(ev[4], s);
  // 4. probes: spoke checks, then one work item per (probe, row)
  CHECK(dPairs.allocate(2 * (size_t)pairCapacity, s));
  CHECK(dPairCount.allocate(1, s));
  CHECK(cudaMemsetAsync(dPairCount.ptr, 0, sizeof(int), s));
  if (probeCount > 0) {
    probeRow.resize(probeCount);
    probeOff.resize(probeCount);
    probeBoxes.assign(4 * (size_t)probeCount, 0.0);
    for (int k = 0; k < probeCount; k++) {
      int r0, r1;
      if (probeKinds[k] == FRGPU_PROBE_INTERIOR) {
        int poly = probePolygons[k];
        double minX = DBL_MAX, minY = DBL_MAX, maxX = -DBL_MAX, maxY = -DBL_MAX;
        for (int i = probeChainStart[probePolygonChain[poly]];
             i < probeChainStart[probePolygonChain[poly + 1]]; i++) {
          minX = std::fmin(minX, probeXy[2 * i]);
          maxX = std::fmax(maxX, probeXy[2 * i]);
          minY = std::fmin(minY, probeXy[2 * i + 1]);
          maxY = std::fmax(maxY, probeXy[2 * i + 1]);
        }
        probeBoxes[4 * k] = minX;
        probeBoxes[4 * k + 1] = minY;
        probeBoxes[4 * k + 2] = maxX;
        probeBoxes[4 * k + 3] = maxY;
        r0 = hostRowFrom(g, minY);
        r1 = hostRowTo(g, maxY);
      } else {
        const double* q = probes + 12 * (size_t)k;
        r0 = hostRowFrom(g, std::fmin(q[1], q[3]) - q[4]);
        r1 = hostRowTo(g, std::fmax(q[1], q[3]) + q[4]);
      }
      probeRow[k] = r0;
      probeOff[k] = probeItems;
      probeItems += r1 >= r0 ? (r1 - r0 + 1) : 0;
    }
    CHECK(dProbes.upload(probes, 12 * (size_t)probeCount, s));
    CHECK(dOwners.upload(probeOwners, (size_t)probeCount, s));
    CHECK(dKinds.upload(probeKinds, (size_t)probeCount, s));
    CHECK(dPolys.upload(probePolygons, (size_t)probeCount, s));
    CHECK(dProbeBoxes.upload(probeBoxes.data(), probeBoxes.size(), s));
    CHECK(dProbeRow.upload(probeRow.data(), probeRow.size(), s));
    CHECK(dProbeOff.upload(probeOff.data(), probeOff.size(), s));
    CHECK(dProbeOk.allocate((size_t)probeCount, s));
    if (probePolygonCount > 0) {
      CHECK(dProbeXy.upload(probeXy, 2 * (size_t)probePoints, s));
      CHECK(dProbeCS.upload(probeChainStart, (size_t)probeChains + 1, s));
      CHECK(dProbePC.upload(probePolygonChain, (size_t)probePolygonCount + 1, s));
    }
    spokeCheckKernel<<<blocks(probeCount, T), T, 0, s>>>(g, blocked.ptr, dProbes.ptr, dKinds.ptr,
                                                          probeCount, dProbeOk.ptr);
    if (probeItems > 0) {
      probeRowKernel<<<blocks(probeItems, T), T, 0, s>>>(
          g, fill.ptr, label.ptr, dProbes.ptr, dOwners.ptr, dKinds.ptr, dPolys.ptr, dProbeXy.ptr,
          dProbeCS.ptr, dProbePC.ptr, dProbeBoxes.ptr, dProbeOk.ptr, dProbeRow.ptr, dProbeOff.ptr,
          probeCount, probeItems, dPairs.ptr, pairCapacity, dPairCount.ptr);
    }
  }
  CHECK(cudaMemcpyAsync(&pairCount, dPairCount.ptr, sizeof(int), cudaMemcpyDeviceToHost, s));
  CHECK(cudaStreamSynchronize(s));
  if (pairCount > pairCapacity) {
    // The pair set does not depend on the room: run the probes again with enough of it.
    pairCapacity = pairCount;
    dPairs.release(s);
    CHECK(dPairs.allocate(2 * (size_t)pairCapacity, s));
    CHECK(cudaMemsetAsync(dPairCount.ptr, 0, sizeof(int), s));
    probeRowKernel<<<blocks(probeItems, T), T, 0, s>>>(
        g, fill.ptr, label.ptr, dProbes.ptr, dOwners.ptr, dKinds.ptr, dPolys.ptr, dProbeXy.ptr,
        dProbeCS.ptr, dProbePC.ptr, dProbeBoxes.ptr, dProbeOk.ptr, dProbeRow.ptr, dProbeOff.ptr,
        probeCount, probeItems, dPairs.ptr, pairCapacity, dPairCount.ptr);
    CHECK(cudaMemcpyAsync(&pairCount, dPairCount.ptr, sizeof(int), cudaMemcpyDeviceToHost, s));
    CHECK(cudaStreamSynchronize(s));
    if (pairCount > pairCapacity) {
      CHECK(cudaErrorUnknown);
    }
  }
  if (pairCount > 0) {
    hostPairs = static_cast<int*>(std::malloc(2 * (size_t)pairCount * sizeof(int)));
    if (hostPairs == nullptr) CHECK(cudaErrorMemoryAllocation);
    CHECK(cudaMemcpyAsync(hostPairs, dPairs.ptr, 2 * (size_t)pairCount * sizeof(int),
                          cudaMemcpyDeviceToHost, s));
  }

  if (profile) cudaEventRecord(ev[5], s);
  // 5. kept runs
  CHECK(kept.allocate(cells, s));
  CHECK(cudaMemsetAsync(kept.ptr, 0, cells, s));
  if (pairCount > 0) markKept<<<blocks(pairCount, T), T, 0, s>>>(dPairs.ptr, pairCount, kept.ptr);
  CHECK(keptBits.allocate(wordsTotal, s));
  CHECK(cudaMemsetAsync(keptBits.ptr, 0, wordsTotal * 8, s));
  keptBitsKernel<<<blocks((long long)cells, T), T, 0, s>>>(g, fill.ptr, label.ptr, kept.ptr,
                                                           keptBits.ptr);
  CHECK(dRowCounts.allocate(g.rows, s));
  keptRuns<<<blocks(g.rows, T), T, 0, s>>>(g, keptBits.ptr, nullptr, dRowCounts.ptr, nullptr,
                                           nullptr, false);
  rowCounts.resize(g.rows);
  CHECK(cudaMemcpyAsync(rowCounts.data(), dRowCounts.ptr, g.rows * sizeof(int),
                        cudaMemcpyDeviceToHost, s));
  CHECK(cudaStreamSynchronize(s));
  rowOffset.resize(g.rows);
  {
    long long total = 0;
    for (int r = 0; r < g.rows; r++) {
      rowOffset[r] = (int)total;
      outKeptRowStart[r] = (int)total;
      total += rowCounts[r];
    }
    outKeptRowStart[g.rows] = (int)total;
    if (total > 0) {
      hostKept = static_cast<int*>(std::malloc(2 * (size_t)total * sizeof(int)));
      if (hostKept == nullptr) CHECK(cudaErrorMemoryAllocation);
      CHECK(dRowOffset.upload(rowOffset.data(), rowOffset.size(), s));
      CHECK(dFrom.allocate((size_t)total, s));
      CHECK(dTo.allocate((size_t)total, s));
      keptRuns<<<blocks(g.rows, T), T, 0, s>>>(g, keptBits.ptr, dRowOffset.ptr, nullptr,
                                               dFrom.ptr, dTo.ptr, true);
      CHECK(cudaMemcpyAsync(hostKept, dFrom.ptr, total * sizeof(int), cudaMemcpyDeviceToHost, s));
      CHECK(cudaMemcpyAsync(hostKept + total, dTo.ptr, total * sizeof(int),
                            cudaMemcpyDeviceToHost, s));
    }
    *outKeptCount = (int)total;
  }
  if (debugFill != nullptr) {
    CHECK(cudaMemcpyAsync(debugFill, fill.ptr, wordsTotal * 8, cudaMemcpyDeviceToHost, s));
  }
  CHECK(cudaGetLastError());
  CHECK(cudaStreamSynchronize(s));
  if (verify) {
    static std::atomic<long long> verifiedJobs{0};
    static std::atomic<unsigned long long> differingCells{0};
    long long jobs = ++verifiedJobs;
    unsigned long long total = (differingCells += verifyCount);
    if (verifyCount != 0) {
      std::fprintf(stderr, "frgpu verify: %dx%d job with %d capsules: %llu cells differ%c",
                   g.cols, g.rows, capsuleCount, verifyCount, 10);
    }
    if (jobs % 1000 == 0) {
      std::fprintf(stderr, "frgpu verify: %lld jobs, %llu cells differ%c", jobs, total, 10);
    }
  }
  if (profile) {
    cudaEventRecord(ev[6], s);
    cudaEventSynchronize(ev[6]);
    float t[6];
    for (int i = 0; i < 6; i++) cudaEventElapsedTime(&t[i], ev[i], ev[i + 1]);
    std::fprintf(stderr,
                 "frgpu pour %dx%d: outline %.2f ms, cut polygons %.2f (%d), capsules %.2f (%d), "
                 "labels %.2f, probes %.2f (%d), kept runs %.2f, pairs %d, wall %.2f ms%c",
                 g.cols, g.rows, t[0], t[1], cutPolygons, t[2], capsuleCount, t[3], t[4],
                 probeCount, t[5], pairCount,
                 std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() -
                                                           wallStart)
                     .count(),
                 10);
    for (auto& e : ev) cudaEventDestroy(e);
  }

done:
  fill.release(s);
  blocked.release(s);
  inside.release(s);
  dAreaXy.release(s);
  dBoardXy.release(s);
  dCaps.release(s);
  dCutXy.release(s);
  dProbes.release(s);
  dProbeXy.release(s);
  dAreaCS.release(s);
  dBoardCS.release(s);
  dCutCS.release(s);
  dCutPC.release(s);
  dCutMarks.release(s);
  dCapRow.release(s);
  dCutRow.release(s);
  dOwners.release(s);
  dKinds.release(s);
  dPolys.release(s);
  dProbeCS.release(s);
  dProbePC.release(s);
  label.release(s);
  dPairs.release(s);
  dPairCount.release(s);
  dRowCounts.release(s);
  dRowOffset.release(s);
  dFrom.release(s);
  dTo.release(s);
  dCapOff.release(s);
  dCutOff.release(s);
  kept.release(s);
  keptBits.release(s);
  dProbeBoxes.release(s);
  dProbeOff.release(s);
  dProbeOk.release(s);
  dProbeRow.release(s);
  dVerify.release(s);
  cudaStreamSynchronize(s);
  cudaGetLastError();
  if (status == 0) {
    *outPairs = hostPairs;
    *outPairCount = pairCount;
    *outKept = hostKept;
  } else {
    std::free(hostPairs);
    std::free(hostKept);
    *outPairCount = 0;
    *outKeptCount = 0;
  }
  return status;
}

FRGPU_API void frgpu_free(void* buffer) { std::free(buffer); }

namespace frgpu {

std::shared_timed_mutex& gate() {
  static std::shared_timed_mutex instance;
  return instance;
}

std::atomic<bool>& closed() {
  static std::atomic<bool> instance{false};
  return instance;
}

bool pourStreamsIdle(Deadline deadline) {
  std::lock_guard<std::mutex> lock(streamMutex);
  for (cudaStream_t s : allStreams) {
    if (!drain(s, deadline)) return false;
  }
  return true;
}

void releasePourStreams() {
  std::lock_guard<std::mutex> lock(streamMutex);
  for (cudaStream_t s : allStreams) cudaStreamDestroy(s);
  allStreams.clear();
  idleStreams.clear();
  cudaGetLastError();
}

}  // namespace frgpu

FRGPU_API int frgpu_close(int timeoutMs) {
  // The outcome of the call that closed the library; a later call reports it again.
  static int outcome = FRGPU_BUSY;
  frgpu::Deadline deadline =
      std::chrono::steady_clock::now() + std::chrono::milliseconds(timeoutMs > 0 ? timeoutMs : 0);
  // New jobs return FRGPU_CLOSED from here on, also when a running job keeps the gate past the
  // deadline (the device is then left as it is: the caller ends the process without it).
  frgpu::closed() = true;
  std::unique_lock<std::shared_timed_mutex> lock(frgpu::gate(), std::defer_lock);
  if (!lock.try_lock_until(deadline)) return FRGPU_BUSY;
  if (outcome != FRGPU_BUSY) return outcome;
  if (!frgpu::pourStreamsIdle(deadline) || !frgpu::rescueBuffersIdle(deadline)) {
    // Queued work that does not finish means the device stopped answering; releasing the
    // context would wait for it forever.
    outcome = FRGPU_STUCK;
    return outcome;
  }
  frgpu::releaseRescueBuffers();
  frgpu::releasePourStreams();
  cudaDeviceReset();
  outcome = FRGPU_RELEASED;
  return outcome;
}

FRGPU_API void frgpu_shutdown() { frgpu_close(INT_MAX); }
