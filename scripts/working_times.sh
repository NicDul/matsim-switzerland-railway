#!/usr/bin/env bash
# Give a prepared case times with seconds, inside its published minutes.
#
#   scripts/working_times.sh olten_2027                       # writes matsim_input/olten_2027/seconds/
#   scripts/run_case.sh olten_2027 --reconstruct matsim_input/olten_2027/seconds/transitSchedule.xml.gz sec
#
# The feed gives whole minutes, so many legs are booked a few seconds shorter than the train needs. This simulates
# every train alone, reads its fastest running time on each leg and picks the second of every call accordingly.
# Published minutes do not change. calls.csv lists the calls that cannot keep their minute even then. WORKERS (default 4) trains run at the same time. HEAP sets the Java memory.
set -euo pipefail
cd "$(dirname "$0")/.."
export PYTHONUTF8=1
case=matsim_input/${1:?name a folder of matsim_input}
jar=$(ls -t matsim-switzerland-railway-*.jar | head -1)
log4j=$(mktemp)
trap 'rm -f "$log4j"' EXIT
cat > "$log4j" <<'XML'
<Configuration status="WARN"><Appenders><Console name="c"/></Appenders><Loggers><Root level="warn"><AppenderRef ref="c"/></Root></Loggers></Configuration>
XML
mkdir -p "$case/solo"
java -ea -Xmx"${HEAP:-6g}" -Djava.awt.headless=true -Dlog4j2.configurationFile="$log4j" -cp "$jar" \
  ch.sbb.run.SoloTrains "$case/config.xml" "$case/solo" "${WORKERS:-4}" > "$case/solo/solo.log" 2>&1 || {
    tail -20 "$case/solo/solo.log" >&2
    exit 4
  }
rm -rf "$case/solo/tmp"
uv run --no-project --python 3.12 --with numpy==2.5.5 --with scipy==1.18.1 python prepare/reconstruct_seconds.py \
  "$case" "$case/solo/legs.csv" "$case/seconds"
