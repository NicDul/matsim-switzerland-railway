#!/usr/bin/env python3
"""Select local track diversions using section-lock denials from a baseline simulation."""

import argparse
import csv
import gzip
import itertools
import xml.etree.ElementTree as ET
from collections import Counter, defaultdict
from pathlib import Path
from tempfile import NamedTemporaryFile

from bern_platform import DOCTYPE
from ortools.sat.python import cp_model


def read(path):
    with gzip.open(path, "rb") as stream:
        return ET.parse(stream)


def read_tracks(directory, turns_file):
    network = read(directory / "transitNetwork.xml.gz")
    resource, length, nodes = {}, {}, {}
    osm = set()
    for link in network.iter("link"):
        key = link.attrib["id"]
        resource[key] = tuple(sorted((link.attrib["from"], link.attrib["to"])))
        length[key] = float(link.attrib["length"])
        nodes[key] = (link.attrib["from"], link.attrib["to"])
        if link.find(".//attribute[@name='osm:way:id']") is not None:
            osm.add(key)
    del network
    junctions, legal = set(), set()
    with turns_file.open() as stream:
        for row in csv.DictReader(stream):
            node = row["node_id"]
            junctions.add(node)
            if row["legal"] == "1":
                legal.add((node, row["from_node"], row["to_node"]))
                legal.add((node, row["to_node"], row["from_node"]))

    def admissible(chain):
        for left, right in itertools.pairwise(chain):
            fr, via = nodes[left]
            start, to = nodes[right]
            if via != start or fr == to:
                return False
            if (
                via in junctions
                and left in osm
                and right in osm
                and (via, fr, to) not in legal
            ):
                return False
        return True

    return resource, length, admissible


def index_schedule(schedule):
    facilities = {
        f.get("id"): f.get("linkRefId") for f in schedule.iter("stopFacility")
    }
    drivers, paths, protected, elements = {}, [], [], []
    for line in schedule.iter("transitLine"):
        for route in line.findall("transitRoute"):
            idx = len(paths)
            for dep in route.iter("departure"):
                drivers[f"pt_line_{line.get('name')}_{dep.get('id')}"] = idx
            elements.append(route.find("route"))
            paths.append(tuple(link.get("refId") for link in elements[-1]))
            protected.append({facilities[s.get("refId")] for s in route.iter("stop")})
    return drivers, paths, protected, elements


def read_conflicts(filename, drivers, resource):
    conflicts = Counter()
    with open(filename) as stream:
        for row in csv.DictReader(stream):
            holder = drivers.get(row["conflict_driver"].rsplit("_", 1)[0])
            requester = drivers.get(row["driver"].rsplit("_", 1)[0])
            if holder is None or requester is None:
                raise ValueError(f"denial driver absent from schedule: {row}")
            track = resource[row["conflict_link"]]
            conflicts[requester, holder, track] += 1
    return conflicts


def index_donors(paths, targets, resource, radius):
    anchors = set()
    for r, tracks in targets.items():
        path = paths[r]
        for i, link in enumerate(path):
            if resource[link] in tracks:
                anchors.update(path[max(0, i - radius) : i])
    donors = defaultdict(dict)
    for path in paths:
        for i, link in enumerate(path):
            if link in anchors:
                tail = path[i + 1 : i + 1 + 2 * radius]
                donors[link][tail] = None
    return donors


def station_gains(baseline, replay):
    def deviations(filename):
        result = {}
        with open(filename) as stream:
            for row in csv.DictReader(stream):
                if row["arr_judged"] == "1":
                    key = (
                        row["line"],
                        row["departure"],
                        row["stop_index"],
                        row["facility"],
                        row["sched_arr"],
                    )
                    result[key] = abs(float(row["dev_arr"]))
        return result

    previous, current = deviations(baseline), deviations(replay)
    if not previous or previous.keys() != current.keys():
        raise ValueError("baseline and replay must cover the same judged arrivals")
    gains = Counter()
    for key, before in previous.items():
        station = key[3].split(":")[0]
        gains[station] += before - current[key]
    return {station for station, gain in gains.items() if gain > 0}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("case", type=Path, help="prepared case with routed/ inputs")
    parser.add_argument("denials", help="matching output/sectionlock_denials.csv")
    parser.add_argument("output", help="candidate transitSchedule.xml.gz")
    parser.add_argument(
        "--feedback", help="lock denials from a replay of a candidate on this network"
    )
    parser.add_argument(
        "--retain-station-gains",
        nargs=2,
        metavar=("BASELINE_PUNCT", "REPLAY_PUNCT"),
        help="keep first-pass edits whose next station improved in the replay",
    )
    args = parser.parse_args()
    directory = args.case / "routed"
    if Path(args.output).resolve() == (directory / "transitSchedule.xml.gz").resolve():
        parser.error("use a separate output schedule for validation")
    schedule = read(directory / "transitSchedule.xml.gz")
    resource, length, admissible = read_tracks(
        directory, args.case.parent / "tables/A04/turns.csv"
    )

    drivers, paths, protected, elements = index_schedule(schedule)

    conflicts = read_conflicts(args.denials, drivers, resource)

    targets = defaultdict(set)
    for a, b, track in conflicts:
        targets[a].add(track)
        targets[b].add(track)

    # Index only links near an observed contention point. Both anchor links
    # must occur on the donor in the same direction, preserving the splice turns.
    radius = 100
    donors = index_donors(paths, targets, resource, radius)

    model = cp_model.CpModel()
    removes = defaultdict(list)
    edits = []
    for r, tracks in targets.items():
        path = paths[r]
        uses = Counter(resource[x] for x in path)
        choices = {}
        for i, link in enumerate(path):
            track = resource[link]
            if track not in tracks or uses[track] != 1:
                continue
            for start in range(max(0, i - radius), i):
                for tail in donors[path[start]]:
                    if not tail or tail[0] == path[start + 1]:
                        continue
                    # First rejoin after divergence. Avoid loops and keep distance comparable.
                    after = set(path[start + 1 : i + radius + 1])
                    j = next((k for k, x in enumerate(tail) if x in after), None)
                    if j is None:
                        continue
                    end = path.index(tail[j], start + 1)
                    old = path[start + 1 : end]
                    new = tail[:j]
                    if end <= i or protected[r].intersection(old + new):
                        continue
                    dist = sum(length[x] for x in old)
                    if not 0.85 * dist <= sum(length[x] for x in new) <= 1.15 * dist:
                        continue
                    if len({resource[x] for x in new}) != len(new):
                        continue
                    if any(resource[x] == track for x in new):
                        continue
                    if admissible((path[start], *new, path[end])):
                        choices[start, end, new] = True
        variables = []
        for start, end, new in choices:
            v = model.new_bool_var(f"diversion_{len(edits)}")
            variables.append(v)
            edits.append((v, r, start, end, new))
            lost = {resource[x] for x in path[start + 1 : end]} - {
                resource[x] for x in new
            }
            for track in lost & tracks:
                if uses[track] == 1:
                    removes[r, track].append(v)
        model.add_at_most_one(variables)

    benefits = []
    for (a, b, track), count in conflicts.items():
        choices = removes[a, track] + removes[b, track]
        if choices:
            covered = model.new_bool_var("covered")
            model.add(covered <= sum(choices))
            benefits.append(count * covered)
    # A candidate can send two trains to another shared track. Count observed
    # replay denials there when both choices still use the resource.
    penalties = []
    if args.feedback:
        feedback = read_conflicts(args.feedback, drivers, resource)
        relevant = defaultdict(set)
        for requester, holder, track in feedback:
            relevant[requester].add(track)
            relevant[holder].add(track)
        present = {r: {resource[link] for link in paths[r]} for r in relevant}
        changes = defaultdict(list)
        for variable, r, start, end, new in edits:
            if r not in relevant:
                continue
            candidate_tracks = {
                resource[x] for x in (*paths[r][: start + 1], *new, *paths[r][end:])
            }
            for track in relevant[r] & (candidate_tracks ^ present[r]):
                changes[r, track].append(
                    variable if track in candidate_tracks else -variable
                )

        for (a, b, track), count in feedback.items():
            if track in present[a] and track in present[b]:
                continue
            use_a = int(track in present[a]) + sum(changes[a, track])
            use_b = int(track in present[b]) + sum(changes[b, track])
            clash = model.new_bool_var("replay_conflict")
            model.add(clash >= use_a + use_b - 1)
            penalties.append(count * clash)
    model.maximize(
        (sum(benefits) - sum(penalties)) * (len(edits) + 1) - sum(v for v, *_ in edits)
    )
    solver = cp_model.CpSolver()
    solver.parameters.num_search_workers = 1
    status = solver.solve(model)
    if status not in (cp_model.FEASIBLE, cp_model.OPTIMAL):
        raise RuntimeError(solver.status_name(status))
    gains = (
        station_gains(*args.retain_station_gains) if args.retain_station_gains else None
    )
    routes = list(schedule.iter("transitRoute"))
    facility_links = {
        f.get("id"): f.get("linkRefId") for f in schedule.iter("stopFacility")
    }
    retained = set()
    for v, r, start, end, new in edits:
        if solver.value(v):
            if gains is not None:
                position = 0
                downstream = None
                for stop in routes[r].iter("stop"):
                    facility = stop.get("refId")
                    position = paths[r].index(facility_links[facility], position)
                    if position > start:
                        downstream = facility.split(":")[0]
                        break
                if downstream not in gains:
                    continue
            replacement = []
            for link in new:
                entry = ET.Element("link", refId=link)
                entry.tail = elements[r][start].tail
                replacement.append(entry)
            elements[r][start + 1 : end] = replacement
            retained.add(v.index)
    covered_polls = sum(
        n
        for (a, b, track), n in conflicts.items()
        if any(v.index in retained for v in removes[a, track] + removes[b, track])
    )
    print(
        f"{len(edits)} candidates, {len(retained)} route diversions, "
        f"{covered_polls}/{sum(conflicts.values())} baseline denied polls covered"
    )
    output = Path(args.output)
    with NamedTemporaryFile(dir=output.parent, delete=False) as temporary:
        temp_path = Path(temporary.name)
    try:
        opener = gzip.open if output.suffix == ".gz" else open
        with opener(temp_path, "wb") as stream:
            header = (
                '<?xml version="1.0" encoding="UTF-8"?>\n'
                + DOCTYPE["transitSchedule"]
                + "\n"
            )
            stream.write(header.encode("utf-8"))
            schedule.write(stream, encoding="utf-8", xml_declaration=False)
        temp_path.replace(output)
    finally:
        temp_path.unlink(missing_ok=True)


if __name__ == "__main__":
    main()
