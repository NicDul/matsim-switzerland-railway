#!/usr/bin/env python3
"""OFFMODEL/legs -- real distance of every consecutive stop pair of the timetable, measured on the
OSM railway graph of the extract (standard gauge, narrow gauge and dual gauge together).

Ported unchanged from round 2 agent F1 (`leg_distance.py`); only the inputs/outputs now come from
`prepare.paths` instead of hard-coded `swarm/` paths.  Depends on the OFFS table.

This is what the router uses to give off-model (unlimited-capacity) links a realistic length:
"length = real distance if known, otherwise straight line x detour factor".

Run (through the pipeline): uv run ... prepare/build_tables.py --only OFFL

Output: <out>/OFFMODEL/leg_distance.csv
  from_stop,to_stop,dist_m,beeline_m,connected,detour
  connected=1  -> shortest path found in the OSM railway graph, dist_m = its length
  connected=0  -> no path (line not in the extract, e.g. abroad); dist_m = beeline * DETOUR

Only pairs that need it are measured: a pair of stops where at least one stop is off-model,
plus every pair of the timetable (the table is the same for real pairs, where the router just
does not use it). Bounded shortest paths from each station to all its neighbours.
"""
import collections
import csv
import gzip
import math
import sys
import xml.etree.ElementTree as ET

import numpy as np
import osmium
from scipy.sparse import csr_matrix
from scipy.sparse.csgraph import connected_components, dijkstra
from pyproj import Transformer

from prepare.paths import get as _paths

DETOUR = 1.25          # detour factor straight line -> track, used only when no path exists
CELL = 200.0

DISUSED = {"disused", "abandoned", "razed", "construction", "proposed",
           "dismantled", "demolished", "unused"}


class NodeCollector(osmium.SimpleHandler):
    def __init__(self):
        super().__init__()
        self.lon = {}
        self.lat = {}

    def node(self, n):
        self.lon[n.id] = n.location.lon
        self.lat[n.id] = n.location.lat


class WayCollector(osmium.SimpleHandler):
    def __init__(self):
        super().__init__()
        self.ways = []

    def way(self, w):
        t = dict(w.tags)
        rw = t.get("railway", "")
        if rw in ("rail", "narrow_gauge") or (rw in ("light_rail", "tram") and "1000" in t.get("gauge", "")):
            self.ways.append((w.id, t, [n.ref for n in w.nodes]))


def run():
    paths = _paths()
    osm = str(paths.osm)
    sched = str(paths.schedule)
    cls_path = str(paths.out / "OFFMODEL/stop_track_gauge.csv")
    out = str(paths.table("OFFMODEL") / "leg_distance.csv")
    print("[1/5] nodes ...", file=sys.stderr, flush=True)
    nc = NodeCollector()
    nc.apply_file(osm, locations=False)
    ids = list(nc.lon.keys())
    tr = Transformer.from_crs("EPSG:4326", "EPSG:2056", always_xy=True)
    px, py = tr.transform([nc.lon[i] for i in ids], [nc.lat[i] for i in ids])
    xy = dict(zip(ids, zip(px, py)))
    del nc, ids, px, py

    print("[2/5] ways ...", file=sys.stderr, flush=True)
    wc = WayCollector()
    wc.apply_file(osm, locations=False)
    adj = collections.defaultdict(list)
    seen = set()
    nseg = 0
    for wid, t, refs in wc.ways:
        pts = [r for r in refs if r in xy]
        for a, b in zip(pts, pts[1:]):
            if a == b:
                continue
            key = (a, b) if a < b else (b, a)
            if key in seen:
                continue
            seen.add(key)
            d = math.hypot(xy[a][0] - xy[b][0], xy[a][1] - xy[b][1])
            adj[a].append((b, d))
            adj[b].append((a, d))
            nseg += 1
    print("      %d ways, %d undirected segments, %d nodes" % (len(wc.ways), nseg, len(adj)),
          file=sys.stderr, flush=True)

    # grid over graph nodes for nearest-node lookup
    grid = collections.defaultdict(list)
    for nid, (x, y) in xy.items():
        if nid in adj:
            grid[(int(x // CELL), int(y // CELL))].append(nid)

    def nearest_nodes(x, y, maxd=200.0, k=4):
        cx, cy = int(x // CELL), int(y // CELL)
        found = []
        for ring in range(0, 4):
            for gx in range(cx - ring, cx + ring + 1):
                for gy in range(cy - ring, cy + ring + 1):
                    if max(abs(gx - cx), abs(gy - cy)) != ring:
                        continue
                    for nid in grid.get((gx, gy), ()):
                        nx, ny = xy[nid]
                        found.append((math.hypot(nx - x, ny - y), nid))
            if found and min(found)[0] <= ring * CELL:
                break
        found.sort()
        return [(nid, d) for d, nid in found[:k] if d <= maxd]

    index = {node: i for i, node in enumerate(adj)}
    neighbours = [index[b] for edges in adj.values() for b, _ in edges]
    weights = [d for edges in adj.values() for _, d in edges]
    offsets = np.cumsum([0] + [len(edges) for edges in adj.values()])
    graph = csr_matrix((weights, neighbours, offsets), shape=(len(adj), len(adj)))
    _, components = connected_components(graph, directed=False)
    sizes = np.bincount(components)
    del adj, seen, neighbours, weights, wc

    print("[3/5] stops and route pairs ...", file=sys.stderr, flush=True)
    cls = {r["stop_id"]: r for r in csv.DictReader(open(cls_path))}
    stopxy = {r["stop_id"]: (float(r["x"]), float(r["y"])) for r in cls.values()}
    node_of = {}
    for sid, (x, y) in stopxy.items():
        near = [(index[n], d) for n, d in nearest_nodes(x, y)]
        node_of[sid] = [(n, d) for n, d in near if sizes[components[n]] >= 200] or near[:1]

    pairs = set()
    routes = 0
    for _, el in ET.iterparse(gzip.open(sched, "rb"), events=("end",)):
        if el.tag == "transitRoute":
            routes += 1
            refs = [s.get("refId") for s in el.iter("stop")]
            for a, b in zip(refs, refs[1:]):
                if a != b:
                    pairs.add((a, b) if a < b else (b, a))
            el.clear()
    print("      %d routes, %d distinct consecutive stop pairs" % (routes, len(pairs)),
          file=sys.stderr, flush=True)

    print("[4/5] distances ...", file=sys.stderr, flush=True)
    # A single search from each of the origin's candidate nodes covers every
    # possible destination. Keep the connector distances at both ends.
    targets = collections.defaultdict(list)
    for a, b in sorted(pairs):
        targets[a].append((b, math.dist(stopxy[a], stopxy[b])))
    rows = []
    nconn = 0
    for a, destinations in targets.items():
        start = node_of[a]
        if start:
            paths = dijkstra(graph, indices=[n for n, _ in start],
                             limit=4 * max(bl for _, bl in destinations) + 2000)
        for b, bl in destinations:
            limit = 4 * bl + 2000
            best = min((da + paths[i, nb] + db
                        for i, (_, da) in enumerate(start) for nb, db in node_of[b]
                        if 0 < paths[i, nb] <= limit), default=math.inf)
            connected = int(math.isfinite(best))
            dist = best if connected else bl * DETOUR
            nconn += connected
            rows.append({"from_stop": a, "to_stop": b, "dist_m": "%.1f" % dist,
                         "beeline_m": "%.1f" % bl, "connected": connected,
                         "detour": "%.3f" % (dist / bl if bl > 1 else 0)})
    with open(out, "w", newline="") as f:
        w = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
        w.writeheader()
        w.writerows(rows)
    print("[5/5] %d pairs, %d connected on the OSM graph (%.1f %%) -> %s"
          % (len(rows), nconn, 100.0 * nconn / max(1, len(rows)), out))

