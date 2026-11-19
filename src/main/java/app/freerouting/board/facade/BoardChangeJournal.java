package app.freerouting.board.facade;

import app.freerouting.geometry.planar.IntBox;

/**
 * Where the board changed, one entry per revision: the layer range and the bounding box of the
 * inserted or removed item, or "everywhere" for a change without a known place (an undo or redo).
 *
 * <p>A cache that depends only on the items of some layers inside some region (the connectivity of
 * a copper pour, for example) asks {@link #changedSince} instead of comparing revisions, so that a
 * change elsewhere on the board does not invalidate it. The journal keeps the most recent entries
 * only; a question about an older revision is answered "changed", which is always safe.
 */
public final class BoardChangeJournal {

  private static final int CAPACITY = 1 << 14;
  private static final int MASK = CAPACITY - 1;

  private final int[] revisions = new int[CAPACITY];
  private final int[] fromLayers = new int[CAPACITY];
  private final int[] toLayers = new int[CAPACITY];
  private final int[] llx = new int[CAPACITY];
  private final int[] lly = new int[CAPACITY];
  private final int[] urx = new int[CAPACITY];
  private final int[] ury = new int[CAPACITY];
  private final int startRevision;
  private long count;

  /** A journal of the changes after {@code startRevision}, the revision of the board now. */
  public BoardChangeJournal(int startRevision) {
    this.startRevision = startRevision;
  }

  /** Records the change that produced {@code revision}, on layers {@code fromLayer..toLayer}. */
  public synchronized void record(int revision, int fromLayer, int toLayer, IntBox box) {
    int slot = (int) (count & MASK);
    revisions[slot] = revision;
    fromLayers[slot] = fromLayer;
    toLayers[slot] = toLayer;
    llx[slot] = box.ll.x;
    lly[slot] = box.ll.y;
    urx[slot] = box.ur.x;
    ury[slot] = box.ur.y;
    count++;
  }

  /** Records a change that produced {@code revision} at an unknown place. */
  public synchronized void recordEverywhere(int revision) {
    int slot = (int) (count & MASK);
    revisions[slot] = revision;
    fromLayers[slot] = Integer.MIN_VALUE;
    toLayers[slot] = Integer.MAX_VALUE;
    llx[slot] = Integer.MIN_VALUE;
    lly[slot] = Integer.MIN_VALUE;
    urx[slot] = Integer.MAX_VALUE;
    ury[slot] = Integer.MAX_VALUE;
    count++;
  }

  /**
   * Whether a change after {@code sinceRevision} reached {@code layer} inside {@code box} (borders
   * included). True when the journal no longer holds every change since then.
   */
  public synchronized boolean changedSince(int sinceRevision, int layer, IntBox box) {
    if (sinceRevision < startRevision) {
      return true; // changed before the journal began
    }
    long oldest = Math.max(0, count - CAPACITY);
    for (long i = count - 1; i >= oldest; i--) {
      int slot = (int) (i & MASK);
      if (revisions[slot] <= sinceRevision) {
        return false;
      }
      if (fromLayers[slot] <= layer
          && layer <= toLayers[slot]
          && llx[slot] <= box.ur.x
          && box.ll.x <= urx[slot]
          && lly[slot] <= box.ur.y
          && box.ll.y <= ury[slot]) {
        return true;
      }
    }
    // Every retained change is newer than sinceRevision: if some were dropped, they may matter.
    return count > CAPACITY;
  }
}
