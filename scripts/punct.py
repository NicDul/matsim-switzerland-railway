#!/usr/bin/env python3
"""Measure both early and late calls against the entire published timetable."""

from __future__ import annotations

import argparse
import csv
import json
from collections import defaultdict
from pathlib import Path
from statistics import fmean

if __package__:
    from .timetable import Run, against_published, files, replay
else:
    from timetable import Run, against_published, files, replay

PENALTY = 3600
COLUMNS = ("departure", "line", "route", "stop_index", "n_stops", "facility", "station",
           "sched_arr", "act_arr", "dev_arr", "sched_dep", "act_dep", "dev_dep", "arr_judged", "dep_judged")


def pct(count: int, total: int) -> float:
    return round(100 * count / total, 3) if total else 0.0


def block(values: list[float], scheduled: int) -> dict:
    times = sorted(values)
    absolute = [abs(t) for t in times]
    result = dict(n=scheduled, realised=len(values), missing=scheduled-len(times),
                  exact_0s=times.count(0), exact_0s_pct=pct(times.count(0), scheduled),
                  sum_early_s=-sum(t for t in times if t < 0), sum_late_s=sum(t for t in times if t > 0),
                  sum_abs_s=sum(absolute), min_s=min(times, default=None), max_s=max(times, default=None),
                  mean_abs_s=round(fmean(absolute), 3) if times else None,
                  mean_signed_s=round(fmean(times), 3) if times else None)
    for key, fraction in (("p05_s", .05), ("median_signed_s", .5), ("p95_s", .95)):
        result[key] = times[int(fraction*len(times))] if times else None
    # The published time is a minute. 00 to 59 seconds after it still show the same minute.
    result.update(after_minute=sum(t >= 60 for t in times), after_minute_s=sum(t - 59 for t in times if t >= 60))
    for seconds in (0, 1, 5, 30, 60, 180, 3600):
        result[f"early_gt_{seconds}"] = sum(t < -seconds for t in times)
        result[f"late_gt_{seconds}"] = sum(t > seconds for t in times)
        within = sum(t <= seconds for t in absolute)
        result[f"within_{seconds}s"] = within
        result[f"within_{seconds}s_pct"] = pct(within, scheduled)
    return result


def summarize(run: Run, top: int, output: Path | None = None) -> dict:
    arrivals: list[float] = []
    departures: list[float] = []
    stations: dict[str, list[float]] = defaultdict(list)
    lines: dict[str, list[float]] = defaultdict(list)
    worst = []
    incomplete = []
    on_time = within_one = early = 0
    scheduled = sum(len(trip.stops) - 1 for trip in run.trips.values())
    with_output = output.open("w", newline="", encoding="utf-8") if output else None
    try:
        writer = csv.DictWriter(with_output, fieldnames=COLUMNS) if with_output else None
        if writer:
            writer.writeheader()
        for key, trip in run.trips.items():
            _, route, departure = key
            trace = run.traces.get(key)
            arr = trace.arrivals if trace else []
            dep = trace.departures if trace else []
            complete = trace is not None and trace.completed(trip)
            n = len(trip.stops)
            if not complete:
                state = ("never started" if not trace else "waiting for entry" if not trace.entered
                         else "left early" if trace.left else "in traffic")
                incomplete.append(dict(line=trip.line, route=route, departure=departure, state=state,
                                       sched_start=trip.start, stops_done=len(arr), stops=n,
                                       next_stop=trip.stops[len(arr)].facility if len(arr) < n else None,
                                       last_time=trace.time if trace else None))
            train_errors = []
            for i, stop in enumerate(trip.stops):
                sa, sd = trip.start + stop.arrival, trip.start + stop.departure
                ta, td = arr[i] if i < len(arr) else None, dep[i] if i < len(dep) else None
                # Origins have no incoming leg. Terminals have no outgoing leg.
                da = ta - sa if i > 0 and ta is not None else None
                dd = td - sd if i+1 < n and td is not None else None
                row = dict(departure=departure, line=trip.line, route=route, stop_index=i, n_stops=n,
                           facility=stop.platform, station=stop.station, sched_arr=sa, act_arr=ta, dev_arr=da,
                           sched_dep=sd, act_dep=td, dev_dep=dd, arr_judged=int(i>0), dep_judged=int(i+1<n))
                if writer:
                    writer.writerow(row)
                if da is not None:
                    arrivals.append(da)
                    stations[stop.station].append(da)
                    lines[trip.line].append(da)
                    train_errors.append(da)
                    if da:
                        worst.append(dict(row, abs_dev_s=abs(da), dev_s=da))
                if dd is not None:
                    departures.append(dd)
            early += any(t < 0 for t in train_errors)
            on_time += complete and all(t == 0 for t in train_errors)
            within_one += complete and all(abs(t) <= 1 for t in train_errors)
    finally:
        if with_output:
            with_output.close()

    def rank(groups: dict[str, list[float]], label: str) -> list[dict]:
        rows = [{label: name, "arrivals": len(times), "sum_abs_dev_s": sum(map(abs, times)),
                 "mean_signed_s": round(fmean(times), 1), "early_gt_5": sum(t < -5 for t in times)}
                for name, times in groups.items()]
        return sorted(rows, key=lambda x: -x["sum_abs_dev_s"])[:top]

    a, d = block(arrivals, scheduled), block(departures, scheduled)
    count = len(run.trips)
    done = count - len(incomplete)
    a.update(trains_all_exact=on_time, trains_all_within_1s=within_one, n_early_trains=early, n_trains_judged=count)
    return dict(departures=count, started=len(run.traces), completed=done, completion_pct=pct(done, count),
                entered=sum(t.entered for t in run.traces.values()), left=sum(t.left for t in run.traces.values()),
                last_event_time_s=run.end, judged_arrivals=scheduled, realised_arrivals=len(arrivals),
                missing_arrivals=a["missing"], stop_completion_pct=pct(len(arrivals), scheduled),
                judged_departures=scheduled, realised_departures=len(departures), missing_departures=d["missing"],
                departures_before_published=d["early_gt_0"], abs_dev_seconds=a["sum_abs_s"] + a["missing"]*PENALTY,
                arrivals=a, departures_block=d, not_completed=incomplete, by_station=rank(stations, "station"),
                by_line=rank(lines, "line"), worst_arrivals=sorted(worst, key=lambda r: -r["abs_dev_s"])[:top])


def print_summary(result: dict) -> None:
    a = result["arrivals"]
    print(f"{result['completed']}/{result['departures']} trains finished. "
          f"{a['exact_0s']}/{a['n']} scheduled arrivals exactly on time.")
    d = result["departures_block"]
    print(f"After the published minute: {a['after_minute']} arrivals ({a['after_minute_s']:.0f} s beyond it), "
          f"{d['after_minute']} departures.")
    for group in result["by_station"][:8]:
        print(f"{group['station']:<32} {group['sum_abs_dev_s']:8.0f} s absolute error")
    print(f"HEADLINE abs_dev_seconds={result['abs_dev_seconds']:.0f} exact0s={a['exact_0s_pct']}% "
          f"within1s={a['within_1s_pct']}% within30={a['within_30s_pct']}% within180={a['within_180s_pct']}% "
          f"early={a['early_gt_0']} late={a['late_gt_0']} late180={a['late_gt_180']} missing={a['missing']} "
          f"departures_early={result['departures_before_published']}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("experiment", type=Path)
    parser.add_argument("--ref", type=Path)
    parser.add_argument("--working", type=Path, help="also measure against these reconstructed clocks")
    parser.add_argument("--any-trip", action="store_true",
                        help="with --working: every trip may run later than published (second-precise reconstruction)")
    parser.add_argument("--top", type=int, default=30)
    parser.add_argument("--score", action="store_true", help="also write the historical all-calls score.json")
    args = parser.parse_args()
    folder = args.experiment
    schedule, events = files(folder)
    if args.working and not args.ref:
        parser.error("--working needs the original timetable in --ref")
    run = replay(schedule, events, args.working or args.ref)
    if args.working:
        published = against_published(run, args.ref, args.any_trip)
        working = summarize(run, args.top, folder / "working.csv")
        working.update(ref=str(args.working), events=str(events), clock="reconstructed")
        (folder / "working.json").write_text(json.dumps(working, indent=2) + "\n")
        print(f"Working timetable only: {working['abs_dev_seconds']:.0f} s. Published results follow.")
        run = published
    result = summarize(run, args.top, folder / "punct.csv")
    if args.working:
        result.update(clock="published", working_schedule=str(args.working))
    result.update(experiment=str(folder), schedule=str(schedule), events=str(events),
                  ref=str(args.ref) if args.ref else None, ref_matched=len(run.trips) if args.ref else 0,
                  ref_missing=0)
    (folder / "punct.json").write_text(json.dumps(result, indent=2) + "\n")
    if args.score:
        from evaluate import report
        report(run, folder / "score.json", result)
    print_summary(result)


if __name__ == "__main__":
    main()
