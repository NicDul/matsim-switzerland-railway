# Tools

Round-3 tools in `scripts/` (scoring, verification, audit) and `prepare/` (data steps).  Only the
input paths and defaults differ from the originals named in each file header; the metrics and the
data transformations are unchanged.

| script | what it does | usage |
|---|---|---|
| `evaluate.py` | reference scorer: completion, stop completion, deviation distribution (arrival **and** departure), `valid` flag against a reference schedule | `python3 scripts/evaluate.py <transitSchedule.xml.gz> <events.xml.gz> [--ref refSchedule.xml.gz] [--json out.json]` |
| `punct.py` | **round-3 metric**: per stop arrival and departure, `deviation = actual − published`; `abs_dev_seconds`, `|dev| ≤ 1/5/30 s`, late/early counts, worst early/late arrival, `departures_early`; writes `punct.csv` + `punct.json` | `python3 scripts/punct.py <run-dir> [--ref published.xml.gz] [--top 30]` |
| `late.py` | round-2 metric, kept for comparison: late-arrival statistics with the tolerances `>0 s`, `>60 s`, `>180 s`, max delay, late-seconds; writes `late.csv` + `late.json` | `python3 scripts/late.py <run-dir> [--top 30]` |
| `check_mapping.py` | static quality of a mapped schedule (invalid routes, artificial km, reversals, illegal turns, wrong-direction km, platform match) — run it on the router output **against the router's own network** | `python3 scripts/check_mapping.py <transitSchedule.xml.gz> <transitNetwork.xml.gz> [--json out.json]` |
| `verify_schedule.py` | proves that a mapped schedule is the same timetable as the unmapped reference (same departures, stop sequence, arrival **and** departure times); exits 1 on any difference | `python3 scripts/verify_schedule.py <mapped.xml.gz> [<reference.xml.gz>]` |
| `audit_safety.py` | independent physical-safety audit of a finished run (two bodies on one track, reservations without a body, teleport/acceleration plausibility, platform occupancy); writes `results.json` + `cache/` into `--out` | `python3 scripts/audit_safety.py --exp <run-dir> [--out <run-dir>/audit]` |
| `deadlocks.py` | who blocks whom, cycles, first blocked train (only useful when trains do not finish) | `python3 scripts/deadlocks.py <run-dir> [--top 20]` |

Data steps of the pipeline, in `prepare/` (each one re-runnable on its own; header = provenance):

| script | step (docs/pipeline.md) | usage |
|---|---|---|
| `restore_dwell.py` (+ `dwlib.py`) | 7 — the published GTFS station dwell times | `python3 prepare/restore_dwell.py <schedule.xml.gz> <gtfs.zip> <out.xml.gz>` |
| `verify_dwell.py` | 8 — the schedule *is* the GTFS timetable (arrival and departure, no tolerance) | `python3 prepare/verify_dwell.py <schedule.xml.gz> <gtfs.zip> [--old <old.xml.gz>]` |
| `trackpatch.py` | 9 — passing loops from real OSM tracks (`corrections/second_tracks.json`) | `python3 prepare/trackpatch.py <sched-in> <net-in> <sched-out> <net-out> <spec.json …> [--check]` |
| `routepatch.py` | 10 — route patches F1/F2/F4/F5 (`corrections/f*.json`) | `python3 prepare/routepatch.py <sched-in> <net-in> <sched-out> <net-out> <spec.json …>` |
| `fix_stops.py` (+ `stoplib.py`) | 11 — stop positions inside the platform track | `python3 prepare/fix_stops.py <sched-in> <net-in> <sched-out> <net-out> --vehicles <csv> [--clearance 10]` |
| `fix_offmodel_speed.py` | 12 — off-model link speed from the published running time | `python3 prepare/fix_offmodel_speed.py <schedule> <net-in> <net-out> [--vehicles <csv>]` |
| `fix_ext_length.py` | 13 — off-model hop length 1.096 × straight line (Switzerland) | `python3 prepare/fix_ext_length.py <net-in> <net-out> [--factor 1.096]` |
| `fix_reversals.py` | 6 — honest reversal geometry (round 2) | `python3 prepare/fix_reversals.py --exp <routed-dir> --out <sched.xml.gz>` |
| `build_tables.py` (+ `tables/`) | 2 — the static tables and the Olten case schedule | `uv run --python 3.12 --with … python prepare/build_tables.py --out matsim_input/tables` |

`check_mapping.py` reads the direction table from `matsim_input/tables/DIR/direction_final.csv`;
override the location with `RAIL_TABLES=/path/to/tables`.

Driver scripts for the four cases

* `scripts/prepare_case.sh all` builds the timetable, track tables and routes once, then selects the Olten, national and express cases.
* `scripts/run_case.sh switzerland` simulates and scores the published plan. It checks train length and track ownership as the simulation runs. Set `FULL_EVENTS=1` to save all movements for offline analysis.
* `scripts/run_case.sh switzerland --reconstruct` runs a separate working timetable. In the sibling folder, `punct.csv` uses the original clock and `working.csv` uses the rebuilt clock. This also works with `olten`.

Requirements: JDK 25 and Maven on PATH (or set `MVN` to the Maven executable), `uv` for the Python builders.

### Solver-assisted track assignment

Run `scripts/run_case.sh olten --solve` after a baseline simulation. The optional third
argument selects a matching baseline's `sectionlock_denials.csv`. Use `switzerland` for
the national case. The command uses OR-Tools CP-SAT via uv, writes the candidate to
`matsim_input/<case>_solver/`, checks the published timetable, runs RailSim, and scores
and audits the result. Rerunning the command replaces that experiment's output.

The candidate generator looks for a train already using a different path between the same
two directed links near a denied reservation. It searches up to 100 links on either side,
preserves every stop link, checks the junction turn table, and limits the change in
segment length to 15%. CP-SAT selects at most one diversion per transit route, shared
by its departures. It maximizes the number of baseline denied polls for which one
participant leaves the disputed physical track, then minimizes the number of edits.
A five-second poll can repeat many times during a single wait.

Candidate coverage measures past contention. New conflicts, train length, acceleration,
and downstream delay are evaluated by replaying the entire day. Compare completion,
arrival and departure deviation, and the physical audit before adopting an assignment.

For a second pass, supply a fourth argument containing the candidate replay's denials.
The solver charges a penalty when both trains would occupy a newly shared resource
that produced a denial during that replay. The result goes to
`matsim_input/<case>_solver_feedback/`. Both denial files must use the same network,
routes and departure identifiers as the prepared case.

To test a smaller assignment, pass `--retain-station-gains` in place of the replay
denial file. This uses the baseline and first candidate's `punct.csv` files to retain
diversions whose next scheduled station had less total absolute arrival deviation.
It writes a fresh simulation to `matsim_input/<case>_solver_pruned/`. A station's
aggregate delay includes other trains, so use the replay to measure the retained subset.

For the saved Olten case, the matching baseline denial log is in the leaves-traffic
replay. These commands reproduce the two measured steps from the prepared inputs.

```bash
OL=matsim_input/olten_leavesfix/output/sectionlock_denials.csv
scripts/run_case.sh olten --solve "$OL"
scripts/run_case.sh olten --solve "$OL" --retain-station-gains
```

Across 612 departures and 5,459 stop calls, the first pass changed 19 routes and
reduced total absolute arrival deviation from 43,027 to 35,107 seconds. Retaining
nine of those routes reduced it to 28,382 seconds. Arrivals over three minutes late
fell from 99 to 40. Bern's aggregate delay returned to its baseline level and
Olten's fell from 12,547 to 4,712 seconds. Both candidates completed every stop.

For Switzerland, the matching archived baseline denials are at
`swarm/r3/P4/ref/ch-ahead/sectionlock_denials.csv`. The nine-route candidate
completed all 2,541 departures but increased total absolute arrival deviation
from 73,530 to 79,504 seconds. The station-based subset retained only the 22:47
Schaffhausen–Zürich HB service. Its replay matched every baseline stop's arrival
and departure deviation and reduced denied lock polls from 6,840 to 6,818.
The original national assignment remains the preferred one for this timetable.
