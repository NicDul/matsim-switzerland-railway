"""Resolve the fleet once per GTFS line. Several operators use the same public names."""

import csv
from pathlib import Path
from typing import TypeVar

T = TypeVar("T")


def choose(table: dict[str, T], line_id: str, name: str, agency: str = "", gauge: int = 1435) -> T:
    for key in (line_id, "@" + agency, "@metre" if gauge == 1000 else None):
        if key is not None and key in table:
            return table[key]
    # The original cases contain name prefixes. New cases use exact GTFS ids.
    return table[max((p for p in table if name.startswith(p)), key=len)]


def read(path: Path) -> dict[str, tuple[float, ...]]:
    with path.open(encoding="utf-8", newline="") as f:
        reader = csv.reader(f)
        next(reader)
        return {key: tuple(map(float, values)) for key, *values in reader}


def assign(specs: Path, routes: Path, report: Path, dest: Path) -> None:
    table = read(specs)
    with routes.open(encoding="utf-8-sig", newline="") as f:
        agencies = {r["route_id"]: r["agency_id"] for r in csv.DictReader(f)}
    with report.open(encoding="utf-8", newline="") as f:
        lines = {(r["line_id"], r["line"], int(r["gauge_mm"])) for r in csv.DictReader(f)}
    with dest.open("w", encoding="utf-8", newline="") as f:
        writer = csv.writer(f, lineterminator="\n")
        writer.writerow(["line_id", "length_m", "vmax_kmh", "acceleration", "deceleration"])
        for line_id, name, gauge in sorted(lines):
            writer.writerow([line_id, *choose(table, line_id, name, agencies[line_id], gauge)])


if __name__ == "__main__":
    import argparse

    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("specs", "routes", "report", "dest"):
        parser.add_argument(arg, type=Path)
    args = parser.parse_args()
    assign(args.specs, args.routes, args.report, args.dest)
