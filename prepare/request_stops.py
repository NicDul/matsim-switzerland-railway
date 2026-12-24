#!/usr/bin/env python3
"""Make a sibling case in which trains pass request stops ("Halt auf Verlangen") without stopping.

The published times at request stops assume that the train usually does not stop. The model stops at every call, so
these legs are often booked shorter than it can run them. Only the NeTEx timetable marks request stops. This removes
those calls from the simulated routes and from the reference that a run is scored against. They are then not scored.

    python3 prepare/request_stops.py matsim_input/olten_2027 <netex.zip> matsim_input/olten_2027_pass \\
        --late matsim_input/olten_2027/seconds/calls.csv

With --late, trains keep their request stops except where they would miss a published minute even when they run alone.
The file comes from scripts/working_times.sh. For each such minute the nearest request stop at or before it goes.
Without --late every request stop goes.

A route call counts as a request stop when most of its departures have the flag. First and last calls stay.
request_stops.csv in the new case lists every removed call. Reading the 2027 timetable (17 GB unpacked) takes a few minutes.
"""

import argparse
import collections
import csv
import gzip
import json
import re
import shutil
import sys
import xml.etree.ElementTree as ET
import zipfile
from multiprocessing import Pool
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from scripts.timetable import read_schedule  # noqa: E402

NS = "{http://www.netex.org.uk/netex}"
ROUTE = re.compile(r'<transitRoute id="([^"]+)"')
STOP = re.compile(r"<stop refId=")


def requested(job):
    """(train number, station number, hh:mm) of every rail call with RequestStop=true in one NeTEx file."""
    archive, name = job
    found = set()
    with zipfile.ZipFile(archive) as z, z.open(name) as stream:
        for _, journey in ET.iterparse(stream):
            if journey.tag != NS + "ServiceJourney":
                continue
            if journey.findtext(NS + "TransportMode") == "rail":
                ref = journey.find(f"{NS}trainNumbers/{NS}TrainNumberRef")
                number = ref.get("ref").rsplit(":", 1)[-1] if ref is not None else ""  # trip_short_name in GTFS
                for call in journey.iter(NS + "Call"):
                    if (call.findtext(NS + "RequestStop") or "").strip() != "true":
                        continue
                    station = re.search(r"\d{7}", call.find(NS + "ScheduledStopPointRef").get("ref"))
                    time = call.findtext(f"{NS}Arrival/{NS}Time") or call.findtext(f"{NS}Departure/{NS}Time") or ""
                    if station:
                        found.add((number, station[0], time[:5]))
            journey.clear()
    return found


def calls_to_drop(trips, numbers, flags, late=None):
    """Stop indices to remove by route, and one row per departure and removed call."""
    votes, rows = collections.defaultdict(collections.Counter), collections.defaultdict(list)
    for (_, route, departure), trip in trips.items():
        number = numbers.get(departure.rsplit("_", 1)[0], "")
        for i, stop in enumerate(trip.stops[1:-1], 1):
            minute = int(trip.start + stop.arrival) // 60
            flag = (number, stop.facility.split(":")[0], f"{minute // 60 % 24:02d}:{minute % 60:02d}") in flags
            votes[route, i][flag] += 1
            rows[route, i].append((departure, i, stop.station))
    drop = collections.defaultdict(set)
    for (route, i), count in votes.items():
        if count[True] > count[False]:
            drop[route].add(i)
    if late is not None:
        drop = needed(drop, late)
    return drop, [row for route, stops in drop.items() for i in stops for row in rows[route, i]]


def needed(drop, late):
    """One request stop for every call that gets later beyond its minute, at most three calls before it."""
    chosen = collections.defaultdict(set)
    for route, calls in late.items():
        before = 0
        for i, seconds in sorted(calls.items()):
            if seconds > before:
                near = [j for j in range(i, max(0, i - 4), -1) if j in drop.get(route, ()) and j not in chosen[route]]
                chosen[route].update(near[:1])
            before = seconds
    return collections.defaultdict(set, {route: stops for route, stops in chosen.items() if stops})


def read_late(path):
    """Seconds beyond the published minute by route and stop index."""
    late = collections.defaultdict(dict)
    with open(path, encoding="utf-8", newline="") as stream:
        for row in csv.DictReader(stream):
            late[row["route"]][int(row["stop_index"])] = max(0, int(row["arr"]) - int(row["pub_arr"]) - 59)
    return late


def strip(source: Path, target: Path, drop) -> int:
    removed, current, index = 0, None, 0
    with gzip.open(source, "rt", encoding="utf-8") as src, gzip.open(target, "wt", encoding="utf-8") as dst:
        for line in src:
            if m := ROUTE.search(line):
                current, index = m.group(1), 0
            elif current is not None and STOP.search(line):
                index += 1
                if index - 1 in drop.get(current, ()):
                    removed += 1
                    continue
            dst.write(line)
    return removed


def main(case: Path, netex: Path, out: Path, late, workers: int) -> None:
    if out.exists():
        sys.exit(f"{out} exists")
    names = [n for n in zipfile.ZipFile(netex).namelist() if "_TIMETABLE_" in n]
    with Pool(workers) as pool:
        flags = set().union(*pool.imap_unordered(requested, [(netex, n) for n in names]))
    with open(case / "timetable/trips.csv", encoding="utf-8", newline="") as stream:
        numbers = {r["trip_id"]: r["train_number"] for r in csv.DictReader(stream)}
    drop, removed = calls_to_drop(read_schedule(case / "unmapped_schedule.xml.gz"), numbers, flags,
                                  read_late(late) if late else None)
    (out / "routed").mkdir(parents=True)
    (out / "config.xml").write_text((case / "config.xml").read_text().replace(f'value="{case.name}"', f'value="{out.name}"'))
    for name in ("run.properties", "vehicles_fs1.csv", "routed/transitNetwork.xml.gz", "routed/transitVehicles.xml.gz",
                 "routed/routing_report.csv"):
        shutil.copy2(case / name, out / name)
    shutil.copytree(case / "timetable", out / "timetable")
    routed = strip(case / "routed/transitSchedule.xml.gz", out / "routed/transitSchedule.xml.gz", drop)
    reference = strip(case / "unmapped_schedule.xml.gz", out / "unmapped_schedule.xml.gz", drop)
    if routed != reference:
        sys.exit(f"The routed schedule lost {routed} calls and the reference {reference}")
    with open(out / "request_stops.csv", "w", encoding="utf-8", newline="") as stream:
        writer = csv.writer(stream)
        writer.writerow(["departure", "stop_index", "station"])
        writer.writerows(sorted(removed))
    print(json.dumps(dict(request_calls_in_netex=len(flags), routes_changed=len(drop), route_calls_removed=routed,
                          train_calls_removed=len(removed))))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("case", type=Path)
    parser.add_argument("netex", type=Path)
    parser.add_argument("out", type=Path)
    parser.add_argument("--late", type=Path, help="calls.csv of scripts/working_times.sh")
    parser.add_argument("--workers", type=int, default=4)
    args = parser.parse_args()
    main(args.case, args.netex, args.out, args.late, args.workers)
