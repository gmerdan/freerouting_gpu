"""Add the KiCad rules that a Specctra DSN export leaves out, so Freerouting routes to them.

KiCad's Specctra exporter drops several things that KiCad's own DRC checks afterwards:

* a pad's local clearance (Pad properties > Clearance overrides): for a pad with no net, such as a
  mounting hole or a fiducial, the pad grown by that clearance is added as a keepout on each of its
  copper layers (for a hole, on every copper layer);
* copper drawn inside a footprint that is not a pad, such as the copper bridge of a net tie: it is
  added as a keepout on its layer, so no foreign track is routed across it;
* netless copper drawn on the board itself (copper text, logos): added as keepouts the same way;
* Board Setup > Constraints (minimum track width, copper-to-edge clearance, hole clearance,
  hole-to-hole distance): written as Freerouting settings (``router_settings``, to pass on the
  command line) to the ``.kicad_board.json`` file next to the DSN;
* the principal courtyard of every footprint, which custom design rules ask about with
  ``intersectsCourtyard()``: written to the same file, which Freerouting reads with
  ``-de board.dsn board.kicad_dru board.kicad_board.json``;
* the fill settings of every copper zone (clearance, minimum width, pad connection, thermal relief
  gap and spoke width, priority, island removal), the rule areas that keep zone fills out, and the
  pads that override their zone connection: the DSN carries only each zone's outline, so Freerouting
  cannot otherwise tell which pads a filled zone really connects;
* the minimum number of thermal relief spokes (Board Setup > Constraints, ``min_resolved_spokes``):
  KiCad's DRC reports a thermal relief with fewer as starved.

The lists of the JSON file are sorted, so the same board always gives the same file (KiCad lists
zones in another order each time it loads a board).

The keepouts are board-level keepouts: Freerouting keeps traces and vias of every net out of them
but never treats them as obstacles to pads, so the footprint's own pads are unaffected.

Pads with a net and a local clearance cannot be expressed as a keepout (it would also block their
own net); they are listed in the JSON report so the gap is visible.

Run with KiCad's bundled Python:

    "C:\\Program Files\\KiCad\\10.0\\bin\\python.exe" -I enrich_specctra_dsn.py board.kicad_pcb board.dsn \
        board.enriched.dsn board.kicad_board.json
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

MAX_ERROR_MM = 0.005
LF = chr(10)


def _fmt(value_um: float) -> str:
    text = f"{value_um:.1f}"
    return text[:-2] if text.endswith(".0") else text


def _dsn_point(pcbnew, x_nm: int, y_nm: int) -> str:
    # The Specctra exporter writes micrometres with the y axis pointing up.
    return f"{_fmt(x_nm / 1000.0)} {_fmt(-y_nm / 1000.0)}"


def _keepouts_from_polyset(pcbnew, polyset, layer_name: str, label: str) -> list[str]:
    result = []
    polyset.Simplify()
    for i in range(polyset.OutlineCount()):
        outline = polyset.Outline(i)
        points = [outline.CPoint(k) for k in range(outline.PointCount())]
        if len(points) < 3:
            continue
        coords = "  ".join(_dsn_point(pcbnew, p.x, p.y) for p in points)
        result.append(f'    (keepout "{label}" (polygon {layer_name} 0  {coords}))')
    return result


def _local_clearance(pad, footprint):
    value = pad.GetLocalClearance()
    if value is None and hasattr(footprint, "GetLocalClearance"):
        value = footprint.GetLocalClearance()
    return value


def collect(pcbnew, board) -> tuple[list[str], dict]:
    max_error = pcbnew.FromMM(MAX_ERROR_MM)
    copper_layers = list(board.GetEnabledLayers().CuStack())
    keepouts: list[str] = []
    report = {"pad_clearance_keepouts": [], "footprint_copper_keepouts": [], "board_copper_keepouts": [],
              "untranslated": []}

    for fp in board.GetFootprints():
        ref = fp.GetReference()
        for pad in fp.Pads():
            clearance = _local_clearance(pad, fp)
            if clearance is None or clearance <= 0:
                continue
            pos = pad.GetPosition()
            name = f"{ref}-{pad.GetNumber()}" if pad.GetNumber() else (
                f"{ref}@{pcbnew.ToMM(pos.x):.2f},{pcbnew.ToMM(pos.y):.2f}")
            if pad.GetNetCode() > 0:
                report["untranslated"].append(
                    f"pad {name} (net {pad.GetNetname()}) has a local clearance of "
                    f"{pcbnew.ToMM(clearance):.3f} mm; a keepout would block its own net")
                continue
            is_npth = pad.GetAttribute() == pcbnew.PAD_ATTRIB_NPTH
            layers = copper_layers if (is_npth or pad.HasHole()) else [
                layer for layer in copper_layers if pad.IsOnLayer(layer)]
            count = 0
            for layer in layers:
                polyset = pcbnew.SHAPE_POLY_SET()
                if pad.IsOnLayer(layer) and pad.GetAttribute() != pcbnew.PAD_ATTRIB_NPTH:
                    pad.TransformShapeToPolygon(polyset, layer, clearance, max_error, pcbnew.ERROR_OUTSIDE)
                if pad.HasHole():
                    pad.TransformHoleToPolygon(polyset, clearance, max_error, pcbnew.ERROR_OUTSIDE)
                if polyset.OutlineCount() == 0 and pad.IsOnLayer(layer):
                    pad.TransformShapeToPolygon(polyset, layer, clearance, max_error, pcbnew.ERROR_OUTSIDE)
                lines = _keepouts_from_polyset(pcbnew, polyset, board.GetLayerName(layer), f"pad_clearance {name}")
                keepouts.extend(lines)
                count += len(lines)
            report["pad_clearance_keepouts"].append(
                {"pad": name, "clearance_mm": round(pcbnew.ToMM(clearance), 4), "keepouts": count})

        net_tie = bool(fp.IsNetTie()) if hasattr(fp, "IsNetTie") else False
        for item in fp.GraphicalItems():
            layer = item.GetLayer()
            if layer not in copper_layers:
                continue
            # A net tie's copper belongs to the nets it joins: a keepout would keep their traces
            # off its pads too. It goes to the .kicad_board.json (fill_obstacles, with its nets),
            # from which Freerouting inserts it as an obstacle of the other nets only.
            lines = []
            if not net_tie:
                polyset = pcbnew.SHAPE_POLY_SET()
                item.TransformShapeToPolygon(polyset, layer, 0, max_error, pcbnew.ERROR_OUTSIDE)
                lines = _keepouts_from_polyset(pcbnew, polyset, board.GetLayerName(layer), f"footprint_copper {ref}")
                keepouts.extend(lines)
            report["footprint_copper_keepouts"].append(
                {"footprint": ref, "layer": board.GetLayerName(layer), "kind": item.GetClass(),
                 "net_tie": net_tie, "keepouts": len(lines)})
        # Rule areas inside a footprint are exported by KiCad (image keepouts); copper zones are not.
        copper_zones = [z for z in fp.Zones() if not z.GetIsRuleArea()]
        if copper_zones:
            report["untranslated"].append(f"footprint {ref} has {len(copper_zones)} copper zone(s); not exported")

    for item in board.GetDrawings():
        layer = item.GetLayer()
        if layer not in copper_layers:
            continue
        if hasattr(item, "GetNetCode") and item.GetNetCode() > 0:
            report["untranslated"].append(
                f"board copper {item.GetClass()} on {board.GetLayerName(layer)} has net {item.GetNetname()}")
            continue
        polyset = pcbnew.SHAPE_POLY_SET()
        item.TransformShapeToPolygon(polyset, layer, 0, max_error, pcbnew.ERROR_OUTSIDE)
        lines = _keepouts_from_polyset(pcbnew, polyset, board.GetLayerName(layer), "board_copper")
        keepouts.extend(lines)
        report["board_copper_keepouts"].append(
            {"layer": board.GetLayerName(layer), "kind": item.GetClass(), "keepouts": len(lines)})
    return keepouts, report


def router_settings(pcbnew, board) -> dict:
    ds = board.GetDesignSettings()

    def um(value):
        return round(pcbnew.ToMM(value) * 1000.0, 3)

    return {
        "copper_to_edge_clearance_um": um(ds.m_CopperEdgeClearance),
        "hole_clearance_um": um(ds.m_HoleClearance),
        "hole_to_hole_um": um(ds.m_HoleToHoleMin),
        "min_trace_width_um": um(ds.m_TrackMinWidth),
    }


def courtyards(pcbnew, board) -> dict:
    """The principal courtyard (on the footprint's own side) of every footprint, in DSN coordinates."""
    result = {}
    for fp in board.GetFootprints():
        if hasattr(fp, "BuildCourtyardCaches"):
            fp.BuildCourtyardCaches()
        side = pcbnew.B_CrtYd if fp.IsFlipped() else pcbnew.F_CrtYd
        polyset = fp.GetCourtyard(side)
        polygons = []
        for i in range(polyset.OutlineCount()):
            outline = polyset.Outline(i)
            points = []
            for k in range(outline.PointCount()):
                p = outline.CPoint(k)
                points.append([round(p.x / 1000.0, 1), round(-p.y / 1000.0, 1)])
            if len(points) >= 3:
                polygons.append(points)
        if polygons:
            result[fp.GetReference()] = polygons
    return result


def _outlines(polyset) -> list:
    """Outlines and holes of a SHAPE_POLY_SET: [{"outline": [[x, y], ...], "holes": [[[x, y], ...]]}]."""
    result = []
    for i in range(polyset.OutlineCount()):
        def points(chain):
            return [[round(chain.CPoint(k).x / 1000.0, 1), round(-chain.CPoint(k).y / 1000.0, 1)]
                    for k in range(chain.PointCount())]
        holes = [points(polyset.CHole(i, h)) for h in range(polyset.HoleCount(i))]
        result.append({"outline": points(polyset.COutline(i)), "holes": holes})
    return result


def _connection_names(pcbnew) -> dict:
    return {pcbnew.ZONE_CONNECTION_INHERITED: "inherit", pcbnew.ZONE_CONNECTION_NONE: "none",
            pcbnew.ZONE_CONNECTION_THERMAL: "thermal", pcbnew.ZONE_CONNECTION_FULL: "solid",
            pcbnew.ZONE_CONNECTION_THT_THERMAL: "thermal_tht"}


def zones(pcbnew, board) -> tuple[list, list, list]:
    """Copper zones with their fill settings, rule areas that keep fills out, and pad overrides."""
    names = _connection_names(pcbnew)
    islands = {pcbnew.ISLAND_REMOVAL_MODE_ALWAYS: "always", pcbnew.ISLAND_REMOVAL_MODE_NEVER: "never",
               pcbnew.ISLAND_REMOVAL_MODE_AREA: "area"}

    def um(value):
        return None if value is None else round(pcbnew.ToMM(value) * 1000.0, 3)

    copper = []
    keepouts = []
    all_zones = list(board.Zones())
    for fp in board.GetFootprints():
        all_zones.extend(fp.Zones())
    for z in all_zones:
        layers = [board.GetLayerName(layer) for layer in z.GetLayerSet().CuStack()]
        if z.GetIsRuleArea():
            if z.GetDoNotAllowZoneFills() and layers:
                keepouts.append({"layers": layers, "polygons": _outlines(z.Outline())})
            continue
        copper.append({
            "net": z.GetNetname(),
            "layers": layers,
            "priority": z.GetAssignedPriority(),
            "clearance_um": um(z.GetLocalClearance()),
            "min_thickness_um": um(z.GetMinThickness()),
            "pad_connection": names.get(z.GetPadConnection(), "inherit"),
            "thermal_gap_um": um(z.GetThermalReliefGap()),
            "spoke_width_um": um(z.GetThermalReliefSpokeWidth()),
            "island_removal": islands.get(z.GetIslandRemovalMode(), "always"),
            "min_island_area_mm2": round(z.GetMinIslandArea() / 1e12, 6),
            "fill_mode": "hatch" if z.GetFillMode() == pcbnew.ZONE_FILL_MODE_HATCH_PATTERN else "solid",
            "polygons": _outlines(z.Outline()),
        })
    overrides = []
    for fp in board.GetFootprints():
        fp_connection = fp.GetLocalZoneConnection() if hasattr(fp, "GetLocalZoneConnection") else None
        for pad in fp.Pads():
            connection = pad.GetLocalZoneConnection()
            if connection == pcbnew.ZONE_CONNECTION_INHERITED and fp_connection is not None:
                connection = fp_connection
            # Unset overrides read as None, or as 0 for the spoke width.
            gap = pad.GetLocalThermalGapOverride() or None
            spoke = pad.GetLocalSpokeWidthOverride() or None
            angle = pad.GetThermalSpokeAngleDegrees()
            # KiCad's default spoke angle: 45 degrees for a circular pad, 90 for any other shape.
            default_angle = 45.0 if pad.GetShape(pad.GetLayer()) == pcbnew.PAD_SHAPE_CIRCLE else 90.0
            if (connection == pcbnew.ZONE_CONNECTION_INHERITED and gap is None and spoke is None
                    and abs(angle - default_angle) < 1e-6):
                continue
            overrides.append({
                "footprint": fp.GetReference(), "pad": pad.GetNumber(),
                "position": [round(pad.GetPosition().x / 1000.0, 1), round(-pad.GetPosition().y / 1000.0, 1)],
                "connection": names.get(connection, "inherit"),
                "thermal_gap_um": um(gap), "spoke_width_um": um(spoke), "spoke_angle_deg": round(angle, 3),
            })
    return copper, keepouts, overrides


def fill_obstacles(pcbnew, board) -> list:
    """What keeps zone fills out besides copper of other nets: unplated holes and netless copper.

    Rule areas that forbid fills are listed apart (pour_keepouts). The DSN keepouts cannot serve:
    they mix rule areas that allow fills with holes.
    """
    max_error = pcbnew.FromMM(MAX_ERROR_MM)
    copper_layers = list(board.GetEnabledLayers().CuStack())
    result = []
    for fp in board.GetFootprints():
        for pad in fp.Pads():
            if pad.GetAttribute() != pcbnew.PAD_ATTRIB_NPTH or not pad.HasHole():
                continue
            polyset = pcbnew.SHAPE_POLY_SET()
            pad.TransformHoleToPolygon(polyset, 0, max_error, pcbnew.ERROR_OUTSIDE)
            hole = {"kind": "hole", "owner": fp.GetReference(),
                    "layers": [board.GetLayerName(layer) for layer in copper_layers],
                    "polygons": _outlines(polyset)}
            # A pad's local clearance keeps fills farther from the hole than the hole clearance.
            clearance = _local_clearance(pad, fp)
            if clearance is not None and clearance > 0:
                hole["clearance_um"] = round(pcbnew.ToMM(clearance) * 1000.0, 3)
            result.append(hole)
        # A net tie's copper joins the nets of its pads: their pours flow over it.
        tied = sorted({p.GetNetname() for p in fp.Pads() if p.GetNetCode() > 0}) \
            if hasattr(fp, "IsNetTie") and fp.IsNetTie() else []
        for item in fp.GraphicalItems():
            layer = item.GetLayer()
            if layer not in copper_layers:
                continue
            polyset = pcbnew.SHAPE_POLY_SET()
            item.TransformShapeToPolygon(polyset, layer, 0, max_error, pcbnew.ERROR_OUTSIDE)
            result.append({"kind": "copper", "owner": fp.GetReference(), "layers": [board.GetLayerName(layer)],
                           "nets": tied, "polygons": _outlines(polyset)})
    for item in board.GetDrawings():
        layer = item.GetLayer()
        if layer not in copper_layers or (hasattr(item, "GetNetCode") and item.GetNetCode() > 0):
            continue
        polyset = pcbnew.SHAPE_POLY_SET()
        item.TransformShapeToPolygon(polyset, layer, 0, max_error, pcbnew.ERROR_OUTSIDE)
        result.append({"kind": "copper", "owner": "", "layers": [board.GetLayerName(layer)],
                       "polygons": _outlines(polyset)})
    return result


def check_coordinates(pcbnew, board, dsn_text: str) -> str:
    """Confirms the coordinate mapping on a footprint placement written by the exporter."""
    for fp in board.GetFootprints():
        ref = fp.GetReference()
        match = re.search(r"\(place " + re.escape(ref) + r" (-?[\d.]+) (-?[\d.]+) ", dsn_text)
        if match is None:
            continue
        pos = fp.GetPosition()
        expected = _dsn_point(pcbnew, pos.x, pos.y).split()
        got = (float(match.group(1)), float(match.group(2)))
        if abs(float(expected[0]) - got[0]) > 1 or abs(float(expected[1]) - got[1]) > 1:
            raise SystemExit(f"coordinate check failed on {ref}: DSN {got}, computed {expected}")
        return f"coordinates checked on {ref}"
    raise SystemExit("coordinate check failed: no footprint placement found in the DSN")


def insert_keepouts(dsn_text: str, keepouts: list[str]) -> str:
    if not keepouts:
        return dsn_text
    lines = dsn_text.splitlines()
    in_structure = False
    for i, line in enumerate(lines):
        if line.startswith("  (structure"):
            in_structure = True
        elif in_structure and line.startswith("    (via "):
            return "\n".join(lines[:i] + keepouts + lines[i:]) + "\n"
        elif in_structure and line.startswith("  (") and not line.startswith("  (structure"):
            break
    raise SystemExit("no '(via ...)' statement found in the structure scope; cannot place the keepouts")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("board", type=Path, help="the .kicad_pcb the DSN was exported from")
    parser.add_argument("dsn", type=Path, help="the DSN exported by KiCad")
    parser.add_argument("out_dsn", type=Path)
    parser.add_argument("out_json", type=Path,
                        help="the .kicad_board.json: Freerouting settings, courtyards and a report")
    args = parser.parse_args()

    try:
        import wx  # type: ignore
        _app = wx.App(False)
        wx.Log.EnableLogging(False)
    except Exception:
        pass
    try:
        import pcbnew  # type: ignore
    except ImportError:
        print("pcbnew is not available; run this script with KiCad's python.exe", file=sys.stderr)
        return 2

    board = pcbnew.LoadBoard(str(args.board))
    dsn_text = args.dsn.read_text(encoding="utf-8")
    checked = check_coordinates(pcbnew, board, dsn_text)
    keepouts, report = collect(pcbnew, board)
    args.out_dsn.parent.mkdir(parents=True, exist_ok=True)
    with open(args.out_dsn, "w", encoding="utf-8", newline=LF) as fh:
        fh.write(insert_keepouts(dsn_text, keepouts))
    settings = router_settings(pcbnew, board)
    yards = courtyards(pcbnew, board)
    copper_zones, pour_keepouts, pad_overrides = zones(pcbnew, board)

    def stable(items: list) -> list:
        """KiCad lists zones in another order each time it loads a board: sort, so that the same
        board always gives the same file."""
        return sorted(items, key=lambda item: json.dumps(item, sort_keys=True))

    payload = {"format": "freerouting-kicad-board", "version": 1, "source": args.board.name,
               "router_settings": settings, "courtyards": yards, "zones": stable(copper_zones),
               "pour_keepouts": stable(pour_keepouts), "pad_zone_overrides": stable(pad_overrides),
               "min_resolved_spokes": board.GetDesignSettings().m_MinResolvedSpokes,
               "fill_obstacles": stable(fill_obstacles(pcbnew, board)),
               "report": {"added_keepouts": len(keepouts), "check": checked, **report}}
    with open(args.out_json, "w", encoding="utf-8", newline=LF) as fh:
        json.dump(payload, fh, indent=1)
    print(f"{args.out_dsn.name}: {len(keepouts)} keepouts, {len(yards)} courtyards, {len(copper_zones)} zones, "
          f"{len(pour_keepouts)} pour keepouts, {len(pad_overrides)} pad overrides ({checked}); "
          f"settings {settings}")
    for line in report["untranslated"]:
        print("  not translated:", line)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
