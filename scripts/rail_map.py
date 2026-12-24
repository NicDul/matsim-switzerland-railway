"""Expand the railway extract for MATSim and all track tables."""

import csv
import os
import sys
from collections import defaultdict

import osmium as osm


def metre_connections(source):
    """Only infer a missing gauge when both ends meet known metre-gauge track."""
    widths = defaultdict(set)
    unknown = {}
    for way in osm.FileProcessor(source, osm.osm.WAY):
        kind = way.tags.get("railway")
        if kind not in {"rail", "narrow_gauge", "tram", "light_rail"} or len(way.nodes) < 2:
            continue
        ends = way.nodes[0].ref, way.nodes[-1].ref
        gauge = way.tags.get("gauge")
        if kind == "narrow_gauge" and not gauge:
            if ends[0] != ends[1]:
                unknown[way.id] = ends
            continue
        for node in ends:
            widths[node].update((gauge or ("1435" if kind == "rail" else "?")).split(";"))
    return {w for w, (a, b) in unknown.items() if widths[a] == widths[b] == {"1000"}}


def speed_corrections(path):
    with open(path, encoding="utf-8", newline="") as table:
        return {int(r["way_id"]): (r["mapped_kmh"] or None, r["kmh"]) for r in csv.DictReader(table)}


def expand(source, target, speeds=None):
    speeds = dict(speeds or {})
    inferred = metre_connections(source)
    print("Inferred metre-gauge connections", sorted(inferred))
    with osm.SimpleWriter(target) as output:
        for item in osm.FileProcessor(source, osm.osm.NODE | osm.osm.WAY):
            changes = {}
            if item.is_way() and item.id in inferred:
                changes["gauge"] = "1000"
            if item.is_way() and item.id in speeds:
                mapped, changes["maxspeed"] = speeds.pop(item.id)
                # A newer map may already be right. Review the correction instead of hiding the new value.
                if item.tags.get("maxspeed") != mapped:
                    raise ValueError(f"Way {item.id} now has maxspeed {item.tags.get('maxspeed')}, not {mapped}")
            if changes:
                item = item.replace(tags=dict(item.tags, **changes))
            output.add(item)
    if speeds:
        raise ValueError(f"Corrected tracks missing from the map: {sorted(speeds)}")


if __name__ == "__main__":
    table = os.environ.get("RAIL_SPEED_OVERRIDES")
    expand(*sys.argv[1:], speeds=speed_corrections(table) if table else None)
