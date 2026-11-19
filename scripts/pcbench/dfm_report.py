"""Manufacturing report for a routed KiCad board: what the routing costs to fabricate.

Measures what the router decides (vias, drills, track widths, hole spacing, vias in pads, acute
track angles) and checks it against a fabrication profile, so that a routed board that would leave
the fab's standard pricing tier, or would be hard to make reliably, is flagged before ordering.

The default profile is a common low-cost tier for 2- to 6-layer boards; pass --profile with a JSON
file to use another one (same keys as DEFAULT_PROFILE, lengths in millimeters).

Run with KiCad's bundled Python after importing the session and refilling the zones:

    "C:\\Program Files\\KiCad\\10.0\\bin\\python.exe" -I dfm_report.py routed.kicad_pcb [report.json]
"""

from __future__ import annotations

import argparse
import json
import math
import sys
from collections import Counter
from pathlib import Path

DEFAULT_PROFILE = {
    "name": "standard tier (typical low-cost fab, 2-6 layers)",
    "min_track_mm": 0.127,
    "min_via_drill_mm": 0.3,
    "min_annular_ring_mm": 0.13,
    "min_hole_to_hole_mm": 0.25,
    "max_layers": 6,
    "acute_angle_deg": 90.0,
}


def load_board(path: Path):
    try:
        import wx  # type: ignore
        _app = wx.App(False)
        wx.Log.EnableLogging(False)
    except Exception:
        pass
    import pcbnew  # type: ignore
    return pcbnew, pcbnew.LoadBoard(str(path))


def measure(pcbnew, board, profile: dict) -> dict:
    mm = pcbnew.ToMM
    tracks = [t for t in board.GetTracks() if t.GetClass() in ("PCB_TRACK", "PCB_ARC")]
    vias = [t for t in board.GetTracks() if t.GetClass() == "PCB_VIA"]
    pads = [p for fp in board.GetFootprints() for p in fp.Pads()]

    widths = Counter(round(mm(t.GetWidth()), 3) for t in tracks)
    length_by_layer = Counter()
    for t in tracks:
        length_by_layer[board.GetLayerName(t.GetLayer())] += mm(t.GetLength())

    via_drills = Counter(round(mm(v.GetDrillValue()), 3) for v in vias)
    annular = [(mm(v.GetWidth(pcbnew.F_Cu)) - mm(v.GetDrillValue())) / 2 for v in vias]

    # every drilled hole: vias and through-hole pads (plated and unplated)
    holes = [(v.GetPosition(), mm(v.GetDrillValue()) / 2, "via") for v in vias]
    for p in pads:
        if p.HasHole():
            holes.append((p.GetPosition(), mm(min(p.GetDrillSizeX(), p.GetDrillSizeY())) / 2,
                          "npth" if p.GetAttribute() == pcbnew.PAD_ATTRIB_NPTH else "pth"))
    closest_holes = math.inf
    cell = 2.0
    grid: dict[tuple[int, int], list[int]] = {}
    for i, (pos, _r, _k) in enumerate(holes):
        grid.setdefault((int(mm(pos.x) // cell), int(mm(pos.y) // cell)), []).append(i)
    for i, (pos, radius, _k) in enumerate(holes):
        gx, gy = int(mm(pos.x) // cell), int(mm(pos.y) // cell)
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                for j in grid.get((gx + dx, gy + dy), []):
                    if j <= i:
                        continue
                    other, other_radius, _ = holes[j]
                    gap = math.hypot(mm(pos.x - other.x), mm(pos.y - other.y)) - radius - other_radius
                    closest_holes = min(closest_holes, gap)

    # vias whose copper overlaps a surface-mount pad of the same layer (need plugging/capping)
    vias_in_pads = 0
    smd_pads = [p for p in pads if p.GetAttribute() in (pcbnew.PAD_ATTRIB_SMD, pcbnew.PAD_ATTRIB_CONN)]
    for v in vias:
        for p in smd_pads:
            if p.GetBoundingBox().Contains(v.GetPosition()) and p.HitTest(v.GetPosition()):
                vias_in_pads += 1
                break

    # acute angles between tracks of one net meeting at a point (acid traps)
    acute = 0
    ends: dict[tuple[int, int, int, int], list] = {}
    for t in tracks:
        if t.GetClass() != "PCB_TRACK":
            continue
        for a, b in ((t.GetStart(), t.GetEnd()), (t.GetEnd(), t.GetStart())):
            ends.setdefault((t.GetLayer(), t.GetNetCode(), a.x, a.y), []).append((b.x - a.x, b.y - a.y))
    limit = math.radians(profile["acute_angle_deg"])
    for directions in ends.values():
        for i in range(len(directions)):
            for j in range(i + 1, len(directions)):
                (ax, ay), (bx, by) = directions[i], directions[j]
                la, lb = math.hypot(ax, ay), math.hypot(bx, by)
                if la == 0 or lb == 0:
                    continue
                angle = math.acos(max(-1.0, min(1.0, (ax * bx + ay * by) / (la * lb))))
                if angle < limit - 1e-6:
                    acute += 1

    bbox = board.GetBoardEdgesBoundingBox()
    return {
        "layers": board.GetCopperLayerCount(),
        "size_mm": [round(mm(bbox.GetWidth()), 2), round(mm(bbox.GetHeight()), 2)],
        "tracks": len(tracks),
        "track_length_mm": round(sum(length_by_layer.values()), 1),
        "track_length_by_layer_mm": {k: round(v, 1) for k, v in sorted(length_by_layer.items())},
        "min_track_mm": min(widths) if widths else None,
        "track_widths_mm": dict(sorted(widths.items())),
        "vias": len(vias),
        "via_drills_mm": dict(sorted(via_drills.items())),
        "min_via_drill_mm": min(via_drills) if via_drills else None,
        "min_annular_ring_mm": round(min(annular), 3) if annular else None,
        "drill_hits": len(holes),
        "min_hole_to_hole_mm": round(closest_holes, 3) if closest_holes != math.inf else None,
        "vias_in_smd_pads": vias_in_pads,
        "acute_track_angles": acute,
    }


def check(metrics: dict, profile: dict) -> list[dict]:
    findings = []

    def flag(rule, ok, value, limit, why):
        findings.append({"rule": rule, "ok": ok, "value": value, "limit": limit, "why": why})

    if metrics["min_track_mm"] is not None:
        flag("min_track", metrics["min_track_mm"] >= profile["min_track_mm"], metrics["min_track_mm"],
             profile["min_track_mm"], "narrower tracks leave the standard tier")
    if metrics["min_via_drill_mm"] is not None:
        flag("min_via_drill", metrics["min_via_drill_mm"] >= profile["min_via_drill_mm"],
             metrics["min_via_drill_mm"], profile["min_via_drill_mm"], "smaller drills cost extra")
    if metrics["min_annular_ring_mm"] is not None:
        flag("min_annular_ring", metrics["min_annular_ring_mm"] >= profile["min_annular_ring_mm"],
             metrics["min_annular_ring_mm"], profile["min_annular_ring_mm"], "thin rings risk breakout")
    if metrics["min_hole_to_hole_mm"] is not None:
        flag("min_hole_to_hole", metrics["min_hole_to_hole_mm"] >= profile["min_hole_to_hole_mm"],
             metrics["min_hole_to_hole_mm"], profile["min_hole_to_hole_mm"], "closer holes may crack")
    flag("layers", metrics["layers"] <= profile["max_layers"], metrics["layers"], profile["max_layers"],
         "more layers leave the standard tier")
    flag("vias_in_smd_pads", metrics["vias_in_smd_pads"] == 0, metrics["vias_in_smd_pads"], 0,
         "vias in pads need filling and capping, or wick solder")
    flag("acute_track_angles", metrics["acute_track_angles"] == 0, metrics["acute_track_angles"], 0,
         "acute angles trap etchant")
    return findings


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("board", type=Path)
    parser.add_argument("out_json", type=Path, nargs="?")
    parser.add_argument("--profile", type=Path, help="fabrication profile JSON (default: standard tier)")
    args = parser.parse_args()
    profile = dict(DEFAULT_PROFILE)
    if args.profile:
        profile.update(json.loads(args.profile.read_text(encoding="utf-8")))
    pcbnew, board = load_board(args.board)
    metrics = measure(pcbnew, board, profile)
    findings = check(metrics, profile)
    report = {"profile": profile, "metrics": metrics, "findings": findings,
              "within_profile": all(f["ok"] for f in findings)}
    if args.out_json:
        args.out_json.write_text(json.dumps(report, indent=1), encoding="utf-8")
    print(f"{args.board.name}: {metrics['vias']} vias, {metrics['drill_hits']} drill hits, "
          f"{metrics['track_length_mm']} mm of track, min track {metrics['min_track_mm']} mm, "
          f"min via drill {metrics['min_via_drill_mm']} mm")
    for f in findings:
        if not f["ok"]:
            print(f"  outside profile: {f['rule']} = {f['value']} (limit {f['limit']}): {f['why']}")
    print("  within profile" if report["within_profile"] else "  NOT within profile")
    return 0


if __name__ == "__main__":
    sys.exit(main())
