"""Export a routed KiCad board as an unrouted Specctra DSN that keeps its copper pours.

Removes the routing (tracks, arcs, vias), refills the zones and exports the DSN, so the pours reach
the router as planes. The published PCBench DSNs (unrouted.dsn) come from boards whose zones were
unfilled, and KiCad's DSN export leaves unfilled zones out: those DSNs have no planes at all.

Rule areas that only keep copper pours out (tracks and vias allowed) are left out of the DSN: KiCad's
exporter writes every rule area as a keepout, which stops all routing there, where KiCad itself
allows tracks and vias. They stay in the saved board, the base for KiCad's DRC of a routed result
and for the zone settings the enrichment writes (enrich_specctra_dsn.py: fill obstacles).

Footprints whose reference is empty or shared with another footprint (logos and mounting holes are
often all "REF**" or "G***") get a unique one: KiCad's exporter refuses a board with them and gives
no reason. The saved board gets the same references, as the session import matches components by
reference.

Must be run with KiCad's bundled Python:
  python.exe -I export_with_pours.py routed.kicad_pcb out.dsn out.kicad_pcb
"""
from __future__ import annotations

import collections
import sys


def unique_references(board) -> list[str]:
    """Gives every footprint with an empty or repeated reference a unique one; returns the new ones."""
    footprints = list(board.GetFootprints())
    counts = collections.Counter(fp.GetReference() for fp in footprints)
    taken = set(counts)
    seen: collections.Counter = collections.Counter()
    renamed = []
    for fp in footprints:
        reference = fp.GetReference()
        if counts[reference] == 1 and reference.strip():
            continue
        seen[reference] += 1
        stem = reference.strip() or "NOREF"
        new = f"{stem}_{seen[reference]}"
        while new in taken:
            seen[reference] += 1
            new = f"{stem}_{seen[reference]}"
        taken.add(new)
        fp.SetReference(new)
        renamed.append(new)
    return renamed


def main() -> int:
    if len(sys.argv) != 4:
        print(__doc__, file=sys.stderr)
        return 2
    try:
        import wx  # type: ignore

        app = wx.App(False)  # noqa: F841 - pcbnew's zone filler needs an application object
        wx.Log.EnableLogging(False)
    except Exception:
        pass
    try:
        import pcbnew  # type: ignore
    except ImportError:
        print("pcbnew is not available; run this script with KiCad's python.exe", file=sys.stderr)
        return 2
    board = pcbnew.LoadBoard(sys.argv[1])
    if board is None:
        print(f"cannot load {sys.argv[1]}", file=sys.stderr)
        return 1
    # Read the zones before anything is removed: afterwards the bindings hand back untyped objects.
    pour_only = [z for z in list(board.Zones())
                 if z.GetIsRuleArea() and not z.GetDoNotAllowTracks() and not z.GetDoNotAllowVias()]
    renamed = unique_references(board)
    for track in list(board.GetTracks()):
        board.Remove(track)
    pcbnew.ZONE_FILLER(board).Fill(board.Zones())
    board.Save(sys.argv[3])
    for zone in pour_only:
        board.Remove(zone)
    if not pcbnew.ExportSpecctraDSN(board, sys.argv[2]):
        print(f"ExportSpecctraDSN failed for {sys.argv[1]}", file=sys.stderr)
        return 1
    print(f"exported; {len(pour_only)} pour-only rule area(s) left out of the DSN; "
          f"{len(renamed)} footprint(s) given a unique reference: {', '.join(renamed)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
