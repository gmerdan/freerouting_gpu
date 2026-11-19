package app.freerouting.autoroute.global;

import app.freerouting.board.facade.BasicBoard;
import app.freerouting.board.model.items.DrillItem;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.Trace;
import app.freerouting.geometry.planar.FloatPoint;
import app.freerouting.rules.Net;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The connections the global router routes: for each signal net, a spanning tree over its connected
 * sets, each edge between the closest terminals of two sets. Plane nets are left out: their items
 * reach the plane through a via.
 */
final class GlobalDemand {

  private GlobalDemand() {}

  /** Where a connection may start or end: a cell on a range of layers. */
  record Terminal(int firstLayer, int lastLayer, int col, int row) {}

  /** A connection between two terminals of a net. */
  record Connection(int net, Terminal from, Terminal to) {

    /** Half the perimeter of the bounding box, in cells. */
    int span() {
      return Math.abs(from.col - to.col) + Math.abs(from.row - to.row);
    }
  }

  static List<Connection> build(BasicBoard board, GlobalGrid grid) {
    List<Connection> result = new ArrayList<>();
    int maxNet = board.rules.nets.maxNetNumber();
    for (int netNo = 1; netNo <= maxNet; netNo++) {
      Net net = board.rules.nets.get(netNo);
      if (net == null || net.containsPlane()) {
        continue;
      }
      Collection<Collection<Item>> sets = board.getConnectedSets(netNo);
      if (sets.size() < 2) {
        continue;
      }
      List<Terminal[]> parts = new ArrayList<>();
      for (Collection<Item> set : sets) {
        Terminal[] terminals = terminals(set, grid);
        if (terminals.length > 0) {
          parts.add(terminals);
        }
      }
      spanningTree(netNo, parts, result);
    }
    return result;
  }

  /** Prim's algorithm from the first part; ties go to the lower index. */
  private static void spanningTree(int netNo, List<Terminal[]> parts, List<Connection> result) {
    int n = parts.size();
    if (n < 2) {
      return;
    }
    boolean[] inTree = new boolean[n];
    int[] best = new int[n];
    Terminal[] bestFrom = new Terminal[n];
    Terminal[] bestTo = new Terminal[n];
    Arrays.fill(best, Integer.MAX_VALUE);
    inTree[0] = true;
    update(parts, 0, inTree, best, bestFrom, bestTo);
    for (int added = 1; added < n; added++) {
      int next = -1;
      for (int i = 0; i < n; i++) {
        if (!inTree[i] && (next < 0 || best[i] < best[next])) {
          next = i;
        }
      }
      inTree[next] = true;
      result.add(new Connection(netNo, bestFrom[next], bestTo[next]));
      update(parts, next, inTree, best, bestFrom, bestTo);
    }
  }

  private static void update(
      List<Terminal[]> parts,
      int added,
      boolean[] inTree,
      int[] best,
      Terminal[] bestFrom,
      Terminal[] bestTo) {
    Terminal[] source = parts.get(added);
    for (int i = 0; i < parts.size(); i++) {
      if (inTree[i]) {
        continue;
      }
      for (Terminal a : source) {
        for (Terminal b : parts.get(i)) {
          int d = distance(a, b);
          if (d < best[i]) {
            best[i] = d;
            bestFrom[i] = a;
            bestTo[i] = b;
          }
        }
      }
    }
  }

  /** Cells apart, plus one for each layer between the layer ranges. */
  private static int distance(Terminal a, Terminal b) {
    int layers = Math.max(0, Math.max(a.firstLayer - b.lastLayer, b.firstLayer - a.lastLayer));
    return Math.abs(a.col - b.col) + Math.abs(a.row - b.row) + layers;
  }

  /** The terminals of a connected set: drill items and trace ends, one per cell and layer range. */
  private static Terminal[] terminals(Collection<Item> set, GlobalGrid grid) {
    Set<Terminal> result = new LinkedHashSet<>();
    for (Item item : set) {
      if (item instanceof DrillItem drill) {
        add(result, grid, drill.getCenter().toFloat(), item.firstLayer(), item.lastLayer());
      } else if (item instanceof Trace trace) {
        add(result, grid, trace.firstCorner().toFloat(), trace.getLayer(), trace.getLayer());
        add(result, grid, trace.lastCorner().toFloat(), trace.getLayer(), trace.getLayer());
      }
    }
    return result.toArray(new Terminal[0]);
  }

  private static void add(
      Set<Terminal> terminals, GlobalGrid grid, FloatPoint p, int first, int last) {
    int firstActive = -1;
    int lastActive = -1;
    for (int layer = first; layer <= last; layer++) {
      if (grid.active[layer]) {
        if (firstActive < 0) {
          firstActive = layer;
        }
        lastActive = layer;
      }
    }
    if (firstActive >= 0) {
      terminals.add(new Terminal(firstActive, lastActive, grid.col(p.x), grid.row(p.y)));
    }
  }
}
