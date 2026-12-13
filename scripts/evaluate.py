#!/usr/bin/env python3
"""Historical benchmark, including origins. The primary arrival metric is in punct.py."""

from __future__ import annotations

import argparse
import json
import re
from collections import defaultdict
from pathlib import Path
from statistics import fmean

if __package__:
    from .punct import PENALTY, block, pct, summarize
    from .timetable import Run, replay
else:
    from punct import PENALTY, block, pct, summarize
    from timetable import Run, replay


def report(run: Run, output: Path | None, result: dict) -> dict:
    """Keep the original benchmark denominator for comparisons to archived score.json files."""
    arrivals: list[float] = []
    departures: list[float] = []
    finals = []
    categories = defaultdict(lambda: dict(departures=0, completed=0))
    scheduled = sum(len(trip.stops) for trip in run.trips.values())
    for key, trip in run.trips.items():
        cat = re.match(r"[A-Za-z]+", trip.line)
        group = categories[cat[0] if cat else "?"]
        group["departures"] += 1
        trace = run.traces.get(key)
        if trace:
            group["completed"] += trace.completed(trip)
            arrivals.extend(t - trip.start - s.arrival for s, t in zip(trip.stops, trace.arrivals))
            departures.extend(t - trip.start - s.departure for s, t in zip(trip.stops, trace.departures))
            if len(trace.arrivals) == len(trip.stops):
                finals.append(max(0., trace.arrivals[-1] - trip.start - trip.stops[-1].arrival))

    a, d = block(arrivals, scheduled), block(departures, scheduled)
    positive = [max(t, 0.) for t in arrivals]
    delay = block(positive, scheduled)
    penalty = PENALTY * a["missing"]
    score = {k: result[k] for k in ("departures", "started", "completed", "completion_pct",
                                     "last_event_time_s", "not_completed")}
    score.update(
        valid=True, invalid_reason="", by_category=categories,
        stop_arrivals_scheduled=scheduled, stop_arrivals_realised=len(arrivals),
        stop_completion_pct=pct(len(arrivals), scheduled),
        score=round((sum(min(t, PENALTY) for t in positive) + penalty) / scheduled, 2),
        score_uncapped=round((sum(positive) + penalty) / scheduled, 2),
        score_abs=round((a["sum_abs_s"] + penalty) / scheduled, 2),
        mean_arrival_delay_s=delay["mean_abs_s"], median_arrival_delay_s=delay["median_signed_s"],
        p95_arrival_delay_s=delay["p95_s"], max_arrival_delay_s=delay["max_s"],
        share_arrivals_delay_gt_180s=round(a["late_gt_180"]/len(arrivals), 4) if arrivals else None,
        mean_final_stop_delay_s=round(fmean(finals), 2) if finals else None, min_raw_delay_s=a["min_s"],
        early_arrivals_gt_60s=a["early_gt_60"], on_time_3min_pct=pct(sum(t < 180 for t in arrivals), scheduled),
        arrivals_gt_1h_late=a["late_gt_3600"], mean_arrival_deviation_s=a["mean_signed_s"],
        mean_abs_arrival_deviation_s=a["mean_abs_s"], median_arrival_deviation_s=a["median_signed_s"],
        p05_arrival_deviation_s=a["p05_s"], p95_arrival_deviation_s=a["p95_s"],
        worst_early_s=a["min_s"], exact_0s=a["exact_0s"], departure_deviations=len(departures),
        mean_departure_deviation_s=d["mean_signed_s"], median_departure_deviation_s=d["median_signed_s"],
        max_departure_delay_s=d["max_s"], worst_early_departure_s=d["min_s"],
        late_departures_gt_60s=d["late_gt_60"], early_departures_gt_60s=d["early_gt_60"])
    for seconds in (1, 5, 30, 60, 180):
        for side in ("early", "late"):
            score[f"{side}_gt_{seconds}s"] = a[f"{side}_gt_{seconds}"]
        score[f"share_in_{seconds}s"] = round(a[f"within_{seconds}s"] / scheduled, 4)
    if output:
        output.write_text(json.dumps(score, indent=2) + "\n")
    return score


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("schedule", type=Path)
    parser.add_argument("events", type=Path)
    parser.add_argument("--json", type=Path)
    parser.add_argument("--stuck", type=int, default=15)
    parser.add_argument("--ref", type=Path)
    parser.add_argument("--case", choices=("olten", "switzerland", "olten_all", "switzerland_all"))
    args = parser.parse_args()
    if args.case and not args.ref:
        args.ref = Path(__file__).resolve().parents[1] / "matsim_input" / args.case / "unmapped_schedule.xml.gz"
    try:
        run = replay(args.schedule, args.events, args.ref)
    except ValueError as error:
        if args.json:
            args.json.write_text(json.dumps(dict(valid=False, invalid_reason=str(error))) + "\n")
        raise SystemExit(str(error)) from error
    score = report(run, args.json, summarize(run, 0))
    print(f"{score['completed']}/{score['departures']} completed. "
          f"Historical mean delay {score['score']} s, absolute deviation {score['score_abs']} s per call.")
    for train in score["not_completed"][:args.stuck]:
        print(train["departure"], train["state"], train["stops_done"], "/", train["stops"])


if __name__ == "__main__":
    main()
