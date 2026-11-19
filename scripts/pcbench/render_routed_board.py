"""Draw a routed KiCad board as PNG images, with the problems KiCad's DRC found marked on them.

Refills the zones (as KiCad's DRC does), saves the board with its zones filled, and draws:

* ``board.png``: every copper layer, bottom first, in KiCad's default layer colors (pours lighter
  than tracks and pads), drill holes and the board edge;
* ``layer-<name>.png``: one image per copper layer, and ``thumb.png``, a small ``board.png``;

and on each, the DRC problems that the unrouted board does not already have: unconnected items
(yellow airline between them; a yellow ring on the item when the other one is a pour, which KiCad
places at the pour's first corner), starved thermal reliefs and isolated copper (orange ring), what
the DSN export cannot carry, such as the copper-to-edge clearance (purple ring), and other routing
violations (white ring). Every mark has a dark outline, to show on copper of any color. Footprint, silkscreen and courtyard findings are not drawn.

Must be run with KiCad's bundled Python (it has pcbnew and Pillow):
  python.exe -I render_routed_board.py routed.kicad_pcb out_dir [--drc drc.json] [--baseline base.json]
      [--title TEXT] [--save-filled board.kicad_pcb] [--size 2400] [--layer-size 1600]
"""
from __future__ import annotations

import argparse
import collections
import json
import sys
from pathlib import Path

# KiCad's default theme colors per copper layer, front first; further inner layers reuse them.
FRONT, BACK = (200, 52, 52), (77, 127, 196)
INNER = [(127, 200, 127), (206, 125, 44), (79, 203, 203), (219, 98, 139), (167, 165, 198), (40, 204, 217),
         (232, 178, 167), (242, 237, 161), (141, 203, 129), (237, 124, 51), (91, 195, 235), (247, 111, 142)]
BACKGROUND = (0, 16, 35)
EDGE = (208, 210, 205)
HOLE = (20, 20, 20)
UNCONNECTED, POUR, VIOLATION, INHERITED = (255, 230, 40), (255, 150, 30), (255, 255, 255), (230, 80, 255)
OUTLINE = (0, 0, 0)
POUR_TYPES = ("isolated_copper", "starved_thermal")
# What the DSN export cannot carry (copper-to-edge clearance, the board's own via geometry): no router
# can get these right, so they are told apart (as in compare_upstream.py).
INHERITED_TYPES = ("copper_edge_clearance", "annular_width", "via_diameter", "hole_size", "drill_out_of_range",
                   "microvia_drill_out_of_range")
NOT_DRAWN = ("lib_footprint", "silk_", "text_", "courtyards_", "footprint_", "missing_courtyard",
             "malformed_courtyard", "npth_inside_courtyard", "pth_inside_courtyard", "unresolved_variable",
             "assertion_", "generic_", "solder_mask_bridge")
TRACK_ALPHA, POUR_ALPHA, LAYER_POUR_ALPHA = 0.85, 0.15, 0.55  # all layers / one layer


class Canvas:
    """Board coordinates (nanometers, y down) to image pixels."""

    def __init__(self, box, size: int):
        margin = max(box.GetWidth(), box.GetHeight()) * 0.03
        self.x0, self.y0 = box.GetX() - margin, box.GetY() - margin
        width, height = box.GetWidth() + 2 * margin, box.GetHeight() + 2 * margin
        self.scale = size / max(width, height)
        self.size = (max(1, int(width * self.scale)), max(1, int(height * self.scale)))

    def point(self, x, y):
        return ((x - self.x0) * self.scale, (y - self.y0) * self.scale)

    def mm(self, x_mm, y_mm):
        return self.point(x_mm * 1e6, y_mm * 1e6)

    def length(self, nm):
        return nm * self.scale


def chain_points(chain) -> list:
    return [(chain.CPoint(k).x, chain.CPoint(k).y) for k in range(chain.PointCount())]


def draw_polyset(draw, canvas, polyset, value: int = 255) -> None:
    for i in range(polyset.OutlineCount()):
        outline = chain_points(polyset.Outline(i))
        if len(outline) >= 3:
            draw.polygon([canvas.point(*p) for p in outline], fill=value)
        for j in range(polyset.HoleCount(i)):
            hole = chain_points(polyset.Hole(i, j))
            if len(hole) >= 3:
                draw.polygon([canvas.point(*p) for p in hole], fill=0)


def draw_segment(draw, canvas, a, b, width_nm: float) -> None:
    w = max(1.0, canvas.length(width_nm))
    pa, pb = canvas.point(a.x, a.y), canvas.point(b.x, b.y)
    draw.line([pa, pb], fill=255, width=max(1, int(round(w))))
    r = w / 2
    for x, y in (pa, pb):  # round ends
        draw.ellipse([x - r, y - r, x + r, y + r], fill=255)


def disc(draw, canvas, center, diameter_nm: float, fill=255) -> None:
    x, y = canvas.point(center.x, center.y)
    r = max(0.5, canvas.length(diameter_nm) / 2)
    draw.ellipse([x - r, y - r, x + r, y + r], fill=fill)


def layer_color(board, layer, index: int, count: int):
    if layer == board.GetLayerID("F.Cu"):
        return FRONT
    if layer == board.GetLayerID("B.Cu"):
        return BACK
    return INNER[(index - 1) % len(INNER)]


def copper_masks(pcbnew, Image, ImageDraw, board, canvas, layer, max_error):
    """Two masks of a layer: its pours, and its tracks, vias and pads."""
    pours = Image.new("L", canvas.size, 0)
    copper = Image.new("L", canvas.size, 0)
    draw_pours, draw_copper = ImageDraw.Draw(pours), ImageDraw.Draw(copper)
    for zone in board.Zones():
        if zone.GetIsRuleArea() or not zone.IsOnLayer(layer):
            continue
        filled = zone.GetFilledPolysList(layer)
        if filled is not None:
            draw_polyset(draw_pours, canvas, filled)
    for fp in board.GetFootprints():
        for pad in fp.Pads():
            if not pad.IsOnLayer(layer):
                continue
            polyset = pcbnew.SHAPE_POLY_SET()
            pad.TransformShapeToPolygon(polyset, layer, 0, max_error, pcbnew.ERROR_INSIDE)
            draw_polyset(draw_copper, canvas, polyset)
    for item in board.GetTracks():
        cls = item.GetClass()
        if cls == "PCB_VIA":
            if item.IsOnLayer(layer):
                try:
                    width = item.GetWidth(layer)
                except TypeError:
                    width = item.GetWidth()
                disc(draw_copper, canvas, item.GetPosition(), width)
        elif item.GetLayer() == layer:
            if cls == "PCB_ARC":
                draw_segment(draw_copper, canvas, item.GetStart(), item.GetMid(), item.GetWidth())
                draw_segment(draw_copper, canvas, item.GetMid(), item.GetEnd(), item.GetWidth())
            else:
                draw_segment(draw_copper, canvas, item.GetStart(), item.GetEnd(), item.GetWidth())
    return pours, copper


def paint(Image, base, mask, color, alpha: float):
    layer = Image.new("RGB", base.size, color)
    return Image.composite(layer, base, mask.point(lambda v: int(v * alpha)))


def holes_and_edge(pcbnew, ImageDraw, image, board, canvas, max_error) -> None:
    draw = ImageDraw.Draw(image)
    for item in board.GetTracks():
        if item.GetClass() == "PCB_VIA":
            disc(draw, canvas, item.GetPosition(), item.GetDrillValue(), fill=HOLE)
    for fp in board.GetFootprints():
        for pad in fp.Pads():
            if pad.HasHole():
                polyset = pcbnew.SHAPE_POLY_SET()
                pad.TransformHoleToPolygon(polyset, 0, max_error, pcbnew.ERROR_INSIDE)
                for i in range(polyset.OutlineCount()):
                    points = [canvas.point(*p) for p in chain_points(polyset.Outline(i))]
                    if len(points) >= 3:
                        draw.polygon(points, fill=HOLE)
    outlines = pcbnew.SHAPE_POLY_SET()
    try:
        board.GetBoardPolygonOutlines(outlines, True)
    except TypeError:
        board.GetBoardPolygonOutlines(outlines)
    width = max(1, int(canvas.size[0] / 800))
    for i in range(outlines.OutlineCount()):
        chains = [outlines.Outline(i)] + [outlines.Hole(i, j) for j in range(outlines.HoleCount(i))]
        for chain in chains:
            points = [canvas.point(*p) for p in chain_points(chain)]
            if len(points) >= 2:
                draw.line(points + [points[0]], fill=EDGE, width=width)


def problems(drc: dict | None, baseline: dict | None) -> tuple[list, list]:
    """The DRC violations and unconnected items that the unrouted board does not already have."""
    if drc is None:
        return [], []

    def key(v):
        return (v.get("type"), tuple(sorted(it.get("description", "") for it in v.get("items", []))))

    known = collections.Counter(key(v) for v in (baseline or {}).get("violations", []))
    known_unconnected = collections.Counter(key(v) for v in (baseline or {}).get("unconnected_items", []))
    new = []
    for v in drc.get("violations", []):
        if v.get("type", "").startswith(NOT_DRAWN):
            continue
        if known[key(v)] > 0:
            known[key(v)] -= 1
            continue
        new.append(v)
    unconnected = []
    for v in drc.get("unconnected_items", []):
        if known_unconnected[key(v)] > 0:  # the routing left it as the unrouted board had it
            known_unconnected[key(v)] -= 1
        unconnected.append(v)
    return new, unconnected


def mentions(v: dict, layer_name: str) -> bool:
    text = v.get("description", "") + " ".join(it.get("description", "") for it in v.get("items", []))
    return layer_name in text or " on " not in text


def circle(draw, x, y, r, color, width) -> None:
    """A ring with a dark outline, which shows on copper of any color."""
    draw.ellipse([x - r - width, y - r - width, x + r + width, y + r + width], outline=OUTLINE, width=width * 3)
    draw.ellipse([x - r, y - r, x + r, y + r], outline=color, width=width)


def mark(ImageDraw, image, canvas, violations, unconnected, layer_name: str | None) -> None:
    draw = ImageDraw.Draw(image)
    ring = max(8, canvas.size[0] // 100)
    width = max(3, canvas.size[0] // 450)
    for v in unconnected:
        items = [it for it in v.get("items", []) if "pos" in it]
        # a pour is placed at its first corner: mark only the item it does not reach
        points = [canvas.mm(it["pos"]["x"], it["pos"]["y"]) for it in items
                  if not it.get("description", "").startswith("Zone")]
        if len(points) >= 2:
            draw.line(points[:2], fill=OUTLINE, width=width * 3)
            draw.line(points[:2], fill=UNCONNECTED, width=width)
        r = ring / 2 if len(points) >= 2 else ring
        for x, y in points:
            circle(draw, x, y, r, UNCONNECTED, width)
    for v in violations:
        if layer_name is not None and not mentions(v, layer_name):
            continue
        kind = v.get("type", "")
        color = POUR if kind.startswith(POUR_TYPES) else INHERITED if kind in INHERITED_TYPES else VIOLATION
        items = [it for it in v.get("items", []) if "pos" in it]
        # the item that routing placed: not the board edge or a pour (placed at their first corner)
        placed = [it for it in items if not it.get("description", "").startswith(("Zone", "Segment", "Rectangle",
                                                                                   "Arc", "Circle", "Polygon"))]
        pos = v.get("pos") or ((placed or items)[-1]["pos"] if items else None)
        if pos is None:
            continue
        x, y = canvas.mm(pos["x"], pos["y"])
        circle(draw, x, y, ring, color, width)


def with_caption(Image, ImageFont, ImageDraw, image, lines: list[str]):
    """The image below a band with the lines of text."""
    size = max(14, image.size[0] // 70)
    try:
        font = ImageFont.load_default(size=size)
    except TypeError:
        font = ImageFont.load_default()
    band = int(size * (0.6 + 1.3 * len(lines)))
    result = Image.new("RGB", (image.size[0], image.size[1] + band), BACKGROUND)
    result.paste(image, (0, band))
    draw = ImageDraw.Draw(result)
    y = size // 3
    for line in lines:
        draw.text((size // 2, y), line, fill=(235, 235, 235), font=font)
        y += int(size * 1.3)
    return result


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("board")
    p.add_argument("out_dir")
    p.add_argument("--drc", default=None)
    p.add_argument("--baseline", default=None)
    p.add_argument("--title", default="")
    p.add_argument("--save-filled", default=None)
    p.add_argument("--size", type=int, default=2400)
    p.add_argument("--layer-size", type=int, default=1600)
    a = p.parse_args()
    try:
        import wx  # type: ignore

        app = wx.App(False)  # noqa: F841 - pcbnew's zone filler needs an application object
        wx.Log.EnableLogging(False)
    except Exception:
        pass
    try:
        import pcbnew  # type: ignore
        from PIL import Image, ImageDraw, ImageFont  # type: ignore
    except ImportError as e:
        print(f"{e}; run this script with KiCad's python.exe", file=sys.stderr)
        return 2
    board = pcbnew.LoadBoard(a.board)
    if board is None:
        print(f"cannot load {a.board}", file=sys.stderr)
        return 1
    pcbnew.ZONE_FILLER(board).Fill(board.Zones())
    if a.save_filled:
        board.Save(a.save_filled)
    drc = json.loads(Path(a.drc).read_text(encoding="utf-8")) if a.drc and Path(a.drc).exists() else None
    base = json.loads(Path(a.baseline).read_text(encoding="utf-8")) if a.baseline and Path(a.baseline).exists() else None
    violations, unconnected = problems(drc, base)
    pours = sum(1 for v in violations if v.get("type", "").startswith(POUR_TYPES))
    inherited = sum(1 for v in violations if v.get("type", "") in INHERITED_TYPES)
    summary = (f"KiCad: {len(unconnected)} unconnected (yellow), {len(violations) - pours - inherited} new "
               f"routing violation(s) (white), {pours} pour problem(s) (orange), {inherited} not in the DSN, "
               f"such as edge clearance (purple)" if drc is not None else "no DRC")
    out = Path(a.out_dir)
    out.mkdir(parents=True, exist_ok=True)
    max_error = board.GetDesignSettings().m_MaxError
    box = board.GetBoardEdgesBoundingBox()
    layers = list(board.GetEnabledLayers().CuStack())  # front first
    names = [board.GetLayerName(layer) for layer in layers]

    def render(size: int, selected: list[int], title: str) -> object:
        canvas = Canvas(box, size)
        image = Image.new("RGB", canvas.size, BACKGROUND)
        for layer in reversed(selected):  # back first, front on top
            index = layers.index(layer)
            color = layer_color(board, layer, index, len(layers))
            pour_mask, copper_mask = copper_masks(pcbnew, Image, ImageDraw, board, canvas, layer, max_error)
            single = len(selected) == 1
            image = paint(Image, image, pour_mask, color, LAYER_POUR_ALPHA if single else POUR_ALPHA)
            image = paint(Image, image, copper_mask, color, 1.0 if single else TRACK_ALPHA)
        holes_and_edge(pcbnew, ImageDraw, image, board, canvas, max_error)
        mark(ImageDraw, image, canvas, violations, unconnected,
             None if len(selected) > 1 else board.GetLayerName(selected[0]))
        return with_caption(Image, ImageFont, ImageDraw, image, [title, summary])

    head = a.title or Path(a.board).stem
    overview = render(a.size, layers, f"{head} - {len(layers)} copper layers")
    overview.save(out / "board.png", optimize=True)
    width = min(900, overview.size[0])  # for galleries
    overview.resize((width, round(overview.size[1] * width / overview.size[0])), Image.LANCZOS).save(
        out / "thumb.png", optimize=True)
    if len(layers) > 1:
        for layer, name in zip(layers, names):
            render(a.layer_size, [layer], f"{head} - {name}").save(out / f"layer-{name}.png", optimize=True)
    print(f"rendered {out}: {len(layers)} layer(s); {summary}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
