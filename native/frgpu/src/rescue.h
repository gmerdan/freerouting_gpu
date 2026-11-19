// C ABI of the raster rescue search (see rescue.cu). Mirrored by
// app.freerouting.autoroute.raster.GpuRescueSearch; the Java search in RasterRescueRouter is the
// reference it must match node for node.
#pragma once

#include "pour.h"

// Shortest path over a layered raster: layers x rows x cols cells, node number
// (layer * rows + row) * cols + col. Every bit set is laid out as rows of words = (cols + 63) / 64
// 64-bit words, bit (col & 63) of word col >> 6.
//
//   freeBits    layers * rows * words: where the trace's centre line may run (a layer not routed
//               on is all zero)
//   layerUsed   layers flags: 1 when the layer has a raster; a layer without one (a power layer)
//               is entered only by a via that lands on a target, and left only by a via
//   viaBits     rows * words, or null when no via may be placed: where a via of the net fits
//   viaFirst, viaLast  the layers the via spans
//   stepCost    8 * layers: the cost of a step in direction d (dx, dy as in the Java reference)
//   viaCost     the cost of a via
//   seedBits, targetBits  layers * rows * words
//
// Distances are exact for every node closer than the nearest target. The end is the lowest
// numbered target at that distance; the path is walked back from it, each step to the lowest
// numbered neighbour whose distance plus the step's cost equals the node's distance.
//
// Returns the number of nodes of the path (from a seed to the end; *outPath is allocated by the
// library and released with frgpu_free), 0 when no target is reachable, FRGPU_CLOSED after
// frgpu_close, or -100 - cudaError.
FRGPU_API int frgpu_rescue_search(int layers, int rows, int cols,
                                  const unsigned long long* freeBits,
                                  const unsigned char* layerUsed,
                                  const unsigned long long* viaBits, int viaFirst, int viaLast,
                                  const int* stepCost, int viaCost,
                                  const unsigned long long* seedBits,
                                  const unsigned long long* targetBits, int** outPath);
