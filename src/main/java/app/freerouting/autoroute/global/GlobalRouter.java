package app.freerouting.autoroute.global;

import app.freerouting.autoroute.global.GlobalDemand.Connection;
import app.freerouting.autoroute.global.GlobalDemand.Terminal;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Negotiated-congestion global routing (PathFinder) on a {@link GlobalGrid}: every connection is
 * routed once, then the connections that cross an edge used beyond its capacity are ripped up and
 * routed again, with a cost that grows on the edges that stay overused. Capacities are soft: an
 * overused edge only costs more.
 *
 * <p>The result is the same in every run: costs are integers, the connections are routed in a fixed
 * order, and the search breaks ties by node number.
 */
final class GlobalRouter {

  /** The cost of one cell step on a layer at trace cost 1. */
  static final int STEP = 100;

  private static final int NODE_BITS = 24;
  private static final long NODE_MASK = (1L << NODE_BITS) - 1;
  private static final int MAX_HISTORY = 1 << 16;

  private final GlobalGrid grid;
  private final int[] costEast;
  private final int[] costNorth;
  private final int viaCost;
  private final int minEast;
  private final int minNorth;

  final int[] useEast;
  final int[] useNorth;
  private final int[] historyEast;
  private final int[] historyNorth;

  /** The weight of present overuse, in halves. */
  private int present = 1;

  // search state, reused: a node's distance is valid when its stamp is the current search
  private final long[] distance;
  private final int[] stamp;
  private final int[] parent;
  private int search;
  private long[] heap = new long[1024];
  private int heapSize;

  /**
   * Creates a router with empty congestion state.
   *
   * @param costEast per layer, the cost of a step east or west
   * @param costNorth per layer, the cost of a step north or south
   * @param viaCost the cost of a via between neighbouring routing layers
   */
  GlobalRouter(GlobalGrid grid, int[] costEast, int[] costNorth, int viaCost) {
    if (grid.nodeCount() > NODE_MASK) {
      throw new IllegalArgumentException("global grid too large: " + grid.nodeCount());
    }
    this.grid = grid;
    this.costEast = costEast;
    this.costNorth = costNorth;
    this.viaCost = viaCost;
    int east = Integer.MAX_VALUE;
    int north = Integer.MAX_VALUE;
    for (int layer = 0; layer < grid.layers; layer++) {
      if (grid.active[layer]) {
        east = Math.min(east, costEast[layer]);
        north = Math.min(north, costNorth[layer]);
      }
    }
    this.minEast = east == Integer.MAX_VALUE ? 0 : east;
    this.minNorth = north == Integer.MAX_VALUE ? 0 : north;
    int nodes = grid.nodeCount();
    this.useEast = new int[nodes];
    this.useNorth = new int[nodes];
    this.historyEast = new int[nodes];
    this.historyNorth = new int[nodes];
    this.distance = new long[nodes];
    this.stamp = new int[nodes];
    this.parent = new int[nodes];
  }

  /** The outcome: per connection its nodes from start to end (null if none was found). */
  record Result(
      List<Connection> connections,
      int[][] paths,
      int iterations,
      int initialOverflow,
      int overflow,
      int overflowEdges) {}

  /** The routing order: short connections first, then by net and position in the list. */
  static Integer[] order(List<Connection> connections) {
    Integer[] order = new Integer[connections.size()];
    for (int i = 0; i < order.length; i++) {
      order[i] = i;
    }
    Arrays.sort(
        order,
        Comparator.comparingInt((Integer i) -> connections.get(i).span())
            .thenComparingInt(i -> connections.get(i).net())
            .thenComparingInt(i -> i));
    return order;
  }

  Result route(List<Connection> connections, int maxIterations) {
    Integer[] order = order(connections);
    int[][] paths = new int[connections.size()][];
    for (int i : order) {
      paths[i] = search(connections.get(i));
      addUsage(paths[i], 1);
    }
    int initialOverflow = overflow();
    int iterations = 0;
    while (iterations < maxIterations && overflow() > 0) {
      iterations++;
      raiseHistory();
      present = present * 3 / 2 + 1;
      for (int i : order) {
        if (crossesOverflow(paths[i])) {
          addUsage(paths[i], -1);
          paths[i] = search(connections.get(i));
          addUsage(paths[i], 1);
        }
      }
    }
    return new Result(connections, paths, iterations, initialOverflow, overflow(), overflowEdges());
  }

  /** The total use beyond capacity over all edges. */
  int overflow() {
    int total = 0;
    for (int e = 0; e < useEast.length; e++) {
      total += Math.max(0, useEast[e] - grid.capEast[e]);
      total += Math.max(0, useNorth[e] - grid.capNorth[e]);
    }
    return total;
  }

  private int overflowEdges() {
    int count = 0;
    for (int e = 0; e < useEast.length; e++) {
      if (useEast[e] > grid.capEast[e]) {
        count++;
      }
      if (useNorth[e] > grid.capNorth[e]) {
        count++;
      }
    }
    return count;
  }

  private void raiseHistory() {
    for (int e = 0; e < useEast.length; e++) {
      int east = useEast[e] - grid.capEast[e];
      if (east > 0) {
        historyEast[e] = Math.min(MAX_HISTORY, historyEast[e] + east);
      }
      int north = useNorth[e] - grid.capNorth[e];
      if (north > 0) {
        historyNorth[e] = Math.min(MAX_HISTORY, historyNorth[e] + north);
      }
    }
  }

  private boolean crossesOverflow(int[] path) {
    if (path == null) {
      return false;
    }
    for (int i = 0; i + 1 < path.length; i++) {
      int a = Math.min(path[i], path[i + 1]);
      int step = Math.abs(path[i] - path[i + 1]);
      if (step == 1 && useEast[a] > grid.capEast[a]
          || step == grid.cols && useNorth[a] > grid.capNorth[a]) {
        return true;
      }
    }
    return false;
  }

  private void addUsage(int[] path, int delta) {
    if (path == null) {
      return;
    }
    for (int i = 0; i + 1 < path.length; i++) {
      int a = Math.min(path[i], path[i + 1]);
      int step = Math.abs(path[i] - path[i + 1]);
      if (step == 1) {
        useEast[a] += delta;
      } else if (step == grid.cols) {
        useNorth[a] += delta;
      }
    }
  }

  /** The cost of crossing an edge once more, given its use, capacity and history. */
  private long edgeCost(int base, int use, int capacity, int history) {
    long cost = (long) base * (1 + history);
    int over = use + 1 - capacity;
    if (over > 0) {
      cost += (long) base * present * over / 2;
    }
    return cost;
  }

  /** A* from the cells of the start terminal to those of the end terminal, in a window. */
  private int[] search(Connection connection) {
    Terminal from = connection.from();
    Terminal to = connection.to();
    int span = connection.span();
    int margin = 3 + span / 4;
    final int col0 = Math.max(0, Math.min(from.col(), to.col()) - margin);
    final int col1 = Math.min(grid.cols - 1, Math.max(from.col(), to.col()) + margin);
    final int row0 = Math.max(0, Math.min(from.row(), to.row()) - margin);
    final int row1 = Math.min(grid.rows - 1, Math.max(from.row(), to.row()) + margin);
    search++;
    heapSize = 0;
    for (int layer = from.firstLayer(); layer <= from.lastLayer(); layer++) {
      if (grid.active[layer]) {
        relax(grid.node(layer, from.col(), from.row()), -1, 0, to);
      }
    }
    int layerNodes = grid.rows * grid.cols;
    while (heapSize > 0) {
      long key = pop();
      int node = (int) (key & NODE_MASK);
      int layer = node / layerNodes;
      int rest = node - layer * layerNodes;
      int row = rest / grid.cols;
      int col = rest - row * grid.cols;
      long g = distance[node];
      if ((key >>> NODE_BITS) != g + heuristic(col, row, to)) {
        continue; // a stale entry
      }
      if (col == to.col()
          && row == to.row()
          && to.firstLayer() <= layer
          && layer <= to.lastLayer()) {
        return path(node);
      }
      if (col < col1) {
        relax(
            node + 1,
            node,
            g + edgeCost(costEast[layer], useEast[node], grid.capEast[node], historyEast[node]),
            to);
      }
      if (col > col0) {
        int e = node - 1;
        relax(
            e,
            node,
            g + edgeCost(costEast[layer], useEast[e], grid.capEast[e], historyEast[e]),
            to);
      }
      if (row < row1) {
        relax(
            node + grid.cols,
            node,
            g + edgeCost(costNorth[layer], useNorth[node], grid.capNorth[node], historyNorth[node]),
            to);
      }
      if (row > row0) {
        int e = node - grid.cols;
        relax(
            e,
            node,
            g + edgeCost(costNorth[layer], useNorth[e], grid.capNorth[e], historyNorth[e]),
            to);
      }
      for (int up = layer + 1; up < grid.layers; up++) {
        if (grid.active[up]) {
          relax(node + (up - layer) * layerNodes, node, g + viaCost, to);
          break;
        }
      }
      for (int down = layer - 1; down >= 0; down--) {
        if (grid.active[down]) {
          relax(node - (layer - down) * layerNodes, node, g + viaCost, to);
          break;
        }
      }
    }
    return null;
  }

  private long heuristic(int col, int row, Terminal to) {
    return (long) Math.abs(col - to.col()) * minEast + (long) Math.abs(row - to.row()) * minNorth;
  }

  private void relax(int node, int from, long g, Terminal to) {
    if (stamp[node] == search && distance[node] <= g) {
      return;
    }
    stamp[node] = search;
    distance[node] = g;
    parent[node] = from;
    int layerNodes = grid.rows * grid.cols;
    int rest = node % layerNodes;
    push(((g + heuristic(rest % grid.cols, rest / grid.cols, to)) << NODE_BITS) | node);
  }

  private int[] path(int end) {
    int length = 0;
    for (int node = end; node >= 0; node = parent[node]) {
      length++;
    }
    int[] result = new int[length];
    for (int node = end, i = length - 1; node >= 0; node = parent[node], i--) {
      result[i] = node;
    }
    return result;
  }

  private void push(long key) {
    if (heapSize == heap.length) {
      heap = Arrays.copyOf(heap, heap.length * 2);
    }
    int i = heapSize++;
    while (i > 0) {
      int up = (i - 1) >>> 1;
      if (heap[up] <= key) {
        break;
      }
      heap[i] = heap[up];
      i = up;
    }
    heap[i] = key;
  }

  private long pop() {
    long top = heap[0];
    long last = heap[--heapSize];
    int i = 0;
    while (true) {
      int child = 2 * i + 1;
      if (child >= heapSize) {
        break;
      }
      if (child + 1 < heapSize && heap[child + 1] < heap[child]) {
        child++;
      }
      if (heap[child] >= last) {
        break;
      }
      heap[i] = heap[child];
      i = child;
    }
    if (heapSize > 0) {
      heap[i] = last;
    }
    return top;
  }
}
