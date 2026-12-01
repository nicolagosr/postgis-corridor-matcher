#!/usr/bin/env bash
# Builds the "metro-real" benchmark dataset from public data. Needs Docker,
# Python 3.9+ and about 1.5 GB of disk; takes a few minutes.
#
#   ./scripts/dataset/build.sh                      # 50,000 trips + 50,000 demands
#   TRIPS=5000 DEMANDS=5000 OUT=target/dataset ./scripts/dataset/build.sh
#
# Downloads and intermediate files go to ./osrm-data (git-ignored) and are
# reused on the next run. See docs/dataset.md for what each source provides.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
DATA="$ROOT/osrm-data"
OUT="${OUT:-$ROOT/dataset}"
TRIPS="${TRIPS:-50000}"
DEMANDS="${DEMANDS:-50000}"
SEED="${SEED:-42}"

OSRM_IMAGE="ghcr.io/project-osrm/osrm-backend:latest"
GDAL_IMAGE="ghcr.io/osgeo/gdal:alpine-small-latest"
POPULATION_URL="https://geodata-eu-central-1-kontur-public.s3.amazonaws.com/kontur_datasets/kontur_population_AU_20231101.gpkg.gz"
CITIES=(sydney melbourne)
PBF_sydney="https://download.bbbike.org/osm/bbbike/Sydney/Sydney.osm.pbf"
PBF_melbourne="https://download.bbbike.org/osm/bbbike/Melbourne/Melbourne.osm.pbf"

mkdir -p "$DATA" "$OUT"
OUT="$(cd "$OUT" && pwd)"
cd "$DATA"

if [[ ! -f kontur_population_AU.gpkg ]]; then
  curl -fL "$POPULATION_URL" -o kontur_population_AU.gpkg.gz
  gunzip -f kontur_population_AU.gpkg.gz
fi

# Shops, offices, amenities and commercial buildings: one "lon,lat" per place.
# For a building the first vertex is enough, the generator bins to ~500 m cells.
places() {
  docker run --rm -v "$DATA:/data" "$GDAL_IMAGE" \
    ogr2ogr -f CSV /vsistdout/ "/data/$1.osm.pbf" "$2" -select osm_id -lco GEOMETRY=AS_WKT -where "$3"
}

port=5101
osrm_args=()
activity_args=()
for city in "${CITIES[@]}"; do
  url_var="PBF_$city"
  [[ -f "$city.osm.pbf" ]] || curl -fL "${!url_var}" -o "$city.osm.pbf"

  if [[ ! -f "$city.osrm.mldgr" ]]; then
    docker run --rm -v "$DATA:/data" "$OSRM_IMAGE" osrm-extract -p /opt/car.lua "/data/$city.osm.pbf"
    docker run --rm -v "$DATA:/data" "$OSRM_IMAGE" osrm-partition "/data/$city.osrm"
    docker run --rm -v "$DATA:/data" "$OSRM_IMAGE" osrm-customize "/data/$city.osrm"
  fi

  if [[ ! -s "$city.activity.csv" ]]; then
    {
      places "$city" points \
        "other_tags LIKE '%\"shop\"=>%' OR other_tags LIKE '%\"office\"=>%' OR other_tags LIKE '%\"amenity\"=>%'"
      places "$city" multipolygons \
        "shop IS NOT NULL OR office IS NOT NULL OR amenity IS NOT NULL OR building IN ('commercial','office','retail','industrial','warehouse','hospital','university','school')"
    } | sed -nE 's/^"?[A-Z]+ ?\(+(-?[0-9.]+) (-?[0-9.]+).*/\1,\2/p' > "$city.activity.csv"
  fi

  docker rm -f "dataset-osrm-$city" > /dev/null 2>&1 || true
  docker run -d --name "dataset-osrm-$city" -p "$port:5000" -v "$DATA:/data:ro" "$OSRM_IMAGE" \
    osrm-routed --algorithm mld --threads 4 "/data/$city.osrm" > /dev/null
  osrm_args+=(--osrm "$city=http://localhost:$port")
  activity_args+=(--activity "$city=$DATA/$city.activity.csv")
  port=$((port + 1))
done
trap 'for city in "${CITIES[@]}"; do docker rm -f "dataset-osrm-$city" > /dev/null 2>&1 || true; done' EXIT

for p in $(seq 5101 $((port - 1))); do
  until curl -sf -m 2 "http://localhost:$p/nearest/v1/driving/151.2,-33.87" > /dev/null \
     || curl -s -m 2 "http://localhost:$p/nearest/v1/driving/151.2,-33.87" | grep -q '"code"'; do
    sleep 1
  done
done

python3 "$ROOT/scripts/dataset/generate.py" \
  --population "$DATA/kontur_population_AU.gpkg" \
  "${activity_args[@]}" "${osrm_args[@]}" \
  --trips "$TRIPS" --demands "$DEMANDS" --seed "$SEED" --out "$OUT"
