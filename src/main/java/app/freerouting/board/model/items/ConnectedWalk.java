package app.freerouting.board.model.items;

import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;

/**
 * The result set of a connected-set walk ({@link Item#getConnectedSet}), which also remembers the
 * islands of copper pours it has entered. A pour split into islands is entered once per island,
 * from any item of that island, so an island reached late in the walk (through a via or another
 * layer) still brings in all its items.
 */
final class ConnectedWalk extends TreeSet<Item> {

  private final Set<Long> visitedIslands = new HashSet<>();

  /** Marks an island of a pour as visited; false if it already was. */
  boolean markIsland(int areaId, int island) {
    return visitedIslands.add(((long) areaId << 32) | (island & 0xffffffffL));
  }
}
