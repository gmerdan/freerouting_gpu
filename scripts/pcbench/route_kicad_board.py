"""Route a KiCad board with Freerouting in one command, then check it the way the fab will.

Steps, all written to an output folder next to the board (the board itself is not modified):

1. export the board to Specctra DSN with KiCad, and add what the export leaves out
   (enrich_specctra_dsn.py: pad-clearance and footprint-copper keepouts, Board Setup constraints,
   courtyards and zone settings in <board>.kicad_board.json);
2. route with Freerouting: the board's custom rules (.kicad_dru), the KiCad pour model, the GPU
   when the frgpu library is available, concurrent fallback strategies, and JVM options that size
   the heap by the live data;
3. import the session into a copy of the board and refill its zones;
4. run KiCad's DRC on the routed copy (zones refilled);
5. write a manufacturing report (dfm_report.py): vias, drill hits, narrowest features, vias in
   pads, acute angles, checked against a fabrication profile.

Run with any Python 3.10+ (KiCad's Python is used for the KiCad steps):

    python route_kicad_board.py board.kicad_pcb --jar freerouting-executable.jar [--gpu-library frgpu.dll]
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
JVM_OPTIONS = [
    "-XX:+UseG1GC",
    "-XX:GCTimeRatio=4",
    "-XX:MinHeapFreeRatio=10",
    "-XX:MaxHeapFreeRatio=30",
    "-XX:G1PeriodicGCInterval=10000",
]


def kicad_tools() -> tuple[Path, Path]:
    candidates = [Path(r"C:\Program Files\KiCad\10.0\bin"), Path("/usr/bin"),
                  Path("/Applications/KiCad/KiCad.app/Contents/MacOS")]
    for folder in candidates:
        python = folder / ("python.exe" if os.name == "nt" else "python3")
        cli = folder / ("kicad-cli.exe" if os.name == "nt" else "kicad-cli")
        if python.exists() and cli.exists():
            return python, cli
    sys.exit("KiCad 10 not found; edit kicad_tools() for this installation")


def run(cmd: list[str], log: Path) -> int:
    with open(log, "w", encoding="utf-8") as fh:
        return subprocess.run(cmd, stdout=fh, stderr=subprocess.STDOUT).returncode


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("board", type=Path, help="the .kicad_pcb (its .kicad_pro and .kicad_dru next to it)")
    parser.add_argument("--jar", type=Path, required=True, help="the Freerouting executable JAR")
    parser.add_argument("--java", default="java", help="the java executable (Java 25)")
    parser.add_argument("--gpu-library", type=Path, help="frgpu library for GPU acceleration")
    parser.add_argument("--out", type=Path, help="output folder (default: <board>-routed next to it)")
    parser.add_argument("--profile", type=Path, help="fabrication profile JSON for the report")
    parser.add_argument("--timeout", default="02:00:00", help="Freerouting job timeout (HH:MM:SS)")
    args = parser.parse_args()

    board = args.board.resolve()
    name = board.stem
    out = (args.out or board.with_name(f"{name}-routed")).resolve()
    out.mkdir(parents=True, exist_ok=True)
    kicad_python, kicad_cli = kicad_tools()
    # KiCad reads the project and the custom rules next to the board
    work = out / "work"
    work.mkdir(exist_ok=True)
    for ext in (".kicad_pcb", ".kicad_pro", ".kicad_dru"):
        source = board.with_suffix(ext)
        if source.exists():
            shutil.copyfile(source, work / f"{name}{ext}")
    started = time.time()

    print("1/5 export and enrich the design")
    dsn = work / f"{name}.dsn"
    export = [str(kicad_python), "-I", str(HERE / "export_specctra_dsn.py"), str(work / f"{name}.kicad_pcb"), str(dsn)]
    if run(export, out / "export.log") != 0 or not dsn.exists():
        sys.exit(f"export failed, see {out / 'export.log'}")
    enriched = work / f"{name}.enriched.dsn"
    info = work / f"{name}.kicad_board.json"
    enrich = [str(kicad_python), "-I", str(HERE / "enrich_specctra_dsn.py"), str(work / f"{name}.kicad_pcb"),
              str(dsn), str(enriched), str(info)]
    if run(enrich, out / "enrich.log") != 0:
        sys.exit(f"enrichment failed, see {out / 'enrich.log'}")
    settings = json.loads(info.read_text(encoding="utf-8"))["router_settings"]

    print("2/5 route")
    ses = out / f"{name}.ses"
    inputs = [str(enriched)]
    if (work / f"{name}.kicad_dru").exists():
        inputs.append(str(work / f"{name}.kicad_dru"))
    inputs.append(str(info))
    env_options = []
    if args.gpu_library:
        env_options.append(f"-Dfreerouting.gpu.library={args.gpu_library.resolve()}")
    route = [args.java, *JVM_OPTIONS, *env_options, "-jar", str(args.jar.resolve()), "-de", *inputs, "-do", str(ses),
             "--gui.enabled=false", "--router.plane_model=kicad", "--router.autorouter.parallel_fallbacks=true",
             f"--router.gpu_acceleration={'true' if args.gpu_library else 'false'}",
             f"--router.job_timeout={args.timeout}"]
    route += [f"--router.{key}={value:g}" for key, value in settings.items() if value is not None]
    if run(route, out / "freerouting.log") != 0 or not ses.exists():
        sys.exit(f"routing failed, see {out / 'freerouting.log'}")

    print("3/5 import the session and refill the zones")
    routed = out / f"{name}.kicad_pcb"
    for ext in (".kicad_pro", ".kicad_dru"):
        if (work / f"{name}{ext}").exists():
            shutil.copyfile(work / f"{name}{ext}", out / f"{name}{ext}")
    imported = [str(kicad_python), "-I", str(HERE / "import_specctra_ses.py"), str(work / f"{name}.kicad_pcb"),
                str(ses), str(routed)]
    if run(imported, out / "import.log") != 0 or not routed.exists():
        sys.exit(f"session import failed, see {out / 'import.log'}")

    print("4/5 KiCad DRC")
    drc_json = out / "drc.json"
    run([str(kicad_cli), "pcb", "drc", "--format", "json", "--refill-zones", "--save-board", "--severity-error",
         "-o", str(drc_json), str(routed)], out / "drc.log")
    drc = json.loads(drc_json.read_text(encoding="utf-8")) if drc_json.exists() else {}
    violations = drc.get("violations", [])
    unconnected = drc.get("unconnected_items", [])

    print("5/5 manufacturing report")
    dfm = [str(kicad_python), "-I", str(HERE / "dfm_report.py"), str(routed), str(out / "dfm.json")]
    if args.profile:
        dfm += ["--profile", str(args.profile)]
    run(dfm, out / "dfm.log")

    by_type: dict[str, int] = {}
    for v in violations:
        by_type[v["type"]] = by_type.get(v["type"], 0) + 1
    print(f"\nRouted in {time.time() - started:.0f} s: {routed}")
    print(f"KiCad DRC errors: {len(violations)} {dict(sorted(by_type.items(), key=lambda kv: -kv[1]))}")
    print(f"Unconnected items: {len(unconnected)}")
    print((out / "dfm.log").read_text(encoding="utf-8").strip())
    return 0


if __name__ == "__main__":
    sys.exit(main())
