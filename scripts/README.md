# Tools

## Prepare and run

| Command | What it does |
|---|---|
| `scripts/fetch_map.sh <new map>` | Makes a current rail map of Switzerland and its neighbours from OpenStreetMap |
| `scripts/prepare_case.sh [scenario folder] [case]` | Builds the program, runs its tests and prepares the cases. `CUT_BORDER=1` keeps trains only inside Switzerland. `KEEP_CONVERTED=1` keeps the converted timetable and map |
| `scripts/run_case.sh <case>` | Simulates, scores and checks a case. `FULL_EVENTS=1` also saves every movement, which takes several gigabytes for the country |
| `scripts/working_times.sh <case>` | Runs every train alone, picks a second for each call inside its published minute and lists the calls that cannot keep it. By itself this makes no train more punctual |
| `scripts/run_case.sh <case> --reconstruct <schedule> <suffix>` | Runs the case with those times, in `matsim_input/<case>_<suffix>` |
| `prepare/request_stops.py <case> <NeTEx.zip> <new case> --late <calls.csv>` | Makes a copy in which trains pass a request stop where they would otherwise miss the minute |

Environment variables: `HEAP` (Java memory), `THREADS` (router), `WORKERS` (working times), `MVN`, `PY` and `JAVA_OPTS`.

The full chain for the country:

```bash
scripts/prepare_case.sh
scripts/working_times.sh switzerland_2027
python3 prepare/request_stops.py matsim_input/switzerland_2027 <NeTEx.zip> matsim_input/switzerland_2027_pass \
  --late matsim_input/switzerland_2027/seconds/calls.csv
scripts/working_times.sh switzerland_2027_pass
scripts/run_case.sh switzerland_2027_pass --reconstruct matsim_input/switzerland_2027_pass/seconds/transitSchedule.xml.gz sec
```

## Find out why a train is late

1. `punct.csv` lists every call with its deviation. With `--reconstruct`, `working.csv` compares with the times in seconds.
2. `matsim_input/<case>/seconds/`, written by `working_times.sh`, lists the calls that miss their minute even when the train runs
   alone. Check the vehicle, the path and the speed limits of the map.
3. If it is late only in traffic, `JAVA_OPTS="-Drail.waits=waits.csv" scripts/run_case.sh <case>` writes who waited for whom. The
   first wait on a leg often explains the later ones. The reasons are `zone` (another train holds the clearance zone), `turn`
   (another train is due first at this junction) and `deadlock` (the move could trap trains). A track that is simply
   occupied is not listed.
4. `-Drail.only=<file>` in `JAVA_OPTS` runs only the departures listed in the file, one id per line. This is quick, but it hides the
   delays that the missing trains cause. Judge a change by a run of the whole day.

A departure attribute `rail.timingPoint.N` with the value `link@second` in the schedule makes a train wait before that link until the
given second. N is the index of the call it is driving to. Use it where two trains cross at a station without a published stop.

## Analysis

| Script | What it does |
|---|---|
| `punct.py <run>` | The main score: deviation of every arrival and departure from the timetable, and arrivals after their minute |
| `check_run.py <run> --verify` | Checks that a run passed and that no file changed since |
| `evaluate.py <schedule> <events>` | Second scorer, written independently: completion and deviations |
| `check_mapping.py <schedule> <network>` | Quality of the routes: gaps, reversals, illegal turns, wrong direction, platform |
| `verify_schedule.py <schedule> [<reference>]` | Proves that a routed timetable has the same trains, stops and times as the reference |
| `audit_safety.py --exp <run>` | Second check of a run with `FULL_EVENTS=1` |
| `deadlocks.py <run>` | Who blocks whom, if trains do not finish |
| `rail_map.py <map.pbf> <out.osm>` | Converts the map for preparation |

`check_mapping.py` reads the table of directions from `matsim_input/tables_<scenario>`. Set `RAIL_TABLES` to that folder.

## Tests

`prepare_case.sh` runs the Java tests. Both suites from the root of the repository:

```bash
sh ./mvnw test
uv run --no-project --python 3.12 --with osmium==4.4.0 --with pyproj==3.8.0 --with numpy==2.5.5 \
  --with scipy==1.18.1 --with shapely==2.2.0 python -m unittest discover -s src/test/python
```
