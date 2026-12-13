"""Expand the railway extract for MATSim and all track tables."""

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


def expand(source, target):
    inferred = metre_connections(source)
    print("Inferred metre-gauge connections", sorted(inferred))
    with osm.SimpleWriter(target) as output:
        for item in osm.FileProcessor(source, osm.osm.NODE | osm.osm.WAY):
            if item.is_way() and item.id in inferred:
                item = item.replace(tags=dict(item.tags, gauge="1000"))
            output.add(item)


if __name__ == "__main__":
    expand(*sys.argv[1:])
