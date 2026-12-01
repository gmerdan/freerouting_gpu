package app.freerouting.board.model.items;

import app.freerouting.autoroute.plane.FastPlaneConnectivityGrid;
import app.freerouting.autoroute.plane.PlaneConnectivityStats;
import app.freerouting.autoroute.plane.PlaneOutlineSmoothing;
import app.freerouting.autoroute.plane.PourFillModel;
import app.freerouting.board.actions.ItemInfoPrinter;
import app.freerouting.board.actions.ItemSelectionFilter;
import app.freerouting.board.facade.BasicBoard;
import app.freerouting.board.model.structure.FixedState;
import app.freerouting.board.model.structure.Unit;
import app.freerouting.board.searchtree.SearchTreeObject;
import app.freerouting.board.searchtree.ShapeSearchTree;
import app.freerouting.datastructures.ShapeTree.TreeEntry;
import app.freerouting.geometry.planar.Area;
import app.freerouting.geometry.planar.FloatPoint;
import app.freerouting.geometry.planar.IntBox;
import app.freerouting.geometry.planar.IntPoint;
import app.freerouting.geometry.planar.Point;
import app.freerouting.geometry.planar.Shape;
import app.freerouting.geometry.planar.TileShape;
import app.freerouting.geometry.planar.Vector;
import app.freerouting.logger.FRLogger;
import app.freerouting.rules.PourSettings;
import app.freerouting.util.TextManager;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** A ObstacleArea, which can be electrically connected to other items. */
public class ConductionArea extends ObstacleArea implements Connectable {

  private static final long serialVersionUID = 9006217382369120553L;

  private static final double PLANE_HATCH_OPACITY = 0.85;

  private boolean isObstacle;
  private boolean isFilled = true;

  /** How the pour is filled (KiCad zone settings), or null for the defaults. */
  private PourSettings pourSettings;

  /** The clearance the fill of the zone keeps to foreign copper, in board units; 0 if unknown. */
  private int fillClearance;

  /** The narrowest neck the fill of the zone keeps, in board units; 0 if unknown. */
  private int fillMinWidth;

  /** How the fill connects the pads of the net; null if unknown. */
  private PadPlaneConnection.Mode padConnection;

  /** The gap of the thermal reliefs of the fill, in board units. */
  private int thermalGap;

  /** The width of the spokes of the thermal reliefs of the fill, in board units. */
  private int thermalSpokeWidth;

  /** The distance the fill keeps to the edge of the board, in board units; 0 if unknown. */
  private int fillEdgeClearance;

  /** Whether the corners of the outline are rounded before the fill (fillets). */
  private boolean cornerFillets;

  /**
   * The radius of the fillets, or the distance of the chamfers, of the corners of the outline
   * before the fill, in board units; 0 for sharp corners.
   */
  private int cornerSmoothing;

  /** The outline with its corners smoothed, built on first use. */
  private transient Area smoothedArea;

  /**
   * Sets how the host CAD system fills this area, when the design file does not say it: the
   * clearance the fill keeps to the copper of other nets, if larger than the clearance of the
   * clearance classes, and the minimum width below which a neck of the fill is removed. Both are in
   * board units; 0 means unknown. They only change where this area counts as fractured.
   */
  public void setFillRules(int clearance, int minWidth) {
    this.fillClearance = Math.max(0, clearance);
    this.fillMinWidth = Math.max(0, minWidth);
    this.clearDerivedData();
  }

  /** The clearance set by {@link #setFillRules(int, int)}, in board units; 0 if unknown. */
  public int getFillClearance() {
    return this.fillClearance;
  }

  /** The minimum width set by {@link #setFillRules(int, int)}, in board units; 0 if unknown. */
  public int getFillMinWidth() {
    return this.fillMinWidth;
  }

  /**
   * Sets how the host CAD system connects the pads of the net to the fill of this area, when the
   * design file does not say it: the kind of connection, and for thermal reliefs their gap and the
   * width of their spokes, in board units. A pad can override them ({@link
   * Pin#setPlaneConnection}). They only change on which island of this area a pad counts.
   */
  public void setPadConnectionRules(
      PadPlaneConnection.Mode padConnection, int thermalGap, int thermalSpokeWidth) {
    this.padConnection = padConnection;
    this.thermalGap = Math.max(0, thermalGap);
    this.thermalSpokeWidth = Math.max(0, thermalSpokeWidth);
    this.clearDerivedData();
  }

  /**
   * Sets the distance the fill of the host CAD system keeps to the edge of the board, in board
   * units, when it is not the clearance of the fill to other copper.
   */
  public void setFillEdgeClearance(int edgeClearance) {
    this.fillEdgeClearance = Math.max(0, edgeClearance);
    this.clearDerivedData();
  }

  /** The distance set by {@link #setFillEdgeClearance}, in board units; 0 if unknown. */
  public int getFillEdgeClearance() {
    return this.fillEdgeClearance;
  }

  /**
   * Sets how the host CAD system smooths the corners of the outline before it fills it: fillets of
   * this radius, or chamfers at this distance from each corner, in board units; 0 for sharp
   * corners.
   */
  public void setFillCornerSmoothing(boolean fillets, int distance) {
    this.cornerFillets = fillets;
    this.cornerSmoothing = Math.max(0, distance);
    this.smoothedArea = null;
    this.clearDerivedData();
  }

  /** Whether the corners are rounded, by {@link #setFillCornerSmoothing}. */
  public boolean hasCornerFillets() {
    return this.cornerFillets;
  }

  /** The distance set by {@link #setFillCornerSmoothing}, in board units; 0 for sharp corners. */
  public int getCornerSmoothing() {
    return this.cornerSmoothing;
  }

  /**
   * The outline that the fill of the host CAD system follows: the area with its corners smoothed as
   * {@link #setFillCornerSmoothing} says, or the area itself.
   */
  public Area getFillOutline() {
    Area area = getArea();
    if (this.cornerSmoothing <= 0 || area == null) {
      return area;
    }
    if (this.smoothedArea == null) {
      this.smoothedArea =
          PlaneOutlineSmoothing.smooth(area, this.cornerFillets, this.cornerSmoothing);
    }
    return this.smoothedArea;
  }

  /** The connection set by {@link #setPadConnectionRules}; null if unknown. */
  public PadPlaneConnection.Mode getPadConnection() {
    return this.padConnection;
  }

  /** The thermal gap set by {@link #setPadConnectionRules}, in board units. */
  public int getThermalGap() {
    return this.thermalGap;
  }

  /** The spoke width set by {@link #setPadConnectionRules}, in board units. */
  public int getThermalSpokeWidth() {
    return this.thermalSpokeWidth;
  }

  /**
   * The distance from the copper of a foreign item within which the fill of this area carries no
   * current: the larger of {@code clearance} (the value of the clearance classes) and the clearance
   * of the fill, plus half the minimum width of the fill. Two obstacles closer than twice this
   * distance leave a neck narrower than the minimum width, which the fill does not keep.
   */
  public double fillKeepout(double clearance) {
    return Math.max(clearance, this.fillClearance) + this.fillMinWidth / 2.0;
  }

  public boolean getIsFilled() {
    return this.isFilled;
  }

  /** SetIsFilled. */
  public void setIsFilled(boolean value) {
    this.isFilled = value;
    this.clearDerivedData();
  }

  /**
   * Diagnostic switch for plane-connectivity experiments: when set, pours are treated as one
   * connected piece (no fracture analysis). Not a user setting; used to bound the cost of the
   * fracture model in benchmarks.
   */
  private static final boolean PLANE_FRACTURE_DISABLED =
      Boolean.getBoolean("freerouting.experiment.disable_plane_fracture");

  private transient int cachedBoardRevision = -1;
  private transient app.freerouting.geometry.planar.PlanarArea cachedBoardFillArea;
  private transient int cachedFractureRevision = -1;
  private transient long cachedNetAssignmentStamp = -1;
  private transient FastPlaneConnectivityGrid.PlaneFractureResult cachedFractureResult;
  private transient IntBox cachedFractureRegion;
  private transient PourFillModel.Copper cachedPourCopper;

  /** The island of each run of {@link #cachedPourCopper}, computed when first asked for. */
  private transient int[] cachedRunIslands;

  /** The fill before any routing (KiCad pour model), computed when first asked for. */
  private transient PourFillModel.FillWithoutRouting cachedFillWithoutRouting;

  private transient long cachedFillWithoutRoutingStamp = -1;
  private transient FastPlaneConnectivityGrid.FractureMemo fractureMemo;

  /** Creates a new instance of ConductionArea. */
  public ConductionArea(
      Area area,
      int layer,
      Vector translation,
      double rotationInDegree,
      boolean sideChanged,
      int[] netNumbers,
      int clearanceClassIndex,
      int id,
      int groupId,
      String name,
      boolean isObstacle,
      FixedState fixedState,
      BasicBoard board) {
    super(
        area,
        layer,
        translation,
        rotationInDegree,
        sideChanged,
        netNumbers,
        clearanceClassIndex,
        id,
        groupId,
        name,
        fixedState,
        board);
    this.isObstacle = isObstacle;
  }

  @Override
  public void clearDerivedData() {
    super.clearDerivedData();
    this.cachedBoardRevision = -1;
    this.cachedBoardFillArea = null;
    this.cachedFractureRevision = -1;
    this.cachedNetAssignmentStamp = -1;
    this.cachedFractureResult = null;
    this.fractureMemo = null;
    this.cachedFractureRegion = null;
    this.cachedPourCopper = null;
    this.cachedRunIslands = null;
    this.cachedFillWithoutRouting = null;
    this.cachedFillWithoutRoutingStamp = -1;
  }

  /** How the pour is filled (KiCad zone settings), or null if the design did not say. */
  public PourSettings getPourSettings() {
    return pourSettings;
  }

  /** Sets how the pour is filled; null restores the defaults. */
  public void setPourSettings(PourSettings settings) {
    this.pourSettings = settings;
    this.clearDerivedData();
  }

  /** Pre-computes detailed plane-fill geometry off the EDT so zoom-in paints stay responsive. */
  public void warmDetailedFillCache() {
    if (!this.isFilled) {
      return;
    }
    int layerIndex = this.getLayer();
    double maxClearanceLookupBoard = 2000.0 * this.board.communication.getResolution(Unit.UM);
    if (this.board.rules != null && this.board.rules.clearanceMatrix != null) {
      double maxMatrixClearance =
          this.board.rules.clearanceMatrix.maxValue(this.clearanceClassIndex(), layerIndex);
      maxClearanceLookupBoard =
          Math.max(
              maxClearanceLookupBoard,
              maxMatrixClearance + 100.0 * this.board.communication.getResolution(Unit.UM));
    }
    ensureDetailedFillCache(maxClearanceLookupBoard, layerIndex);
  }

  /**
   * Returns the detailed fill geometry for this conduction area, computing clearances against all
   * overlapping items if needed.
   */
  public app.freerouting.geometry.planar.PlanarArea getDetailedFillArea() {
    warmDetailedFillCache();
    return cachedBoardFillArea;
  }

  /**
   * Returns the cached detailed fill geometry for renderer-owned painting.
   *
   * <p>The cache remains owned by the conduction-area model because it depends on board revision
   * and clearance geometry. The renderer owns the AWT paint operation that consumes this geometry.
   */
  public app.freerouting.geometry.planar.PlanarArea getDetailedFillArea(
      double maxClearanceLookupBoard, int layerIndex) {
    ensureDetailedFillCache(maxClearanceLookupBoard, layerIndex);
    return cachedBoardFillArea;
  }

  private void ensureDetailedFillCache(double maxClearanceLookupBoard, int layerIndex) {
    boolean boardChanged = this.board.getRevision() != cachedBoardRevision;
    if (cachedBoardFillArea != null && !boardChanged) {
      return;
    }

    app.freerouting.geometry.planar.PlanarArea fillArea =
        app.freerouting.geometry.planar.PlanarArea.fromArea(this.getArea());
    if (fillArea == null) {
      fillArea = app.freerouting.geometry.planar.PlanarArea.empty();
    }
    if (!fillArea.isEmpty()) {
      IntBox bbox = this.boundingBox();
      double spokeWidth = 400.0 * this.board.communication.getResolution(Unit.UM);
      int maxCl = (int) Math.round(maxClearanceLookupBoard);
      IntBox inflatedBbox =
          new IntBox(
              new IntPoint(bbox.ll.x - maxCl, bbox.ll.y - maxCl),
              new IntPoint(bbox.ur.x + maxCl, bbox.ur.y + maxCl));

      java.util.List<app.freerouting.geometry.planar.PlanarArea> foreignClearances =
          new java.util.ArrayList<>();
      java.util.List<app.freerouting.geometry.planar.PlanarArea> sameNetClearances =
          new java.util.ArrayList<>();

      Set<SearchTreeObject> overlaps = this.board.overlappingObjects(inflatedBbox, layerIndex);
      for (SearchTreeObject ob : overlaps) {
        if (!(ob instanceof Item currentItem) || currentItem == this) {
          continue;
        }
        if (!currentItem.sharesLayer(this)) {
          continue;
        }

        if (currentItem instanceof Trace || currentItem instanceof ConductionArea) {
          if (currentItem.sharesNet(this)) {
            continue;
          }
        }

        int clClass1 = this.clearanceClassIndex();
        int clClass2 = currentItem.clearanceClassIndex();
        double clearanceDist = this.board.clearanceValue(clClass1, clClass2, layerIndex);

        if (currentItem.sharesNet(this)) {
          if (currentItem instanceof DrillItem drillItem) {
            FloatPoint center = drillItem.getCenter().toFloat();
            Shape shape = drillItem.getShapeOnLayer(layerIndex);
            if (shape == null) {
              continue;
            }

            Shape enlargedShape = shape.enlarge(clearanceDist);
            app.freerouting.geometry.planar.PlanarArea clearanceArea =
                app.freerouting.geometry.planar.PlanarArea.fromShape(enlargedShape);
            if (clearanceArea == null || clearanceArea.isEmpty()) {
              continue;
            }

            IntBox itemBbox = drillItem.boundingBox();
            double expansionRadiusBoard =
                Math.hypot(itemBbox.width() / 2.0, itemBbox.height() / 2.0)
                    + clearanceDist
                    + spokeWidth;
            double spokeLength = 2 * expansionRadiusBoard;

            app.freerouting.geometry.planar.PlanarArea spoke1 =
                app.freerouting.geometry.planar.PlanarArea.createRotatedSpoke(
                    center.x, center.y, spokeWidth, spokeLength, Math.PI / 4.0);
            app.freerouting.geometry.planar.PlanarArea spoke2 =
                app.freerouting.geometry.planar.PlanarArea.createRotatedSpoke(
                    center.x, center.y, spokeWidth, spokeLength, -Math.PI / 4.0);
            app.freerouting.geometry.planar.PlanarArea spokes = spoke1.union(spoke2);

            app.freerouting.geometry.planar.PlanarArea thermalCutout =
                clearanceArea.difference(spokes);
            if (!thermalCutout.isEmpty()) {
              sameNetClearances.add(thermalCutout);
            }
          }
        } else {
          if (currentItem instanceof DrillItem drillItem) {
            Shape shape = drillItem.getShapeOnLayer(layerIndex);
            if (shape != null) {
              Shape enlargedShape = shape.enlarge(clearanceDist);
              app.freerouting.geometry.planar.PlanarArea clearanceArea =
                  app.freerouting.geometry.planar.PlanarArea.fromShape(enlargedShape);
              if (clearanceArea != null && !clearanceArea.isEmpty()) {
                foreignClearances.add(clearanceArea);
              }
            }
          } else {
            int shapeCount = currentItem.tileShapeCount();
            for (int i = 0; i < shapeCount; i++) {
              if (currentItem.shapeLayer(i) == layerIndex) {
                TileShape tileShape = currentItem.getTileShape(i);
                if (tileShape != null) {
                  Shape enlargedShape = tileShape.enlarge(clearanceDist);
                  app.freerouting.geometry.planar.PlanarArea clearanceArea =
                      app.freerouting.geometry.planar.PlanarArea.fromShape(enlargedShape);
                  if (clearanceArea != null && !clearanceArea.isEmpty()) {
                    foreignClearances.add(clearanceArea);
                  }
                }
              }
            }
          }
        }
      }

      fillArea = fillArea.subtractAll(foreignClearances);
      fillArea = fillArea.subtractAll(sameNetClearances);
    }
    cachedBoardFillArea = fillArea;
    cachedBoardRevision = this.board.getRevision();
  }

  @Override
  public Item copy(int id) {
    ConductionArea result =
        new ConductionArea(
            getRelativeArea(),
            getLayer(),
            getTranslation(),
            getRotationInDegree(),
            getSideChanged(),
            netNumbers,
            clearanceClassIndex(),
            id,
            getComponentId(),
            this.name,
            isObstacle,
            getFixedState(),
            board);
    result.pourSettings = this.pourSettings;
    result.fillClearance = this.fillClearance;
    result.fillMinWidth = this.fillMinWidth;
    result.padConnection = this.padConnection;
    result.thermalGap = this.thermalGap;
    result.thermalSpokeWidth = this.thermalSpokeWidth;
    result.fillEdgeClearance = this.fillEdgeClearance;
    result.cornerFillets = this.cornerFillets;
    result.cornerSmoothing = this.cornerSmoothing;
    return result;
  }

  /**
   * Whether this conduction area is dead copper: a board-attached copper pour fragment (on either a
   * signal or power layer) that has no normal contacts with any other item of its net. Such
   * floating islands are skipped by {@code BatchAutorouter.coversAllPlanesOfNet} and are not
   * counted as incomplete connections.
   */
  public boolean isDeadCopper() {
    if (board == null) {
      return false;
    }
    return getNormalContacts().isEmpty();
  }

  @Override
  public Set<Item> getNormalContacts() {
    ShapeSearchTree defaultTree = board.searchTreeManager.getDefaultTree();
    // A plane spans most of its layer, often in thousands of tiles: rather than one tree query per
    // tile, look up the tiles that contain the ends of the traces and the centres of the vias, and
    // that overlap the pins of the net.
    Set<SearchTreeObject> overlaps =
        defaultTree.overlappingObjectsWithPointIn(
            this, getLayer(), this::contactPoints, this::isPinCandidate);
    Set<Item> result = new TreeSet<>();
    if (overlaps == null) {
      // Not in the tree: query tile by tile.
      for (int i = 0; i < tileShapeCount(); i++) {
        TileShape tile = getTileShape(i);
        for (SearchTreeObject currentObject : board.overlappingObjects(tile, getLayer())) {
          if (isContactInTile(currentObject, tile)) {
            result.add((Item) currentObject);
          }
        }
      }
      return result;
    }
    for (SearchTreeObject currentObject : overlaps) {
      result.add((Item) currentObject);
    }
    return result;
  }

  /**
   * The points of object of which one must lie in a tile of this area for a contact, or null if
   * object cannot be a contact or is a pin, looked up by its shape.
   */
  private Point[] contactPoints(SearchTreeObject object) {
    if (!(object instanceof Item item)
        || item == this
        || !item.sharesNet(this)
        || !item.sharesLayer(this)) {
      return null;
    }
    if (item instanceof Trace trace) {
      return new Point[] {trace.firstCorner(), trace.lastCorner()};
    }
    return item instanceof Via via ? new Point[] {via.getCenter()} : null;
  }

  /**
   * Whether object is a pin of the net of this area, which is a contact when its copper overlaps a
   * tile. Its centre need not be in the area: a thermal relief of a filled zone leaves the centre
   * of the pad in a hole, the spokes covering only its edge. A via, placed by the router with its
   * centre in the area, keeps that rule.
   */
  private boolean isPinCandidate(SearchTreeObject object) {
    return object instanceof Pin pin && pin.sharesNet(this) && pin.sharesLayer(this);
  }

  private boolean isContactInTile(SearchTreeObject object, TileShape tile) {
    if (isPinCandidate(object)) {
      return overlapsTile((Pin) object, tile);
    }
    Point[] points = contactPoints(object);
    if (points != null) {
      for (Point point : points) {
        if (tile.contains(point)) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * Whether the copper of drillItem on the layer of this area overlaps tile with a positive area.
   */
  private boolean overlapsTile(DrillItem drillItem, TileShape tile) {
    TileShape drillShape =
        drillItem.getTreeShapeOnLayer(board.searchTreeManager.getDefaultTree(), getLayer());
    return drillShape != null && tile.intersection(drillShape).dimension() == 2;
  }

  /**
   * Whether drillItem, a pin of the net of this area, overlaps a tile of this area with a positive
   * area: the counterpart of {@link #getNormalContacts()} for {@link
   * DrillItem#getNormalContacts()}.
   */
  boolean overlapsCopperOf(DrillItem drillItem) {
    if (!isPinCandidate(drillItem)) {
      return false;
    }
    ShapeSearchTree defaultTree = board.searchTreeManager.getDefaultTree();
    TileShape drillShape = drillItem.getTreeShapeOnLayer(defaultTree, getLayer());
    if (drillShape == null) {
      return false;
    }
    if (getSearchTreeEntries(defaultTree) == null) {
      for (int i = 0; i < tileShapeCount(); i++) {
        if (getTileShape(i).intersection(drillShape).dimension() == 2) {
          return true;
        }
      }
      return false;
    }
    Collection<TreeEntry> entries = new ArrayList<>();
    defaultTree.overlappingTreeEntries(drillShape, getLayer(), entries);
    for (TreeEntry entry : entries) {
      if (entry.object == this
          && getTreeShape(defaultTree, entry.shapeIndexInObject)
                  .intersection(drillShape)
                  .dimension()
              == 2) {
        return true;
      }
    }
    return false;
  }

  /**
   * Returns true if the connected set reaches an unfractured plane of the net, and no other
   * unfractured plane of the net that carries a pin is left in the unconnected set. A net can have
   * several disjoint planes (for example two zones of the same net on one layer): being on one of
   * them does not connect an item to the pads of the others, so the connection must still be
   * routed. A plane piece that no pin of the net reaches (a floating fill fragment) does not need a
   * connection: routing to it would only add an antenna, and a connected set without a pin that
   * reaches such a fragment is not routed either.
   *
   * @param connectedSet the connected set of the item to route
   * @param unconnectedSet the items of the same net outside {@code connectedSet}
   * @param netNo the net of the connection
   * @return true if the connection can be left to the planes the item already touches
   */
  public static boolean coversAllPlanesOfNet(
      Collection<Item> connectedSet, Collection<Item> unconnectedSet, int netNo) {
    boolean onPlane = false;
    boolean hasPin = false;
    for (Item item : connectedSet) {
      if (item instanceof ConductionArea ca && !ca.isFractured()) {
        onPlane = true;
      } else if (item instanceof Pin) {
        hasPin = true;
      }
    }
    if (!onPlane) {
      return false;
    }
    if (!hasPin) {
      // a floating fragment, or copper that only hangs on one: nothing needs it
      return true;
    }
    for (Item item : unconnectedSet) {
      if (item instanceof ConductionArea ca && !ca.isFloatingFragment(netNo)) {
        return false;
      }
    }
    for (Item item : connectedSet) {
      if (item instanceof ConductionArea ca && ca.hasUnreachedPinIsland(connectedSet)) {
        return false;
      }
    }
    return true;
  }

  /**
   * Returns true if no pin of the net is reached from this conduction area: a fill piece that the
   * net needs no connection to (see {@link #coversAllPlanesOfNet}).
   */
  public boolean isFloatingFragment(int netNo) {
    if (isFractured()) {
      return !hasPinOnAnyIsland(netNo);
    }
    return !reachesPinOfNet(netNo);
  }

  /** Returns true if any island of this fractured conduction area contains a pin. */
  public boolean hasPinOnAnyIsland() {
    return hasPinOnAnyIsland(0);
  }

  /**
   * Returns true if any island of this fractured conduction area contains a pin belonging to {@code
   * netNo} (or any pin when {@code netNo <= 0}).
   */
  public boolean hasPinOnAnyIsland(int netNo) {
    FastPlaneConnectivityGrid.PlaneFractureResult res = getFractureResult();
    if (res == null || !res.isFractured) {
      return false;
    }
    for (List<Item> island : res.islandItems.values()) {
      for (Item item : island) {
        if (item instanceof Pin && (netNo <= 0 || item.containsNet(netNo))) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * Returns true if this fractured conduction area has an island containing a pin that is not in
   * {@code connectedSet}.
   */
  public boolean hasUnreachedPinIsland(Collection<Item> connectedSet) {
    FastPlaneConnectivityGrid.PlaneFractureResult res = getFractureResult();
    if (res == null || !res.isFractured) {
      return false;
    }
    for (List<Item> island : res.islandItems.values()) {
      for (Item item : island) {
        if (item instanceof Pin && !connectedSet.contains(item)) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * Returns true if a pin of the net can be reached from this conduction area through items of the
   * net. A plane piece without such a pin is a floating fragment.
   */
  public boolean reachesPinOfNet(int netNo) {
    for (Item item : getConnectedSet(netNo)) {
      if (item instanceof Pin) {
        return true;
      }
    }
    return false;
  }

  /**
   * Collects one representative {@link Pin} from each island of this fractured conduction area that
   * contains a pin.
   */
  public void collectPinsOnFracturedIslands(Collection<Pin> out) {
    FastPlaneConnectivityGrid.PlaneFractureResult res = getFractureResult();
    if (res == null || !res.isFractured) {
      return;
    }
    for (List<Item> island : res.islandItems.values()) {
      for (Item item : island) {
        if (item instanceof Pin pin) {
          out.add(pin);
          break;
        }
      }
    }
  }

  /**
   * Returns true if this conduction area is split into multiple isolated copper islands by
   * obstacles.
   */
  public boolean isFractured() {
    FastPlaneConnectivityGrid.PlaneFractureResult res = getFractureResult();
    return res != null && res.isFractured;
  }

  /**
   * Forgets the connectivity this pour's fill gives, so that the next query computes it again. The
   * cached result outlives only the changes the board's change journal records: an item changed in
   * place (a via shoved, two traces joined) records none, so the result can describe copper that is
   * no longer there.
   */
  public void forgetConnectivity() {
    this.cachedFractureRevision = -1;
    this.cachedFractureResult = null;
    this.cachedFractureRegion = null;
    this.cachedPourCopper = null;
    this.cachedRunIslands = null;
  }

  /**
   * Returns what a copy of this conduction area may reuse of its fracture analysis, or null. Called
   * while the board is written for a deep copy, so the board does not change meanwhile.
   */
  public FastPlaneConnectivityGrid.FractureMemo fractureMemoForCopy() {
    FastPlaneConnectivityGrid.FractureMemo memo = this.fractureMemo;
    if (memo == null || this.board == null) {
      return null;
    }
    return memo.detach(getArea());
  }

  /**
   * Gives this conduction area, the deep copy of another one, the fracture memo of its original
   * (see {@link #fractureMemoForCopy}). The memo checks its inputs on every lookup, so it only
   * saves the rasterization and the flood fill when the copy still has the same plane.
   */
  public void adoptFractureMemo(FastPlaneConnectivityGrid.FractureMemo detached) {
    if (detached == null || this.board == null) {
      return;
    }
    BasicBoard copyBoard = this.board;
    this.fractureMemo = detached.attach(getArea(), copyBoard::getItem);
  }

  /** Returns the cached or freshly computed fracture analysis result for this conduction area. */
  public FastPlaneConnectivityGrid.PlaneFractureResult getFractureResult() {
    if (this.board == null || PLANE_FRACTURE_DISABLED) {
      return null;
    }
    int currentRevision = this.board.getRevision();
    long currentNetAssignmentStamp = this.board.getNetAssignmentChangeCount();
    if (this.cachedFractureResult != null
        && this.cachedNetAssignmentStamp == currentNetAssignmentStamp) {
      // The analysis depends only on the items of this layer near the area: a change elsewhere on
      // the board leaves it valid. The legacy analysis gives its own box, or none when it does not
      // know it; the KiCad pour model keeps the region of the area and of the pours around it.
      IntBox region =
          this.cachedFractureResult.dependencyBox != null
              ? this.cachedFractureResult.dependencyBox
              : this.cachedFractureRegion;
      if (this.cachedFractureRevision == currentRevision
          || (region != null
              && !this.board.changedSince(this.cachedFractureRevision, getLayer(), region))) {
        this.cachedFractureRevision = currentRevision;
        PlaneConnectivityStats.recordCacheHit();
        return this.cachedFractureResult;
      }
    }
    long started = System.nanoTime();
    Collection<Item> contacts = getNormalContacts();
    long cells;
    if (usesPourModel()) {
      PourFillModel.Evaluation evaluation = PourFillModel.evaluate(this, this.board, contacts);
      this.cachedFractureResult = evaluation.result();
      this.cachedPourCopper = evaluation.copper();
      this.cachedRunIslands = null;
      cells = evaluation.cells();
    } else {
      FastPlaneConnectivityGrid.FractureMemo memo = this.fractureMemo;
      if (memo == null) {
        memo = new FastPlaneConnectivityGrid.FractureMemo();
        this.fractureMemo = memo;
      }
      FastPlaneConnectivityGrid connectivityGrid = new FastPlaneConnectivityGrid();
      this.cachedFractureResult =
          connectivityGrid.evaluateFracture(this, this.board, contacts, memo);
      cells = (long) connectivityGrid.getCols() * connectivityGrid.getRows();
    }
    PlaneConnectivityStats.recordEvaluation(System.nanoTime() - started, cells);
    this.cachedFractureRevision = currentRevision;
    this.cachedNetAssignmentStamp = currentNetAssignmentStamp;
    this.cachedFractureRegion = usesPourModel() ? fractureRegion() : null;
    return this.cachedFractureResult;
  }

  /**
   * The copper this pour keeps after filling (KiCad pour model), which pours of lower priority keep
   * their clearance from; null with the legacy model or when the pour keeps no copper.
   */
  public PourFillModel.Copper getPourCopper() {
    if (this.board == null || !usesPourModel()) {
      return null;
    }
    getFractureResult();
    return this.cachedPourCopper;
  }

  /**
   * The fill of this pour before any routing (KiCad pour model): without traces and vias, pours of
   * higher priority with their own fill before routing. Routing does not change it, so it is
   * computed once (again only when nets are reassigned). Null with the legacy model.
   */
  public PourFillModel.FillWithoutRouting getFillWithoutRouting() {
    if (this.board == null || !usesPourModel()) {
      return null;
    }
    long stamp = this.board.getNetAssignmentChangeCount();
    if (this.cachedFillWithoutRouting == null || this.cachedFillWithoutRoutingStamp != stamp) {
      List<Item> contacts = new ArrayList<>();
      for (Item contact : getNormalContacts()) {
        if (!(contact instanceof Trace) && !(contact instanceof Via)) {
          contacts.add(contact);
        }
      }
      this.cachedFillWithoutRouting =
          PourFillModel.evaluateWithoutRouting(this, this.board, contacts);
      this.cachedFillWithoutRoutingStamp = stamp;
    }
    return this.cachedFillWithoutRouting;
  }

  /** The copper this pour keeps before any routing (see {@link #getFillWithoutRouting}). */
  public PourFillModel.Copper getPourCopperWithoutRouting() {
    PourFillModel.FillWithoutRouting fill = getFillWithoutRouting();
    return fill == null ? null : fill.copper();
  }

  /**
   * Whether connected-set walks enter this pour island by island ({@link #enterFrom}): with the
   * KiCad pour model, whose result says exactly which items each island connects.
   */
  public boolean walksByIsland() {
    if (this.board == null || !usesPourModel()) {
      return false;
    }
    FastPlaneConnectivityGrid.PlaneFractureResult result = getFractureResult();
    return result != null && result.isStrict();
  }

  /**
   * The island of this pour whose kept copper covers the point, numbered as in {@link
   * FastPlaneConnectivityGrid.PlaneFractureResult#islandItems}; -1 when no kept copper covers it.
   * Kept copper is the shrunk fill, so a point on it is at least half the minimum width inside the
   * copper. Only meaningful when {@link #walksByIsland()}.
   */
  public int islandAt(FloatPoint point) {
    FastPlaneConnectivityGrid.PlaneFractureResult result = getFractureResult();
    PourFillModel.Copper copper = this.cachedPourCopper;
    if (result == null || copper == null) {
      return -1;
    }
    int run = copper.runAt(point.x, point.y);
    if (run < 0) {
      return -1;
    }
    if (this.cachedRunIslands == null) {
      int[] islands = copper.runIslands();
      int count = 0;
      for (int island : islands) {
        count = Math.max(count, island + 1);
      }
      if (count != result.islandCount) {
        // the kept copper and the islands disagree: no point is known to be on an island
        java.util.Arrays.fill(islands, -1);
      }
      this.cachedRunIslands = islands;
    }
    return this.cachedRunIslands[run];
  }

  /** The items of the pour's net that an island of this pour connects (see {@link #islandAt}). */
  public List<Item> islandItems(int island) {
    FastPlaneConnectivityGrid.PlaneFractureResult result = getFractureResult();
    if (result == null) {
      return List.of();
    }
    return result.islandItems.getOrDefault(island, List.of());
  }

  /**
   * The islands of this pour's fill that {@code item} belongs to (KiCad pour model, see {@link
   * #walksByIsland()}).
   */
  public Set<Integer> islandSet(Item item) {
    Set<Integer> result = new TreeSet<>();
    for (int island : getFractureResult().islandsOf(item)) {
      result.add(island);
    }
    return result;
  }

  /**
   * The islands of this pour's fill at one end of a trace that touches the pour there (KiCad pour
   * model, see {@link #walksByIsland()}): those of the trace's other contacts at that end, and the
   * one under the end point. A trace touches a pour wherever its end lies inside the outline, but
   * only the fill connects: an end on a pad the fill does not reach is not joined to the pour.
   *
   * @param start the start of the trace, else its end
   */
  public Set<Integer> islandsAtEnd(Trace trace, boolean start) {
    FastPlaneConnectivityGrid.PlaneFractureResult fracture = getFractureResult();
    Set<Integer> result = new TreeSet<>();
    for (Item contact : start ? trace.getStartContacts() : trace.getEndContacts()) {
      if (contact != this && contact != trace) {
        for (int island : fracture.islandsOf(contact)) {
          result.add(island);
        }
      }
    }
    int under = islandAt((start ? trace.firstCorner() : trace.lastCorner()).toFloat());
    if (under >= 0) {
      result.add(under);
    }
    return result;
  }

  /**
   * Whether the fill of this pour reaches one end of {@code trace}, which lies inside its outline:
   * with the KiCad pour model, when the fill comes within half the trace's width of the end point
   * ({@link PourFillModel.Copper#reaches}: the whole fill with its thermal spokes, not only the
   * shrunk part {@link #islandAt} tests); otherwise, or while the model has no copper, always.
   * KiCad tests a track's ends against the fill so: a track ending where the fill does not reach is
   * a dangling track.
   *
   * @param start the start of the trace, else its end
   */
  public boolean fillsEnd(Trace trace, boolean start) {
    if (!walksByIsland()) {
      return true;
    }
    PourFillModel.Copper copper = this.cachedPourCopper;
    Point corner = start ? trace.firstCorner() : trace.lastCorner();
    if (copper == null || corner == null) {
      return true;
    }
    FloatPoint point = corner.toFloat();
    return copper.reaches(point.x, point.y, trace.getHalfWidth());
  }

  /**
   * Whether the fill of this pour joins both ends of {@code trace}, which touches it at both: with
   * the KiCad pour model, when the islands at its ends meet; otherwise as {@link #joinsEndsOf}
   * tells (a fractured plane joins them only on a common island).
   */
  public boolean joinsEnds(Trace trace) {
    if (!walksByIsland()) {
      return joinsEndsOf(trace);
    }
    return !Collections.disjoint(islandsAtEnd(trace, true), islandsAtEnd(trace, false));
  }

  /** Walks the islands of this pour that {@code from} belongs to. */
  void enterFrom(Item from, Set<Item> result, int netNumber, boolean stopAtPlane) {
    FastPlaneConnectivityGrid.PlaneFractureResult fracture = getFractureResult();
    for (int island : fracture.islandsOf(from)) {
      visitIsland(fracture, island, result, netNumber, stopAtPlane);
    }
  }

  private void visitIsland(
      FastPlaneConnectivityGrid.PlaneFractureResult fracture,
      int island,
      Set<Item> result,
      int netNumber,
      boolean stopAtPlane) {
    if (result instanceof ConnectedWalk walk && !walk.markIsland(this.getId(), island)) {
      return;
    }
    List<Item> members = fracture.islandItems.get(island);
    if (members == null) {
      return;
    }
    for (Item member : members) {
      if (member != this
          && (netNumber <= 0 || member.containsNet(netNumber))
          && result.add(member)) {
        member.getConnectedSetRecu(result, netNumber, stopAtPlane);
      }
    }
  }

  /** Whether the board selected the KiCad pour model (router.plane_model=kicad). */
  private boolean usesPourModel() {
    return this.board.rules != null && this.board.rules.getPourRules() != null;
  }

  /**
   * Whether the fill of this pour connects {@code item}, one of its normal contacts. Always true
   * with the legacy plane model; with the KiCad pour model, false for an item that touches the
   * outline but not the copper (a pad without zone connection, or one standing in a void).
   */
  public boolean connectsElectrically(Item item) {
    if (this.board == null || !usesPourModel()) {
      return true;
    }
    FastPlaneConnectivityGrid.PlaneFractureResult result = getFractureResult();
    return result == null || !result.isStrict() || result.connectedContacts.contains(item);
  }

  /**
   * The region whose items the fracture analysis reads: the area's bounding box, grown by twice the
   * largest clearance on its layer (the obstacle query grows it by the clearance, and the search
   * tree's clearance compensation may reach that far again). The KiCad pour model reads further
   * (four clearances, the thermal gap, half the minimum width and a cell).
   */
  private IntBox fractureRegion() {
    IntBox box = this.boundingBox();
    if (box == null) {
      return null;
    }
    int maxClearance = 0;
    if (this.board.rules != null && this.board.rules.clearanceMatrix != null) {
      var matrix = this.board.rules.clearanceMatrix;
      int layer = this.getLayer();
      for (int i = 0; i < matrix.getClassCount(); i++) {
        for (int j = 0; j < matrix.getClassCount(); j++) {
          maxClearance = Math.max(maxClearance, matrix.getValue(i, j, layer, true));
        }
      }
    }
    int margin = 2 * maxClearance + 2;
    if (usesPourModel()) {
      PourSettings pour = this.pourSettings != null ? this.pourSettings : PourSettings.defaults();
      double umToBoard = this.board.communication.getResolution(Unit.UM);
      double extraUm =
          4 * pour.clearanceUm() + pour.thermalGapUm() + pour.minThicknessUm() + 1000.0;
      margin = 4 * maxClearance + (int) Math.ceil(extraUm * umToBoard) + 2;
      box = withHigherPriorityPours(box, margin);
    }
    return new IntBox(box.ll.x - margin, box.ll.y - margin, box.ur.x + margin, box.ur.y + margin);
  }

  /**
   * The bounding box of this pour joined with those of the pours of higher priority on its layer
   * that overlap it, and of the pours above those: their copper shapes this fill, and changes
   * inside them change their copper.
   */
  private IntBox withHigherPriorityPours(IntBox box, int margin) {
    List<ConductionArea> layerPours = new ArrayList<>();
    for (Item item : this.board.getItems()) {
      if (item instanceof ConductionArea other
          && other != this
          && other.getLayer() == this.getLayer()
          && other.netCount() > 0) {
        layerPours.add(other);
      }
    }
    List<ConductionArea> reached = new ArrayList<>();
    reached.add(this);
    IntBox result = box;
    for (int i = 0; i < reached.size(); i++) {
      ConductionArea lower = reached.get(i);
      int lowerPriority = lower.pourSettings == null ? 0 : lower.pourSettings.priority();
      IntBox lowerBox = lower.boundingBox();
      if (lowerBox == null) {
        continue;
      }
      IntBox grown =
          new IntBox(
              lowerBox.ll.x - margin,
              lowerBox.ll.y - margin,
              lowerBox.ur.x + margin,
              lowerBox.ur.y + margin);
      for (ConductionArea other : layerPours) {
        int otherPriority = other.pourSettings == null ? 0 : other.pourSettings.priority();
        IntBox otherBox = other.boundingBox();
        if (otherPriority > lowerPriority
            && otherBox != null
            && !reached.contains(other)
            && otherBox.intersects(grown)) {
          reached.add(other);
          result = result.union(otherBox);
        }
      }
    }
    return result;
  }

  @Override
  void getConnectedSetRecu(Set<Item> result, int netNumber, boolean stopAtPlane) {
    if (this.board == null) {
      super.getConnectedSetRecu(result, netNumber, stopAtPlane);
      return;
    }

    FastPlaneConnectivityGrid.PlaneFractureResult fractureResult = getFractureResult();
    if (fractureResult == null || (!fractureResult.isFractured && !fractureResult.isStrict())) {
      super.getConnectedSetRecu(result, netNumber, stopAtPlane);
      return;
    }
    if (fractureResult.isStrict()) {
      // The pour itself starts the walk: its first island. Otherwise, the islands of the items
      // found so far (entering from an item is handled by enterFrom).
      List<Item> found = new ArrayList<>(result);
      boolean entered = false;
      for (Item item : found) {
        if (item != this && item.sharesNet(this) && item.sharesLayer(this)) {
          for (int island : fractureResult.islandsOf(item)) {
            entered = true;
            visitIsland(fractureResult, island, result, netNumber, stopAtPlane);
          }
        }
      }
      if (!entered && result.size() <= 1) {
        // the first island that connects something
        for (Map.Entry<Integer, List<Item>> entry : fractureResult.islandItems.entrySet()) {
          if (!entry.getValue().isEmpty()) {
            visitIsland(fractureResult, entry.getKey(), result, netNumber, stopAtPlane);
            break;
          }
        }
      }
      return;
    }

    // Determine which islands have already been contacted by items in result. A trace whose ends
    // touch two islands is in both.
    Set<Integer> reachedIslands = new HashSet<>();
    for (Item resItem : result) {
      if (resItem != this && resItem.sharesNet(this) && resItem.sharesLayer(this)) {
        for (Map.Entry<Integer, List<Item>> entry : fractureResult.islandItems.entrySet()) {
          if (entry.getValue().contains(resItem)) {
            reachedIslands.add(entry.getKey());
          }
        }
      }
    }

    if (reachedIslands.isEmpty() && (!fractureResult.isStrict() || result.size() <= 1)) {
      // If this conduction area itself is the start item, only visit island 0 so severed islands
      // are not falsely bridged. The KiCad pour model never enters the fill from an item it does
      // not reach.
      reachedIslands.add(0);
    }

    for (int islandId : reachedIslands) {
      List<Item> reachableItems = fractureResult.islandItems.get(islandId);
      if (reachableItems != null) {
        for (Item item : reachableItems) {
          if (item != this && (netNumber <= 0 || item.containsNet(netNumber))) {
            if (result.add(item)) {
              item.getConnectedSetRecu(result, netNumber, stopAtPlane);
            }
          }
        }
      }
    }
  }

  /**
   * Returns true if the first or last corner of a trace of the net touches the fill of this area:
   * false for an end in the clearance band of foreign copper, or in the relief of a pad.
   */
  public boolean touchesEndOf(Trace trace, boolean first) {
    FastPlaneConnectivityGrid.PlaneFractureResult fractureResult = getFractureResult();
    if (fractureResult == null) {
      return true;
    }
    int[] islands = fractureResult.endIslands(trace, first);
    return islands == null || islands.length > 0;
  }

  /**
   * Returns true if this area joins the two ends of a trace of its net, so that the trace closes a
   * cycle with it. An area in one piece joins any two points of it. A fractured area joins them
   * only if they touch a common island: a trace that bridges a cut of the area is no cycle.
   */
  public boolean joinsEndsOf(Trace trace) {
    FastPlaneConnectivityGrid.PlaneFractureResult fractureResult = getFractureResult();
    if (fractureResult == null || !fractureResult.isFractured) {
      return true;
    }
    int[] first = fractureResult.endIslands(trace, true);
    int[] last = fractureResult.endIslands(trace, false);
    if (first == null || last == null) {
      return true;
    }
    for (int a : first) {
      for (int b : last) {
        if (a == b) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * Completes a connected set that passes through fractured conduction areas. Such an area opens
   * only the islands reached when the walk first meets it; an island reached later, through a via
   * and another layer, stays closed, so the result depends on the walk order. This adds, until
   * nothing changes, the items of every island of a fractured area in {@code result} that holds an
   * item of {@code result}.
   */
  static void addLaterReachedIslands(Set<Item> result, int netNumber, boolean stopAtPlane) {
    boolean changed = true;
    while (changed) {
      changed = false;
      List<ConductionArea> fractured = new ArrayList<>();
      for (Item item : result) {
        if (item instanceof ConductionArea ca && ca.board != null && ca.isFractured()) {
          fractured.add(ca);
        }
      }
      for (ConductionArea ca : fractured) {
        for (List<Item> island : ca.getFractureResult().islandItems.values()) {
          boolean reached = false;
          for (Item item : island) {
            if (item != ca && result.contains(item)) {
              reached = true;
              break;
            }
          }
          if (!reached) {
            continue;
          }
          for (Item item : island) {
            if (item != ca && (netNumber <= 0 || item.containsNet(netNumber)) && result.add(item)) {
              item.getConnectedSetRecu(result, netNumber, stopAtPlane);
              changed = true;
            }
          }
        }
      }
    }
  }

  @Override
  boolean isCycleRecu(
      Set<Item> visitedItems, Item searchItem, Item comeFromItem, boolean ignoreAreas) {
    if (ignoreAreas) {
      return false;
    }
    if (this.board == null) {
      return super.isCycleRecu(visitedItems, searchItem, comeFromItem, ignoreAreas);
    }
    FastPlaneConnectivityGrid.PlaneFractureResult fractureResult = getFractureResult();
    if (fractureResult == null || (!fractureResult.isFractured && !fractureResult.isStrict())) {
      return super.isCycleRecu(visitedItems, searchItem, comeFromItem, ignoreAreas);
    }

    // The islands the walk enters from comeFromItem. The walk for a cycle through a trace starts
    // at its first corner: from the trace itself, only the islands of that end are entered, and the
    // trace closes a cycle if its last corner touches one of them.
    Set<Integer> fromIslands = null;
    if (comeFromItem != null && fractureResult.isStrict()) {
      // KiCad pour model: the walk enters from the first island of the item it came from
      for (Map.Entry<Integer, List<Item>> entry : fractureResult.islandItems.entrySet()) {
        if (entry.getValue().contains(comeFromItem)) {
          fromIslands = Set.of(entry.getKey());
          break;
        }
      }
      if (fromIslands == null) {
        return false; // the fill does not reach the item the walk came from
      }
    } else if (comeFromItem != null) {
      int[] startIslands =
          comeFromItem == searchItem ? fractureResult.endIslands(comeFromItem, true) : null;
      if (startIslands != null) {
        fromIslands = new HashSet<>();
        for (int island : startIslands) {
          fromIslands.add(island);
        }
        for (int island : fractureResult.endIslands(comeFromItem, false)) {
          if (fromIslands.contains(island)) {
            return true;
          }
        }
      } else {
        for (Map.Entry<Integer, List<Item>> entry : fractureResult.islandItems.entrySet()) {
          if (entry.getValue().contains(comeFromItem)) {
            if (fromIslands == null) {
              fromIslands = new HashSet<>();
            }
            fromIslands.add(entry.getKey());
          }
        }
        if (fromIslands == null && fractureResult.traceEndIslands.containsKey(comeFromItem)) {
          // a trace whose ends touch no fill of this area
          return false;
        }
      }
    }

    Collection<Item> contactList = getNormalContacts();
    if (contactList == null) {
      return false;
    }
    for (Item currentContact : contactList) {
      if (currentContact == comeFromItem) {
        continue;
      }
      if (fractureResult.isStrict() && !fractureResult.connectedContacts.contains(currentContact)) {
        continue;
      }
      if (fromIslands != null) {
        boolean onSameIsland = false;
        for (int island : fromIslands) {
          List<Item> islandMembers = fractureResult.islandItems.get(island);
          if (islandMembers != null && islandMembers.contains(currentContact)) {
            onSameIsland = true;
            break;
          }
        }
        if (!onSameIsland) {
          continue;
        }
      }
      if (currentContact == searchItem) {
        return true;
      }
      if (visitedItems.add(currentContact)) {
        if (currentContact.isCycleRecu(visitedItems, searchItem, this, ignoreAreas)) {
          return true;
        }
      }
    }
    return false;
  }

  @Override
  public TileShape getTraceConnectionShape(ShapeSearchTree searchTree, int index) {
    if (index < 0 || index >= this.treeShapeCount(searchTree)) {
      FRLogger.warn("ConductionArea.get_trace_connection_shape index out of range");
      return null;
    }
    return this.getTreeShape(searchTree, index);
  }

  @Override
  public Point[] getRatsnestCorners() {
    Point[] result;
    FloatPoint[] corners = this.getArea().cornerApproxArr();
    result = new Point[corners.length];
    for (int i = 0; i < corners.length; i++) {
      result[i] = corners[i].round();
    }

    return result;
  }

  @Override
  public boolean isObstacle(Item other) {
    if (!this.isObstacle) {
      return false;
    }
    if (isKiCadZone() && (other instanceof Pin || other instanceof ConductionArea)) {
      return false;
    }
    return super.isObstacle(other);
  }

  /**
   * Whether the pour is a zone of the KiCad pour model: KiCad fills it around the pads of other
   * nets with its clearance and around other zones by priority, so neither is a violation even
   * where it lies inside the zone's outline. A zone that is an obstacle keeps only the traces and
   * vias of other nets out. Without such a model a plane's shape may be its copper.
   */
  public boolean isKiCadZone() {
    return this.board != null
        && this.board.rules != null
        && this.board.rules.getPourRules() != null
        && this.board.rules.getPourRules().isFromKiCad();
  }

  /** Returns if this conduction area is regarded as obstacle to traces of foreign nets. */
  public boolean getIsObstacle() {
    return this.isObstacle;
  }

  /** Sets, if this conduction area is regarded as obstacle to traces and vias of foreign nets. */
  public void setIsObstacle(boolean value) {
    if (this.isObstacle != value) {
      this.isObstacle = value;
      this.clearDerivedData();
    }
  }

  @Override
  public boolean isTraceObstacle(int netNumber) {
    return this.isObstacle && !this.containsNet(netNumber);
  }

  @Override
  public boolean isDrillable(int netNumber) {
    return !this.isObstacle || this.containsNet(netNumber);
  }

  @Override
  public boolean isSelectedByFilter(ItemSelectionFilter filter) {
    if (!this.isSelectedByFixedFilter(filter)) {
      return false;
    }
    return filter.isSelected(ItemSelectionFilter.SelectableChoices.CONDUCTION);
  }

  @Override
  public void printInfo(ItemInfoPrinter printer, Locale locale) {
    TextManager tm = new TextManager(this.getClass(), locale);

    printer.appendBold(tm.getText("conductionArea"));
    this.printShapeInfo(printer, locale);
    this.printConnectableItemInfo(printer, locale);
    printer.newline();
  }
}
