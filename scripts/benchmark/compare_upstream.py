#!/usr/bin/env python3
"""Upstream comparison: Freerouting's main branch against this fork, on public boards only.

  python scripts/benchmark/compare_upstream.py build [--ref REF | --local-ref master]  build both jars
  python scripts/benchmark/compare_upstream.py prepare --set tier-a                     derive pours inputs ahead
  python scripts/benchmark/compare_upstream.py run --set quick [--configs ...] [--reps N] [--tag NAME]
  python scripts/benchmark/compare_upstream.py run --configs fork-gpu --like BASE --tag NAME   same boards as BASE
  python scripts/benchmark/compare_upstream.py run --tag NAME --resume                   continue a stopped run
  python scripts/benchmark/compare_upstream.py compare --tags BASE,NAME                  one report over both
  python scripts/benchmark/compare_upstream.py report --tag NAME                         write the report again
  python scripts/benchmark/compare_upstream.py runs                                     list the kept runs
  python scripts/benchmark/compare_upstream.py render --tag NAME                         images of a run's boards
  python scripts/benchmark/compare_upstream.py boards [--set NAME]                       list the public boards
  python scripts/benchmark/compare_upstream.py ps | stop [--all] | pause | resume | follow LOG

Needs psutil (pip install -r scripts/benchmark/requirements.txt), JDK 25 (JAVA_HOME or ~/.jdks), and,
for the KiCad conformity check, KiCad 10 (kicad-cli and its python.exe).

Boards
  Only the public board sets tracked in this repository (scripts/benchmark/fixtures): the PCBench
  corpus (open-hardware KiCad projects; source and license of each in PCBench/catalog.json), the
  DAC 2020 contest boards and the KiCad 10 demo exports. Every board file must be tracked by git and
  unmodified, so a local or private board cannot be run, not even by replacing a fixture; there is no
  option to route an arbitrary file.

Configurations (all get the same input file, JVM options and job timeout)
  upstream   the upstream jar, default settings
  fork       this fork's jar, default settings: the fork's changes to the default path
  fork-gpu   this fork's jar with its GPU and routing features (FORK_GPU_ARGS) and the frgpu library
  fork-gpu-spokes  fork-gpu with the thermal spoke keepouts experiment

Measured per run
  time      wall time (not counting pauses), phase times from the result manifest, peak memory
  quality   unrouted connections, Freerouting's clearance violations, vias, wire length (from the SES)
  referee   the upstream jar's DRC of the routed board: the same judge for every configuration
  KiCad     PCBench boards: SES imported into the unrouted KiCad board, KiCad DRC with zones refilled;
            routing violations counted against the unrouted board's own DRC, and unconnected items
  kept      per run: the input, the session, the routed KiCad board with its zones filled, and images
            of it (all copper layers and each one, KiCad's new DRC findings marked); gallery.html
            next to each report shows the configurations side by side
  failures  exit status, killed at the timeout, exit hang, job state, missing output, exceptions

Process control (procctl.py): every command that starts processes runs them in a job object that dies
with it, ends when its shell goes away, and registers its runs, so `ps`, `stop`, `pause` and `resume`
work from any shell (also for other benchmark tools on the machine).

Privacy
  Results go to a folder of their own (--out, default ../freerouting_public_bench next to the
  repository). The report holds board ids, numbers and commit ids: no paths, user or host names.
  --private-guard DIR (or FREEROUTING_PRIVATE_GUARD) names a local folder whose subfolder names must
  never appear in a report; the check runs on this machine, so those names never enter the repository.
"""
from __future__ import annotations

import argparse
import collections
import concurrent.futures
import dataclasses
import hashlib
import json
import math
import os
import platform
import re
import shutil
import statistics
import subprocess
import sys
import threading
import time
from dataclasses import dataclass, field
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import procctl  # noqa: E402
import psutil  # noqa: E402

REPO = procctl.REPO
FIXTURES = REPO / "scripts" / "benchmark" / "fixtures"
PCBENCH = FIXTURES / "PCBench"
DEFAULT_OUT = REPO.parent / "freerouting_public_bench"
UPSTREAM_URL = "https://github.com/freerouting/freerouting.git"
UPSTREAM_BRANCH = "master"
KICAD_BIN = Path(os.environ.get("FREEROUTING_KICAD_BIN", r"C:\Program Files\KiCad\10.0\bin"))
KICAD_CLI = KICAD_BIN / ("kicad-cli.exe" if procctl.WINDOWS else "kicad-cli")
KICAD_PY = KICAD_BIN / ("python.exe" if procctl.WINDOWS else "python3")
SES_IMPORT = REPO / "scripts" / "pcbench" / "import_specctra_ses.py"
EXPORT_POURS = REPO / "scripts" / "pcbench" / "export_with_pours.py"
ENRICH = REPO / "scripts" / "pcbench" / "enrich_specctra_dsn.py"
RENDER = REPO / "scripts" / "pcbench" / "render_routed_board.py"
POURS_MIN_BUDGET_S = 1800  # pours make boards much harder than their reference time (taken without them)

FORK_GPU_ARGS = [
    "--router.plane_model=kicad",
    "--router.gpu_acceleration=true",
    "--router.autorouter.parallel_fallbacks=true",
    "--router.autorouter.raster_rescue=true",
    "--router.small_pour_obstacle_percent=2",
]
CONFIGS = {
    "upstream": {"jar": "upstream", "args": [], "gpu": False},
    "fork": {"jar": "fork", "args": [], "gpu": False},
    "fork-gpu": {"jar": "fork", "args": FORK_GPU_ARGS, "gpu": True},
    # fork-gpu with the thermal spoke keepouts experiment (ThermalSpokeReservations)
    "fork-gpu-spokes": {"jar": "fork", "args": FORK_GPU_ARGS, "gpu": True,
                        "jvm": ["-Dfreerouting.experiment.thermal_spoke_keepouts=true"]},
}
# Board Setup constraints every version understands as flags (the pours profile passes them to all),
# and the ones only this fork does (passed to fork-gpu with the .kicad_board.json file).
SHARED_RULE_SETTINGS = ("copper_to_edge_clearance_um", "hole_clearance_um", "hole_to_hole_um")
FORK_RULE_SETTINGS = ("min_trace_width_um",)
QUICK_REFERENCE_S = 180  # the quick set: Tier T boards whose reference time is at most this
EXIT_GRACE_S = 120
REFEREE_TIMEOUT_S = 900
KICAD_TIMEOUT_S = 1800

# KiCad DRC types that routing cannot cause or fix (footprint library, silkscreen, courtyard, text),
# and the pour types reported apart.
NON_ROUTING_PREFIXES = ("lib_footprint", "silk_", "text_", "courtyards_", "footprint_", "missing_courtyard",
                        "malformed_courtyard", "npth_inside_courtyard", "pth_inside_courtyard",
                        "unresolved_variable", "assertion_", "generic_", "solder_mask_bridge")
POUR_PREFIXES = ("isolated_copper", "starved_thermal")
EDGE_TYPE = "copper_edge_clearance"
# What the DSN export cannot carry, so no configuration can get right: the copper-to-edge clearance
# (left out of the export) and the geometry of the board's own via definitions (the router only
# places the vias the DSN defines). Counted apart from the routing violations.
INHERITED_TYPES = (EDGE_TYPE, "annular_width", "via_diameter", "hole_size", "drill_out_of_range",
                   "microvia_drill_out_of_range")


def kicad_split(by_type: dict | None) -> dict:
    """New KiCad violations by kind: routing, inherited from the DSN export, pour."""
    if by_type is None:
        return {}
    routing = sum(n for t, n in by_type.items()
                  if t not in INHERITED_TYPES and not t.startswith(NON_ROUTING_PREFIXES + POUR_PREFIXES))
    inherited = sum(n for t, n in by_type.items() if t in INHERITED_TYPES)
    pour = sum(n for t, n in by_type.items() if t.startswith(POUR_PREFIXES))
    return {"kicad_new_routing": routing, "kicad_new_inherited": inherited, "kicad_new_pour": pour}

procctl.STRAY_ROOTS.append(DEFAULT_OUT)
procctl.SHOW_COMMAND_LINES = False  # its output may be shared: never print other processes' command lines
procctl.STRAY_COMMANDS.extend(["compare_upstream.py build", "compare_upstream.py run", "compare_upstream.py prepare",
                                "compare_upstream.py render"])


# ----------------------------------------------------------------------------- helpers
def git(*args: str, cwd: Path = REPO, check: bool = True) -> str:
    done = subprocess.run(["git", *args], cwd=cwd, capture_output=True, text=True, encoding="utf-8",
                          errors="replace")
    if check and done.returncode != 0:
        raise SystemExit(f"git {' '.join(args)} failed: {done.stderr.strip()}")
    return done.stdout.strip()


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for block in iter(lambda: fh.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def java_exe() -> str:
    home = procctl.jdk_home()
    if home and (home / "bin" / ("java.exe" if procctl.WINDOWS else "java")).exists():
        return str(home / "bin" / ("java.exe" if procctl.WINDOWS else "java"))
    found = shutil.which("java")
    if not found:
        raise SystemExit("no Java found: set JAVA_HOME to a JDK 25")
    return found


def hms(seconds: float) -> str:
    seconds = int(seconds)
    return f"{seconds // 3600:02d}:{seconds // 60 % 60:02d}:{seconds % 60:02d}"


# ----------------------------------------------------------------------------- public boards
@dataclass
class Board:
    id: str
    set: str
    dsn: Path
    kicad_pcb: Path | None = None
    raw_pcb: Path | None = None  # PCBench: the human-routed original, the source of the pours profile
    board_info: Path | None = None  # pours profile: .kicad_board.json (zone settings, courtyards), fork only
    rule_flags: list[str] = field(default_factory=list)  # pours profile: flags for every configuration
    fork_flags: list[str] = field(default_factory=list)  # pours profile: flags only this fork understands
    source: str = ""
    license: str = ""
    layers: int | None = None
    nets: int | None = None
    reference_s: float | None = None
    tags: list[str] = field(default_factory=list)

    def budget_s(self, cap: int) -> int:
        """Time the router gets: five times the corpus reference time, 10 to 60 minutes, at most cap."""
        if self.reference_s:
            return int(min(cap, max(600, 5 * self.reference_s, 600), 3600))
        return int(min(cap, 1800))


def license_of(entry: dict) -> str:
    if entry.get("license_spdx"):
        return entry["license_spdx"]
    text = entry.get("license")
    if isinstance(text, list):
        return ", ".join(str(x.get("name", "?")) for x in text if isinstance(x, dict)) or "unknown"
    return text if isinstance(text, str) and text and text != "None" else "unknown"


def load_boards() -> dict[str, Board]:
    boards: dict[str, Board] = {}
    catalog = json.loads((PCBENCH / "catalog.json").read_text(encoding="utf-8"))
    for b in catalog["boards"]:
        folder = PCBENCH / b["board_id"]
        if not (folder / "unrouted.dsn").exists():
            continue
        tags = list(b.get("tags") or [])
        if b.get("tier_t"):
            tags.append("tier-t")
        tags.append(f"tier-{str(b.get('tier', '?')).lower()}")
        pcb = folder / "unrouted.kicad_pcb"
        raw = folder / "raw.kicad_pcb"
        boards[b["board_id"]] = Board(
            id=b["board_id"], set="pcbench", dsn=folder / "unrouted.dsn", kicad_pcb=pcb if pcb.exists() else None,
            raw_pcb=raw if raw.exists() else None,
            source=b.get("source", ""), license=license_of(b),
            layers=b.get("board", {}).get("layers"), nets=b.get("board", {}).get("nets"),
            reference_s=b.get("reference_seconds"), tags=tags)
    for folder, set_name, source in (("DAC2020_boards", "dac2020", "DAC 2020 routing contest"),
                                     ("KiCad_10_demos", "kicad-demos", "KiCad 10 demo projects")):
        for dsn in sorted((FIXTURES / folder).glob("*.dsn")):
            board_id = f"{set_name}/{dsn.stem}"
            boards[board_id] = Board(id=board_id, set=set_name, dsn=dsn, source=source, license="see source")
    return boards


def select_boards(boards: dict[str, Board], set_name: str, ids: str) -> list[Board]:
    if ids:
        chosen = []
        for board_id in ids.split(","):
            if board_id not in boards:
                raise SystemExit(f"{board_id} is not a public board of this repository (see `boards`)")
            chosen.append(boards[board_id])
        return chosen
    pcbench = [b for b in boards.values() if b.set == "pcbench"]
    sets = {
        "quick": [b for b in pcbench if "tier-t" in b.tags and (b.reference_s or 0) <= QUICK_REFERENCE_S],
        "tier-t": [b for b in pcbench if "tier-t" in b.tags],
        "dac2020": [b for b in boards.values() if b.set == "dac2020"],
        "kicad-demos": [b for b in boards.values() if b.set == "kicad-demos"],
    }
    for tier in "abcd":
        sets[f"tier-{tier}"] = [b for b in pcbench if f"tier-{tier}" in b.tags]
    sets["all-small"] = sets["quick"] + sets["dac2020"] + sets["kicad-demos"]
    sets["pcbench"] = pcbench
    chosen: dict[str, Board] = {}
    for name in [s.strip() for s in set_name.split(",") if s.strip()]:  # several sets: their union
        if name not in sets:
            raise SystemExit(f"unknown set {name}; one of {', '.join(sets)}")
        for board in sets[name]:
            chosen.setdefault(board.id, board)
    return sorted(chosen.values(), key=lambda b: (b.reference_s or 0, b.id))


def verify_public(paths: list[Path]) -> None:
    """Every file must be tracked by git and unmodified: the public version of a public board."""
    rel = [p.resolve().relative_to(REPO).as_posix() for p in paths]
    if not rel:
        return
    # One query over the fixtures (a file list for a whole tier is too long for a command line).
    folder = FIXTURES.relative_to(REPO).as_posix()
    outside = [r for r in rel if not r.startswith(folder + "/")]
    if outside:
        raise SystemExit(f"not a fixture of this repository: {outside[:3]}")
    tracked = set(git("ls-files", "--", folder).splitlines())
    missing = [r for r in rel if r not in tracked]
    if missing:
        raise SystemExit(f"not tracked by git, so not a public board file: {missing[:3]}")
    changed = set(git("diff", "--name-only", "HEAD", "--", folder).splitlines()) & set(rel)
    if changed:
        raise SystemExit(f"modified locally, so not the public version: {sorted(changed)[:3]}")


# ----------------------------------------------------------------------------- jars
def jar_dir(out: Path) -> Path:
    d = out / "jars"
    d.mkdir(parents=True, exist_ok=True)
    return d


def gradle_jar(worktree: Path, log: Path, label: str) -> Path:
    env = dict(os.environ)
    home = procctl.jdk_home()
    if home:
        env["JAVA_HOME"] = str(home)
    gradlew = ["cmd", "/c", str(worktree / "gradlew.bat")] if procctl.WINDOWS else [str(worktree / "gradlew")]
    procctl.say(f"building {label} (log {log.name})")
    r = procctl.supervise([*gradlew, "executableJar", "--console=plain"], log, env, f"build/{label}", 1800,
                          EXIT_GRACE_S, cwd=worktree)
    jar = worktree / "build" / "libs" / "freerouting-current-executable.jar"
    if r["rc"] != 0 or not jar.exists():
        raise SystemExit(f"the {label} build failed (rc {r['rc']}); see {log}")
    return jar


def build_upstream(out: Path, ref: str | None, local_ref: str | None) -> dict:
    if local_ref:
        sha = git("rev-parse", local_ref)
        source = f"local {local_ref}"
    else:
        target = ref or UPSTREAM_BRANCH
        procctl.say(f"fetching {UPSTREAM_URL} {target}")
        git("fetch", "--no-tags", UPSTREAM_URL, target)
        sha = git("rev-parse", "FETCH_HEAD")
        source = f"{UPSTREAM_URL} {target}"
    jars = jar_dir(out)
    jar = jars / f"upstream-{sha[:12]}.jar"
    info_file = jar.with_suffix(".json")
    if jar.exists() and info_file.exists():
        procctl.say(f"upstream {sha[:12]} already built")
        return json.loads(info_file.read_text())
    worktree = out / "worktrees" / f"upstream-{sha[:12]}"
    if worktree.exists():
        git("worktree", "remove", "--force", str(worktree), check=False)
        shutil.rmtree(worktree, ignore_errors=True)
    worktree.parent.mkdir(parents=True, exist_ok=True)
    git("worktree", "add", "--detach", str(worktree), sha)
    try:
        built = gradle_jar(worktree, jars / f"upstream-{sha[:12]}.build.log", f"upstream {sha[:12]}")
        shutil.copy2(built, jar)
    finally:
        git("worktree", "remove", "--force", str(worktree), check=False)
        git("worktree", "prune", check=False)
    info = {"label": f"upstream-{sha[:12]}", "commit": sha, "source": source,
            "commit_date": git("show", "-s", "--format=%cI", sha), "jar": str(jar), "jar_sha256": sha256(jar),
            "built_at": time.strftime("%Y-%m-%dT%H:%M:%S")}
    info_file.write_text(json.dumps(info, indent=2))
    return info


def build_fork(out: Path) -> dict:
    head = git("rev-parse", "HEAD")
    dirty = bool(git("status", "--porcelain", "--untracked-files=no"))
    jars = jar_dir(out)
    built = gradle_jar(REPO, jars / "fork.build.log", "fork (working tree)")
    digest = sha256(built)
    label = f"fork-{head[:12]}{'-dirty' if dirty else ''}-{digest[:8]}"
    jar = jars / f"{label}.jar"
    shutil.copy2(built, jar)
    gpu = REPO / "native" / "frgpu" / "build" / ("frgpu.dll" if procctl.WINDOWS else "libfrgpu.so")
    library = None
    if gpu.exists():
        library = jars / f"{label}-{gpu.name}"
        shutil.copy2(gpu, library)
    info = {"label": label, "commit": head, "dirty": dirty, "branch": git("rev-parse", "--abbrev-ref", "HEAD"),
            "jar": str(jar), "jar_sha256": digest, "gpu_library": str(library) if library else None,
            "built_at": time.strftime("%Y-%m-%dT%H:%M:%S")}
    jar.with_suffix(".json").write_text(json.dumps(info, indent=2))
    return info


def latest_jar(out: Path, kind: str) -> dict:
    infos = sorted(jar_dir(out).glob(f"{kind}-*.json"), key=lambda p: p.stat().st_mtime)
    if not infos:
        raise SystemExit(f"no {kind} jar built yet: run `build` first")
    return json.loads(infos[-1].read_text())


def cmd_build(a) -> None:
    out = Path(a.out).resolve()
    procctl.start_managing("compare_upstream.py build", 1)
    if not a.fork_only:
        info = build_upstream(out, a.ref, a.local_ref)
        procctl.say(f"upstream: {info['label']} ({info['source']}, {info['commit_date']})")
    if not a.upstream_only:
        info = build_fork(out)
        procctl.say(f"fork: {info['label']}" + ("" if info["gpu_library"] else " (no frgpu library built)"))


# ----------------------------------------------------------------------------- one run
RE_WIRE = re.compile(r"\(wire\s*\(path\s+(\S+)\s+([\d.]+)\s+([-\d.\s]+?)\)", re.S)
RE_VIA = re.compile(r"\(via\s+\"?[^\s\"]+\"?\s+-?[\d.]+\s+-?[\d.]+")
RE_RES = re.compile(r"\(resolution\s+(\w+)\s+(\d+)\)")


def parse_ses(path: Path) -> dict:
    text = path.read_text(encoding="utf-8", errors="replace")
    res = RE_RES.search(text)
    unit, per = (res.group(1), int(res.group(2))) if res else ("um", 1)
    to_mm = {"um": 1e-3, "mm": 1.0, "mil": 0.0254, "inch": 25.4}.get(unit, 1e-3) / per
    routes = text.split("(network_out", 1)[1] if "(network_out" in text else ""
    length, segments = 0.0, 0
    for _layer, _width, coords in RE_WIRE.findall(routes):
        v = [float(x) for x in coords.split()]
        points = list(zip(v[0::2], v[1::2]))
        for (x1, y1), (x2, y2) in zip(points, points[1:]):
            length += math.hypot(x2 - x1, y2 - y1) * to_mm
            segments += 1
    return {"vias": len(RE_VIA.findall(routes)), "segments": segments, "wire_mm": round(length, 2),
            "routes_sha1": hashlib.sha1(routes.encode()).hexdigest()[:12]}


def dig(obj, *path, default=None):
    for key in path:
        if not isinstance(obj, dict):
            return default
        obj = obj.get(key)
    return default if obj is None else obj


def from_manifest(manifest: dict) -> dict:
    stats = manifest.get("boardStatistics") or manifest.get("board_statistics") or {}
    phases = manifest.get("phases") or {}
    m = {"final_state": manifest.get("finalState") or manifest.get("final_state"),
         "output_written": manifest.get("outputWritten", manifest.get("output_written"))}
    m["unrouted"] = dig(stats, "connections", "incomplete_count", default=dig(stats, "connections", "incompleteCount"))
    m["fr_violations"] = dig(stats, "clearance_violations", "total_count",
                             default=dig(stats, "clearanceViolations", "totalCount"))
    m["fr_vias"] = dig(stats, "vias", "total_count", default=dig(stats, "items", "via_count"))
    m["fr_wire_mm"] = dig(stats, "traces", "total_length", default=dig(stats, "traces", "totalLength"))
    for phase in ("fanout", "autorouter", "optimizer"):
        m[f"{phase}_s"] = dig(phases, phase, "durationSeconds", default=dig(phases, phase, "duration_seconds"))
    phase_times = [m[f"{p}_s"] for p in ("fanout", "autorouter", "optimizer") if isinstance(m[f"{p}_s"], (int, float))]
    m["router_s"] = round(sum(phase_times), 3) if phase_times else None
    m["peak_heap_mb"] = max([dig(phases, p, "peakHeapMb", default=dig(phases, p, "peak_heap_mb")) or 0
                             for p in ("fanout", "autorouter", "optimizer")]) or None
    return m


def log_problems(console: Path) -> dict:
    text = console.read_text(encoding="utf-8", errors="replace") if console.exists() else ""
    return {"log_errors": len(re.findall(r"^\S+ \S+ ERROR\b", text, re.M)),
            "exceptions": len(re.findall(r"^\s+at [\w.$]+\(", text, re.M)) and
            len(re.findall(r"(?:Exception|Error)(?::|$)", text, re.M))}


def failures_of(m: dict) -> list[str]:
    found = []
    if m.get("unkillable"):
        found.append("could not be terminated")
    if m.get("timed_out"):
        found.append("killed at the timeout")
    if m.get("exit_hang"):
        found.append("exit hang")
    if m.get("rc") not in (0, None) and not m.get("timed_out"):
        found.append(f"exit status {m['rc']}")
    if not m.get("ses_written"):
        found.append("no output")
    if m.get("final_state") and m["final_state"] != "COMPLETED":
        found.append(f"job {str(m['final_state']).lower()}")
    if m.get("exceptions"):
        found.append("exception")
    return found


def referee(board: Board, ses: Path, d: Path, upstream_jar: str, java: str) -> dict:
    """The upstream jar's DRC of the routed board: the same judge for every configuration."""
    report = d / "referee.json"
    cmd = [java, "-Xmx4g", "-jar", upstream_jar, "-de", str(board.dsn), str(ses), "-drc", str(report),
           "--gui.enabled=false", "--api_server.enabled=false", f"--user_data_path={d / 'userdata-referee'}",
           f"--logging.file.location={d / 'referee.log'}"]
    r = procctl.supervise(cmd, d / "referee.console.log", None, f"referee/{board.id}", REFEREE_TIMEOUT_S,
                          EXIT_GRACE_S)
    if not report.exists():
        return {"referee_error": f"no report (rc {r['rc']})"}
    data = json.loads(report.read_text(encoding="utf-8"))
    violations = data.get("violations") or []
    unconnected = data.get("unconnected_items", data.get("unconnectedItems")) or []
    by_type: dict[str, int] = {}
    for v in violations:
        by_type[v.get("type", "?")] = by_type.get(v.get("type", "?"), 0) + 1
    # Dead copper islands are upstream's own coarse reading of the pours, not clearance violations;
    # KiCad's isolated_copper is the judge for pours.
    islands = sum(n for t, n in by_type.items() if t.startswith("isolated_island"))
    return {"referee_violations": len(violations) - islands, "referee_islands": islands,
            "referee_unconnected": len(unconnected), "referee_by_type": by_type}


def kicad_drc(pcb: Path, out_json: Path) -> dict | None:
    procctl.run_capped([str(KICAD_CLI), "pcb", "drc", "--format", "json", "--refill-zones", "--severity-error",
                        "--severity-warning", "-o", str(out_json), str(pcb)], KICAD_TIMEOUT_S, capture_output=True)
    if not out_json.exists():
        return None
    data = json.loads(out_json.read_text(encoding="utf-8"))
    by_type: dict[str, int] = {}
    for v in data.get("violations", []):
        by_type[v["type"]] = by_type.get(v["type"], 0) + 1
    return {"by_type": by_type, "unconnected": len(data.get("unconnected_items", []))}


_baseline_locks: dict[str, threading.Lock] = {}
_baseline_guard = threading.Lock()


def derive_pours(board: Board, out: Path) -> Board | None:
    """The pours profile of a PCBench board: the human-routed original with its routing removed and
    its zones refilled (scripts/pcbench/export_with_pours.py), so the pours reach the router as
    planes. Derived only from the git-verified original, cached by the original's hash."""
    if board.raw_pcb is None:
        return None
    d = out / "derived" / "pours" / board.id
    dsn, pcb, info_file = d / "unrouted.dsn", d / "unrouted.kicad_pcb", d / "source.json"
    enriched, board_info = d / "unrouted.enriched.dsn", d / "unrouted.kicad_board.json"
    failed_file = d / "failed.json"
    source_hash = sha256(board.raw_pcb)
    tools_hash = sha256(EXPORT_POURS)[:12] + sha256(ENRICH)[:12]
    failed = json.loads(failed_file.read_text()) if failed_file.exists() else {}
    if failed.get("sha256") == source_hash and failed.get("tools") == tools_hash:
        return None  # failed before with the same original and tools
    info = json.loads(info_file.read_text()) if info_file.exists() else {}
    if (info.get("sha256") != source_hash or info.get("tools") != tools_hash
            or not all(f.exists() for f in (dsn, pcb, enriched, board_info))):
        d.mkdir(parents=True, exist_ok=True)

        def fail(step: str, done) -> None:
            text = "" if done is None else (done.stderr or "") + (done.stdout or "")
            lines = [line for line in text.splitlines()
                     if line.strip() and "image handler" not in line and "memory leak" not in line]
            reason = f"{step} failed" + (f": {lines[-1].strip()[:200]}" if lines else "")
            failed_file.write_text(json.dumps({"sha256": source_hash, "tools": tools_hash, "reason": reason},
                                              indent=2))
            procctl.warn(f"{board.id}: {reason}; board left out")

        done = procctl.run_capped([str(KICAD_PY), "-I", str(EXPORT_POURS), str(board.raw_pcb), str(dsn), str(pcb)],
                                  KICAD_TIMEOUT_S, capture_output=True, text=True)
        if done is None or done.returncode != 0 or not dsn.exists() or not pcb.exists():
            fail("the pours export", done)
            return None
        summary = re.search(r"exported;[^\n]*", done.stdout or "")  # KiCad's bindings print noise around it
        (d / "export.log").write_text(summary.group(0) if summary else "", encoding="utf-8")
        # The rules the DSN export leaves out (pad clearances, copper text and footprint copper as
        # keepouts; Board Setup constraints, zone fill settings and courtyards in the board info).
        done = procctl.run_capped([str(KICAD_PY), "-I", str(ENRICH), str(pcb), str(dsn), str(enriched),
                                   str(board_info)], KICAD_TIMEOUT_S, capture_output=True, text=True)
        if done is None or done.returncode != 0 or not enriched.exists() or not board_info.exists():
            fail("enriching the DSN", done)
            return None
        planes = dsn.read_text(encoding="utf-8", errors="replace").count("(plane ")
        info = {"source": board.raw_pcb.relative_to(REPO).as_posix(), "sha256": source_hash, "tools": tools_hash,
                "planes": planes}
        info_file.write_text(json.dumps(info, indent=2))
        failed_file.unlink(missing_ok=True)
    settings = json.loads(board_info.read_text(encoding="utf-8")).get("router_settings") or {}
    flags = lambda keys: [f"--router.{k}={settings[k]:g}" for k in keys  # noqa: E731
                          if isinstance(settings.get(k), (int, float))]
    return dataclasses.replace(board, dsn=enriched, kicad_pcb=pcb, board_info=board_info,
                               rule_flags=flags(SHARED_RULE_SETTINGS), fork_flags=flags(FORK_RULE_SETTINGS),
                               tags=board.tags + [f"planes-{info['planes']}"])


def kicad_baseline(board: Board, out: Path, inputs: str = "published") -> dict | None:
    """KiCad DRC of the unrouted board, once per board and input profile: what routing did not cause."""
    with _baseline_guard:
        lock = _baseline_locks.setdefault(f"{inputs}/{board.id}", threading.Lock())
    with lock:
        d = out / "kicad-baseline" / inputs / board.id
        cached = d / "baseline.json"
        source = sha256(board.kicad_pcb)  # a derived board changes when the tools that derive it do
        if cached.exists():
            result = json.loads(cached.read_text())
            if result.get("source_sha256") == source:
                return result
        d.mkdir(parents=True, exist_ok=True)
        copy = d / "unrouted.kicad_pcb"
        shutil.copy2(board.kicad_pcb, copy)  # never let KiCad touch the repository's file
        result = kicad_drc(copy, d / "drc.json")
        if result is not None:
            result["source_sha256"] = source
            cached.write_text(json.dumps(result, indent=2))
        return result


def kicad_check(board: Board, ses: Path, d: Path, out: Path, inputs: str) -> dict:
    base = kicad_baseline(board, out, inputs)
    if base is None:
        return {"kicad_error": "baseline DRC failed"}
    k = d / "kicad"
    k.mkdir(exist_ok=True)
    routed = k / "routed.kicad_pcb"
    procctl.run_capped([str(KICAD_PY), "-I", str(SES_IMPORT), str(board.kicad_pcb), str(ses), str(routed)],
                       KICAD_TIMEOUT_S, capture_output=True)
    if not routed.exists():
        return {"kicad_error": "SES import failed"}
    result = kicad_drc(routed, k / "drc.json")
    if result is None:
        return {"kicad_error": "DRC failed"}
    new = {t: n - base["by_type"].get(t, 0) for t, n in result["by_type"].items() if n > base["by_type"].get(t, 0)}
    counted = {t: n for t, n in new.items() if not t.startswith(NON_ROUTING_PREFIXES)}
    return {"kicad_unconnected": result["unconnected"], "kicad_new_by_type": counted, **kicad_split(counted)}


def render_images(board_id: str, config: str, d: Path, out: Path, inputs: str) -> bool:
    """Images of a routed board (scripts/pcbench/render_routed_board.py) into d/images, with KiCad's
    new DRC findings marked; the routed KiCad board is saved with its zones filled."""
    k = d / "kicad"
    routed = k / "routed.kicad_pcb"
    if not routed.exists():
        return False
    images = d / "images"
    shutil.rmtree(images, ignore_errors=True)
    base = out / "kicad-baseline" / inputs / board_id / "drc.json"
    done = procctl.run_capped([str(KICAD_PY), "-I", str(RENDER), str(routed), str(images), "--drc", str(k / "drc.json"),
                               "--baseline", str(base), "--title", f"{board_id} - {config}",
                               "--save-filled", str(routed)], KICAD_TIMEOUT_S, capture_output=True, text=True)
    return done is not None and done.returncode == 0 and (images / "board.png").exists()


def run_one(board: Board, config: str, rep: int, ctx: dict) -> dict:
    out, tag = ctx["out"], ctx["tag"]
    d = out / "runs" / tag / board.id.replace("/", "--") / config / f"rep{rep}"
    d.mkdir(parents=True, exist_ok=True)
    spec = CONFIGS[config]
    jar = ctx["jars"][spec["jar"]]
    ses, manifest = d / "routed.ses", d / "result.json"
    for stale in (ses, manifest, d / "referee.json"):
        stale.unlink(missing_ok=True)
    budget = board.budget_s(ctx["budget_cap"])
    if ctx["inputs"] == "pours" and board.set == "pcbench":
        budget = max(budget, min(ctx["budget_cap"], POURS_MIN_BUDGET_S))
    inputs = [str(board.dsn)]
    extra = list(board.rule_flags)
    if spec["gpu"] and board.board_info is not None:  # this fork's KiCad board information
        inputs.append(str(board.board_info))
        extra += board.fork_flags
    if spec["jar"] == "upstream" and ctx.get("upstream_kicad") and board.kicad_pcb is not None:
        # the project's rules and the board's zones, which upstream reads itself since v2.6.0
        project = board.kicad_pcb.with_suffix(".kicad_pro")
        inputs += [str(f) for f in (project, board.kicad_pcb) if f.exists()]
    cmd = [ctx["java"], f"-Xmx{ctx['xmx']}", "-XX:+ExitOnOutOfMemoryError", *spec.get("jvm", []), "-jar", jar["jar"],
           "-de", *inputs, "-do", str(ses),
           "--gui.enabled=false", "--api_server.enabled=false",
           f"--user_data_path={d / 'userdata'}", f"--router.job_timeout={hms(budget)}",
           f"--router.result_json={manifest}", f"--logging.file.location={d / 'freerouting.log'}",
           "--logging.console.level=INFO", *extra, *spec["args"]]
    env = {k: v for k, v in os.environ.items() if k != "FREEROUTING_GPU_LIBRARY"}
    if spec["gpu"]:
        if not jar.get("gpu_library"):
            raise SystemExit("fork-gpu needs the frgpu library: build native/frgpu, then `build` again")
        env["FREEROUTING_GPU_LIBRARY"] = jar["gpu_library"]
    (d / "cmd.txt").write_text(" ".join(cmd))
    for source in inputs:  # the exact input, kept with the result
        suffix = ".kicad_board.json" if source.endswith(".kicad_board.json") else Path(source).suffix
        shutil.copy2(source, d / f"input{suffix}")
    r = procctl.supervise(cmd, d / "console.log", env, f"{config}/{board.id} rep{rep}", budget + 300, EXIT_GRACE_S,
                          tag=tag, board=board.id, config=config, rep=rep)
    m = {"board": board.id, "set": board.set, "config": config, "rep": rep, "jar": jar["label"],
         "budget_s": budget, **{k: r[k] for k in ("rc", "wall_s", "paused_s", "peak_rss_mb", "timed_out",
                                                    "exit_hang", "unkillable")}}
    if manifest.exists():
        try:
            m.update(from_manifest(json.loads(manifest.read_text(encoding="utf-8"))))
        except ValueError:
            m["manifest_error"] = "unreadable"
    m["ses_written"] = ses.exists() and ses.stat().st_size > 0
    m.update(log_problems(d / "console.log"))
    if m["ses_written"]:
        m.update(parse_ses(ses))
        if ctx["referee"]:
            m.update(referee(board, ses, d, ctx["jars"]["upstream"]["jar"], ctx["java"]))
        if ctx["kicad"] and board.kicad_pcb is not None:
            m.update(kicad_check(board, ses, d, out, ctx["inputs"]))
            if ctx.get("images", True) and m.get("kicad_unconnected") is not None:
                m["images"] = render_images(board.id, config, d, out, ctx["inputs"])
    m["failures"] = failures_of(m)
    (d / "metrics.json").write_text(json.dumps(m, indent=2))
    status = "FAIL " + ", ".join(m["failures"]) if m["failures"] else (
        "complete" if m.get("unrouted") == 0 else f"{m.get('unrouted')} unrouted")
    procctl.say(f"[{config:8s}] {board.id[:44]:44s} rep{rep} {m['wall_s']:8.1f} s  {status}; "
                f"FR viol {m.get('fr_violations')}, referee {m.get('referee_violations')}/"
                f"{m.get('referee_unconnected')}, KiCad {m.get('kicad_new_routing', '-')}/{m.get('kicad_new_inherited', '-')}/"
                f"{m.get('kicad_unconnected', '-')}, vias {m.get('vias')}, wire {m.get('wire_mm')} mm")
    return m


# ----------------------------------------------------------------------------- run
RUN_DEFAULTS = {"set": "quick", "inputs": "published", "reps": 1, "jobs": 1, "xmx": "8g", "budget_cap": 3600,
                "upstream_kicad": False}


def run_dir(out: Path, tag: str) -> Path:
    return out / "runs" / tag


def read_run(out: Path, tag: str) -> dict:
    path = run_dir(out, tag) / "run.json"
    if not path.exists():
        raise SystemExit(f"no run {tag} in {out / 'runs'}")
    return json.loads(path.read_text())


def run_settings(a, out: Path) -> tuple[dict, list[str] | None, dict | None]:
    """The run's settings: the options given, else those of the run named by --like (or the run
    resumed), else the defaults. Also returns the earlier run's board selection and upstream jar,
    so a second run routes the same boards with the same referee."""
    earlier = read_run(out, a.tag) if a.resume else (read_run(out, a.like) if a.like else None)
    settings = {}
    for key, default in RUN_DEFAULTS.items():
        given = getattr(a, key)
        if a.resume and earlier is not None:
            given = earlier.get(key, default)  # a resumed run keeps its own settings
        elif given is None and earlier is not None:
            given = earlier.get({"budget_cap": "budget_cap_s"}.get(key, key), default)
        settings[key] = default if given is None else given
    if a.resume and earlier is not None:
        settings["budget_cap"] = earlier.get("budget_cap_s", RUN_DEFAULTS["budget_cap"])
    selection = None
    if earlier is not None and not a.boards and (a.resume or a.set is None):
        selection = earlier.get("selection") or earlier["boards"] + earlier.get("left_out", [])
    upstream = earlier["jars"]["upstream"] if earlier is not None and not a.upstream_jar else None
    return settings, selection, upstream


def cmd_run(a) -> None:
    out = Path(a.out).resolve()
    if a.resume and not a.tag:
        raise SystemExit("--resume needs the --tag of the run to resume")
    if a.redo_window and not a.resume:
        raise SystemExit("--redo-window needs --resume")
    settings, selection, like_upstream = run_settings(a, out)
    if a.resume:
        a.configs = ",".join(read_run(out, a.tag)["configs"])
    for key, value in settings.items():
        setattr(a, key, value)
    if a.jobs > procctl.MAX_JOBS:
        raise SystemExit(f"--jobs: at most {procctl.MAX_JOBS}")
    configs = [c.strip() for c in a.configs.split(",") if c.strip()]
    for c in configs:
        if c not in CONFIGS:
            raise SystemExit(f"unknown configuration {c}; one of {', '.join(CONFIGS)}")
    boards = select_boards(load_boards(), a.set, ",".join(selection) if selection else a.boards)
    if a.limit:
        boards = boards[:a.limit]
    selected = [b.id for b in boards]
    files = [b.dsn for b in boards] + [b.kicad_pcb for b in boards if b.kicad_pcb is not None]
    if a.inputs == "pours":
        files += [b.raw_pcb for b in boards if b.raw_pcb is not None]
    verify_public(files)
    if like_upstream is not None:
        jars = {"upstream": like_upstream}  # the earlier run's: the same referee for both runs
        if not Path(like_upstream["jar"]).exists():
            raise SystemExit(f"the upstream jar of the earlier run is gone: {like_upstream['label']}")
    else:
        jars = {"upstream": latest_jar(out, "upstream") if not a.upstream_jar
                else json.loads(Path(a.upstream_jar).read_text())}
    if any(CONFIGS[c]["jar"] == "fork" for c in configs):
        if a.resume and "fork" in read_run(out, a.tag)["jars"]:
            jars["fork"] = read_run(out, a.tag)["jars"]["fork"]  # the jar the run started with
        else:
            jars["fork"] = latest_jar(out, "fork") if not a.fork_jar else json.loads(Path(a.fork_jar).read_text())
    kicad = not a.no_kicad and KICAD_CLI.exists() and KICAD_PY.exists()
    tag = a.tag or time.strftime("%Y%m%d-%H%M")
    tag_dir = run_dir(out, tag)
    plan = [(board, config, rep) for rep in range(1, a.reps + 1) for i, board in enumerate(boards)
            for config in configs[i % len(configs):] + configs[:i % len(configs)]]  # rotate the order per board
    procctl.say(f"comparison {tag} ({a.inputs} inputs): {len(boards)} board(s) x {len(configs)} configuration(s) x {a.reps} rep(s) "
                f"= {len(plan)} run(s), {a.jobs} at a time; referee {'on' if not a.no_referee else 'off'}, "
                f"KiCad {'on' if kicad else 'off'}" + (f"; settings and boards of run {a.like}" if a.like else ""))
    if a.dry_run:
        for board in boards:
            procctl.say(f"  {board.id:46s} {board.set:11s} budget {hms(board.budget_s(a.budget_cap))}  {board.license}")
        return
    has_results = tag_dir.exists() and any(tag_dir.rglob("metrics.json"))
    if has_results and not (a.force or a.resume):
        raise SystemExit(f"tag {tag} already has results; pass --resume, --force or another --tag")
    machine = procctl.start_managing(f"compare_upstream.py run {tag}", a.jobs, a.detach, a.require_quiet)
    left_out: list[str] = []
    if a.inputs == "pours":
        derived = []
        for board in boards:
            if board.set != "pcbench":
                derived.append(board)
                continue
            pours = derive_pours(board, out)
            if pours is None:
                left_out.append(board.id)
            else:
                derived.append(pours)
                procctl.say(f"  {board.id:46s} pours profile: {pours.tags[-1].replace('planes-', '')} plane(s)")
        boards = derived
        plan = [(board, config, rep) for rep in range(1, a.reps + 1) for i, board in enumerate(boards)
                for config in configs[i % len(configs):] + configs[:i % len(configs)]]
    tag_dir.mkdir(parents=True, exist_ok=True)
    now = time.strftime("%Y-%m-%dT%H:%M:%S")
    if a.resume and (tag_dir / "run.json").exists():
        info = json.loads((tag_dir / "run.json").read_text())
        info.setdefault("resumed", []).append({"at": now, "machine": machine})
        info["left_out"] = left_out
        info["boards"] = [b.id for b in boards]
        if a.redo_window:
            set_aside(out, tag, a.redo_window)
            info.setdefault("notes", []).append(
                f"runs whose routing overlapped {a.redo_window.replace(',', ' to ')} (a busy machine) were "
                f"routed again on {now[:16].replace('T', ' ')}; the earlier results are in superseded/{tag}")
        done = [item for item in plan if (tag_dir / item[0].id.replace("/", "--") / item[1] / f"rep{item[2]}"
                                          / "metrics.json").exists()]
        plan = [item for item in plan if item not in done]
        procctl.say(f"resuming {tag}: {len(done)} run(s) done, {len(plan)} to go")
    else:
        info = {"tag": tag, "started": now, "set": a.set, "selection": selected, "boards": [b.id for b in boards],
                "configs": configs, "reps": a.reps, "jobs": a.jobs, "xmx": a.xmx, "budget_cap_s": a.budget_cap,
                "inputs": a.inputs, "left_out": left_out, "like": a.like or None,
                "fork_gpu_args": FORK_GPU_ARGS, "jars": jars, "referee": not a.no_referee, "kicad": kicad,
                "upstream_kicad": bool(a.upstream_kicad), "machine_at_start": machine, "environment": environment()}
    (tag_dir / "run.json").write_text(json.dumps(info, indent=2))
    ctx = {"out": out, "tag": tag, "jars": jars, "java": java_exe(), "xmx": a.xmx, "budget_cap": a.budget_cap,
           "referee": not a.no_referee, "kicad": kicad, "inputs": a.inputs, "images": not a.no_images,
           "upstream_kicad": bool(a.upstream_kicad)}

    def task(item):
        board, config, rep = item
        procctl.wait_while_paused()
        try:
            return run_one(board, config, rep, ctx)
        except SystemExit:
            raise
        except Exception as e:  # one broken run does not stop the comparison
            procctl.warn(f"{config}/{board.id} rep{rep}: {e!r}")
            return None

    try:
        with concurrent.futures.ThreadPoolExecutor(max_workers=a.jobs) as pool:
            for future in [pool.submit(task, item) for item in plan]:
                future.result()
    except KeyboardInterrupt:
        procctl.say("interrupted: stopping everything this comparison started")
        procctl.end_everything(130)
    write_report(out, tag, a.private_guard)
    procctl.say(f"comparison {tag} finished")


def set_aside(out: Path, tag: str, window: str) -> int:
    """Moves the runs of a tag whose routing overlapped the time window (START,END, local ISO times
    such as 2026-11-16T21:25) to superseded/<tag>/, so that a resumed run routes them again."""
    start_text, end_text = (t.strip() for t in window.split(","))
    start = time.mktime(time.strptime(start_text[:19], "%Y-%m-%dT%H:%M:%S" if len(start_text) > 16 else "%Y-%m-%dT%H:%M"))
    end = time.mktime(time.strptime(end_text[:19], "%Y-%m-%dT%H:%M:%S" if len(end_text) > 16 else "%Y-%m-%dT%H:%M"))
    moved = 0
    for metrics_file in sorted(run_dir(out, tag).rglob("metrics.json")):
        d = metrics_file.parent
        m = json.loads(metrics_file.read_text(encoding="utf-8"))
        began = (d / "cmd.txt").stat().st_mtime if (d / "cmd.txt").exists() else metrics_file.stat().st_mtime
        ended = began + (m.get("wall_s") or 0)
        if began <= end and ended >= start:
            target = out / "superseded" / tag / d.relative_to(run_dir(out, tag))
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.move(str(d), str(target))
            moved += 1
    procctl.say(f"{tag}: {moved} run(s) that overlapped {window} set aside to route again")
    return moved


def cmd_prepare(a) -> None:
    """Derives the pours inputs of a set and the KiCad DRC of each unrouted board ahead of the runs,
    so the runs only route; lists the boards that cannot be derived. Routes nothing, uses no GPU."""
    out = Path(a.out).resolve()
    boards = [b for b in select_boards(load_boards(), a.set, a.boards) if b.set == "pcbench"]
    if a.limit:
        boards = boards[:a.limit]
    verify_public([b.raw_pcb for b in boards if b.raw_pcb is not None])
    kicad = not a.no_kicad and KICAD_CLI.exists() and KICAD_PY.exists()
    procctl.say(f"prepare {a.set}: {len(boards)} PCBench board(s), {a.jobs} at a time; pours inputs"
                + (" and the unrouted boards' KiCad DRC" if kicad else ""))
    if a.dry_run:
        return
    procctl.start_managing(f"compare_upstream.py prepare {a.set}", a.jobs, a.detach, a.require_quiet)
    index_file = out / "derived" / "pours" / "index.json"
    index = json.loads(index_file.read_text()) if index_file.exists() else {}
    lock = threading.Lock()
    started = time.monotonic()
    finished = 0

    def task(board: Board) -> None:
        nonlocal finished
        procctl.wait_while_paused()
        pours = derive_pours(board, out)
        if pours is None:
            failed = out / "derived" / "pours" / board.id / "failed.json"
            reason = json.loads(failed.read_text()).get("reason") if failed.exists() else "no original"
            entry = {"left_out": reason}
        else:
            entry = {"planes": int(pours.tags[-1].replace("planes-", ""))}
            if kicad:
                entry["baseline_drc"] = kicad_baseline(pours, out, "pours") is not None
        with lock:
            index[board.id] = entry
            finished += 1
            if finished % 25 == 0 or finished == len(boards):
                index_file.parent.mkdir(parents=True, exist_ok=True)
                index_file.write_text(json.dumps(dict(sorted(index.items())), indent=1))
                procctl.say(f"  {finished}/{len(boards)} prepared, {time.monotonic() - started:.0f} s")

    try:
        with concurrent.futures.ThreadPoolExecutor(max_workers=a.jobs) as pool:
            for future in [pool.submit(task, board) for board in boards]:
                future.result()
    except KeyboardInterrupt:
        procctl.say("interrupted: stopping everything prepare started")
        procctl.end_everything(130)
    index_file.parent.mkdir(parents=True, exist_ok=True)
    index_file.write_text(json.dumps(dict(sorted(index.items())), indent=1))
    mine = {b.id: index.get(b.id, {}) for b in boards}
    left = {k: v["left_out"] for k, v in mine.items() if "left_out" in v}
    no_planes = sum(1 for v in mine.values() if v.get("planes") == 0)
    no_drc = sum(1 for v in mine.values() if v.get("baseline_drc") is False)
    procctl.say(f"prepared {len(mine) - len(left)} of {len(mine)} board(s) in {time.monotonic() - started:.0f} s; "
                f"{no_planes} without a plane, {no_drc} whose baseline DRC failed, {len(left)} left out")
    for board_id, reason in sorted(left.items()):
        procctl.say(f"  left out {board_id}: {reason}")
    procctl.say(f"index: {index_file}")


# ----------------------------------------------------------------------------- report
def environment() -> dict:
    """The machine, without host or user names."""
    env = {"os": f"{platform.system()} {platform.release()}", "logical_cpus": psutil.cpu_count(),
           "physical_cpus": psutil.cpu_count(logical=False),
           "ram_gb": round(psutil.virtual_memory().total / 2**30), "cpu": platform.processor()}
    if procctl.WINDOWS:
        try:
            import winreg
            with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r"HARDWARE\DESCRIPTION\System\CentralProcessor\0") as key:
                env["cpu"] = winreg.QueryValueEx(key, "ProcessorNameString")[0].strip()
        except OSError:
            pass
    done = procctl.run_capped(["nvidia-smi", "--query-gpu=name,driver_version", "--format=csv,noheader"], 30,
                              capture_output=True, text=True) if shutil.which("nvidia-smi") else None
    if done is not None and done.returncode == 0:
        env["gpu"] = done.stdout.strip().splitlines()[0]
    try:
        version = subprocess.run([java_exe(), "-version"], capture_output=True, text=True, timeout=60)
        env["java"] = (version.stderr or version.stdout).splitlines()[0]
    except (OSError, subprocess.TimeoutExpired, IndexError):
        pass
    return env


def load_metrics(out: Path, tag: str) -> list[dict]:
    return [json.loads(p.read_text(encoding="utf-8")) for p in sorted((out / "runs" / tag).rglob("metrics.json"))]


def median(values):
    values = [v for v in values if isinstance(v, (int, float))]
    return statistics.median(values) if values else None


def fmt(value, spec="{:.0f}"):
    return "-" if value is None else spec.format(value)


def open_connections(s: dict):
    """Connections left open: KiCad's unconnected items when the board has a KiCad result (the final
    judge; Freerouting's own count can disagree with KiCad's zone fill), else Freerouting's count."""
    return s["kicad_unconnected"] if s.get("kicad_unconnected") is not None else s.get("unrouted")


def summarize(rows: list[dict]) -> dict:
    """One row per (board, config): medians over the repetitions, failures over all of them."""
    out: dict[tuple, dict] = {}
    groups: dict[tuple, list[dict]] = {}
    for m in rows:
        if m.get("referee_by_type") is not None and "referee_islands" not in m:  # older runs
            islands = sum(n for t, n in m["referee_by_type"].items() if t.startswith("isolated_island"))
            m["referee_violations"], m["referee_islands"] = m["referee_violations"] - islands, islands
        if m.get("kicad_new_by_type") is not None:  # the split of the current definitions
            m.update(kicad_split({t: n for t, n in m["kicad_new_by_type"].items()
                                  if not t.startswith(NON_ROUTING_PREFIXES)}))
        groups.setdefault((m["board"], m["config"]), []).append(m)
    for key, ms in groups.items():
        s = {k: median([m.get(k) for m in ms]) for k in
             ("wall_s", "router_s", "unrouted", "fr_violations", "referee_violations", "referee_unconnected",
              "kicad_new_routing", "kicad_new_inherited", "kicad_new_pour", "kicad_unconnected", "vias", "wire_mm",
              "peak_rss_mb")}
        s["failures"] = sorted({f for m in ms for f in m.get("failures", [])})
        s["reps"] = len(ms)
        s["paused"] = any(m.get("paused_s") for m in ms)
        s["routes"] = sorted({m.get("routes_sha1") for m in ms if m.get("routes_sha1")})
        s["set"] = ms[0].get("set")
        out[key] = s
    return out


def merge_runs(out: Path, sources: list[str]) -> tuple[dict, list[dict], list[str]]:
    """The settings and runs of one or more runs as one comparison (for example a baseline run of
    upstream and a later run of fork-gpu on the same boards), and notes on what differs between them."""
    infos = [read_run(out, s) for s in sources]
    # A configuration in several runs (the same one before and after a change) is told apart by run.
    counts = collections.Counter(c for i in infos for c in i["configs"])
    repeated = {c for c, n in counts.items() if n > 1} if len(sources) > 1 else set()
    rows = []
    seen: dict[tuple, str] = {}
    for source in sources:
        for m in load_metrics(out, source):
            m["config_dir"] = m["config"]
            if m["config"] in repeated:
                m["config"] = f"{m['config']}@{source}"
            key = (m["board"], m["config"], m["rep"])
            if key in seen:
                raise SystemExit(f"{m['config']} on {m['board']} is in both {seen[key]} and {source}; "
                                 "compare runs of different configurations")
            seen[key] = source
            m["run_tag"] = source
            rows.append(m)
    if len(infos) == 1:
        return infos[0], rows, []
    if len({i.get("inputs", "published") for i in infos}) > 1:
        raise SystemExit("the runs have different inputs (published / pours); they cannot be compared")
    info = dict(infos[0])
    info["configs"] = list(dict.fromkeys(f"{c}@{source}" if c in repeated else c
                                         for source, i in zip(sources, infos) for c in i["configs"]))
    info["boards"] = list(dict.fromkeys(b for i in infos for b in i["boards"]))
    info["left_out"] = sorted({b for i in infos for b in i.get("left_out", [])} - set(info["boards"]))
    info["set"] = " + ".join(dict.fromkeys(i["set"] for i in infos))
    info["jars"] = {}
    for i in infos:
        for kind, jar in i["jars"].items():
            info["jars"].setdefault(kind, jar)
    notes = [f"{c} is in several runs: shown as {c}@<run>" for c in sorted(repeated)]
    for source, i in zip(sources, infos):
        load = i.get("machine_at_start", {})
        notes.append(f"run `{source}`: {', '.join(i['configs'])}; started {i['started'][:16].replace('T', ' ')}, "
                     f"{i['jobs']} run(s) at a time, heap {i['xmx']}, budget cap {i.get('budget_cap_s')} s, "
                     f"{load.get('busy_cores', 0)} cores busy in other processes at start"
                     + (f", resumed {len(i['resumed'])} time(s)" if i.get("resumed") else "")
                     + f"; jars {', '.join(j.get('label', '?') for j in i['jars'].values())}")
    for source, i in zip(sources, infos):
        notes += [f"run `{source}`: {note}" for note in i.get("notes", [])]
    for key, label in (("jobs", "runs at a time"), ("xmx", "heap"), ("budget_cap_s", "budget cap")):
        if len({str(i.get(key)) for i in infos}) > 1:
            notes.append(f"the runs differ in {label}: timings are not comparable")
    referees = {i["jars"]["upstream"].get("jar_sha256") for i in infos}
    if len(referees) > 1:
        notes.append("the runs used different upstream jars, so different referees")
    info["jobs"] = max(i["jobs"] for i in infos)
    return info, rows, notes


def write_csv(path: Path, summary: dict, boards: list[str], configs: list[str]) -> None:
    """One row per board and configuration (medians over repetitions), for analysis elsewhere."""
    import csv
    keys = ("wall_s", "router_s", "unrouted", "fr_violations", "referee_violations", "referee_unconnected",
            "kicad_new_routing", "kicad_new_inherited", "kicad_new_pour", "kicad_unconnected", "vias", "wire_mm",
            "peak_rss_mb")
    with open(path, "w", newline="", encoding="utf-8") as fh:
        writer = csv.writer(fh)
        writer.writerow(["board", "config", "reps", "failures", "complete", *keys])
        for b in boards:
            for c in configs:
                s = summary.get((b, c))
                if s:
                    complete = not s["failures"] and open_connections(s) == 0
                    writer.writerow([b, c, s["reps"], ";".join(s["failures"]), int(complete),
                                     *("" if s.get(k) is None else s[k] for k in keys)])


def write_report(out: Path, tag: str, private_guard: str | None, sources: list[str] | None = None) -> None:
    tag_dir = run_dir(out, tag)
    info, rows, notes = merge_runs(out, sources or [tag])
    summary = summarize(rows)
    configs = [c for c in info["configs"] if any(k[1] == c for k in summary)]
    boards = [b for b in info["boards"] if any(k[0] == b for k in summary)]
    jars = info["jars"]
    env = info.get("environment", {})
    load = info.get("machine_at_start", {})
    title = f"{' vs '.join(sources)}" if sources and len(sources) > 1 else tag
    lines = [f"# Freerouting upstream vs fork: {title}", ""]
    lines += [f"- {note[0].upper()}{note[1:]}" for note in notes]
    if not sources or len(sources) == 1:
        lines += [f"- Note: {note}" for note in info.get("notes", [])]
    lines.append(f"- Upstream: `{jars['upstream']['commit'][:12]}` ({jars['upstream']['source'].replace(UPSTREAM_URL, 'freerouting/freerouting')}, "
                 f"committed {jars['upstream']['commit_date'][:10]})")
    if "fork" in jars:
        fork = jars["fork"]
        lines.append(f"- Fork: `{fork['commit'][:12]}` on {fork['branch']}" + (" with uncommitted changes" if fork["dirty"] else "")
                     + f" (jar {fork['jar_sha256'][:8]})")
    if info.get("inputs", "published") == "pours":
        lines.append("- Inputs: pours - each PCBench board exported from its human-routed original with the routing "
                     "removed and the zones refilled (scripts/pcbench/export_with_pours.py), the DSN enriched with "
                     "the rules the export leaves out (scripts/pcbench/enrich_specctra_dsn.py) and the Board Setup "
                     "constraints every version understands as flags; fork-gpu also gets the .kicad_board.json "
                     "(zone fill settings, courtyards) and the minimum track width as a flag"
                     + ("; upstream also gets the board's .kicad_pro and .kicad_pcb (project rules, zones and "
                        "thermal reliefs, which upstream reads since v2.6.0)" if info.get("upstream_kicad") else
                        ", which only this fork reads"))
    else:
        lines.append("- Inputs: PCBench DSNs as published (their copper pours were lost in the conversion)")
    if info.get("left_out"):
        lines.append(f"- Left out: {len(info['left_out'])} board(s) of the set whose pours inputs could not be "
                     f"derived (the reason of each: `prepare`, or derived/pours/<board>/failed.json): "
                     f"{', '.join(info['left_out'])}")
    lines.append(f"- Boards: {len(boards)} public board(s), set `{info['set']}`; {info['reps']} repetition(s), "
                 f"{info['jobs']} run(s) at a time, heap {info['xmx']}")
    lines.append(f"- Machine: {env.get('cpu', '?')}, {env.get('logical_cpus')} logical CPUs, {env.get('ram_gb')} GB, "
                 f"{env.get('gpu', 'no NVIDIA GPU')}, {env.get('os')}, {env.get('java', '')}")
    contended = load.get("busy_processes") or load.get("other_benchmark_runs") or load.get("stuck_processes")
    lines.append(f"- Load at start: {load.get('busy_cores', 0)} cores busy in {load.get('busy_processes', 0)} other "
                 f"process(es), {load.get('other_benchmark_runs', 0)} other benchmark run(s)"
                 + (" - timings are contended" if contended or info["jobs"] > 1 else " - quiet machine"))
    lines.append(f"- fork-gpu settings: `{' '.join(info['fork_gpu_args'])}`")
    for c in configs:
        jvm = CONFIGS.get(c.split("@")[0], {}).get("jvm")
        if jvm:
            lines.append(f"- {c}: as fork-gpu, with `{' '.join(jvm)}`")
    # Totals only over the boards every configuration routed, so that a failed run does not make a
    # configuration look better; failures are counted on their own.
    common = [b for b in boards if all((b, c) in summary and "no output" not in summary[(b, c)]["failures"]
                                       for c in configs)]
    lines += ["", "## Summary", "",
              f"Totals over the {len(common)} of {len(boards)} boards that every configuration routed; "
              "complete, clean and failed over all boards.", ""]
    head = ("| configuration | runs | complete | complete and clean | failed | unrouted | FR violations | "
            "referee violations | "
            "referee unconnected | KiCad new routing DRC | KiCad pour problems | KiCad inherited from DSN | KiCad unconnected | "
            "vias | wire m | "
            "wall s | router s | speed vs upstream |")
    lines += [head, "|" + "---|" * head.count("|")[:-1] if False else "|" + "---|" * (head.count("|") - 1)]
    for c in configs:
        every = {b: summary[(b, c)] for b in boards if (b, c) in summary}
        mine = {b: s for b, s in every.items() if b in common}
        ups = {b: summary[(b, "upstream")] for b in boards if (b, "upstream") in summary}
        complete = sum(1 for s in every.values() if not s["failures"] and open_connections(s) == 0)
        clean = sum(1 for s in every.values() if not s["failures"] and open_connections(s) == 0
                    and not s["fr_violations"] and not s["referee_violations"]
                    and not s.get("kicad_new_routing") and not s.get("kicad_new_pour"))
        failed = sum(1 for s in every.values() if s["failures"])
        total = lambda k: sum(s[k] for s in mine.values() if isinstance(s.get(k), (int, float)))  # noqa: E731
        ratios = [ups[b]["wall_s"] / s["wall_s"] for b, s in mine.items()
                  if b in ups and not s["failures"] and not ups[b]["failures"] and s["wall_s"] and ups[b]["wall_s"]]
        speed = math.exp(sum(math.log(r) for r in ratios) / len(ratios)) if ratios and c != "upstream" else None
        has_kicad = any(s.get("kicad_unconnected") is not None for s in mine.values())
        lines.append(f"| {c} | {len(every)} | {complete} | {clean} | {failed} | {total('unrouted'):.0f} | {total('fr_violations'):.0f} | "
                     f"{total('referee_violations'):.0f} | {total('referee_unconnected'):.0f} | "
                     f"{fmt(total('kicad_new_routing') if has_kicad else None)} | {fmt(total('kicad_new_pour') if has_kicad else None)} | "
                     f"{fmt(total('kicad_new_inherited') if has_kicad else None)} | "
                     f"{fmt(total('kicad_unconnected') if has_kicad else None)} | "
                     f"{total('vias'):.0f} | {total('wire_mm') / 1000:.1f} | {total('wall_s'):.0f} | {total('router_s'):.0f} | "
                     f"{'-' if speed is None else f'{speed:.2f}x (geomean, {len(ratios)} boards)'} |")
    lines += ["", "## Per board", ""]
    head = ("| board | layers / nets | configuration | status | wall s | router s | unrouted | FR viol | "
            "referee viol / unconn | KiCad new DRC / pour / inherited / unconn | vias | wire mm | routes |")
    lines += [head, "|" + "---|" * (head.count("|") - 1)]
    catalog = load_boards()
    for b in boards:
        board = catalog.get(b)
        size = f"{board.layers} / {board.nets}" if board and board.layers else "-"
        for c in configs:
            s = summary.get((b, c))
            if not s:
                continue
            left = open_connections(s)
            status = ("FAIL: " + ", ".join(s["failures"])) if s["failures"] else (
                "complete" if left == 0 else f"{fmt(left)} open")
            if s["paused"]:
                status += " (paused)"
            kicad = (f"{fmt(s['kicad_new_routing'])} / {fmt(s['kicad_new_pour'])} / {fmt(s['kicad_new_inherited'])} / "
                     f"{fmt(s['kicad_unconnected'])}"
                     if s.get("kicad_unconnected") is not None else "-")
            lines.append(f"| {b} | {size} | {c} | {status} | {fmt(s['wall_s'], '{:.1f}')} | "
                         f"{fmt(s['router_s'], '{:.1f}')} | {fmt(s['unrouted'])} | "
                         f"{fmt(s['fr_violations'])} | {fmt(s['referee_violations'])} / {fmt(s['referee_unconnected'])} | "
                         f"{kicad} | {fmt(s['vias'])} | {fmt(s['wire_mm'])} | {','.join(r[:8] for r in s['routes'])} |")
    lines += ["", "## Definitions", "",
              "- complete: no failure and no open connection - KiCad's unconnected items where the board has a "
              "KiCad result (the final judge; Freerouting's own count can disagree with KiCad's zone fill), else "
              "Freerouting's unrouted count. clean: complete, and no clearance violation (Freerouting, referee), "
              "no new KiCad routing violation and no pour problem (isolated copper, starved thermal).",
              "- FR violations: clearance violations Freerouting reports for its own result.",
              "- referee: the upstream jar's DRC (`-drc`) of each result, the same judge for every configuration; "
              "its dead copper islands (its own coarse reading of pours) are left out, KiCad judges pours.",
              "- KiCad: the session imported into the unrouted KiCad board, KiCad DRC with zones refilled; routing "
              "violations that the unrouted board does not already have, and unconnected items. Inherited from DSN: "
              "what the DSN export cannot carry, so no configuration can get right - the copper-to-edge clearance "
              "(left out of the export) and the geometry of the board's own via definitions (annular ring, via "
              "diameter, hole size). Pour problems (isolated copper, starved thermals) are in report.json. "
              "The export also leaves out copper text and pad-specific clearances, so a board can show the same "
              "routing violations for every configuration; compare configurations, not absolute counts.",
              "- wall s: the whole process, JVM start included; router s: the fanout, first routing and optimizer "
              "phases of the result manifest. It leaves out the fallback routing passes (direct-first, short-escape, "
              "no-fanout and others), which can take most of a board's time; compare wall time.",
              "- speed vs upstream: geometric mean of upstream wall time / configuration wall time over the boards "
              "where neither failed. Medians over repetitions.",
              "- Boards: public fixtures of this repository; PCBench boards keep their own licenses "
              "(scripts/benchmark/fixtures/PCBench/catalog.json)."]
    text = "\n".join(lines) + "\n"
    text = scrub(text)
    check_private(text, private_guard)
    tag_dir.mkdir(parents=True, exist_ok=True)
    (tag_dir / "report.md").write_text(text, encoding="utf-8")
    write_csv(tag_dir / "results.csv", summary, boards, configs)
    gallery = write_gallery(tag_dir, tag, title, rows, summary, boards, configs, private_guard)
    public_rows = [{k: v for k, v in m.items() if k not in ("jar_path",)} for m in rows]
    (tag_dir / "report.json").write_text(scrub(json.dumps({"tag": tag, "sources": sources or [tag],
                                                           "upstream": jars["upstream"]["commit"],
                                                           "fork": jars.get("fork", {}).get("commit"),
                                                           "fork_dirty": jars.get("fork", {}).get("dirty"),
                                                           "environment": env, "machine_at_start": load,
                                                           "notes": notes, "runs": public_rows}, indent=2)),
                                         encoding="utf-8")
    procctl.say(f"report: {tag_dir / 'report.md'}" + (f"; images: {gallery}" if gallery else ""))


def write_gallery(tag_dir: Path, tag: str, title: str, rows: list[dict], summary: dict, boards: list[str],
                  configs: list[str], private_guard: str | None) -> Path | None:
    """gallery.html: the images of every board, the configurations side by side, with links to the
    routed files. Paths are relative, so the results folder can be moved or copied whole."""
    import html
    where: dict[tuple, str] = {}
    for m in sorted(rows, key=lambda m: m["rep"], reverse=True):  # the first repetition wins
        where[(m["board"], m["config"])] = (f"{'' if m.get('run_tag', tag) == tag else '../' + m['run_tag'] + '/'}"
                                            f"{m['board'].replace('/', '--')}/{m.get('config_dir', m['config'])}/"
                                            f"rep{m['rep']}")
    if not any((tag_dir / p / "images" / "board.png").exists() or
               (tag_dir.parent / p.removeprefix("../") / "images" / "board.png").exists() for p in where.values()):
        return None
    catalog = load_boards()
    sections = []
    for b in boards:
        board = catalog.get(b)
        size = f"{board.layers} layers, {board.nets} nets" if board and board.layers else ""
        figures = []
        for c in configs:
            s, rel = summary.get((b, c)), where.get((b, c))
            if not s or not rel:
                continue
            folder = (tag_dir / rel).resolve()
            left = open_connections(s)
            status = ("FAIL: " + ", ".join(s["failures"])) if s["failures"] else (
                "complete" if left == 0 else f"{fmt(left)} open")
            facts = (f"{status}; {fmt(s['wall_s'], '{:.1f}')} s; KiCad new DRC {fmt(s.get('kicad_new_routing'))}, "
                     f"pour {fmt(s.get('kicad_new_pour'))}; vias {fmt(s['vias'])}")
            links = [f'<a href="{rel}/{name}">{label}</a>' for name, label in
                     (("routed.ses", "session"), ("kicad/routed.kicad_pcb", "KiCad board"), ("kicad/drc.json", "DRC"),
                      ("console.log", "log")) if (folder / name).exists()]
            links += [f'<a href="{rel}/images/{p.name}">{html.escape(p.stem.removeprefix("layer-"))}</a>'
                      for p in sorted((folder / "images").glob("layer-*.png"))]
            thumb = "thumb.png" if (folder / "images" / "thumb.png").exists() else "board.png"
            image = (f'<a href="{rel}/images/board.png"><img loading="lazy" src="{rel}/images/{thumb}" '
                     f'alt="{html.escape(b)} {c}"></a>' if (folder / "images" / "board.png").exists()
                     else '<div class="none">no image</div>')
            figures.append(f'<figure>{image}<figcaption><b>{html.escape(c)}</b>: {html.escape(facts)}<br>'
                           f'{" &middot; ".join(links)}</figcaption></figure>')
        differs = len({(open_connections(summary[(b, c)]), summary[(b, c)].get("kicad_new_routing"),
                        summary[(b, c)].get("kicad_new_pour")) for c in configs if (b, c) in summary}) > 1
        sections.append(f'<section data-name="{html.escape(b.lower())}" data-differs="{int(differs)}">'
                        f'<h2>{html.escape(b)} <small>{size}</small></h2><div class="row">{"".join(figures)}</div>'
                        f'</section>')
    page = f"""<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Routed boards</title>
<style>
:root {{ color-scheme: dark; }}
body {{ background:#0b1220; color:#e6e6e6; font:14px system-ui, sans-serif; margin:0 16px 32px; }}
header {{ position:sticky; top:0; background:#0b1220; padding:12px 0; z-index:1; border-bottom:1px solid #263247; }}
input, select {{ background:#141d2e; color:#e6e6e6; border:1px solid #33415c; padding:4px 8px; }}
h1 {{ font-size:18px; margin:0 0 8px; }} h2 {{ font-size:15px; margin:20px 0 6px; }} small {{ color:#9aa5b8; }}
.row {{ display:grid; grid-template-columns:repeat(auto-fit, minmax(320px, 1fr)); gap:12px; }}
figure {{ margin:0; }} img {{ width:100%; height:auto; display:block; border:1px solid #263247; }}
figcaption {{ margin-top:4px; color:#c7cfdb; }} a {{ color:#8ab4f8; }} .none {{ padding:40px; border:1px dashed #33415c; }}
</style></head><body>
<header><h1>{html.escape(title)}: routed boards</h1>
Images drawn from the routed KiCad board, zones refilled, with KiCad's findings that the unrouted board does not
have: yellow = unconnected (a ring alone: not reached by its pour), white ring = routing violation, orange ring =
starved thermal or isolated copper, purple ring = what the DSN cannot carry (copper-to-edge clearance).
<br><input id="q" placeholder="filter boards" oninput="f()"> <select id="d" onchange="f()">
<option value="">all boards</option><option value="1">boards where the results differ</option></select>
<span id="n"></span></header>
{"".join(sections)}
<script>
function f() {{
  const q = document.getElementById('q').value.toLowerCase(), d = document.getElementById('d').value;
  let n = 0;
  for (const s of document.querySelectorAll('section')) {{
    const show = s.dataset.name.includes(q) && (!d || s.dataset.differs === d);
    s.style.display = show ? '' : 'none'; n += show;
  }}
  document.getElementById('n').textContent = n + ' board(s)';
}}
f();
</script></body></html>
"""
    page = scrub(page)
    check_private(page, private_guard)
    path = tag_dir / "gallery.html"
    path.write_text(page, encoding="utf-8")
    return path


def cmd_render(a) -> None:
    """Images of the routed boards of runs that have none yet (or of all, with --force), then the
    report and gallery again."""
    out = Path(a.out).resolve()
    info = read_run(out, a.tag)
    todo = []
    for metrics_file in sorted(run_dir(out, a.tag).rglob("metrics.json")):
        d = metrics_file.parent
        if (d / "kicad" / "routed.kicad_pcb").exists() and (a.force or not (d / "images" / "board.png").exists()):
            todo.append(metrics_file)
    procctl.say(f"render {a.tag}: {len(todo)} routed board(s), {a.jobs} at a time")
    if not todo:
        write_report(out, a.tag, a.private_guard)
        return
    procctl.start_managing(f"compare_upstream.py render {a.tag}", a.jobs, a.detach, False)

    def task(metrics_file: Path) -> None:
        procctl.wait_while_paused()
        m = json.loads(metrics_file.read_text(encoding="utf-8"))
        m["images"] = render_images(m["board"], m["config"], metrics_file.parent, out, info.get("inputs", "published"))
        metrics_file.write_text(json.dumps(m, indent=2))
        if not m["images"]:
            procctl.warn(f"{m['config']}/{m['board']}: no image")

    with concurrent.futures.ThreadPoolExecutor(max_workers=a.jobs) as pool:
        for future in [pool.submit(task, f) for f in todo]:
            future.result()
    write_report(out, a.tag, a.private_guard)


def scrub(text: str) -> str:
    """No paths, user or host names in a report."""
    for secret, placeholder in ((str(DEFAULT_OUT), "<out>"), (str(REPO), "<repo>"), (str(Path.home()), "<home>"),
                                (os.environ.get("USERNAME") or os.environ.get("USER") or "", "<user>"),
                                (platform.node(), "<host>")):
        if secret and len(secret) >= 3:
            text = re.sub(re.escape(secret), placeholder, text, flags=re.I)
            text = re.sub(re.escape(secret.replace("\\", "\\\\")), placeholder, text, flags=re.I)
    return text


def check_private(text: str, guard: str | None) -> None:
    guard = guard or os.environ.get("FREEROUTING_PRIVATE_GUARD")
    if not guard:
        return
    folder = Path(guard)
    if not folder.is_dir():
        raise SystemExit("the private guard folder does not exist; report not written")
    lowered = text.lower()
    hits = [d.name for d in folder.iterdir() if d.is_dir() and len(d.name) >= 4 and d.name.lower() in lowered]
    if hits:
        raise SystemExit(f"the report names {len(hits)} private board(s); report not written")


def cmd_report(a) -> None:
    out = Path(a.out).resolve()
    combined = run_dir(out, a.tag) / "compare.json"
    sources = json.loads(combined.read_text())["sources"] if combined.exists() else None
    write_report(out, a.tag, a.private_guard, sources)


def cmd_runs(a) -> None:
    """Lists the runs and comparisons kept in the results folder, and writes runs/INDEX.md."""
    out = Path(a.out).resolve()
    rows = []
    for folder in sorted((out / "runs").iterdir() if (out / "runs").is_dir() else [],
                         key=lambda p: p.stat().st_mtime):
        if (folder / "compare.json").exists():
            sources = json.loads((folder / "compare.json").read_text())["sources"]
            rows.append(f"| {folder.name} | comparison of {', '.join(sources)} | | | | | |")
            continue
        if not (folder / "run.json").exists():
            continue
        info = json.loads((folder / "run.json").read_text())
        metrics = load_metrics(out, folder.name)
        planned = len(info["boards"]) * len(info["configs"]) * info["reps"]
        summary = summarize(metrics) if metrics else {}
        complete = {c: sum(1 for (b, cc), s in summary.items() if cc == c and not s["failures"]
                           and open_connections(s) == 0) for c in info["configs"]}
        jars = ", ".join(j.get("label", "?") for j in info["jars"].values())
        state = "done" if len(metrics) >= planned else f"{len(metrics)}/{planned} runs"
        rows.append(f"| {folder.name} | {info['started'][:16].replace('T', ' ')} | {', '.join(info['configs'])} | "
                    f"`{info['set']}`, {info.get('inputs', 'published')}, {len(info['boards'])} boards | {state} | "
                    f"{', '.join(f'{c} {n}' for c, n in complete.items())} | {jars} |")
    lines = ["# Runs", "", "| tag | started | configurations | boards | state | complete | jars |",
             "|---|---|---|---|---|---|---|", *rows]
    text = scrub("\n".join(lines) + "\n")
    check_private(text, a.private_guard)
    (out / "runs").mkdir(parents=True, exist_ok=True)
    (out / "runs" / "INDEX.md").write_text(text, encoding="utf-8")
    print(text)


def cmd_compare(a) -> None:
    """One report over several runs of different configurations, e.g. an upstream baseline run and a
    later fork-gpu run with --like: written to runs/<name>, the runs themselves stay as they are."""
    sources = [t.strip() for t in a.tags.split(",") if t.strip()]
    if len(sources) < 2:
        raise SystemExit("--tags: at least two runs, separated by commas")
    name = a.name or "-vs-".join(sources)
    out = Path(a.out).resolve()
    if name in sources:
        raise SystemExit("--name must differ from the runs' tags")
    target = run_dir(out, name)
    if target.exists() and any(target.rglob("metrics.json")):
        raise SystemExit(f"{name} is a run; choose another --name")
    write_report(out, name, a.private_guard, sources)
    (target / "compare.json").write_text(json.dumps({"sources": sources}, indent=2))


def cmd_boards(a) -> None:
    boards = select_boards(load_boards(), a.set, "")
    for b in boards:
        print(f"{b.id:48s} {b.set:11s} layers {b.layers or '-':>2} nets {b.nets or '-':>4} "
              f"reference {fmt(b.reference_s, '{:.0f}'):>4} s  {b.license}")
    print(f"{len(boards)} board(s)")


def cmd_follow(a) -> None:
    """Prints the result lines of a comparison log until the comparison finishes, no manager has run
    for --idle seconds, or the shell goes away (instead of tail -f | grep)."""
    procctl.watch_parent()
    pattern = re.compile(r"^\[|WARNING|Traceback|report:|finished$")
    log = Path(a.log)
    position, last_manager = 0, time.monotonic()
    while True:
        if log.exists():
            with open(log, encoding="utf-8", errors="replace") as fh:
                fh.seek(position)
                chunk = fh.read()
                position = fh.tell()
            for line in chunk.splitlines():
                if pattern.search(line):
                    print(line, flush=True)
                if re.match(r"comparison \S+ finished$", line):
                    return
        if any(e["kind"] == "manager" for e, _ in procctl.entries()):
            last_manager = time.monotonic()
        elif time.monotonic() - last_manager > a.idle:
            print(f"follow: no benchmark manager for {a.idle:.0f} s; stopping", flush=True)
            return
        time.sleep(1.0)


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--out", default=str(DEFAULT_OUT), help="results folder (default: %(default)s)")
    sp = p.add_subparsers(dest="cmd", required=True)
    b = sp.add_parser("build", help="build the upstream jar (git worktree) and this fork's jar")
    b.add_argument("--ref", default=None, help=f"upstream branch or commit to fetch (default {UPSTREAM_BRANCH})")
    b.add_argument("--local-ref", default=None, help="use a local ref instead of fetching (e.g. the fork point)")
    b.add_argument("--upstream-only", action="store_true")
    b.add_argument("--fork-only", action="store_true")
    b.set_defaults(fn=cmd_build)
    sets_help = ("quick, tier-t, tier-a..d, pcbench (all tiers), dac2020, kicad-demos, all-small; "
                 "several separated by commas")
    r = sp.add_parser("run", help="route public boards with each configuration and write the report")
    r.add_argument("--set", default=None, help=f"{sets_help} (default {RUN_DEFAULTS['set']})")
    r.add_argument("--boards", default="", help="comma-separated board ids instead of a set (see `boards`)")
    r.add_argument("--limit", type=int, default=0, help="only the first N boards of the set")
    r.add_argument("--configs", default="upstream,fork,fork-gpu")
    r.add_argument("--inputs", choices=("published", "pours"), default=None,
                   help="PCBench input: the DSN as published (its pours were lost in the conversion), or pours: "
                        "derived from the human-routed original with the routing removed and the zones refilled "
                        "(default published)")
    r.add_argument("--reps", type=int, default=None, help="repetitions (default 1)")
    r.add_argument("--jobs", type=int, default=None, help="runs at a time (1 for clean timings, at most 8; default 1)")
    r.add_argument("--xmx", default=None, help="heap (default 8g)")
    r.add_argument("--budget-cap", type=int, default=None,
                   help="most seconds the router gets on a board (default 3600)")
    r.add_argument("--like", default="", help="take the boards, inputs, jobs, heap, budget and upstream jar "
                                             "(the referee) of this earlier run; options given still apply")
    r.add_argument("--resume", action="store_true", help="continue the run --tag: only the runs without a result")
    r.add_argument("--redo-window", default="", help="with --resume: route again the runs whose routing overlapped "
                                                     "START,END (local times, 2026-11-16T21:25), e.g. a busy machine")
    r.add_argument("--upstream-kicad", action="store_true", default=None,
                   help="pours inputs: also give upstream the board's .kicad_pro and .kicad_pcb, which it reads "
                        "since v2.6.0 (kept by --resume and --like)")
    r.add_argument("--tag", default="")
    r.add_argument("--upstream-jar", default="", help="jar info .json from `build` (default: the latest)")
    r.add_argument("--fork-jar", default="", help="jar info .json from `build` (default: the latest)")
    r.add_argument("--no-referee", action="store_true")
    r.add_argument("--no-kicad", action="store_true")
    r.add_argument("--no-images", action="store_true", help="no images of the routed boards")
    r.add_argument("--require-quiet", action="store_true", help="refuse to start on a busy machine")
    r.add_argument("--detach", action="store_true", help="keep running when the starting shell goes away")
    r.add_argument("--force", action="store_true", help="run again over an existing tag")
    r.add_argument("--dry-run", action="store_true", help="list the plan only")
    r.add_argument("--private-guard", default=None)
    r.set_defaults(fn=cmd_run)
    pr = sp.add_parser("prepare", help="derive the pours inputs and unrouted KiCad DRC of a set (routes nothing)")
    pr.add_argument("--set", default="tier-t", help=sets_help)
    pr.add_argument("--boards", default="", help="comma-separated board ids instead of a set")
    pr.add_argument("--limit", type=int, default=0)
    pr.add_argument("--jobs", type=int, default=4, help="boards at a time (at most 8)")
    pr.add_argument("--no-kicad", action="store_true", help="only the inputs, not the baseline DRC")
    pr.add_argument("--require-quiet", action="store_true")
    pr.add_argument("--detach", action="store_true")
    pr.add_argument("--dry-run", action="store_true")
    pr.set_defaults(fn=cmd_prepare)
    rp = sp.add_parser("report", help="write the report of a tag (or of a comparison) again")
    rp.add_argument("--tag", required=True)
    rp.add_argument("--private-guard", default=None)
    rp.set_defaults(fn=cmd_report)
    cp = sp.add_parser("compare", help="one report over several runs, e.g. an upstream baseline and a fork-gpu run "
                                       "(a configuration in several runs is shown as <configuration>@<run>)")
    cp.add_argument("--tags", required=True, help="the runs, separated by commas")
    cp.add_argument("--name", default="", help="folder of the report under runs/ (default: <tag>-vs-<tag>)")
    cp.add_argument("--private-guard", default=None)
    cp.set_defaults(fn=cmd_compare)
    rn = sp.add_parser("render", help="images of the routed boards of a run (those without), then its report")
    rn.add_argument("--tag", required=True)
    rn.add_argument("--jobs", type=int, default=4)
    rn.add_argument("--force", action="store_true", help="render every board again")
    rn.add_argument("--detach", action="store_true")
    rn.add_argument("--private-guard", default=None)
    rn.set_defaults(fn=cmd_render)
    ru = sp.add_parser("runs", help="list the runs kept in the results folder (also runs/INDEX.md)")
    ru.add_argument("--private-guard", default=None)
    ru.set_defaults(fn=cmd_runs)
    bl = sp.add_parser("boards", help="list the public boards of a set")
    bl.add_argument("--set", default="quick", help=sets_help)
    bl.set_defaults(fn=cmd_boards)
    fo = sp.add_parser("follow", help="print the result lines of a comparison log until it finishes")
    fo.add_argument("log")
    fo.add_argument("--idle", type=float, default=30.0)
    fo.set_defaults(fn=cmd_follow)
    procctl.add_process_commands(sp)
    a = p.parse_args()
    if (getattr(a, "jobs", None) or 1) > procctl.MAX_JOBS:
        raise SystemExit(f"--jobs: at most {procctl.MAX_JOBS}")
    a.fn(a)


if __name__ == "__main__":
    main()
