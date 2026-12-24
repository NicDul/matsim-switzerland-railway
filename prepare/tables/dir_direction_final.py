"""Write the router's direction table from the same map and services being routed."""

import csv
from collections import defaultdict

from prepare.paths import get
from prepare.tables.h12_direction_fusion import BOTH, F, B, direction, running_side


def rows(path):
    with path.open(newline="", encoding="utf-8") as stream:
        yield from csv.DictReader(stream)


def run():
    folder = get().out
    ways = [w for w in rows(folder / "A01/ways.csv") if w["routable"] == "1"]
    geometry = {r["way_id"]: r for r in rows(folder / "A02a/direction.csv")}
    usage = defaultdict(lambda: (set(), set()))
    for r in rows(folder / "A06/relation_ways.csv"):
        if r["travel_dir"] in (F, B):
            usage[r["way_id"]][r["travel_dir"] == B].add(r["rel_id"])
    routes = {
        k: (BOTH if a and b else F if a else B, len(a) + len(b))
        for k, (a, b) in usage.items()
    }
    right = running_side(ways, geometry, routes)
    with (get().table("DIR") / "direction_final.csv").open("w", newline="") as stream:
        writer = csv.writer(stream)
        writer.writerow(["way_id", "direction", "confidence", "source"])
        for w in sorted(ways, key=lambda w: int(w["way_id"])):
            k, op = w["way_id"], w["operator"]
            use_right = right.get((op, w["ref"]), right.get(op, False))
            d, confidence, source = direction(
                w, geometry.get(k, {}), routes.get(k, (None, 0)), use_right
            )
            writer.writerow([k, d, f"{confidence:.3f}", source])
