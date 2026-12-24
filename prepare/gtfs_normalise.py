"""Reduce a Swiss GTFS feed to the rail trips of one service day, with stop ids the preparation can read.

    python3 prepare/gtfs_normalise.py <gtfs.zip> <yyyymmdd> <out.zip> <side-table-dir>

Recent Swiss feeds name stops by SLOID (``ch:1:sloid:3000:10:18``) and give the station number
(``didok``) and platform (``platform_code``) in separate columns. Older ones used ``8503000:0:18``.
The preparation reads the station and the platform from the id, so the ids are rewritten here:

* ``<didok>:0:<platform>`` for a platform, ``<didok>`` without a platform, ``Parent<didok>`` for
  a station.
* A platform section published as its own stop (``13D-F``, ``3AB``) keeps its coordinate and becomes
  ``<didok>:<section>:<track>``, for example ``8507000:D-F:13``. The preparation reads the track
  ``13``, as it reads ``7AB`` as track 7.
* A clash of two ids for one station and platform gets a numbered middle part (``:0b:``).

``--corrections`` applies a reviewed table (``scenarios/2027/timetable.csv``):
``route_type`` gives a category or a route another GTFS route type, ``unnumbered`` lets one
route (``*``: every route) call at a stop without its platform number, ``coordinate`` gives a stop
another point (``lat lon``) and ``platform`` moves the intermediate calls of one route from one
stop to another (``from>to``). Times never change.

``--cut-border`` keeps each trip only from its first to its last call in Switzerland. A call is
foreign when its station number has a foreign UIC country code (80-84, 86-88; Liechtenstein's
stations are numbered by the ÖBB, 81). Foreign calls between two Swiss calls stay (Basel -
Waldshut - Schaffhausen). The new first call gets its published departure as arrival, the new last
call its published arrival as departure. Trips with fewer than two Swiss calls are dropped.

Only trips that run on the given day are kept, with their times, stop sequence, pickup and drop-off
unchanged. The other columns go to side tables:
``stops.csv`` (SLOID, new id, didok, platform, section) and ``trips.csv`` (train number,
journey id, notes, category). Times are written as published. The script fails on a time with
seconds other than :00 only if ``--minutes`` is given; it always reports the count.
"""
import argparse
import csv
import datetime as dt
import hashlib
import io
import json
import re
import sys
import zipfile
from collections import Counter, defaultdict

WEEKDAYS = ["monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday"]
# The columns the preparation reads.
COLUMNS = {
    "agency.txt": ["agency_id", "agency_name", "agency_url", "agency_timezone", "agency_lang", "agency_phone"],
    "routes.txt": ["route_id", "agency_id", "route_short_name", "route_long_name", "route_desc", "route_type"],
    "trips.txt": ["route_id", "service_id", "trip_id", "trip_headsign", "trip_short_name", "direction_id", "block_id"],
    "stop_times.txt": ["trip_id", "arrival_time", "departure_time", "stop_id", "stop_sequence", "pickup_type",
                       "drop_off_type"],
    "stops.txt": ["stop_id", "stop_name", "stop_lat", "stop_lon", "location_type", "parent_station"],
    "calendar.txt": ["service_id"] + WEEKDAYS + ["start_date", "end_date"],
    "calendar_dates.txt": ["service_id", "date", "exception_type"],
    "transfers.txt": ["from_stop_id", "to_stop_id", "transfer_type", "min_transfer_time"],
    "feed_info.txt": ["feed_publisher_name", "feed_publisher_url", "feed_lang", "feed_start_date", "feed_end_date",
                      "feed_version"],
}
FOREIGN = {"80", "81", "82", "83", "84", "86", "87", "88"}
SECTION = re.compile(r"^(\d+)([A-Z](?:-[A-Z]|[A-Z]*)?)$")


def rows(feed, name):
    with feed.open(name) as raw:
        yield from csv.DictReader(io.TextIOWrapper(raw, encoding="utf-8-sig", newline=""))


def active_services(feed, day):
    date = dt.date(int(day[:4]), int(day[4:6]), int(day[6:]))
    services = set()
    for r in rows(feed, "calendar.txt"):
        if r["start_date"] <= day <= r["end_date"] and r[WEEKDAYS[date.weekday()]] == "1":
            services.add(r["service_id"])
    for r in rows(feed, "calendar_dates.txt"):
        if r["date"] == day:
            (services.add if r["exception_type"] == "1" else services.discard)(r["service_id"])
    return services


def stop_ids(feed):
    """SLOID -> station and platform id, plus the side table."""
    table, wanted = [], {}
    for r in rows(feed, "stops.txt"):
        didok, code = r["didok"].strip(), r["platform_code"].strip()
        if not didok:
            raise ValueError(f"Stop {r['stop_id']} has no station number")
        section, track = "0", code
        match = SECTION.match(code)
        if match:
            track, section = match.group(1), match.group(2)
        if r["location_type"] == "1":
            wanted[r["stop_id"]] = "Parent" + didok
        else:
            wanted[r["stop_id"]] = f"{didok}:{section}:{track}" if code else didok
        table.append({"sloid": r["stop_id"], "didok": didok, "platform_code": code, "section": section if match else "",
                      "track": track})
    # Two stops with the same station and platform keep separate ids.
    taken, result, clashes = defaultdict(list), {}, 0
    for sloid in sorted(wanted):
        taken[wanted[sloid]].append(sloid)
    for new, sloids in taken.items():
        for k, sloid in enumerate(sloids):
            if k == 0:
                result[sloid] = new
                continue
            clashes += 1
            parts = new.split(":")
            if len(parts) == 3:
                result[sloid] = f"{parts[0]}:{parts[1]}{chr(ord('a') + k)}:{parts[2]}"
            else:
                result[sloid] = f"{new}:{k}:"
    for row in table:
        row["stop_id"] = result[row["sloid"]]
    return result, table, clashes


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("gtfs")
    parser.add_argument("day", help="service day, yyyymmdd")
    parser.add_argument("out")
    parser.add_argument("side")
    parser.add_argument("--minutes", action="store_true", help="fail on a time with seconds")
    parser.add_argument("--corrections", help="reviewed corrections, see scenarios/2027/timetable.csv")
    parser.add_argument("--cut-border", action="store_true", help="keep each trip only inside Switzerland")
    args = parser.parse_args()
    feed = zipfile.ZipFile(args.gtfs)
    services = active_services(feed, args.day)
    ids, stop_table, clashes = stop_ids(feed)

    trips, extra = {}, []
    counts = Counter()
    routes = {r["route_id"]: r for r in rows(feed, "routes.txt")}
    unnumbered, points, moves, applied = {}, {}, {}, Counter()
    if args.corrections:
        with open(args.corrections, encoding="utf-8", newline="") as f:
            for c in csv.DictReader(f):
                if c["kind"] == "route_type":
                    hits = [r for r in routes.values() if c["key"] in (r["route_id"], r["route_desc"])]
                    if not hits:
                        sys.exit(f"Correction matches no route: {c['key']}")
                    for r in hits:
                        r["route_type"] = c["value"]
                    applied[f"route_type {c['key']}={c['value']}"] = len(hits)
                elif c["kind"] == "unnumbered":
                    if (c["key"] != "*" and c["key"] not in routes) or c["value"] not in ids.values():
                        sys.exit(f"Correction matches nothing: {c['key']} {c['value']}")
                    unnumbered[(c["key"], c["value"])] = c["value"].split(":")[0]
                elif c["kind"] == "coordinate":
                    if c["key"] not in ids.values():
                        sys.exit(f"Correction matches no stop: {c['key']}")
                    lat, lon = c["value"].split()
                    points[c["key"]] = (lat, lon)
                elif c["kind"] == "platform":
                    old, new = c["value"].split(">")
                    if c["key"] not in routes or old not in ids.values() or new not in ids.values():
                        sys.exit(f"Correction matches nothing: {c['key']} {c['value']}")
                    moves[(c["key"], old)] = new
                else:
                    sys.exit(f"Unknown correction {c['kind']}")
    for r in rows(feed, "trips.txt"):
        if r["service_id"] in services:
            trips[r["trip_id"]] = r
            extra.append({"trip_id": r["trip_id"], "route_id": r["route_id"], "train_number": r["trip_short_name"],
                          "journey": r.get("original_trip_id", ""), "hints": r.get("hints", ""),
                          "category": routes[r["route_id"]]["route_desc"],
                          "route_type": routes[r["route_id"]]["route_type"]})
    ends = {}  # trip -> (first, last) stop_sequence, only for routes with a platform move
    if moves:
        moved_routes = {route for route, _ in moves}
        for r in rows(feed, "stop_times.txt"):
            if r["trip_id"] in trips and trips[r["trip_id"]]["route_id"] in moved_routes:
                k = int(r["stop_sequence"])
                first, last = ends.get(r["trip_id"], (k, k))
                ends[r["trip_id"]] = (min(first, k), max(last, k))
    swiss = {}  # trip -> (first, last) stop_sequence of its calls in Switzerland
    if args.cut_border:
        didok = {r["sloid"]: r["didok"] for r in stop_table}
        calls, trip_first, trip_last = Counter(), {}, {}
        for r in rows(feed, "stop_times.txt"):
            if r["trip_id"] not in trips:
                continue
            k = int(r["stop_sequence"])
            trip_first[r["trip_id"]] = min(trip_first.get(r["trip_id"], k), k)
            trip_last[r["trip_id"]] = max(trip_last.get(r["trip_id"], k), k)
            if didok[r["stop_id"]][:2] in FOREIGN:
                continue
            first, last = swiss.get(r["trip_id"], (k, k))
            swiss[r["trip_id"]] = (min(first, k), max(last, k))
            calls[r["trip_id"]] += 1
        for trip in list(trips):
            if calls[trip] < 2:
                del trips[trip]
                swiss.pop(trip, None)
                counts["border_trips_dropped"] += 1
        extra = [e for e in extra if e["trip_id"] in trips]
    used_routes = {t["route_id"] for t in trips.values()}
    used_agencies = {routes[r]["agency_id"] for r in used_routes}

    used_stops = set()
    moved = {}  # unnumbered copy -> stop it copies
    with zipfile.ZipFile(args.out, "w", zipfile.ZIP_DEFLATED) as out:
        def write(name, records):
            buffer = io.StringIO()
            writer = csv.DictWriter(buffer, COLUMNS[name], extrasaction="ignore", quoting=csv.QUOTE_ALL,
                                    lineterminator="\n")
            writer.writeheader()
            for record in records:
                writer.writerow(record)
                counts[name] += 1
            out.writestr(name, buffer.getvalue())

        def stop_times():
            for r in rows(feed, "stop_times.txt"):
                if r["trip_id"] not in trips:
                    continue
                if args.cut_border:
                    k, (first, last) = int(r["stop_sequence"]), swiss[r["trip_id"]]
                    if k < first or k > last:
                        counts["border_calls_cut"] += 1
                        continue
                    if k == first and k != trip_first[r["trip_id"]]:
                        r["arrival_time"] = r["departure_time"]
                        counts["border_trips_cut_start"] += 1
                    if k == last and k != trip_last[r["trip_id"]]:
                        r["departure_time"] = r["arrival_time"]
                        counts["border_trips_cut_end"] += 1
                for column in ("arrival_time", "departure_time"):
                    if r[column] and not r[column].endswith(":00"):
                        counts["times_with_seconds"] += 1
                    counts["times"] += bool(r[column])
                r["stop_id"] = ids[r["stop_id"]]
                target = moves.get((trips[r["trip_id"]]["route_id"], r["stop_id"]))
                if target and int(r["stop_sequence"]) not in ends[r["trip_id"]]:
                    applied[f"platform {r['stop_id']} -> {target}"] += 1
                    r["stop_id"] = target
                bare = (unnumbered.get((trips[r["trip_id"]]["route_id"], r["stop_id"]))
                        or unnumbered.get(("*", r["stop_id"])))
                if bare:
                    moved[bare] = r["stop_id"]
                    applied[f"unnumbered {r['stop_id']} -> {bare}"] += 1
                    r["stop_id"] = bare
                used_stops.add(r["stop_id"])
                yield r

        write("stop_times.txt", stop_times())
        if args.minutes and counts["times_with_seconds"]:
            sys.exit(f"{counts['times_with_seconds']} times carry seconds")
        write("trips.txt", trips.values())
        write("routes.txt", (routes[r] for r in sorted(used_routes)))
        write("agency.txt", (r for r in rows(feed, "agency.txt") if r["agency_id"] in used_agencies))

        def stops():
            parents = {ids[r["parent_station"]] for r in rows(feed, "stops.txt")
                       if r["parent_station"] and ids[r["stop_id"]] in used_stops}
            for r in rows(feed, "stops.txt"):
                new = ids[r["stop_id"]]
                if new in moved:
                    sys.exit(f"Unnumbered stop {new} already exists")
                if new in used_stops or new in parents:
                    if new in points:
                        applied[f"coordinate {new}"] += 1
                        r = dict(r, stop_lat=points[new][0], stop_lon=points[new][1])
                    yield dict(r, stop_id=new, parent_station=ids[r["parent_station"]] if r["parent_station"] else "")
                for bare, source in moved.items():
                    if new == source:
                        yield dict(r, stop_id=bare, parent_station=ids[r["parent_station"]] if r["parent_station"] else "")

        write("stops.txt", stops())
        write("calendar.txt", (r for r in rows(feed, "calendar.txt") if r["service_id"] in services))
        write("calendar_dates.txt", (r for r in rows(feed, "calendar_dates.txt")
                                     if r["service_id"] in services and r["date"] == args.day))
        write("transfers.txt", [])
        write("feed_info.txt", rows(feed, "feed_info.txt"))
        if "frequencies.txt" in feed.namelist():
            frequent = [r for r in rows(feed, "frequencies.txt") if r["trip_id"] in trips]
            if frequent:
                rail = [r["trip_id"] for r in frequent
                        if trips[r["trip_id"]]["route_id"] in routes
                        and routes[trips[r["trip_id"]]["route_id"]]["route_type"] in ("2",) + tuple(map(str, range(100, 118)))]
                if rail:
                    sys.exit(f"Frequency-based rail trips are not supported: {rail[:5]}")
                counts["frequency_trips_dropped_not_rail"] = len(frequent)

    import os
    os.makedirs(args.side, exist_ok=True)
    with open(os.path.join(args.side, "stops.csv"), "w", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, ["sloid", "stop_id", "didok", "platform_code", "section", "track"], lineterminator="\n")
        w.writeheader()
        w.writerows(r for r in stop_table if r["stop_id"] in used_stops)
    with open(os.path.join(args.side, "trips.csv"), "w", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, ["trip_id", "route_id", "train_number", "journey", "hints", "category", "route_type"],
                           lineterminator="\n")
        w.writeheader()
        w.writerows(extra)
    digest = hashlib.sha256()
    with open(args.gtfs, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            digest.update(block)
    summary = {"source": os.path.basename(args.gtfs), "source_sha256": digest.hexdigest(), "day": args.day,
               "services": len(services), "trips": len(trips), "stop_id_clashes": clashes,
               "sections_used": sum(1 for r in stop_table if r["section"] and r["stop_id"] in used_stops),
               "corrections": dict(applied),
               **counts}
    with open(os.path.join(args.side, "summary.json"), "w", encoding="utf-8") as f:
        json.dump(summary, f, indent=1)
    print(json.dumps(summary))


if __name__ == "__main__":
    main()
