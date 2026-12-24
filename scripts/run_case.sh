#!/usr/bin/env bash
# Run, score and audit one case against the original timetable.
#
#   scripts/run_case.sh olten_2027
#   HEAP=12g scripts/run_case.sh switzerland_2027
#   FULL_EVENTS=1 scripts/run_case.sh olten_2027          # also keep all movements for offline analysis
#   scripts/run_case.sh olten_2027 --reconstruct          # trains without travel time get estimated times
#   scripts/run_case.sh olten_2027 --reconstruct output/x/transitSchedule.xml.gz sec
#                                                         # another timetable, in matsim_input/olten_2027_sec
#   scripts/run_case.sh switzerland_2027_reference --seconds
#                                                         # the prepared timetable itself has times with seconds
#
# The first argument is a folder of matsim_input, prepared with scripts/prepare_case.sh.
# Writes into that folder: sim.log, output/, score.json, punct.csv, punct.json, punct.txt,
# output/audit.json and run.json. The last one exists only after a run that passed every check.
# Full events add the offline audit and deadlock report.
set -euo pipefail
export PYTHONUTF8=1
ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"

CASE=${1:-}
usage="usage: $0 <folder of matsim_input> [--seconds | --reconstruct [schedule.xml.gz [suffix]]]"
[[ "$CASE" =~ ^[A-Za-z0-9_]+$ ]] || { echo "$usage" >&2; exit 2; }
if [[ "$CASE" == switzerland* ]]; then HEAP=${HEAP:-12g}; else HEAP=${HEAP:-8g}; fi
CASE_DIR="matsim_input/$CASE"
JAR=$(ls -1t matsim-switzerland-railway-*.jar 2>/dev/null | head -1 || true)
[ -n "$JAR" ] || { echo "no jar - run scripts/prepare_case.sh" >&2; exit 3; }
for f in "$CASE_DIR/config.xml" "$CASE_DIR/run.properties" "$CASE_DIR/routed/transitSchedule.xml.gz"; do
  [ -e "$f" ] || { echo "missing $f - run scripts/prepare_case.sh" >&2; exit 3; }
done

# Keep the same reference when testing a reconstructed schedule or another track assignment.
REF="$CASE_DIR/unmapped_schedule.xml.gz"
[ -e "$REF" ] || { echo "missing $REF - run scripts/prepare_case.sh" >&2; exit 3; }

# Experiments write to a sibling case. Keep the reference and the baseline results intact.
score_options=()
SOURCE=
if [ "${2:-}" = "--reconstruct" ] && [ "$#" -ge 2 ] && [ "$#" -le 4 ]; then
  # Optional: another reconstructed schedule and the suffix of its sibling case (default: the router's working copy).
  SOURCE=$CASE_DIR
  CASE_DIR="${SOURCE}_${4:-working}"
  WORKING="${3:-$ROOT/$SOURCE/routed/workingSchedule.xml.gz}"
  [[ "$WORKING" == /* ]] || WORKING="$ROOT/$WORKING"
  [ -s "$WORKING" ] || { echo "No reconstructed schedule. Prepare a case with zero-second legs first." >&2; exit 3; }
  score_options=(--working "$WORKING")
  # A schedule given on the command line may move any trip within its minutes, not only zero-time legs.
  [ -z "${3:-}" ] || score_options+=(--any-trip)
elif [ "${2:-}" = "--seconds" ] && [ "$#" -eq 2 ]; then
  score_options=(--working "$ROOT/$CASE_DIR/routed/transitSchedule.xml.gz" --any-trip)
elif [ "$#" -ne 1 ]; then
  echo "$usage" >&2
  exit 2
fi
mkdir -p "$CASE_DIR"
# Scoring and cleanup write fixed filenames in this case. Keep the lock descriptor open
# until the driver exits, including during post-processing.
exec 9>"$CASE_DIR/.run.lock"
python3 - <<'LOCK'
import fcntl
import sys

try:
    fcntl.flock(9, fcntl.LOCK_EX | fcntl.LOCK_NB)
except BlockingIOError:
    sys.exit("Another run is writing this case.")
LOCK

if [ -n "$SOURCE" ]; then
  mkdir -p "$CASE_DIR/routed"
  cp "$SOURCE/config.xml" "$SOURCE/run.properties" "$SOURCE/vehicles_fs1.csv" "$CASE_DIR/"
  for f in transitNetwork.xml.gz transitVehicles.xml.gz; do
    ln -sfn "../../$CASE/routed/$f" "$CASE_DIR/routed/$f"
  done
  ln -sfn "../$CASE/unmapped_schedule.xml.gz" "$CASE_DIR/unmapped_schedule.xml.gz"
fi
if [ "${2:-}" = "--reconstruct" ]; then
  cp "$WORKING" "$CASE_DIR/routed/transitSchedule.xml.gz"
fi

case "${FULL_EVENTS:-0}" in
  0) compact=true ;;
  1) compact=false ;;
  *) echo "FULL_EVENTS must be 0 or 1" >&2; exit 2 ;;
esac
cd "$CASE_DIR"
rm -rf output run.json score.json score.txt punct.csv punct.json punct.txt working.csv working.json audit audit.log deadlocks.txt deadlocks.json
START=$(date +%s)
java -ea ${JAVA_OPTS:-} -Drail.audit=true -Drail.compact="$compact" -Xmx"$HEAP" -Djava.awt.headless=true -cp "../../$JAR" \
  ch.sbb.run.RunSwitzerlandRailway config.xml > sim.log 2>&1 || {
    status=$?
    tail -20 sim.log >&2
    if [ "$status" -gt 128 ]; then
      echo "Java was stopped from outside by signal $((status - 128)). Nothing was verified. Run the case again." >&2
    else
      echo "Simulation or audit failed. See $CASE_DIR/sim.log" >&2
    fi
    exit 4
  }
echo "Simulation finished in $(($(date +%s)-START)) seconds."
python3 ../../scripts/punct.py "$PWD" --ref "../../$REF" --score ${score_options[@]+"${score_options[@]}"} | tee punct.txt
python3 ../../scripts/check_run.py "$PWD" --jar "../../$JAR" --ref "../../$REF"
if [[ "$compact" == false ]]; then
  python3 ../../scripts/audit_safety.py --exp "$PWD" --out audit > audit.log 2>&1 || {
    tail -5 audit.log >&2
    exit 7
  }
  python3 ../../scripts/deadlocks.py "$PWD" > /dev/null
fi
rm -rf output/ITERS output/tmp
