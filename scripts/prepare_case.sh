#!/usr/bin/env bash
# Build the program and prepare every case of a scenario.
#
#   scripts/prepare_case.sh              # scenarios/2027
#   scripts/prepare_case.sh scenarios/2027 olten
#   CUT_BORDER=1 scripts/prepare_case.sh # keep each trip only between its first and last Swiss call
#
# A scenario is a folder with scenario.sh, config.xml, run.properties and its correction tables.
# Case "olten" of scenarios/2027 goes to matsim_input/olten_2027. Every service is routed once, so a
# train has the same track in every case.
set -euo pipefail
cd "$(dirname "$0")/.."
usage="usage: $0 [scenario folder] [case]"
SCENARIO=${1:-scenarios/2027}
SCENARIO=${SCENARIO%/}
[[ $# -le 2 && -f "$SCENARIO/scenario.sh" ]] || { echo "$usage" >&2; exit 2; }
# shellcheck source=/dev/null
source "$SCENARIO/scenario.sh"
tag=$(basename "$SCENARIO")
normalise_options=()
[[ -z "${CORRECTIONS:-}" ]] || normalise_options=(--corrections "$CORRECTIONS")
[[ "${CUT_BORDER:-0}" != 1 ]] || { tag=${tag}_ch; normalise_options+=(--cut-border); }
[[ "$tag" =~ ^[A-Za-z0-9_]+$ ]] || { echo "Name the scenario folder with letters, digits and _ only" >&2; exit 2; }

names=()
router_cases=()
for entry in "${CASES[@]}"; do
  name=${entry%%=*}
  [[ -z "${2:-}" || "$2" == "$name" ]] || continue
  names+=("$name")
  if [[ "$entry" == *=* ]]; then router_cases+=(--case "${name}_$tag=${entry#*=}"); else router_cases+=(--case "${name}_$tag"); fi
done
[[ ${#names[@]} -gt 0 ]] || { echo "$SCENARIO has no case ${2:-}" >&2; exit 2; }
for file in "$GTFS" "$MAP" "$COUNTRY" "$FLEET"; do
  [[ -s "$file" ]] || { echo "Missing $file. See $SCENARIO/scenario.sh." >&2; exit 1; }
done

# Station names contain accents. Do not depend on the encoding of the user's locale.
export PYTHONUTF8=1
# These versions produced the published results.
read -r -a python_cmd <<< "${PY:-uv run --no-project --python 3.12 --with osmium==4.4.0 --with pyproj==3.8.0 --with numpy==2.5.5 --with scipy==1.18.1 --with shapely==2.2.0 python}"
if [[ -n "${MVN:-}" ]]; then maven=("$MVN")
elif command -v mvn >/dev/null; then maven=(mvn)
else maven=(sh ./mvnw)
fi
# A failed build must not leave an older program for run_case.sh.
rm -f matsim-switzerland-railway-*.jar
"${maven[@]}" --batch-mode --no-transfer-progress clean package
jar=$(ls -t matsim-switzerland-railway-*.jar | head -1)
run=(java "-Xmx${HEAP:-10g}" -Djava.awt.headless=true -cp "$jar")

# Isolate intermediate files, including the GTFS extractor's directory and relation cache.
work=$(mktemp -d "$PWD/matsim_input/build.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
mkdir "$work/tmp"
# Keep the rail trips of the day and give their stops ids that name station and platform.
python3 prepare/gtfs_normalise.py "$GTFS" "$DAY" "$work/tmp/source.zip" "$work/timetable" ${normalise_options[@]+"${normalise_options[@]}"}
"${python_cmd[@]}" scripts/rail_map.py "$MAP" "$work/tmp/rail.osm"
"${run[@]}" ch.sbb.prepare.GenerateRailsimInput --gtfs "$work/tmp/source.zip" --date "$DAY" \
  --osm "$work/tmp/rail.osm" --area "$COUNTRY" --out "$work/tmp"
"${python_cmd[@]}" prepare/build_tables.py --out "$work/tables" --osm "$work/tmp/rail.osm" --pbf "$MAP" \
  --schedule "$work/tmp/schedule_rail.xml.gz" --network "$work/tmp/network_osm.xml.gz"
"${run[@]}" ch.sbb.prepare.router.TrackRouter "${router_cases[@]}" --out "$work" \
  --gtfs "$work/tmp/source.zip" --fleet "$FLEET" --threads "${THREADS:-4}"
for name in "${names[@]}"; do
  python3 scripts/verify_schedule.py "$work/${name}_$tag/routed/transitSchedule.xml.gz" "$work/${name}_$tag/unmapped_schedule.xml.gz"
done
for name in "${names[@]}"; do
  dest=matsim_input/${name}_$tag
  mkdir -p "$dest/routed"
  sed "s/value=\"CASE\"/value=\"${name}_$tag\"/" "$SCENARIO/config.xml" > "$dest/config.xml"
  cp "$SCENARIO/run.properties" "$work/${name}_$tag"/{unmapped_schedule.xml.gz,vehicles_fs1.csv} "$dest/"
  # Without trains that have no travel time there is no working schedule.
  rm -f "$dest/routed/workingSchedule.xml.gz"
  cp "$work/${name}_$tag"/routed/* "$dest/routed/"
  rm -rf "$dest/timetable"
  cp -R "$work/timetable" "$dest/timetable"
  echo "Prepared $dest. Run it with: scripts/run_case.sh ${name}_$tag"
done
# check_mapping.py reads these.
rm -rf "matsim_input/tables_$tag"
cp -R "$work/tables" "matsim_input/tables_$tag"
# The platform mapper of pt2matsim (see README.md) starts from the same converted files.
if [[ "${KEEP_CONVERTED:-0}" == 1 ]]; then
  rm -rf "matsim_input/tmp_$tag"
  cp -R "$work/tmp" "matsim_input/tmp_$tag"
fi
