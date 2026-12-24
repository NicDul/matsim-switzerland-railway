#!/usr/bin/env python3
"""Single entry point of the static-table preparation.

Turns the rail map and the converted timetable into the tables the track router reads:

    A01  ways.csv, components.csv          OSM ways + routable components
    A02a direction.csv                     running direction from geometry
    A03a platform_tracks.csv               GTFS platform -> OSM track way
    A04  turns.csv, node_degree.csv        legal movements at junctions
    A05  segment_block.csv, blocks.csv, ...OSM main signals as block sections
    A06  relation_ways.csv, match.csv, ... OSM route=train relations
    DIR  direction_final.csv               running direction from map and services

scripts/prepare_case.sh calls it with every path. --only runs single steps, in dependency order.

Every step is deterministic (no randomness, sorted iteration, rounded floats); `<out>/MANIFEST.json`
records the md5 of every output and of every input together with the wall time of each step, so a
re-run can be compared file by file.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from prepare import paths as pathmod  # noqa: E402

# (step name, module, needs, outputs) - `needs` is what the step consumes, for the manifest and for
# the input check.  Order matters: it is the dependency order of the chain.
STEPS = [
    ("A01", "prepare.tables.a01_ways", ["osm", "schedule"],
     ["A01/ways.csv", "A01/components.csv", "A01/stops_distance.csv"]),
    ("A02a", "prepare.tables.a02a_direction_geometry", ["osm"],
     ["A02a/direction.csv"]),
    ("A04", "prepare.tables.a04_turns", ["osm"],
     ["A04/turns.csv", "A04/node_degree.csv", "A04/stats.txt"]),
    ("A05", "prepare.tables.a05_blocks", ["osm"],
     ["A05/segment_block.csv", "A05/blocks.csv", "A05/boundaries.csv"]),
    ("A06", "prepare.tables.a06_relations", ["pbf", "schedule"],
     ["A06/relation_ways.csv", "A06/match.csv", "A06/way_usage_direction.csv",
      "A06/relations.csv", "A06/relation_stops.csv"]),
    ("A03a", "prepare.tables.a03a_platform_tracks", ["osm", "schedule"],
     ["A03a/platform_tracks.csv"]),
    ("DIR", "prepare.tables.dir_direction_final", ["A01", "A02a", "A06"],
     ["DIR/direction_final.csv"]),
]

METHODS = {
    "A01": "pyosmium + pyproj, rail map",
    "A02a": "pyosmium + pyproj + numpy + scipy (KD-tree), rail map",
    "A03a": "pyosmium + pyproj + numpy + shapely, rail map + unmapped schedule",
    "A04": "pyosmium + pyproj + numpy, rail map",
    "A05": "pyosmium + pyproj + numpy, rail map",
    "A06": "pyosmium + pyproj on the map with route relations",
    "DIR": "stdlib only, reads A01, A02a and A06",
}


def md5(path: Path) -> str | None:
    if not path.exists():
        return None
    h = hashlib.md5()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--osm", required=True, help="rail map as written by scripts/rail_map.py")
    ap.add_argument("--pbf", required=True, help="the same map with its route relations")
    ap.add_argument("--schedule", required=True, help="unmapped rail schedule of GenerateRailsimInput")
    ap.add_argument("--network", required=True, help="network of GenerateRailsimInput")
    ap.add_argument("--out", required=True, help="table directory")
    ap.add_argument("--only", action="append", default=[], metavar="STEP",
                    help="run only these steps (repeatable), e.g. --only DIR")
    args = ap.parse_args(argv)

    paths = pathmod.configure(osm=args.osm, pbf=args.pbf, schedule=args.schedule,
                              network=args.network, out=args.out)
    print(f"repository  {paths.root}")
    print(f"tables      {paths.out}")
    paths.out.mkdir(parents=True, exist_ok=True)

    todo = [s for s in STEPS if not args.only or s[0] in args.only]
    unknown = set(args.only) - {s[0] for s in STEPS}
    if unknown:
        sys.exit(f"unknown step(s) {sorted(unknown)}; choose from {[s[0] for s in STEPS]}")

    # a step needs its input files to exist: fail early instead of after ten minutes of work
    inputs = {"osm": paths.osm, "pbf": paths.pbf, "schedule": paths.schedule,
              "network": paths.network}
    for name, _mod, needs, _outs in todo:
        for n in needs:
            if n in inputs and not inputs[n].exists():
                sys.exit(f"missing input for {name}: {inputs[n]}")

    timings, manifest = {}, {"inputs": {}, "steps": {}, "outputs": {}}
    for n in {x for _s, _m, needs, _o in todo for x in needs}:
        if n in inputs:
            manifest["inputs"][n] = {"path": str(inputs[n]), "md5": md5(inputs[n])}
    for name, module, _needs, outs in todo:
        print(f"\n=== {name}: {METHODS[name]}", file=sys.stderr, flush=True)
        t0 = time.time()
        mod = __import__(module, fromlist=["run"])
        if hasattr(mod, "run"):
            mod.run()
        dt = time.time() - t0
        timings[name] = dt
        manifest["steps"][name] = {
            "method": METHODS[name],
            "module": module + ".py",
            "seconds": round(dt, 1),
            "outputs": {},
        }
        for rel in outs:
            p = paths.out / rel
            h = md5(p)
            if h is None:
                sys.exit(f"{name}: expected output {p} was not written")
            manifest["steps"][name]["outputs"][rel] = {"md5": h, "bytes": p.stat().st_size}
            manifest["outputs"][rel] = {"md5": h, "bytes": p.stat().st_size}

    dest = paths.out / "MANIFEST.json"
    dest.write_text(json.dumps(manifest, indent=1, sort_keys=True) + "\n", encoding="utf-8")

    print("\nstep      seconds   outputs")
    for name, dt in timings.items():
        print(f"{name:<9} {dt:8.1f}   {len(manifest['steps'][name]['outputs'])}")
    print(f"\nmanifest  {dest}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
