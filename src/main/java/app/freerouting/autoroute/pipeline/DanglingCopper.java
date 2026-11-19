package app.freerouting.autoroute.pipeline;

import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.items.ConductionArea;
import app.freerouting.board.model.items.Item;
import app.freerouting.drc.NetIncompletes;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * freerouting.net: removes the dangling copper the stages leave on the board that is written: a via
 * with copper of its net on one layer only and a trace with a free end, with the stub behind each
 * up to the next fork, pin or fixed item ({@link RoutingBoard#removeTraceTails}, the pass loop's
 * own cleanup). User-placed copper is fixed and stays. Net by net, undone if it opens a connection
 * of the net; removing copper of one net frees space for the others and opens none of theirs.
 */
public final class DanglingCopper {

  /**
   * At most this many removal passes: a removed stub can leave the via behind it with one layer of
   * copper.
   */
  private static final int MAX_PASSES = 16;

  private DanglingCopper() {}

  /**
   * Removes the dangling copper on {@code board}. Returns the line to log, or null when there was
   * none. A trace end counts as free here as KiCad tests a track's end: inside a pour's outline
   * unless the pour's fill reaches it, and on a pad only off its copper ({@link
   * RoutingBoard#setPourEndsByFill}), on the fill of each pour as it is now ({@link
   * ConductionArea#forgetConnectivity}).
   */
  public static String remove(RoutingBoard board, String where) {
    for (Item item : board.getItems()) {
      if (item instanceof ConductionArea pour) {
        pour.forgetConnectivity();
      }
    }
    boolean byFill = board.pourEndsByFill();
    board.setPourEndsByFill(true);
    try {
      return removeTails(board, where);
    } finally {
      board.setPourEndsByFill(byFill);
    }
  }

  private static String removeTails(RoutingBoard board, String where) {
    SortedMap<Integer, Integer> tailsByNet = new TreeMap<>();
    for (Item item : board.getItems()) {
      if (item.isRoutable() && item.netCount() == 1 && item.isTail()) {
        tailsByNet.merge(item.getNetNumber(0), 1, Integer::sum);
      }
    }
    if (tailsByNet.isEmpty()) {
      return null;
    }
    int removedVias = 0;
    int removedTraces = 0;
    int removedTails = 0;
    int keptTails = 0;
    int keptNets = 0;
    int wouldOpen = 0;
    int openAfter = 0;
    int maxPasses = 0;
    for (var entry : tailsByNet.entrySet()) {
      int net = entry.getKey();
      int openBefore = open(board, net);
      int viasBefore = board.getVias().size();
      int tracesBefore = board.getTraces().size();
      board.generateSnapshot();
      int passes = 0;
      while (passes < MAX_PASSES && board.removeTraceTails(net, Item.StopConnectionOption.NONE)) {
        passes++;
      }
      int open = open(board, net);
      if (open > openBefore) {
        board.undo(null);
        keptTails += entry.getValue();
        keptNets++;
        wouldOpen += open - openBefore;
        openAfter += openBefore;
        continue;
      }
      board.popSnapshot();
      removedVias += viasBefore - board.getVias().size();
      removedTraces += tracesBefore - board.getTraces().size();
      removedTails += entry.getValue();
      openAfter += open;
      maxPasses = Math.max(maxPasses, passes);
    }
    StringBuilder line =
        new StringBuilder("Dangling copper after ")
            .append(where)
            .append(": removed ")
            .append(removedVias)
            .append(" via(s) and ")
            .append(removedTraces)
            .append(" trace piece(s) behind ")
            .append(removedTails)
            .append(" tail(s) in at most ")
            .append(maxPasses)
            .append(" pass(es) per net");
    if (keptTails > 0) {
      line.append("; ")
          .append(keptTails)
          .append(" tail(s) of ")
          .append(keptNets)
          .append(" net(s) left as routed, removing them would open ")
          .append(wouldOpen)
          .append(" connection(s)");
    }
    return line.append("; ")
        .append(openAfter)
        .append(" connection(s) of the ")
        .append(tailsByNet.size())
        .append(" net(s) with tails open, as before.")
        .toString();
  }

  private static int open(RoutingBoard board, int net) {
    return new NetIncompletes(net, board.getConnectableItems(net), board).count();
  }
}
