#!/usr/bin/env python3
"""Rebuild second-precise station times inside the published minutes.

The published timetable gives whole minutes. The planned times are seconds, and each published minute
covers a window of 60 possible seconds. For every route this script chooses one second per call so that:

  * every leg takes at least the engine's fastest running time (logged by a solo run in legs.csv),
  * every intermediate call stands at least --dwell seconds,
  * the first departure keeps its published time,
  * no call is earlier than the window of its published minute,
  * every call stays inside that window where that is possible (otherwise it is later),
  * and, among those, the times stay as close to the published minutes as possible.

A call that cannot be kept inside its window is moved as little as possible and listed. These calls are
infeasible in the model even if the times are real seconds.

Rounding conventions (the published minute T covers the planned seconds):
  floor    T .. T+59   (published = planned time truncated to the minute)
  nearest  T-30 .. T+29 (published = planned time rounded to the nearest minute)

scripts/working_times.sh does all steps. This one alone:

    uv run --with scipy python prepare/reconstruct_seconds.py matsim_input/olten_2027 \
        matsim_input/olten_2027/solo/legs.csv out_dir --convention floor

Writes out_dir/transitSchedule.xml.gz (the routed schedule with new offsets, otherwise byte-identical),
out_dir/calls.csv (every call, published and rebuilt) and out_dir/summary.json.
"""

from __future__ import annotations

import argparse
import csv
import gzip
import json
import math
import re
from collections import Counter, defaultdict
from pathlib import Path

import numpy as np
from scipy.optimize import linprog
from scipy.sparse import coo_matrix

WINDOWS = {"floor": (0, 59), "nearest": (-30, 29)}
PENALTY = 1000.0  # per second outside the window, against 1 per second away from the published minute

ROUTE = re.compile(r'<transitRoute id="([^"]+)"')
STOP = re.compile(r'(<stop refId="[^"]+" arrivalOffset=")([^"]+)(" departureOffset=")([^"]+)(")')


def seconds(clock: str) -> int:
    h, m, s = clock.split(":")
    return int(h) * 3600 + int(m) * 60 + int(s)


def clock(value: int) -> str:
    return f"{value // 3600:02d}:{value % 3600 // 60:02d}:{value % 60:02d}"


def read_routes(schedule: Path) -> tuple[dict[str, list[tuple[int, int]]], Counter]:
    routes: dict[str, list[tuple[int, int]]] = {}
    departures: Counter = Counter()
    current = name = None
    with gzip.open(schedule, "rt", encoding="utf-8") as stream:
        for line in stream:
            if m := ROUTE.search(line):
                name = m.group(1)
                current = routes.setdefault(name, [])
            elif (m := STOP.search(line)) and current is not None:
                current.append((seconds(m.group(2)), seconds(m.group(4))))
            elif "<departure " in line and name is not None:
                departures[name] += 1
    return routes, departures


def read_fastest(legs: Path, extra: dict[tuple[str, int], float]) -> tuple[dict[tuple[str, int], int], Counter]:
    """Fastest leg time per (route, arrival stop index): the slowest departure of the route decides."""
    raw: dict[tuple[str, int], float] = {}
    count = Counter()
    with legs.open(encoding="utf-8") as stream:
        for row in csv.DictReader(stream):
            key = (row["route"], int(row["stop_index"]))
            raw[key] = max(raw.get(key, 0.0), float(row["fastest_s"]))
            count["legs_logged"] += 1
    fastest = {key: math.ceil(value) for key, value in raw.items()}
    for key, add in extra.items():
        fastest[key] = fastest.get(key, 0) + math.ceil(add)
    return fastest, count


def solve(published: list[tuple[int, int]], fastest: list[int | None], low: int, high: int, dwell: int):
    """Variables: arrival and departure of every call, then one slack per side of every window,
    then the distance to the published second split into a positive and a negative part."""
    n = len(published)
    nt = 2 * n
    target = [t for call in published for t in call]
    rows, cols, vals, rhs = [], [], [], []

    def le(terms, bound):  # sum(c * x) <= bound
        r = len(rhs)
        for c, v in terms:
            rows.append(r), cols.append(c), vals.append(v)
        rhs.append(bound)

    slack = nt          # 2 slacks per time: below window, above window
    dist = nt + 2 * nt  # 2 distance parts per time
    nv = nt + 4 * nt
    for k in range(nt):
        le([(k, -1)], -(target[k] + low))                        # t >= T + low, hard: never earlier than the window
        le([(k, 1), (slack + 2 * k + 1, -1)], target[k] + high)  # t <= T + high + above
    for i in range(n):
        a, d = 2 * i, 2 * i + 1
        if 0 < i < n - 1:
            le([(a, 1), (d, -1)], -dwell)  # d - a >= dwell
        if i > 0 and fastest[i] is not None:
            le([(2 * (i - 1) + 1, 1), (a, -1)], -fastest[i])  # a_i - d_{i-1} >= fastest
    a_ub = coo_matrix((vals, (rows, cols)), shape=(len(rhs), nv)).tocsr()
    # Equalities: t - T = plus - minus, the first call stays at its published time, the last call's departure is its arrival.
    erows, ecols, evals, erhs = [], [], [], []
    for k in range(nt):
        r = len(erhs)
        erows += [r, r, r]; ecols += [k, dist + 2 * k, dist + 2 * k + 1]; evals += [1, -1, 1]
        erhs.append(target[k])
    for k in (0, 1):
        r = len(erhs); erows.append(r); ecols.append(k); evals.append(1); erhs.append(target[k])
    r = len(erhs); erows += [r, r]; ecols += [nt - 1, nt - 2]; evals += [1, -1]; erhs.append(0)
    a_eq = coo_matrix((evals, (erows, ecols)), shape=(len(erhs), nv)).tocsr()
    cost = np.zeros(nv)
    cost[slack:dist] = PENALTY
    cost[dist:] = 1.0
    bounds = [(None, None)] * nt + [(0, None)] * (4 * nt)
    result = linprog(cost, A_ub=a_ub, b_ub=rhs, A_eq=a_eq, b_eq=erhs, bounds=bounds, method="highs")
    if result.status != 0:
        raise RuntimeError(result.message)
    times = [int(round(x)) for x in result.x[:nt]]
    return [(times[2 * i], times[2 * i + 1]) for i in range(n)]


def rewrite(schedule: Path, rebuilt: dict[str, list[tuple[int, int]]], out: Path) -> None:
    current, index = None, 0
    with gzip.open(schedule, "rt", encoding="utf-8") as src, gzip.open(out, "wt", encoding="utf-8") as dst:
        for line in src:
            if m := ROUTE.search(line):
                current, index = m.group(1), 0
            elif current is not None and (m := STOP.search(line)):
                a, d = rebuilt[current][index]
                line = line[:m.start()] + m.group(1) + clock(a) + m.group(3) + clock(d) + m.group(5) + line[m.end():]
                index += 1
            dst.write(line)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("case", type=Path)
    parser.add_argument("legs", type=Path, help="legs.csv of a solo run of this case")
    parser.add_argument("out", type=Path)
    parser.add_argument("--convention", choices=WINDOWS, default="floor")
    parser.add_argument("--dwell", type=int, default=0, help="minimum standing time at intermediate calls (s)")
    parser.add_argument("--margin", type=int, default=0, help="seconds added to every fastest leg time")
    parser.add_argument("--extra", type=Path, help="CSV route,stop_index,add_s from a validation round")
    args = parser.parse_args()

    extra = {}
    if args.extra:
        with args.extra.open(encoding="utf-8") as stream:
            for row in csv.DictReader(stream):
                extra[(row["route"], int(row["stop_index"]))] = float(row["add_s"])
    schedule = args.case / "routed/transitSchedule.xml.gz"
    routes, departures = read_routes(schedule)
    fastest, count = read_fastest(args.legs, extra)
    low, high = WINDOWS[args.convention]

    args.out.mkdir(parents=True, exist_ok=True)
    rebuilt = {}
    stats = Counter(count)
    shifts = []
    with (args.out / "calls.csv").open("w", newline="", encoding="utf-8") as stream:
        writer = csv.writer(stream)
        writer.writerow(["route", "stop_index", "pub_arr", "pub_dep", "arr", "dep", "shift_arr", "shift_dep",
                         "booked_leg_s", "fastest_leg_s", "leg_s", "outside_window_s"])
        for route, calls in routes.items():
            legs = [None] + [fastest.get((route, i)) for i in range(1, len(calls))]
            legs = [None if x is None else x + args.margin for x in legs]
            stats["legs"] += departures[route] * (len(calls) - 1)
            stats["legs_without_minimum"] += departures[route] * sum(x is None for x in legs[1:])
            times = solve(calls, legs, low, high, args.dwell)
            rebuilt[route] = times
            for i, ((pa, pd), (a, d)) in enumerate(zip(calls, times)):
                outside = max(0, (pa + low) - a, a - (pa + high)) + (max(0, (pd + low) - d, d - (pd + high))
                                                                    if 0 < i < len(calls) - 1 else 0)
                booked = pa - calls[i - 1][1] if i else ""
                leg = a - times[i - 1][1] if i else ""
                writer.writerow([route, i, pa, pd, a, d, a - pa, d - pd, booked,
                                 "" if legs[i] is None else legs[i], leg, outside])
                if i:
                    w = departures[route]  # every count below is over train calls, not routes
                    stats["arrivals"] += w
                    stats["arrivals_moved"] += w * (a != pa)
                    stats["arrivals_outside_window"] += w * (outside > 0)
                    stats["outside_window_s"] += w * outside
                    shifts += [a - pa] * w
                    if legs[i] is not None and booked < legs[i]:
                        stats["legs_booked_below_fastest"] += w
            stats["routes"] += 1
            stats["routes_changed"] += times != calls
            stats["trains"] += departures[route]
            stats["trains_changed"] += departures[route] * (times != calls)
    rewrite(schedule, rebuilt, args.out / "transitSchedule.xml.gz")
    shifts.sort()
    summary = dict(case=str(args.case), legs_file=str(args.legs), convention=args.convention, window=[low, high],
                   dwell_s=args.dwell, margin_s=args.margin, extra=str(args.extra) if args.extra else None,
                   **stats, arrival_shift_s=dict(min=shifts[0], median=shifts[len(shifts) // 2],
                                                  p95=shifts[int(.95 * len(shifts))], max=shifts[-1]))
    (args.out / "summary.json").write_text(json.dumps(summary, indent=1) + "\n")
    print(json.dumps(summary, indent=1))


if __name__ == "__main__":
    main()
