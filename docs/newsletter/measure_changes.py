"""Rebuild the figures and trip picker in changes.html from scored runs and Swiss rail records."""

import argparse
import csv
import gzip
import io
import json
import statistics
import zipfile
from collections import Counter, defaultdict
from contextlib import contextmanager
from itertools import pairwise
from pathlib import Path
from typing import NamedTuple

HERE = Path(__file__).resolve().parent
GTFS = Path("original_data/gtfs/gtfs_fp2024_2024-03-20_04-15.zip")
HISTORY = {
    "olten": ("united1-olten-day",),
    "switzerland": ("nation6",),
    "olten_express": ("github-olten", "united1-olten_express-day"),
    "switzerland_express": ("github-ch", "united1-switzerland_express-day"),
}


class Call(NamedTuple):
    name: str
    platform: str
    arrival: int
    departure: int
    actual_arrival: int
    actual_departure: int


def read(folder, stem="punct"):
    trips = defaultdict(dict)
    labels = {}
    with (folder / f"{stem}.csv").open(encoding="utf-8", newline="") as stream:
        for row in csv.DictReader(stream):
            trip, index = row["departure"], int(row["stop_index"])
            assert index not in trips[trip]
            labels[trip] = row["line"]
            assert int(row["arr_judged"]) == (index > 0)
            times = [
                float(row[k]) for k in ("sched_arr", "sched_dep", "act_arr", "act_dep")
            ]
            assert all(t.is_integer() for t in times)
            trips[trip][index] = Call(row["station"], row["facility"], *map(int, times))
    ordered = {key: [rows[i] for i in range(len(rows))] for key, rows in trips.items()}
    return ordered, labels


def score(folder, trips, stem="punct"):
    report = json.loads((folder / f"{stem}.json").read_text())
    assert report["departures"] == report["completed"] == len(trips)
    deltas = [
        s.actual_arrival - s.arrival for calls in trips.values() for s in calls[1:]
    ]
    expected = report["arrivals"]
    stats = dict(
        n=len(deltas),
        exact_0s=deltas.count(0),
        sum_abs_s=sum(map(abs, deltas)),
        late_gt_180=sum(d > 180 for d in deltas),
        max_s=max(deltas),
    )
    # The November scorer did not yet include an exact-to-the-second field.
    for key, value in stats.items():
        if key != "exact_0s" or key in expected:
            assert expected[key] == value, (folder, key, value, expected[key])
    assert min(deltas) >= 0
    assert all(
        s.actual_departure >= s.departure
        for stops in trips.values()
        for s in stops[:-1]
    )
    return dict(
        stats,
        trips=len(trips),
        late_trips=sum(
            t[-1].actual_arrival - t[-1].arrival > 180 for t in trips.values()
        ),
    )


def compare(before, after, labels):
    assert before.keys() == after.keys()
    by_line = defaultdict(Counter)
    changes = Counter()
    for trip, calls in before.items():
        for i, (a, b) in enumerate(zip(calls, after[trip], strict=True)):
            assert (a.name, a.arrival, a.departure) == (b.name, b.arrival, b.departure)
            changes["platforms"] += a.platform != b.platform
            if i:
                diff = b.actual_arrival - a.actual_arrival
                changes["later" if diff > 0 else "earlier" if diff < 0 else "same"] += 1
                x = by_line[labels[trip]]
                x["n"] += 1
                x["before"] += a.actual_arrival - a.arrival
                x["after"] += b.actual_arrival - b.arrival
    return dict(
        changes,
        lines=[
            [k, v["n"], v["before"], v["after"]] for k, v in sorted(by_line.items())
        ],
    )


def hhmmss(t):
    h, m, s = map(int, t.split(":"))
    return h * 3600 + m * 60 + s


def feed(archive, affected):
    keys = {key.rsplit("_", 1)[0]: v for key, v in affected.items()}
    assert len(keys) == len(affected)
    with zipfile.ZipFile(archive) as z:
        with z.open("trips.txt") as f:
            rows = csv.DictReader(io.TextIOWrapper(f, encoding="utf-8-sig"))
            numbers = {
                r["trip_id"]: r["trip_short_name"] for r in rows if r["trip_id"] in keys
            }
        assert numbers.keys() == keys.keys()
        # Check every call in the affected trips against the raw feed, including its stop order.
        raw = defaultdict(list)
        with z.open("stop_times.txt") as f:
            for row in csv.reader(io.TextIOWrapper(f, encoding="utf-8-sig")):
                if row[0] in keys:
                    raw[row[0]].append(
                        (int(row[4]), row[3], hhmmss(row[1]), hhmmss(row[2]))
                    )
        for key, calls in keys.items():
            assert [r[1:] for r in sorted(raw[key])] == [
                (s.platform, s.arrival, s.departure) for s in calls
            ], key
    return numbers


@contextmanager
def day(path):
    if path.suffix == ".zip":
        with zipfile.ZipFile(path) as z:
            (name,) = [
                s for s in z.namelist() if "2024-03-08" in s and s.endswith(".csv")
            ]
            with z.open(name) as f:
                yield io.TextIOWrapper(f, encoding="utf-8-sig")
    else:
        with (gzip.open if path.suffix == ".gz" else open)(
            path, "rt", encoding="utf-8-sig"
        ) as f:
            yield f


def seconds(value):
    if not value:
        return None
    date, clock = value.split()
    return (int(date[:2]) - 8) * 86400 + hhmmss(
        clock if len(clock) > 5 else clock + ":00"
    )


def records(archive, needed):
    services = defaultdict(list)
    with day(archive) as stream:
        for r in csv.DictReader(stream, delimiter=";"):
            if r["PRODUKT_ID"] != "Zug" or r["LINIEN_ID"] not in needed:
                continue
            if any(
                r[k] == "true"
                for k in ("ZUSATZFAHRT_TF", "FAELLT_AUS_TF", "DURCHFAHRT_TF")
            ):
                continue
            services[r["FAHRT_BEZEICHNER"]].append(r)
    matches = defaultdict(list)
    for service, calls in services.items():
        for a, b in pairwise(calls):
            if a["LINIEN_ID"] != b["LINIEN_ID"]:
                continue
            key = (
                a["LINIEN_TEXT"],
                a["LINIEN_ID"],
                a["BPUIC"],
                b["BPUIC"],
                seconds(a["ABFAHRTSZEIT"]),
                seconds(b["ANKUNFTSZEIT"]),
            )
            if key[-2] == key[-1]:
                status = a["AB_PROGNOSE_STATUS"] + "/" + b["AN_PROGNOSE_STATUS"]
                matches[key].append(
                    (
                        service,
                        status,
                        seconds(a["AB_PROGNOSE"]),
                        seconds(b["AN_PROGNOSE"]),
                    )
                )
    return matches


def clocks(booked, working, labels, gtfs, actuals):
    assert booked.keys() == working.keys()
    affected = {
        t: calls
        for t, calls in booked.items()
        if any(
            a.name != b.name and a.departure == b.arrival for a, b in pairwise(calls)
        )
    }
    numbers = feed(gtfs, affected)
    observed = records(actuals, set(numbers.values()))
    journeys = []
    counts = Counter()
    durations, positive, errors, finals = [], [], [], []
    for key, calls in booked.items():
        adjusted = working[key]
        for i, (a, b) in enumerate(zip(calls, adjusted, strict=True)):
            assert (
                a[:2] == b[:2] and a.arrival <= b.arrival and a.departure <= b.departure
            )
            if key not in affected:
                assert a[:4] == b[:4]
            elif 0 < i < len(calls) - 1:
                assert b.departure >= b.arrival + 15
        if key not in affected:
            continue
        assert calls[0].departure == adjusted[0].departure
        finals.append(adjusted[-1].arrival - calls[-1].arrival)
        train = key.rsplit("_", 1)[0]
        number, line = numbers[train], labels[key]
        gaps = []
        for i, (a, b) in enumerate(pairwise(calls)):
            runtime = adjusted[i + 1].arrival - adjusted[i].departure
            assert runtime > 0
            if a.departure != b.arrival or a.name == b.name:
                continue
            durations.append(runtime)
            candidates = observed[
                (
                    line,
                    number,
                    a.platform.split(":")[0],
                    b.platform.split(":")[0],
                    a.departure,
                    b.arrival,
                )
            ]
            obs = (
                candidates[0] if len(candidates) == 1 else ("", "unmatched", None, None)
            )
            _, status, left, arrived = obs
            if status == "REAL/REAL" and left is not None and arrived is not None:
                elapsed = arrived - left
                counts[
                    "positive" if elapsed > 0 else "zero" if not elapsed else "negative"
                ] += 1
                if elapsed > 0:
                    positive.append(elapsed)
                    errors.append(runtime - elapsed)
            else:
                counts["unmatched" if not obs[0] else "uncertain"] += 1
            gaps.append([i, *obs])
        journeys.append(
            dict(
                line=line,
                number=number,
                id=train,
                gaps=gaps,
                stops=[
                    [
                        a.name,
                        a.arrival,
                        a.departure,
                        b.arrival,
                        b.departure,
                        b.actual_arrival,
                        b.actual_departure,
                    ]
                    for a, b in zip(calls, adjusted, strict=True)
                ],
            )
        )
    print(len(journeys), "trips,", len(durations), "legs,", dict(counts))
    print(
        "Reconstruction",
        min(durations),
        statistics.median(durations),
        max(durations),
        "s. Final unchanged / same minute / max shift",
        finals.count(0),
        sum(t < 60 for t in finals),
        max(finals),
    )
    print(
        "Observed median",
        statistics.median(positive),
        "s. Mean absolute difference",
        round(statistics.mean(map(abs, errors)), 1),
        "s. Quicker than model",
        sum(t > 0 for t in errors),
    )
    return sorted(journeys, key=lambda j: (j["line"], j["stops"][0][2], j["id"]))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--history", type=Path, required=True, help="Saved comparison runs"
    )
    parser.add_argument("--cases", type=Path, default=Path("matsim_input"))
    parser.add_argument(
        "--clock-study", type=Path, help="Paired original and working runs on the same track plan"
    )
    parser.add_argument(
        "--actuals", type=Path, required=True, help="March 2024 ZIP or 8 March CSV[.gz]"
    )
    parser.add_argument("--gtfs", type=Path, default=GTFS)
    parser.add_argument(
        "--out", type=Path, help="Write a JSON file instead of updating the page"
    )
    args = parser.parse_args()
    data = {"results": {}}
    for case, old in HISTORY.items():
        folder = args.cases / case
        now, labels = read(folder)
        comparison = {}
        for name in old:
            older, old_labels = read(args.history / name)
            assert labels == old_labels
            comparison = compare(older, now, labels)
            comparison["before"] = score(args.history / name, older)
            data["results"][name] = comparison
            del older
        comparison["now"] = score(folder, now)
        print(
            case, comparison["now"], "changed platform labels", comparison["platforms"]
        )
        if case.endswith("_express"):
            data["results"][old[0]]["now"] = comparison["now"]
            continue
        study = args.clock_study or args.cases
        if study != args.cases:
            original, original_labels = read(study / case)
            assert labels == original_labels
            compare(now, original, labels)
            now = original
        comparison["clock_baseline"] = score(study / case, now)
        working = study / (case + "_working")
        same_clocks, working_labels = read(working)
        assert working_labels == labels
        compare(now, same_clocks, labels)
        comparison["replay"] = score(working, same_clocks)
        other_clocks, _ = read(working, "working")
        for trip, rows in other_clocks.items():
            assert all(
                a[4:] == b[4:] for a, b in zip(rows, same_clocks[trip], strict=True)
            )
        comparison["working"] = score(working, other_clocks, "working")
        if case == "switzerland":
            data["journeys"] = clocks(
                now, other_clocks, labels, args.gtfs, args.actuals
            )
    value = json.dumps(data, ensure_ascii=False, separators=(",", ":")).replace(
        "<", r"\u003c"
    )
    if args.out:
        args.out.write_text(value, encoding="utf-8")
    else:
        page = HERE / "changes.html"
        marker = '<script type="application/json" id="measurements">'
        first, rest = page.read_text(encoding="utf-8").split(marker)
        _, last = rest.split("</script>", 1)
        page.write_text(first + marker + value + "</script>" + last, encoding="utf-8")


if __name__ == "__main__":
    main()
