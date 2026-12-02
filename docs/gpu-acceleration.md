# GPU acceleration plan

This document records how routing time was profiled in this fork, what the profile shows, and the
plan for cutting routing time with an NVIDIA GPU (development target: RTX 5080, compute capability
12.0, CUDA 13.2) without giving up routing quality or design-rule conformity.

## Where the time goes

Profiled with Java Flight Recorder (`-XX:StartFlightRecording=settings=profile`) and the built-in
pass profiler (`-Dfreerouting.benchmark.profile=true`) on real 2- and 4-layer KiCad boards with
copper pours, using default settings (fanout, autorouter, fallback strategies and optimizer all on).

1. **Fallback strategies dominate wall time.** When the default configuration stagnates, five
   alternative strategies each restart from the unrouted board and run a full fanout and pass loop,
   one after another. On the measured boards this is roughly 70% of the wall time, and the final
   choice was still the default configuration.
2. **The stagnation is mostly caused by plane (pour) connectivity.** `FastPlaneConnectivityGrid`
   rasterizes each pour on a grid of at most 512 x 512 cells, inflates pads to the circle that
   circumscribes their bounding box, and over-dilates obstacle areas. This finds islands that the
   EDA tool's zone fill actually connects, so the router keeps trying to route GND pads that are
   already connected. Switching fracture analysis off entirely (diagnostic flag
   `-Dfreerouting.experiment.disable_plane_fracture=true`) made the measured boards route 5-6x faster
   but left more pads truly unconnected in KiCad DRC, so the model is needed; it has to be accurate,
   not removed.
3. **CPU profile of the routing thread.** About 50-55% of samples end inside `ShapeSearchTree`
   (`MinAreaTree.collectOverlapsUnlocked`, `ShapeSearchTree45Degree.completeShapeUnlocked`), driven
   by expansion-room completion in the maze search. Plane fracture evaluation was another ~20%:
   its cache is keyed on the global board revision, and `partitionItemsByIsland` was quadratic.
4. **Threading.** Each autorouter pass is single-threaded; only the optimizer evaluates candidates
   on worker threads, each on a deep copy of the board.

## Why the GPU is not a drop-in for the hot spots

A single search-tree query costs a few microseconds and is issued from a sequential, data-dependent
search. A GPU round trip under the Windows WDDM driver costs tens of microseconds. Offloading
individual queries would make routing slower. The GPU pays off only where the work can be batched
into millions of independent, regular operations: rasterization, connected-component labeling,
and grid-based wavefront routing of many connections at once.

## Workstreams

| ID | Workstream | Kind | Expected effect | Result-identical |
|---|---|---|---|---|
| C2 | Linear `partitionItemsByIsland` | CPU | removes an O(items x islands) loop | yes (verified) |
| G1 | Accurate pour connectivity: high-resolution GPU raster of each pour minus clearance-inflated foreign copper, exact pad shapes, then connected-component labeling | GPU + CPU fallback | removes phantom unrouted plane connections, which drive stagnation and fallbacks | no, measured by KiCad DRC |
| C1 | Run fallback strategies concurrently, then replay the existing sequential selection over the results in order | CPU | wall time of the slowest attempt instead of the sum | yes |
| C3 | Determinism: replace identity-hash iteration (`HashSet<Item>` in `NetIncompletes`, `ExitStubs`, ...) with id-ordered sets | CPU | reproducible results; cheaper benchmarking | changes results once |
| G2 | GPU global router: negotiated congestion (PathFinder) over a layer x grid model for all connections in parallel; feeds net order, layer assignment and corridor costs to the maze search | GPU | fewer rip-ups and passes on congested boards | no |
| G3 | GPU detailed grid router for bulk connections; Freerouting's shape-based engine legalizes, finishes and optimizes | GPU | largest potential gain, largest risk | no |

Order: C2 (done), G1 (done), C1 (done), C3, then G2 and G3 as the main GPU routing engine.

## Status

- **Complete design rules for the router (done).** `scripts/pcbench/enrich_specctra_dsn.py` adds
  what the KiCad Specctra export drops: pad-clearance keepouts, netless footprint copper as
  keepouts, Board Setup constraints as router settings, and a `.kicad_board.json` with courtyards
  (for `intersectsCourtyard()` in `.kicad_dru` rules), zone fill settings, rule areas that forbid
  fills, unplated holes, net-tie copper with the nets it joins and pad zone-connection overrides.
  `router.min_trace_width_um` bounds every narrowing of a trace.
- **Net ties (done).** A net tie's bridge copper used to be exported as a keepout, which also kept
  the two tied nets away: their pad centres lie on the bridge's edge, so no trace could end there
  (a trace contacts a pad only at its centre), and the net ties stayed unconnected on four of the five
  boards (the only KiCad unconnected items left on board E). The enrichment now leaves net-tie
  copper out of the DSN, and `KiCadNetTies` inserts it from the `.kicad_board.json` as an
  obstacle area that belongs to both tied nets: other nets keep their clearance from it, the tied
  nets may touch it. The pour model already let the tied nets' pours flow over it. Measured on
  the five boards (tags N1-base / N1-rescue against the same settings before): KiCad unconnected
  items 14 to 11 without the raster rescue and 8 to 4 with it; board D now completes in the default
  strategy, so no fallback strategy runs (wall 1587 to 284 s, KiCad 0 unconnected, 0 routing
  errors); board E with rescue 2345 to 1008 s. Board B (no net tie) routes byte-identically. One
  dangling fanout via on board A without rescue (a route that changed; Freerouting leaves such
  vias in other runs too). The wall times of these runs are only indicative: four ran at once.
- **Small pours as obstacles (`router.small_pour_obstacle_percent`, off by default).** In the five
  hand routes, tracks of other nets cross only the large ground fills (3.7% of the board and up);
  the small zones of a net (supply and auxiliary paths, all under 2%) are never crossed by
  a track, and no pad of another net touches one. Freerouting routed through them, split them
  into islands and then failed to reconnect their pads, which started the fallback strategies on
  board E. With the setting at 2 those pours keep the traces and vias of other nets out: board E
  completes in the default strategy (KiCad 0 unconnected, 0 routing errors, same via count),
  2110 s before today, 1008 s with the net-tie fix, 265 s with both (on a loaded machine).
- **KiCad zones are filled around pads and other zones (done).** With the KiCad pour model, a pour
  that is an obstacle keeps out only the traces and vias of other nets: a pad of another net near
  its outline, or an overlapping zone of another net (KiCad fills them by priority), is no
  violation. Without the KiCad model a plane's shape may be its copper and the old rule stands.
- **Unplated holes keep their own clearance in the pour model (done).** The mounting holes of a
  module footprint on four boards carry a local clearance of 1 mm; KiCad keeps fills that far
  away, the model kept only the hole clearance (0.25 mm). On a routed board the model's copper
  around the holes joined a 189 mm2 ground island to the rest of the net that KiCad leaves apart,
  so Freerouting reported the board complete while KiCad reported it split. The enrichment now
  writes the local clearance of a hole (`clearance_um`), and the model clears the larger of the
  two: on that board it then has no copper that KiCad lacks, and it finds the same split.
- **Change journal (done, result-identical).** `BoardChangeJournal` records the layers and box of
  each revision; a pour's connectivity is recomputed only when something changed on its layer near
  it. Parity-verified on two boards.
- **G1, KiCad pour model (done, `router.plane_model=kicad`).** `PourFillModel` gathers the geometry
  of a pour (outline, board edge, clearance-grown copper of other nets, higher-priority pours by
  the copper they keep, thermal reliefs with spoke clearance checks, minimum width) into a
  `PourRasterJob`; an engine rasterizes it, labels the components and probes the contacts. On
  complete, hand-routed boards it reports no phantom unrouted connections (the legacy model
  reported 37 and 87 on the two largest boards). Connected-set walks enter a split pour island by
  island (`ConnectedWalk`).
- **Thermal spoke minimum (experiment, off by default).** KiCad's DRC reports a thermal relief as
  starved when fewer than the Board Setup minimum of spokes (`min_resolved_spokes`, default 2)
  reach the fill. A track from inside the pad into the fill counts as a spoke. A spoke into an
  island that connects nothing but the pad does not count. The model counts a pad as connected
  with one spoke, so fork-gpu routed foreign traces tight against ground pads: 37 starved thermals
  on 15 Tier T boards, against upstream's 23.
  - With `-Dfreerouting.experiment.thermal_spoke_minimum=true`, a starved pad (below the minimum,
    and below what it has before routing) belongs to no island. The router then has to give it a
    track or move the trace.
  - Measured on the 20 Tier T boards with pours: starved thermals and isolated copper 75 → 56, but
    KiCad unconnected 129 → 135 and new routing DRC 37 → 65.
  - The cause: a pad the router cannot satisfy keeps the board incomplete. That sends routing into
    its fallbacks (on one board, the winning one left a ground pin open) and stops it without the
    final cleanup of tails, so the dead fanout vias stay.
  - A through-hole pad starved on one layer stays out of reach, as it connects on another.
  - Off, the routes are byte-identical to before (11 boards checked).
  - Next: keep foreign traces out of the spokes instead (below), and clean up tails when routing
    stalls.
- **Thermal spoke keepouts (experiment, off by default).** `ThermalSpokeReservations` inserts, before
  routing, a `ThermalSpokeArea` on each spoke a thermal pad needs: as many of the spokes that reach
  the fill before routing as KiCad's minimum, those pointing under the part first. The area
  belongs to the pad's net and blocks only traces and vias of other nets; pads and fills are
  unchanged, and DSN export leaves it out.
  - Switched on with `-Dfreerouting.experiment.thermal_spoke_keepouts=true` (the comparison's
    `fork-gpu-spokes` configuration).
  - On the 20 Tier T boards with pours: starved thermals and isolated copper 75 → 43, KiCad
    unconnected 129 → 131, new routing DRC 37 → 48. Of the 11 new findings, 10 are dead vias of
    stalled routing and 1 is a pad's own clearance, which the DSN export does not carry.
  - Off, the routes are byte-identical to before; on, they are deterministic.
  - On the 979 Tier A and B boards, against the same code with the experiment off (both the build
    of `05cc028ba`): starved thermals 1201 → 521 (307 boards lower, 53 higher), complete and clean
    376 → 462, but complete 749 → 738 (17 lost, mostly to one open connection each, 6 gained),
    KiCad unconnected 2636 → 2701, new routing DRC 2180 → 2119 (without shorting items and items
    in rule areas, whose KiCad count varies between runs; see
    [upstream-comparison.md](upstream-comparison.md)), vias +0.5%. Wall time rose by 8%
    (geometric mean over the 978 boards both finished; the boards that first shared the machine
    with another job were routed again, with byte-identical routes), and one board ran into its
    30-minute budget (1010 s with the experiment off).
- **G1 on the GPU (done, `router.gpu_acceleration=true`).** `frgpu_pour_run` executes the same job
  in CUDA. It is bit-identical to the Java reference (unit tests with random jobs, and all 66 pours
  of four real boards), and routing runs with it produce byte-identical routes, so the switch
  changes speed only. Probes and kept runs are spread over (probe, row) and per-cell work items;
  the CUDA memory pool keeps its blocks between jobs. The library allocates the variable-size
  results itself (ABI 3): with buffers sized by the caller, the largest pours outgrew them, ran
  twice or silently fell back to the CPU engine. A capsule cut tests only the three columns at
  each end of its span on a row: the squared distance to a segment is convex along the row, so
  the columns between lie inside by about a cell squared, far above rounding
  (`FRGPU_VERIFY=1` tests every column as well and reports any cell that differs). On the three
  measured boards whose routes came out byte-identical before and after these two changes, the
  engine time of a full routing run fell from 884 to 208 s, 1100 to 272 s and 169 to 39 s, and
  wall time from 1502 to 1387 s, 2221 to 2070 s and 45.5 to 32.1 s: on the large boards the pour
  engine is no longer the main cost, and gathering a pour's geometry in Java now takes about as
  long as the engine.
- **Island-aware plane targets (done, with the KiCad pour model).** A pour split into islands
  stays a routing destination: the maze search looks up the island under each landing point (a
  union-find over the kept runs of the fill reproduces the islands of the model) and accepts it
  only on an island that holds none of the start items. Before, any split pour stopped being a
  target, so pads in small isolated islands could only reach the net through another pad or via.
  On a 4-layer board this left 11 GND islands unconnected; with island targets KiCad reports 1
  unconnected item instead of 13, and 13 instead of 25 over the five measured boards.
- **Shared pour result cache (done, result-identical).** `PourResultCache` keys results by a
  128-bit hash of the job content and is shared by every board copy in the process: the
  optimizer's workers and undo bring the same pour states back. On a 2-layer board with full-board
  pours it answered 73% of the jobs.
- **C1, parallel fallbacks (done, `router.autorouter.parallel_fallbacks=true`).** The alternative
  strategies run at once, each with its own `AttemptJob` (board, settings, stop state; logs go to
  the job), and their results are replayed in the configured order with the same decisions as the
  sequential loop, including the repeated-fanout detection. Parity runs give identical outcomes per
  strategy and identical routes.
- **C3, determinism (done).** `Item.hashCode()` returns the item's id, so hashed sets and maps of
  items iterate in the same order in every run (the board's own contact and connected sets were
  already id-ordered tree sets). Routes are byte-identical across runs, JVM identity-hash schemes
  (`-XX:hashCode=2`, `4` and the default) and machine load, with the concurrent fallbacks and the
  multi-threaded optimizer, on board B, board A and board C. One run per board now measures
  quality, and quality runs can share the machine.
- **Memory (done).** The optimizer starts no more workers than the heap holds copies of the board
  (`OptimizerMemoryBudget`; the worker count is result-neutral, verified in parity mode), fallback
  attempts are bounded the same way, and the KiCad plugin and the jpackage launchers pass G1
  options that size the heap by the live data (peak RAM 7.4 GB to 3.8 GB on a 4-layer board, same
  speed).

- **Manufacturing report (done).** `scripts/pcbench/dfm_report.py` measures what the routing
  costs to fabricate: vias and drill hits, the narrowest track, via drills and annular rings, the
  closest holes, vias in surface-mount pads and acute track angles, checked against a fabrication
  profile (a JSON file; the default is a common low-cost tier).
- **One-command flow (done).** `scripts/pcbench/route_kicad_board.py board.kicad_pcb --jar ...`
  exports and enriches the design, routes it with the board's rules, the KiCad pour model, the GPU
  when the library is given and concurrent fallbacks, imports the session into a copy of the
  board, refills the zones, runs KiCad's DRC and writes the manufacturing report.
- **Dangling copper cleanup (done).** `DanglingCopper` runs after the last stage. It removes, per
  net, the traces and vias that end in nothing as KiCad judges a track end: joined where a pour's
  fill reaches it or where it lies on a pad's copper, not only at the pad's centre as Freerouting
  connects it. It refreshes the pour connectivity first and undoes a net's removal when that
  would open a connection. Measured on 184 public boards that had dangling tracks or vias (tags
  cycle-after and dangling-after5, the same settings, four jobs): KiCad `track_dangling` 431 to
  202 (lower on 125 boards, higher on none), boards clean by the referee and KiCad 2 to 25, KiCad
  unconnected 1107 to 1104 (3 lower, 1 higher), vias and Freerouting violations unchanged.
  Freerouting's own unrouted count rose by one on two boards, where the refreshed pour
  connectivity finds a connection open that KiCad reported open before too.
  A track end also counts as joined as KiCad's DRC counts it: a pad or via within half the
  track's width of the end, or another track of the net there; a track that reaches both ends of
  a short piece joins only the end nearer to its own ends (tag ends-base). On the same 184
  boards, routes are identical on 160 and the other 24 differ only in what the cleanup removes:
  KiCad unconnected 1104 to 1103, `via_dangling` 193 to 190, `track_dangling` 202 to 201,
  Freerouting unrouted and vias unchanged. On all 979 public boards against cycle-after (no
  cleanup): `track_dangling` 463 to 232 (lower on 127 boards, higher on none), boards clean by
  the referee and KiCad 353 to 374, KiCad unconnected 2739 to 2735 (3 lower, none higher), vias
  26623 to 26620.
- **No guessed drill for surface-mount pads (done).** A DSN from KiCad carries no pad drills, and
  `Padstack.getDrillRadius` guessed one (0.45 of the pad's smallest half size) for every padstack,
  surface-mount ones included. With a hole clearance set (the bench passes each board's, 0.25 mm)
  the router kept tracks further from small SMD pads than KiCad asks. It now guesses a drill only
  for a padstack that can have a hole (hole only, one shape, or several layers). Measured on all
  979 public boards (tags ends-base and smd-after, four jobs): routes changed on 134,
  Freerouting unrouted 1608 to 1516, KiCad unconnected 2735 to 2657 (38 boards lower, 25
  higher), KiCad routing violations 2561 to 2445 (clearance 1270 to 1245), boards complete by
  KiCad 738 to 745, boards clean by the referee and KiCad 374 to 375 (6 lost, 7 gained), vias
  26620 to 26691. One new KiCad clearance violation: a large custom-shape pad without a net,
  which Freerouting's own check and the referee see as clear; KiCad's pad reaches about 0.09 mm
  further than the exported shape, and the guessed drill used to keep tracks that far away.
- **In-place changes reach the change journal (done).** A via shoved, two traces joined, a trace
  shortened or an item's nets or clearance class changed now raise the board revision and record
  the place they leave and the place they take (`BasicBoard.noteChangingInPlace` and
  `noteChangedInPlace`), as a removal and an insertion do. Before, they recorded nothing, so a
  pour's cached connectivity could describe copper that had moved and Freerouting undercounted
  unrouted connections. Measured on all 979 public boards (tags smd-after and stale-after, four
  jobs): routes changed on 111, boards complete by KiCad 745 to 749 (5 lost, 9 gained), boards
  clean by the referee and KiCad 375 to 377 (4 lost, 6 gained), KiCad unconnected 2657 to 2636
  (23 boards lower, 17 higher), vias 26691 to 26312. On the changed boards KiCad routing
  violations fell from 562 to 527 (`via_dangling` 35 fewer, `track_dangling` 8 more, clearance
  3 fewer, hole clearance 4 fewer, copper to edge 10 fewer) and pour violations rose
  from 265 to 288 (`starved_thermal` 23 more); the KiCad differences on boards with identical
  routes (`items_not_allowed` 103 more on four boards, 3 shorts on one) are the judge's noise.
  Freerouting unrouted 1516 to 1525; it now differs from KiCad's unconnected count by 1307 in
  total instead of 1335, and calls 55 boards complete that KiCad does not, instead of 62.
  The `starved_thermal` rise is route churn, not an effect of the fix: on the changed boards
  172 starved pads appeared and 150 went (26 boards up, 19 down; the SMD fix moved it by 17
  the other way). A pad turns starved when other nets' copper comes within its thermal reach
  (66 of 108 pads whose own tracks did not change) and recovers when it leaves (61 of 89).
  The pour model counts a pad with one spoke as connected, so the router does not steer clear
  of spokes in either run.
- **Upstream v2.6.0 merged (done, `fc16e82a8`).** The default path behaves as upstream's and the
  KiCad pour model (`router.plane_model=kicad`) as this fork's; the optimizer's memory budget reads
  the live heap through `RuntimeTelemetryProvider.liveHeapBytes()`, as upstream keeps
  `java.lang.management` out of the routing packages. Measured on all 979 public boards with the
  `fork-gpu` settings (tags stale-after and v260-merged, four jobs): routes changed on 848,
  boards complete by KiCad 749 to 771 (14 lost, 36 gained), complete and clean by the referee and
  KiCad 378 to 381, KiCad unconnected 2636 to 2501 (99 boards lower, 53 higher), new KiCad
  routing violations 2180 to 1808 (without shorting items and items in rule areas), pour problems
  1258 to 1272, vias 26312 to 25734, wire unchanged. Wall time: geometric mean 2% higher, total 2%
  lower. One board ran into its 30-minute budget (TMC261-stepstick, 1196 s before); routed again
  alone on a quiet machine it took 1652 s (autorouter 742 s and optimizer 269 s, before 511 s and
  89 s). Against upstream v2.6.0 given each board's `.kicad_pro` and `.kicad_pcb`, in the same
  run: complete 689 against 771, KiCad unconnected 2849 against 2501, new routing violations 2068
  against 1808, speed 1.14x (geometric mean; see the README). Upstream itself went from 420 to 689
  complete boards between `12f085e6efa0` (DSN only) and v2.6.0 with the KiCad files.

## G2 design: GPU global router

Where the time goes after G1 and C1 (board E, 4 layers, 2070 s): fanout 22 s, the default
strategy 352 s (36 passes, most of the gain in the first 7), the five fallback strategies 639 s
(concurrent; they start whenever the default strategy stagnates with unrouted connections), a
continuation of 87 s and the optimizer 964 s. All of it is the shape-based maze search, which
routes one connection at a time in net-number order and learns about congestion only by ripping
up. G2 gives it a plan before it starts.

- **Model.** A grid of G-cells (a few routing pitches wide) over the board, per layer. The
  capacity of each cell edge is the number of tracks that cross it through free space, counted on
  a fine raster of the obstacles grown by clearance and half a track width (the pour engine's
  rasterizer: capsules and polygons), so pin fields and keepouts cut capacity where they are. Via
  capacity per cell comes from the free area for a via pad.
- **Demand.** One connection per airline between connected sets of a net. A plane-net item needs
  a via in a cell where its pour island is reachable (from the G1 model).
- **Algorithm.** Negotiated congestion (PathFinder). Each iteration routes every connection on
  the G-cell grid with the costs of the previous iteration (length and layer direction from
  `AutorouteControl`, vias, history and present overuse), so connections are independent: one CUDA
  block per connection searches its bounding box. Usage is summed with integer atomics, history
  grows on overflowing edges, and the loop stops when nothing overflows or after a fixed number of
  iterations. Integer costs and lowest-index tie-breaks keep it deterministic; a Java
  implementation of the same algorithm is the reference and the CPU fallback.
- **Use in the detailed router, in stages, each kept only if measured better:**
  1. the congestion map compared offline with where the maze router rips up and fails;
  2. order: connections through congested cells routed first in the first pass;
  3. corridors: a non-negative cost for door sections outside a connection's global route (the
     A* estimate stays a lower bound);
  4. refresh between passes, with routed connections as fixed usage.
- **Stage 1 result (prototype, `app.freerouting.autoroute.global`).** Building the capacity grid
  and routing all 500-900 signal connections takes 0.1-0.4 s on the CPU at cells of 4 pitches
  (5 s at 2 pitches on the largest board), so the GPU is not needed for the search itself. The
  plan is not the lever on the measured boards, though: when the default strategy stagnates,
  almost every connection left is a pad that does not reach the pour or plane of its own net
  (small signal-net zones, net-tie pads, adjacent same-net pads of an IC, pour islands), not a
  signal connection squeezed out by congestion. Those connections trigger the fallback strategies
  and the stagnation passes, about 45% of the wall time on board E, so they come first; the
  global router stays a prototype until a board shows signal congestion.

## G3a design: raster rescue router

On board A the shape-based router fails the same connections in every pass, mostly because the
inserter rejects the path the maze search found ("a trace did not fit": 239 times, "a via did not
fit": 63 times, in one run). A grid router plans on the real clearances instead and is the classic
GPU router (a Lee wavefront):

- **Rasters.** For the net being routed, per layer: where its trace centre line may run (the free
  space of `FreeSpaceRaster`, with the net's own copper not an obstacle), and where a via centre may
  go (free space for the via pad on every layer it spans). Seeds are the cells of the start set's
  copper, targets those of the rest of the net, including the kept copper of pour islands the
  start set does not reach.
- **Search.** Shortest path over layer x row x column with eight neighbours per layer and vias at
  via cells; integer costs, ties broken by cell number. The Java implementation is the reference,
  a CUDA wavefront the fast path.
- **Insertion.** The path becomes traces and vias inserted as they are, without shoving: the raster
  already keeps the clearance, with a margin of one cell. The new items are checked for clearance
  violations and removed again if there is any. A kept path is pulled tight in its changed area at
  once, as a maze route is (`optChangedArea`); before, it kept its raster staircase until a later
  connection's pull-tight or the optimizer reached it.
- **Use.** A connection the shape-based router fails in a pass is tried again with the raster
  router. Kept only if the five boards measure better.
- **Freerouting's contact rules shape the path ends.** A trace touches a pad or via only where its
  end equals the pad's centre, and another trace only at an end corner (or through
  `connectToTrace`). The raster router therefore starts and ends on cells a cell deep inside a pad
  and extends the path to the centre, or on cells next to a trace's end corner and extends it to the
  corner. Obstacles are cut by their tile shapes (the octagons the design rule check measures, up to
  8% larger than a round pad or trace end), and the trace's own reach is its half width over
  cos(22.5 degrees). Via cells keep away from all existing copper, so no via lands in a pad. A cell
  counts as a start or target only if the extension to the centre or corner runs over free cells:
  where a keepout touches a pad's centre (as at a net tie), every path ending there was rejected
  by the final clearance check (381 times in one board E run), and the wider windows were
  never tried.
- **Result, quality (`router.autorouter.raster_rescue=true`, Java search).** Retried after an item's
  first, second, fourth, eighth and sixteenth failure (the same result as retrying after every
  failure, with a tenth of the attempts). KiCad unconnected items over the five boards 14 to 8
  (board C 4 to 0, board A 5 to 4, board E 3 to 2, board D and board B unchanged), no
  routing DRC errors, no vias in pads, narrowest track 0.2 mm or more. Costs: 89 more vias on
  board C (410 to 499) and 12 on board A, wire 1-5% longer, 2-8 more acute track angles per
  board (mostly two traces meeting at a pad centre). Rescue time is 0.1-50 s per strategy.
- **Result, time (tags T1-base / T1-rescue, one run each, both versions alternated per board on a
  quiet machine, same routes as the quality runs).** Wall s: board B 32.5 / 35.6, board A
  21.0 / 18.5, board C 907 / 613, board D 1587 / 1710, board E 2110 / 2345; 4657 / 4721 in
  total (+1.4%). The rescue's own time is small (1-147 s summed over all strategies, most of it on
  parallel fallback threads); the wall time moves because the routes change. Board C stagnates
  sooner with fewer leftovers. On board E the slowest fallback strategy ran 999 s instead of
  672 s, because rescued connections keep the score improving and so delay stagnation. Net: quality
  better, time about even, so the lever for time is still the leftovers that start the fallback
  strategies (on board E: four wide-class pad-to-zone connections and a net tie, which the
  rescue does not reach either).
- **A maze-router violation the rescue exposed.** In the board E run with rescue, the
  `open-escape` fallback ends with 3 clearance violations. A per-item DRC check (temporary
  diagnostic) shows that the maze router causes them, not the rescue. In pass 2 it routes a
  signal net and inserts traces 0.008-0.034 mm too close to a fanout via of another net
  (2658-2916 of 3000). The board state differs from the run without rescue, because one rescued
  connection came first. The fallback chooser never takes a strategy that adds violations
  (`RoutingFallback.canReplace`), so the result is clean, but the maze inserter has a latent
  clearance defect (open).
- **Pull-tight after a rescue (tags SP3 / SP4, small pours 2%, net ties, hole clearance).** A
  rescued path used to keep its raster staircase until a later connection's pull-tight reached
  it. On board E one rescued connection ended as two traces doubled on top of each other (the
  only duplicated segments in 30 routed boards) and 4 of its acute angles. Pulled tight at once:
  no duplicated segments on any board, acute angles board E 19 to 18 and board C 19 to 14, wire
  board E -1.2% and board C -0.9%, KiCad unconnected and routing errors unchanged (2 and 0 over
  the five boards).
- **Where rescue time goes.** Board D, 72 attempts: 59.4 s, of which the search 49.5 s, rasters
  4.9 s, start and target cells 4.7 s, insertion 0.1 s. An attempt that finds no path explores
  every reachable cell of up to four layers of 4 million cells each. The search is the part for
  the GPU wavefront (G3b, below).
- **Pours that nothing of their net touches.** A pass never queues such a pour: a pad on a pour
  counts as connected to the plane, and so does the pour itself. The board still counts it as
  unconnected, so the router stagnates, and KiCad reports isolated copper. On board C a power
  pour on an inner layer in a corner (the designer stitches it with 62 vias) was left floating
  by the default run and kept it from finishing. With raster rescue on, passes 1, 2, 4, 8 and 16
  first join each such pour of a plane net to the rest of its net, usually with one via onto
  another pour of the net. It is not queued as an item, because a failed item rips the traces of
  its net around its bounding box. The search starts in the pour's outline, on cells a via's
  radius inside it: with the KiCad pour model such a pour keeps no copper (its islands connect
  nothing). On a power layer, where the net routes no traces and so has no raster, it starts on
  the cells where a via fits and leaves the layer through the via. Board C, input board: one via
  0.56 mm inside the corner of the pour, which then joins the 53 other items of its net.
- **Rescue from the start's pour islands, vias onto power-layer planes.** A pad whose pour
  island the routing cut off from the rest of its net (board C: a ground pad on an island of its
  own, walled in by other nets) could only leave through the pad itself. The search now also
  starts on the kept copper of the start's own islands, so one via anywhere on the island joins
  it, and a via may land on a target island of a power layer (where the net has no raster; such a
  layer is entered only by a via onto a target, as the maze search drops a pad into an inner
  plane).
- **Result (tags SP5 to SP9, one run each, quality only: these ran four at a time).**
  SP6, the path walked back from the distances: other tie-breaks, the same KiCad results. SP7,
  last-mile rip-up before the one-time fanout recovery: board D reaches 0 unrouted in pass 15
  instead of 16, no other change in the results. SP8, the stitching from the outline: board C's
  floating power pour is joined in pass 1 (no isolated copper), but the default run still
  stagnates on another connection. SP9, the island starts: board C completes in the default run
  for the first time, no fallback strategy, wire 12,332 to 11,979 mm (-2.9% against SP5), acute
  angles 14 to 12; boards A, B and E unchanged, board D other routes with the same results. Over
  the five boards KiCad reports 2 unconnected items (board A) and no routing errors in every
  run.

## G3b design: rescue search on the GPU

- **Same answer by construction.** The Java search (Dijkstra with integer costs) stops at the
  nearest target, the lowest numbered of the nearest, and walks the path back from it: each step
  goes to the lowest numbered neighbour whose distance plus the step's cost equals the node's
  distance. When the search stops, every node closer than the end has its final distance, so the
  path depends only on the distances, not on the order the search took. A wavefront that computes
  the same distances in any order finds the same end and the same path.
- **Kernel (`frgpu_rescue_search`, `native/frgpu/src/rescue.cu`).** Free space, seeds, targets
  and via cells go up as bit rows (the layout of `FreeSpaceRaster`). Each round relaxes the nodes
  whose distance dropped in the round before (eight neighbours per layer, vias at via cells) with
  `atomicMin`, and skips nodes at or beyond the nearest target found so far. Then the end
  (lowest numbered target at the nearest distance) and the walk back, on one thread. Each calling
  thread keeps its own stream and device buffers.
- **Use.** `router.gpu_acceleration=true` with raster rescue; a library without the export
  leaves the search on the CPU. `FRGPU_VERIFY=1` repeats every GPU search on the CPU and uses the
  CPU path if they differ.
- **Check.** Board B with verification: 50 searches (the default run and the five fallback
  strategies), no difference, and the same routes (same hash) as the CPU search. Full runs
  (SP8 on the GPU against SP7 on the CPU): the same routes on boards A, B, D and E.
- **Profile (board E, JFR, search on the GPU).** The rescue's own work is 0.25% of the samples;
  most of the time is the shape search tree under the maze search and the optimizer. The
  optimizer's workers spent 11% of all samples pulling rescued paths tight: the optimizer runs
  rescue in its re-routes too, although it keeps a re-route only if the board scores better.
- **Rescue at the neck width needs a width to narrow to.** Found by the upstream comparison
  (`docs/upstream-comparison.md`) on two public boards. With neither `router.neck_width_um` nor a
  minimum trace width set, the neck half width is 0 ("no limit"). The rescue's retry at the neck
  width then routed a trace of width 0, the session file could not be written, and the job ended
  with no output. The retry now runs only when the neck width is positive.
  - Runs that set a minimum trace width are unchanged; the private benchmark always does.
  - After the fix, `fork-gpu` routes both boards like the fork's default configuration.
  - The maze router's own necked retry narrows to the same 0. It produced no such trace in these
    runs, but it is shared with upstream and left as found.
- **No rescue in the optimizer's re-routes (tag SP10 against SP9).** The same routes on boards
  A, B, D and E (so no rescued re-route was ever kept), board C nearly the same (wire +0.3%,
  acute angles 12 to 10, optimizer score 334.5 to 334.3); KiCad unchanged. Optimizer stage
  board E 147 to 92 s, board B 5.1 to 3.5 s (SP10 ran with less load on the machine, so part of
  that is the load).
- **Where board E's routing time goes now (benchmark profile, SP10 settings).** Routing stage:
  17 passes, 95.6 s routing items, 87.5 s of it in the maze search; pass 1 routes 476 items (52
  of plane nets) in 20.9 s, later passes spend 0.2 s and more per item on the hard ones. Optimizer
  stage (90 s on 23 workers): 1555 re-route passes, 960 thread-s routing (852 s maze search) and
  243 thread-s choosing the items to route: each re-route walks the connected copper of every
  net of the board, about 160 ms, to find the one or two nets it moved. The per-net incomplete
  counts of the routing ledger could skip the complete nets, if they agree exactly with the walk
  (for example on traces that connect nothing); open.

## Native GPU module

- CUDA C++ library `frgpu` (DLL on Windows), built with `native/frgpu/build.bat` (nvcc for sm_120
  plus PTX, against MSVC).
- Called from Java through the Foreign Function and Memory API (`java.lang.foreign`), so no JNI
  glue is needed. The executable JAR needs `Enable-Native-Access: ALL-UNNAMED`. The library is
  found through `-Dfreerouting.gpu.library=...`, `FREEROUTING_GPU_LIBRARY`, or the library path.
- The device is released from a JVM shutdown hook, and the process never waits for it without a
  limit:
  - `frgpu_close(timeoutMs)` closes the library: later jobs get `FRGPU_CLOSED` and use the CPU
    engine. It waits up to the timeout for the running jobs and the work they queued (polling the
    streams, so a device that stops answering cannot hold it). Then it destroys the streams and
    buffers kept between jobs and calls `cudaDeviceReset`.
  - It returns `FRGPU_BUSY` when a job still runs at the deadline and `FRGPU_STUCK` when queued
    work does not finish. The hook then ends the process at once with status 3, through
    `TerminateProcess` on Windows or `_exit` elsewhere, skipping the libraries' exit path. It does
    the same when the call does not return within the timeout plus 10 s.
  - The timeout is `-Dfreerouting.gpu.shutdown_timeout_ms`, 15000 by default.
- Streams and search buffers are lent to a job and given back, not kept per thread. The optimizer
  starts new threads every pass, and per-thread resources were never freed: a long run piled up one
  stream and one set of rescue buffers for every thread that ever called the GPU. Now there are
  never more than the jobs that ran at the same time, and `frgpu_close` frees them all.
- Why: three routing processes hung for good after saving their results. One native thread spun
  in user mode, and Windows refused to terminate them, because they were already exiting (the
  CUDA runtime's cleanup runs at exit under the loader lock, after the other threads are gone).
  - All three had held the device through a burst of 37 corrected PCIe errors on the GPU, logged
    by WHEA five minutes before the first hang. Runs that exited before the burst, or started after
    it, exited normally.
  - The 60 GPU runs after the first shutdown hook (before the deadline) all exited within 4 s.
  - The hard end covers what a reset cannot: a device left in a bad state now costs the process its
    normal exit, never the machine a core until reboot.
- Every GPU feature has a CPU implementation of the same model, selected by
  `router.gpu_acceleration`; a missing driver or DLL, or a native error, falls back to the CPU.
- Kernels must give the same result as the CPU reference, whatever the thread order:
  - double-precision expressions identical to the Java code, compiled with `-fmad=false` (no fused
    multiply-adds; division and square root are IEEE-rounded by default);
  - commutative updates only (atomic AND for cuts, atomic OR for marks), and sorted crossings with
    ties kept for polygon interiors;
  - union-find labeling that keeps the smaller index as root, read through volatile pointers (an
    L1 copy may be stale while other multiprocessors link roots), and a final pass that only reads
    the chain to the root (path halving there could overwrite another cell's finished root);
  - results returned as sets, deduplicated and sorted on the host.
- The project rules on determinism and time-budget agnosticism apply unchanged.

## Benchmark protocol

The measurements use five real designs that are not public: board A (2 layers, small), boards B to E
(4 layers; D and E the largest, with full-board pours and wide power classes).

Two modes, always with the same boards, settings and worker count for baseline and candidate:

- **Parity mode** proves a change is result-identical: `-XX:+UnlockExperimentalVMOptions
  -XX:hashCode=2 --router.optimizer.max_threads=1`. With every identity hash equal, identity-keyed
  hash collections iterate in insertion order, and the single-threaded optimizer removes
  scheduling order, so routes are byte-identical run to run. `-XX:hashCode=3` is not sufficient:
  the order in which objects receive hash codes shifts with code changes and background threads.
  This mode is 3-4x slower and is not used for timing.
- **Performance mode** uses default JVM and router settings, runs boards one at a time, and reports
  medians over repeats. Since C3 the routes do not vary between runs, so repeats only measure the
  timing noise; the unmodified router is not deterministic run to run.

Quality gates for any change that alters results, checked by importing the SES into KiCad,
refilling zones and running `kicad-cli pcb drc`:

1. No new routing-related KiCad DRC violations (clearance, track width, holes, shorts).
2. KiCad unconnected items no higher than baseline.
3. Via count and total wire length reported; regressions need a justification.
