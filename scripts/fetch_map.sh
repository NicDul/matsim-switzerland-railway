#!/usr/bin/env bash
# Make a current rail map of Switzerland and the regions around it from OpenStreetMap.
#
#   scripts/fetch_map.sh original_data/osm/rail_2028.osm.pbf
#   scripts/fetch_map.sh original_data/osm/rail_2028.osm.pbf switzerland liechtenstein germany/bayern/schwaben
#
# Needs osmium-tool (https://osmcode.org/osmium-tool/). Downloads about 3 GB from Geofabrik, keeps the railways and the
# train routes, and deletes the downloads. Regions are paths on https://download.geofabrik.de/europe/.
# The map does not reach far abroad. Prepare with CUT_BORDER=1, or add the regions that the trains pass.
set -euo pipefail
target=${1:?name the new map, for example original_data/osm/rail_2028.osm.pbf}
shift
regions=("$@")
[[ $# -gt 0 ]] || regions=(switzerland liechtenstein austria italy/nord-ovest france/alsace france/franche-comte
  france/rhone-alpes germany/baden-wuerttemberg/freiburg-regbez germany/baden-wuerttemberg/tuebingen-regbez)
[[ ! -e "$target" ]] || { echo "$target exists" >&2; exit 2; }
command -v osmium >/dev/null || { echo "Install osmium-tool first" >&2; exit 2; }
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
parts=()
for region in "${regions[@]}"; do
  part=$work/${region//\//_}
  curl -fsSL --retry 3 -o "$part.osm.pbf" "https://download.geofabrik.de/europe/$region-latest.osm.pbf"
  osmium tags-filter --no-progress "$part.osm.pbf" w/railway r/route=train -o "$part.rail.osm.pbf"
  rm "$part.osm.pbf"
  parts+=("$part.rail.osm.pbf")
  echo "$region"
done
osmium merge --no-progress "${parts[@]}" -o "$work/map.osm.pbf"
# Two regions of different days can hold two versions of one object.
osmium check-refs --no-progress "$work/map.osm.pbf" || true
osmium fileinfo -e --no-progress "$work/map.osm.pbf" | grep -E "Multiple versions|Number of"
mv "$work/map.osm.pbf" "$target"
echo "Wrote $target"
