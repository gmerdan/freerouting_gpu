# Comparing this fork with upstream Freerouting

`scripts/benchmark/compare_upstream.py` routes public boards with Freerouting's main branch and with this
fork, and reports time, quality and failures side by side. Use it to track the fork's progress against
upstream as both move.

## Quick start

```bash
pip install -r scripts/benchmark/requirements.txt         # psutil
python scripts/benchmark/compare_upstream.py build        # fetch upstream master, build both jars
python scripts/benchmark/compare_upstream.py run --set quick
```

The report is written to `../freerouting_public_bench/runs/<tag>/report.md` (next to the repository,
never inside it), with every run's data in `report.json` and one row per board and configuration in
`results.csv`.

- `build --local-ref <commit>` builds an upstream commit you already have, for example this fork's
  branch point, to separate the fork's own changes from upstream's newer ones.
- `run --dry-run` lists the plan.
- `run --tag <tag> --resume` continues a run that was stopped: only the runs without a result.
- `run --tag <tag> --resume --redo-window START,END` also routes again the runs whose routing overlapped
  that time window (local times such as `2026-11-16T21:25`), for example when the machine was busy. The
  earlier results move to `superseded/<tag>/`, and the report notes the window.
- `boards --set <set>` lists the boards.
- `report --tag <tag>` writes a report again.
- `runs` lists the runs kept in the results folder, with their configurations, boards, state and
  jars, and writes it to `runs/INDEX.md`.

### A baseline first, the fork later

A large set takes hours per configuration, so the configurations can run at different times:

```bash
python scripts/benchmark/compare_upstream.py prepare --set tier-a,tier-b                  # inputs only
python scripts/benchmark/compare_upstream.py run --configs upstream --set tier-a,tier-b --inputs pours --tag base
python scripts/benchmark/compare_upstream.py run --configs fork-gpu --like base --tag gpu
python scripts/benchmark/compare_upstream.py compare --tags base,gpu       # runs/base-vs-gpu/report.md
```

- `prepare` derives the pours inputs and the unrouted boards' KiCad DRC ahead of the runs (no
  routing, no GPU), and lists the boards that cannot be derived, with the reason.
- `run --like <tag>` takes the boards, inputs, jobs, heap, time budget and upstream jar (the referee)
  of the earlier run, so both runs route the same boards under the same conditions. Options given
  on the command line still apply.
- `compare` writes one report over the runs into `runs/<name>`. It refuses runs with different
  inputs, and notes in the report where the runs differ (jobs, heap, budget, jars, referee, load at
  start). A configuration in several runs, such as `fork-gpu` before and after a change, is shown
  as `fork-gpu@<run>`. The runs themselves are left as they are.

## Boards

Only the public board sets tracked in this repository under `scripts/benchmark/fixtures` can be routed:

| set | boards |
|---|---|
| `quick` | PCBench Tier T canaries with a reference time of at most 3 minutes (15) |
| `tier-t` | all PCBench Tier T canaries (20) |
| `tier-a` .. `tier-d` | the PCBench tiers (open-hardware KiCad projects; source and license in `PCBench/catalog.json`): 452, 527, 141 and 22 boards |
| `pcbench` | all 1142 PCBench boards |
| `dac2020` | the DAC 2020 routing contest boards (10) |
| `kicad-demos` | the KiCad 10 demo exports (10) |
| `all-small` | `quick` + `dac2020` + `kicad-demos` |

Several sets separated by commas (`--set tier-a,tier-b`) route their union.

Every board file must be tracked by git and unmodified. A local or private board cannot be run, not
even by replacing a fixture file, and there is no option to route an arbitrary file.

### Input profiles (`run --inputs`)

- `published` (default): the PCBench DSNs as they are in the repository. They have **no copper
  pours**. The conversion unfilled every zone, and KiCad's DSN export leaves unfilled zones out, so
  none of the 1142 boards has a plane. These inputs test signal routing only. The pour model, the
  GPU pour engine and plane connectivity, which are this fork's main work, are never exercised.
- `pours`: derived by the tool from each board's human-routed original (`raw.kicad_pcb`, which must
  be tracked and unmodified). The derived files are cached by the original's hash in the results
  folder, never in the repository. Steps:
  1. Remove the routing, refill the zones and export the DSN (`scripts/pcbench/export_with_pours.py`),
     so the pours reach the router as planes. Rule areas that only keep pours out (tracks and vias
     allowed) are left out of the DSN. KiCad's exporter writes every rule area as a keepout, which
     blocks all routing there; on one Tier T board such an area covered two thirds of the top layer,
     and every version left most connections open. The saved board keeps them, for KiCad's DRC and
     the fill obstacles of the enrichment.
  2. Enrich the DSN with the rules the export leaves out (`scripts/pcbench/enrich_specctra_dsn.py`).
  3. Pass the Board Setup constraints that every version understands as flags (copper-to-edge
     clearance, hole clearance, hole-to-hole) to every configuration.
  4. Give `fork-gpu` the `.kicad_board.json` (zone fill settings, courtyards) and the minimum track
     width as well, which only this fork reads.
  5. With `--upstream-kicad`, give `upstream` the saved board's `.kicad_pcb` and `.kicad_pro` as
     well. Since v2.6.0 upstream reads from them the zone clearances, minimum widths and thermal
     reliefs and the project's minimum track width. A resumed run, or one started with `--like`,
     keeps the setting.

  Each board's time budget is at least 30 minutes, as pours make boards much harder than their
  reference time, which was measured without them.

  KiCad's exporter refuses a board on which footprints share a reference or have none, and gives
  no reason (logos and mounting holes are often all `REF**` or `G***`; 5 of the 20 Tier T boards).
  The export gives each such footprint a unique reference, in the DSN and in the saved board alike,
  since the session import matches components by reference. A board that still cannot be derived
  is left out and listed in the report; `prepare` prints the reason, which is also kept in
  `derived/pours/<board>/failed.json`.

  The derived files are the same each time: KiCad lists zones in another order on every load, so the
  enrichment sorts the lists of the `.kicad_board.json`.

## Configurations

All three get the same input file, JVM options and job timeout.

| configuration | jar | settings |
|---|---|---|
| `upstream` | upstream main branch | defaults |
| `fork` | this fork | defaults: the fork's changes to the default path |
| `fork-gpu` | this fork + the frgpu library | the GPU and routing features (`FORK_GPU_ARGS`) |
| `fork-gpu-spokes` | the same | `fork-gpu` with the thermal spoke keepouts experiment (`-Dfreerouting.experiment.thermal_spoke_keepouts=true`) |

## What is measured

- **Time:** wall time (JVM start included, pauses excluded), the router's own phase times (fanout,
  first routing, optimizer) from its result manifest (`--router.result_json`), and peak memory. The
  manifest leaves out the fallback routing passes (direct-first, short-escape, no-fanout and
  others), which can take most of a board's time, so wall time is the measure. The speed ratio is
  the geometric mean of upstream wall time / configuration wall time over the boards where neither
  failed.
- **Quality:**
  - unrouted connections, Freerouting's clearance violations, vias and wire length, read from the
    session file;
  - a referee: the upstream jar's DRC (`-drc`) of every result, the same judge for every
    configuration;
  - for PCBench boards, KiCad's DRC. The session is imported into the unrouted KiCad board, zones
    are refilled, and violations are counted against the unrouted board's own DRC.
  - "Inherited from DSN" counts what the DSN export cannot carry, which no configuration can get
    right: the copper-to-edge clearance, and the geometry of the board's own via definitions.
    Copper text and pad-specific clearances are also left out of the export, so a board can show
    the same routing violations for every configuration. Compare configurations, not absolute counts.
  - KiCad's DRC does not always give the same count for the same routed board. Three runs on one
    board found 14, 22 and 23 shorting items (`shorting_items`); on another, a run found 152 items
    in a rule area (`items_not_allowed`) where three later runs of the same file found none. Of
    280 boards routed twice with byte-identical routes, these two types changed on 7 boards and
    three other types on one board each; unconnected items, starved thermals and isolated copper
    came out the same on all. A difference in these two types between runs can come from this
    alone.
  - Complete: no failure and no open connection. Where the board has a KiCad result, KiCad's
    unconnected items decide, since KiCad is the final judge and Freerouting's own count can
    disagree with KiCad's zone fill. Elsewhere Freerouting's unrouted count decides. Clean:
    complete, with no clearance violation (Freerouting or referee), no new KiCad routing violation
    and no pour problem (isolated copper, starved thermal).
  - With `--upstream-kicad`, upstream's own violation count also holds the violations it finds in
    the KiCad board before routing (pins against keepouts or the board outline, for example), which
    v2.6.0 reports as pre-existing and unfixable. On the 979 Tier A and B boards it counted 8675,
    8635 of them pre-existing, where the referee found 1333. Upstream's "complete and clean" in the report is then lower than the referee and
    KiCad alone would make it; compare the configurations by the referee and KiCad.
  - The referee's dead copper islands (its own coarse reading of pours) are left out of its
    violation count. KiCad judges the pours.
  - Totals are summed only over the boards that every configuration routed, so a failed run cannot
    make a configuration look better. Failures are counted separately.
- **Failures:**
  - a non-zero exit status, or no output;
  - a job that did not complete;
  - an exception;
  - a run killed at its time budget (five times the corpus reference time, 10 to 60 minutes);
  - an exit hang: the result was saved but the process did not exit.

Timings are only comparable on a quiet machine with one run at a time (`--jobs 1`, the default). The
report records the load at start, and `--require-quiet` refuses to start on a busy machine.

## What is kept

Each run keeps, in `runs/<tag>/<board>/<configuration>/rep<n>/`:

- the input it was given (`input.dsn`, `input.kicad_board.json` for `fork-gpu`, and
  `input.kicad_pro` and `input.kicad_pcb` for `upstream` with `--upstream-kicad`), so the run can be
  repeated after the derived inputs change;
- the result: `routed.ses`, and `kicad/routed.kicad_pcb`, the session imported into the KiCad board
  with its zones filled, which opens in KiCad as routed;
- the judges' findings (`kicad/drc.json`, `referee.json`), the result manifest and the logs;
- `images/`, drawn by `scripts/pcbench/render_routed_board.py` from the routed KiCad board:
  `board.png` (every copper layer, pours lighter than tracks), `layer-<name>.png` (each copper
  layer) and `thumb.png`. KiCad's findings that the unrouted board does not have are marked:
  unconnected items in yellow (a line between the two items, or a ring alone on an item that its
  pour does not reach), routing violations in white, starved thermals and isolated copper in
  orange, and what the DSN cannot carry (copper-to-edge clearance) in purple. The images match
  findings item by item, the report counts the difference per type: where routing removed one
  finding of the unrouted board and added two, the image marks two, the report counts one.

`gallery.html`, written next to each report and comparison, shows the images of every board with
the configurations side by side, the numbers of each, and links to the routed files. Its filter
can show only the boards where the configurations' results differ. `render --tag <tag>` draws the
images of a run made without them (`run --no-images` skips them).

## Process control

Runs go through `scripts/benchmark/procctl.py`. It contains each command in a Windows job object that
dies with it, ends the command when the shell that started it goes away, and kills runs that exceed
their budget or do not exit after saving. It registers every run in a per-user registry, so these
commands work from any shell, also for other benchmark tools that use `procctl`:

- `ps`, `stop [--all]`, `pause` and `resume`;
- `follow <log>`, to watch a comparison's output until it finishes.

## Privacy

- Results stay in their own folder, apart from any private benchmark.
- The report holds board ids, numbers, commit ids and the machine's CPU, GPU and OS. It holds no
  paths, user or host names.
- `--private-guard <folder>` (or `FREEROUTING_PRIVATE_GUARD`) names a local folder whose subfolder
  names must never appear in a report. The check runs on the local machine, so those names never
  enter the repository.
