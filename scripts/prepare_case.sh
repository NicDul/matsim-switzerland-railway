#!/usr/bin/env bash
# Build one timetable and route each service once. The cases differ only by selection.
set -euo pipefail
cd "$(dirname "$0")/.."
selection=${1:-}
case "$selection" in
  all) cases=(olten switzerland olten_express switzerland_express) ;;
  olten|switzerland|olten_express|switzerland_express) cases=("$selection") ;;
  *) echo "usage: $0 olten|switzerland|olten_express|switzerland_express|all" >&2; exit 2 ;;
esac

gtfs=original_data/gtfs/gtfs_fp2024_2024-03-20_04-15.zip
map=original_data/osm/rail.osm.pbf
for file in "$gtfs" "$map"; do
  [[ -s "$file" ]] || { echo "Missing $file" >&2; exit 1; }
done
read -r -a python_cmd <<< "${PY:-uv run --python 3.12 --with osmium --with pyproj --with numpy --with scipy --with shapely python}"
"${MVN:-mvn}" --batch-mode --no-transfer-progress clean package
jar=$(ls -t matsim-switzerland-railway-*.jar | head -1)
run=(java "-Xmx${HEAP:-10g}" -Djava.awt.headless=true -cp "$jar")

# Isolate intermediate files, including the GTFS extractor's directory and relation cache.
work=$(mktemp -d "$PWD/matsim_input/build.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
mkdir "$work/tmp"
cp "$gtfs" "$work/tmp/source.zip"
"${python_cmd[@]}" scripts/rail_map.py "$map" "$work/tmp/rail.osm"

"${run[@]}" ch.sbb.prepare.GenerateRailsimInput --gtfs "$work/tmp/source.zip" \
  --osm "$work/tmp/rail.osm" --out "$work/tmp"
"${python_cmd[@]}" prepare/build_tables.py --out "$work/tables" --osm "$work/tmp/rail.osm" \
  --pbf "$map" --schedule "$work/tmp/schedule_rail.xml.gz" --network "$work/tmp/network_osm.xml.gz" \
  --only A01 --only A02a --only A04 --only A05 --only A06 --only A03a --only DIR --no-case
"${run[@]}" ch.sbb.prepare.router.TrackRouter --case "$selection" --out "$work" \
  --gtfs "$gtfs" --threads "${THREADS:-4}"
for name in "${cases[@]}"; do
  python3 scripts/verify_schedule.py "$work/$name/routed/transitSchedule.xml.gz" "$work/$name/unmapped_schedule.xml.gz"
done
for name in "${cases[@]}"; do
  dest=matsim_input/$name
  mkdir -p "$dest/routed"
  if [[ "$name" == *_express ]]; then
    cp "matsim_input/${name%_express}"/{config.xml,run.properties} "$dest/"
  fi
  cp "$work/$name"/{unmapped_schedule.xml.gz,vehicles_fs1.csv} "$dest/"
  # Express-only selections can have no zero-time journeys.
  rm -f "$dest/routed/workingSchedule.xml.gz"
  cp "$work/$name"/routed/* "$dest/routed/"
done
# Keep mapping evidence for check_mapping and legal turns for the optional solver.
for table in A01 A02a A03a A04 A05 DIR; do
  mkdir -p "matsim_input/tables/$table"
  cp "$work/tables/$table/"*.csv "matsim_input/tables/$table/"
done
