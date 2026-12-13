#!/usr/bin/env bash
# Run, score and audit one case against the original timetable.
#
#   scripts/run_case.sh olten
#   HEAP=12g scripts/run_case.sh switzerland
#   FULL_EVENTS=1 scripts/run_case.sh olten  # also keep all movements for offline analysis
#   scripts/run_case.sh olten --reconstruct  # separate run with feasible station times
#
# Requires `scripts/prepare_case.sh <case>` to have been run (matsim_input/<case>/routed/).
# Writes, inside matsim_input/<case>/: sim.log, output/, score.json, score.txt, punct.csv, punct.json,
# punct.txt and output/audit.json. Full events use the offline audit and deadlock report.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"

CASE=${1:-}
case "$CASE" in
  olten|switzerland|olten_express|switzerland_express) ;;
  *) echo "usage: $0 <olten|switzerland|olten_express|switzerland_express>" >&2; exit 2 ;;
esac


if [[ "$CASE" == switzerland* ]]; then HEAP=${HEAP:-12g}; else HEAP=${HEAP:-8g}; fi
CASE_DIR="matsim_input/$CASE"
JAR=$(ls -1t matsim-switzerland-railway-*.jar 2>/dev/null | head -1 || true)
[ -n "$JAR" ] || { echo "no jar - run scripts/prepare_case.sh $CASE" >&2; exit 3; }
for f in "$CASE_DIR/config.xml" "$CASE_DIR/run.properties" "$CASE_DIR/routed/transitSchedule.xml.gz"; do
  [ -e "$f" ] || { echo "missing $f - run scripts/prepare_case.sh $CASE" >&2; exit 3; }
done

# Keep the same reference when testing a reconstructed schedule or another track assignment.
REF="$CASE_DIR/unmapped_schedule.xml.gz"
[ -e "$REF" ] || { echo "missing $REF - run scripts/prepare_case.sh $CASE" >&2; exit 3; }

# Experiments write to a sibling case. Keep the reference and the baseline results intact.
score_options=()
SOURCE=
if [ "${2:-}" = "--reconstruct" ] && [ "$#" -eq 2 ]; then
  SOURCE=$CASE_DIR
  CASE_DIR="${SOURCE}_working"
  WORKING="$ROOT/$SOURCE/routed/workingSchedule.xml.gz"
  [ -s "$WORKING" ] || { echo "No reconstructed schedule. Prepare a case with zero-second legs first." >&2; exit 3; }
  score_options=(--working "$WORKING")
elif [ "${2:-}" = "--solve" ]; then
  DENIALS=${3:-"$CASE_DIR/output/sectionlock_denials.csv"}
  [ -r "$DENIALS" ] || { echo "missing baseline lock denials: $DENIALS" >&2; exit 3; }
  [ "$#" -le 4 ] || { echo "unexpected solver arguments" >&2; exit 2; }
  SOURCE=$CASE_DIR
  CASE_DIR="${SOURCE}_solver"
  solver_options=()
  if [ "${4:-}" = "--retain-station-gains" ]; then
    solver_options=(--retain-station-gains "$SOURCE/punct.csv" "$CASE_DIR/punct.csv")
    CASE_DIR="${CASE_DIR}_pruned"
  elif [ "$#" -eq 4 ]; then
    solver_options=(--feedback "$4")
    CASE_DIR="${CASE_DIR}_feedback"
  fi
elif [ "$#" -ne 1 ]; then
  echo "usage: $0 <olten|switzerland|olten_express|switzerland_express> [--reconstruct | --solve [baseline-denials.csv [replay-denials.csv]]]" >&2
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
elif [ "${2:-}" = "--solve" ]; then
  uv run --python 3.12 --with ortools==9.15.6755 python prepare/solve_conflicts.py \
    "$SOURCE" "$DENIALS" "$CASE_DIR/routed/transitSchedule.xml.gz" ${solver_options[@]+"${solver_options[@]}"} | tee "$CASE_DIR/solver.log"
  python3 scripts/verify_schedule.py "$CASE_DIR/routed/transitSchedule.xml.gz" "$REF"
fi

case "${FULL_EVENTS:-0}" in
  0) compact=true ;;
  1) compact=false ;;
  *) echo "FULL_EVENTS must be 0 or 1" >&2; exit 2 ;;
esac
cd "$CASE_DIR"
rm -rf output score.json score.txt punct.csv punct.json punct.txt working.csv working.json audit audit.log deadlocks.txt deadlocks.json
START=$(date +%s)
java -ea ${JAVA_OPTS:-} -Drail.compact="$compact" -Xmx"$HEAP" -Djava.awt.headless=true -cp "../../$JAR" \
  ch.sbb.run.RunSwitzerlandRailway config.xml > sim.log 2>&1 || { tail -20 sim.log >&2; exit 4; }
echo "Simulation finished in $(($(date +%s)-START)) seconds."
python3 ../../scripts/punct.py "$PWD" --ref "../../$REF" --score ${score_options[@]+"${score_options[@]}"} | tee punct.txt
if [[ "$compact" == true ]]; then
  cat output/audit.json
else
  python3 ../../scripts/audit_safety.py --exp "$PWD" --out audit > audit.log 2>&1 || {
    tail -5 audit.log >&2
    exit 7
  }
  python3 ../../scripts/deadlocks.py "$PWD" > /dev/null
fi
rm -rf output/ITERS output/tmp
