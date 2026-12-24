#!/usr/bin/env python3
"""Accept a run only if its audit and its score cover the same complete set of trains.

Writes run.json with the verdict and the checksum of every input and result. A failed
run leaves no run.json. Repeat the check later with --verify to detect changed files.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path

VIOLATIONS = ("conflicting_owners", "unreserved", "released_under_train", "open_at_end", "off_route",
              "wrong_length", "jumps", "unfinished_trains")
INPUTS = ("config.xml", "run.properties", "vehicles_fs1.csv", "routed/transitSchedule.xml.gz",
          "routed/transitNetwork.xml.gz", "routed/transitVehicles.xml.gz")
RESULTS = ("output/audit.json", "punct.csv", "punct.json")


def digest(path: Path) -> str:
    total = hashlib.sha256()
    with path.open("rb") as stream:
        while data := stream.read(1024 * 1024):
            total.update(data)
    return total.hexdigest()


def problems(audit: dict, score: dict) -> list[str]:
    found = []
    if audit.get("passed") is not True:
        found.append("the audit did not pass")
    # A missing key is as bad as a violation. It means that the check did not run.
    found += [f"{key} = {audit.get(key)}" for key in VIOLATIONS if audit.get(key) != 0]
    found += [f"{key} = {audit.get(key)}" for key in ("train_states", "track_updates", "occupied_segments")
              if not audit.get(key)]
    # Runs without clearance zones only count shared crossings. Older runs did not look.
    if audit.get("clearance_zones"):
        found += [f"{key} = {audit.get(key)}" for key in ("shared_crossings", "fouled_zones") if audit.get(key) != 0]
    trains = audit.get("scheduled_trains")
    counts = dict(audit_finished=audit.get("finished_trains"), scored=score["departures"],
                  completed=score["completed"])
    if not trains or any(n != trains for n in counts.values()):
        found.append(f"{trains} audited trains, but {counts}")
    found += [f"{key} = {score[key]}" for key in ("missing_arrivals", "missing_departures") if score[key]]
    return found


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run", type=Path)
    parser.add_argument("--jar", type=Path)
    parser.add_argument("--ref", type=Path)
    parser.add_argument("--verify", action="store_true", help="compare the files with an existing run.json")
    args = parser.parse_args()
    folder = args.run
    record = folder / "run.json"
    audit = json.loads((folder / "output/audit.json").read_text())
    score = json.loads((folder / "punct.json").read_text())
    if found := problems(audit, score):
        raise SystemExit("Run rejected: " + "; ".join(found))

    if args.verify:
        saved = json.loads(record.read_text())["sha256"]
        changed = [name for name, old in saved.items()
                   if not (folder / name).is_file() or digest(folder / name) != old]
        if changed:
            raise SystemExit("Changed since the run: " + ", ".join(changed))
        print(f"{len(saved)} files unchanged since the audited run.")
        return

    if not args.jar or not args.ref:
        parser.error("--jar and --ref are required to record a run")
    files = [folder / name for name in (*INPUTS, *RESULTS)] + [Path(score["events"]), args.jar, args.ref]
    sums = {os.path.relpath(path, folder): digest(path) for path in files}
    arrivals = score["arrivals"]
    record.write_text(json.dumps(dict(
        passed=True, trains=score["departures"], judged_arrivals=score["judged_arrivals"],
        exact_arrivals=arrivals["exact_0s"], early_arrivals=arrivals["early_gt_0"],
        early_departures=score["departures_before_published"], late_over_180s=arrivals["late_gt_180"],
        arrivals_after_minute=arrivals["after_minute"], seconds_after_minute=arrivals["after_minute_s"],
        absolute_error_s=score["abs_dev_seconds"], audit=audit, sha256=sums), indent=2) + "\n")
    print(f"AUDIT PASSED for all {audit['scheduled_trains']} trains on {audit['physical_tracks']} tracks: "
          f"{audit['train_states']} train states, {audit['track_updates']} track updates, "
          f"{audit['occupied_segments']} occupied segments, no violation.")
    if audit.get("clearance_zones"):
        print(f"Clearance held at {audit['clearance_zones']} junctions and crossings.")
    elif audit.get("shared_crossings"):
        print(f"WARNING: {audit['shared_crossings']} times two trains met on one crossing. "
              "Set clearance in run.properties to keep them apart.")


if __name__ == "__main__":
    main()
