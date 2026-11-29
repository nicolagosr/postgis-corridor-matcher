#!/usr/bin/env bash
# Prepares an OSRM MLD dataset for the optional `osrm` compose profile.
#
#   OSRM_PBF_URL=https://download.geofabrik.de/australia-oceania/australia-latest.osm.pbf \
#     ./scripts/osrm-prepare.sh
#
# Any Geofabrik/BBBike extract works; smaller is faster. Output: ./osrm-data/region.osrm*
set -euo pipefail

PBF_URL="${OSRM_PBF_URL:?Set OSRM_PBF_URL to an .osm.pbf extract}"
REGION="${OSRM_REGION:-region}"
IMAGE="ghcr.io/project-osrm/osrm-backend:latest"
DATA_DIR="$(cd "$(dirname "$0")/.." && pwd)/osrm-data"

mkdir -p "$DATA_DIR"
if [[ ! -f "$DATA_DIR/$REGION.osm.pbf" ]]; then
  curl -fL "$PBF_URL" -o "$DATA_DIR/$REGION.osm.pbf"
fi

docker run --rm -v "$DATA_DIR:/data" "$IMAGE" osrm-extract -p /opt/car.lua "/data/$REGION.osm.pbf"
docker run --rm -v "$DATA_DIR:/data" "$IMAGE" osrm-partition "/data/$REGION.osrm"
docker run --rm -v "$DATA_DIR:/data" "$IMAGE" osrm-customize "/data/$REGION.osrm"
echo "OSRM dataset ready in $DATA_DIR ($REGION.osrm)"
